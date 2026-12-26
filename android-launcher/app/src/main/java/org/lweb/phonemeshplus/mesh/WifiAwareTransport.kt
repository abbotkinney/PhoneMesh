package org.lweb.phonemeshplus.mesh

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySession
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareNetworkInfo
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wi-Fi Aware discovery plus a real IPv6 TCP data path for voice-sized PhoneMesh packets.
 * Small setup messages use NAN follow-up; once a data path is ready, packet bytes use the socket.
 * Application payloads remain end-to-end encrypted by the PhoneMesh voice/SOS envelope.
 */
class WifiAwareTransport(
    context: Context,
    private val serviceName: String = "com.lweb.phonemesh.native.v1",
    private val localNodeHash: ByteArray = ByteArray(8)
) : MeshTransport {
    override val transportId: String = "android-wifi-aware"
    override fun estimateFanout(): Int = peers.size

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(WifiAwareManager::class.java)
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val running = AtomicBoolean(false)
    private val messageIds = AtomicInteger(1)
    private val peers = ConcurrentHashMap<PeerHandle, DiscoverySession>()
    private val socketLinks = ConcurrentHashMap<PeerHandle, AwareSocketLink>()
    private val serverSockets = ConcurrentHashMap<PeerHandle, ServerSocket>()
    private val networkCallbacks = ConcurrentHashMap<PeerHandle, ConnectivityManager.NetworkCallback>()
    private val pendingDataPaths = ConcurrentHashMap.newKeySet<PeerHandle>()
    private val executor = Executors.newCachedThreadPool { r -> Thread(r, "PhoneMesh-WiFiAware").apply { isDaemon = true } }
    @Volatile private var awareSession: WifiAwareSession? = null
    @Volatile private var publishSession: PublishDiscoverySession? = null
    @Volatile private var subscribeSession: SubscribeDiscoverySession? = null
    @Volatile private var packetHandler: ((ByteArray) -> Unit)? = null
    @Volatile private var errorHandler: ((Throwable) -> Unit)? = null

    init { require(localNodeHash.size == 8) { "PhoneMesh node hash must be 8 bytes" } }

    override fun supportsPayloadSize(bytes: Int): Boolean {
        val followupLimit = effectiveFollowupLimit()
        return bytes in MeshPacket.HEADER_SIZE..MAX_PACKET_BYTES &&
            (bytes <= followupLimit || socketLinks.isNotEmpty())
    }

    override fun start(onRawPacketReceived: (ByteArray) -> Unit, onTransportError: (Throwable) -> Unit) {
        check(running.compareAndSet(false, true)) { "Wi-Fi Aware transport already started" }
        packetHandler = onRawPacketReceived
        errorHandler = onTransportError
        if (!appContext.packageManager.hasSystemFeature("android.hardware.wifi.aware")) {
            running.set(false)
            throw UnsupportedOperationException("This device does not declare Wi-Fi Aware support")
        }
        if (manager == null || !manager.isAvailable || connectivity == null) {
            running.set(false)
            throw IllegalStateException("Wi-Fi Aware is not currently available")
        }
        manager.attach(object : AttachCallback() {
            override fun onAttached(session: WifiAwareSession) {
                if (!running.get()) { session.close(); return }
                awareSession = session
                startPublish(session)
                startSubscribe(session)
            }
            override fun onAttachFailed() = reportError(IllegalStateException("Wi-Fi Aware attach failed"))
        }, null)
    }

    override fun send(rawPacket: ByteArray): TransportSendResult = sendPaced(rawPacket) {}

    override fun sendPaced(rawPacket: ByteArray, beforeEachDestination: () -> Unit): TransportSendResult {
        check(running.get()) { "Wi-Fi Aware transport is not running" }
        require(rawPacket.size in MeshPacket.HEADER_SIZE..MAX_PACKET_BYTES)
        val destinations = peers.entries.toList()
        check(destinations.isNotEmpty()) { "No discovered Wi-Fi Aware peers" }
        var accepted = 0
        val failed = linkedMapOf<String, String>()
        destinations.forEach { (peer, session) ->
            try {
                val link = socketLinks[peer]
                if (link != null && link.isOpen()) {
                    beforeEachDestination()
                    link.send(rawPacket)
                    accepted++
                } else if (rawPacket.size <= effectiveFollowupLimit()) {
                    beforeEachDestination()
                    session.sendMessage(peer, messageIds.getAndIncrement(), rawPacket.copyOf())
                    accepted++
                } else {
                    failed[peer.hashCode().toString()] = "Wi-Fi Aware data path is not ready for this peer"
                }
            } catch (error: Exception) {
                failed[peer.hashCode().toString()] = error.message ?: error.javaClass.simpleName
                reportError(error)
            }
        }
        return TransportSendResult(acceptedDestinations = accepted, failedDestinations = failed)
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        networkCallbacks.values.toList().forEach { callback ->
            runCatching { connectivity?.unregisterNetworkCallback(callback) }
        }
        networkCallbacks.clear()
        serverSockets.values.toList().forEach { runCatching { it.close() } }
        serverSockets.clear()
        socketLinks.values.toList().forEach { it.close() }
        socketLinks.clear()
        pendingDataPaths.clear()
        peers.clear()
        publishSession?.close()
        subscribeSession?.close()
        publishSession = null
        subscribeSession = null
        awareSession?.close()
        awareSession = null
        packetHandler = null
        errorHandler = null
        executor.shutdownNow()
    }

    @SuppressLint("MissingPermission")
    private fun startPublish(session: WifiAwareSession) {
        if (!hasWifiAwareRuntimePermission()) { reportError(SecurityException("Wi-Fi Aware runtime permission is not granted")); return }
        session.publish(
            PublishConfig.Builder().setServiceName(serviceName).setServiceSpecificInfo(localNodeHash).build(),
            object : DiscoverySessionCallback() {
                override fun onPublishStarted(discoverySession: PublishDiscoverySession) {
                    publishSession = discoverySession
                }
                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                    publishSession?.let { peers[peerHandle] = it }
                    if (message.contentEquals(CONNECT_REQUEST)) startResponderDataPath(peerHandle)
                    else if (!isControlMessage(message)) deliver(message, fromDataPath = false)
                }
                override fun onMessageSendFailed(messageId: Int) =
                    reportError(IllegalStateException("Wi-Fi Aware publish message failed: $messageId"))
                override fun onSessionConfigFailed() =
                    reportError(IllegalStateException("Wi-Fi Aware publish configuration failed"))
                override fun onSessionTerminated() {
                    val old = publishSession
                    publishSession = null
                    if (old != null) peers.entries.filter { it.value === old }.map { it.key }.forEach(::closePeer)
                }
            }, null
        )
    }

    @SuppressLint("MissingPermission")
    private fun startSubscribe(session: WifiAwareSession) {
        if (!hasWifiAwareRuntimePermission()) { reportError(SecurityException("Wi-Fi Aware runtime permission is not granted")); return }
        session.subscribe(
            SubscribeConfig.Builder().setServiceName(serviceName).build(),
            object : DiscoverySessionCallback() {
                override fun onSubscribeStarted(discoverySession: SubscribeDiscoverySession) {
                    subscribeSession = discoverySession
                }
                override fun onServiceDiscovered(peerHandle: PeerHandle, serviceSpecificInfo: ByteArray, matchFilter: List<ByteArray>) {
                    val discovery = subscribeSession ?: return
                    peers[peerHandle] = discovery
                    if (serviceSpecificInfo.size == 8 && compareUnsigned(localNodeHash, serviceSpecificInfo) < 0) {
                        runCatching { discovery.sendMessage(peerHandle, messageIds.getAndIncrement(), CONNECT_REQUEST) }
                            .onFailure(::reportError)
                    }
                }
                override fun onServiceLost(peerHandle: PeerHandle, reason: Int) {
                    peers.remove(peerHandle)
                    closePeer(peerHandle)
                }
                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                    subscribeSession?.let { peers[peerHandle] = it }
                    if (message.contentEquals(CONNECT_READY)) startInitiatorDataPath(peerHandle)
                    else if (!isControlMessage(message)) deliver(message, fromDataPath = false)
                }
                override fun onMessageSendFailed(messageId: Int) =
                    reportError(IllegalStateException("Wi-Fi Aware subscribe message failed: $messageId"))
                override fun onSessionConfigFailed() =
                    reportError(IllegalStateException("Wi-Fi Aware subscribe configuration failed"))
                override fun onSessionTerminated() {
                    val old = subscribeSession
                    subscribeSession = null
                    if (old != null) peers.entries.filter { it.value === old }.map { it.key }.forEach(::closePeer)
                }
            }, null
        )
    }

    @SuppressLint("MissingPermission")
    private fun startResponderDataPath(peer: PeerHandle) {
        if (!running.get() || !pendingDataPaths.add(peer)) return
        val publisher = publishSession ?: run { pendingDataPaths.remove(peer); return }
        try {
            val server = ServerSocket(0)
            serverSockets[peer] = server
            executor.execute {
                try {
                    val socket = server.accept()
                    if (running.get()) registerSocket(peer, socket) else socket.close()
                } catch (error: Exception) {
                    if (running.get()) {
                        reportError(error)
                        closePeer(peer)
                    }
                }
            }
            val specifier = WifiAwareNetworkSpecifier.Builder(publisher, peer)
                .setPort(server.localPort)
                .build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                .setNetworkSpecifier(specifier)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = Unit
                override fun onLost(network: Network) = closePeer(peer)
                override fun onUnavailable() {
                    reportError(IllegalStateException("Wi-Fi Aware responder data path unavailable"))
                    closePeer(peer)
                }
            }
            networkCallbacks[peer] = callback
            connectivity?.requestNetwork(request, callback)
            publisher.sendMessage(peer, messageIds.getAndIncrement(), CONNECT_READY)
        } catch (error: Exception) {
            reportError(error)
            closePeer(peer)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startInitiatorDataPath(peer: PeerHandle) {
        if (!running.get() || !pendingDataPaths.add(peer)) return
        val subscriber = subscribeSession ?: run { pendingDataPaths.remove(peer); return }
        try {
            val specifier = WifiAwareNetworkSpecifier.Builder(subscriber, peer).build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                .setNetworkSpecifier(specifier)
                .build()
            val connecting = AtomicBoolean(false)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = Unit
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val info = networkCapabilities.transportInfo as? WifiAwareNetworkInfo ?: return
                    val address = info.peerIpv6Addr ?: return
                    val port = info.port
                    if (port !in 1..65535 || !connecting.compareAndSet(false, true)) return
                    executor.execute {
                        try {
                            val socket = network.socketFactory.createSocket(address, port)
                            if (running.get()) registerSocket(peer, socket) else socket.close()
                        } catch (error: Exception) {
                            connecting.set(false)
                            reportError(error)
                            closePeer(peer)
                        }
                    }
                }
                override fun onLost(network: Network) = closePeer(peer)
                override fun onUnavailable() {
                    reportError(IllegalStateException("Wi-Fi Aware initiator data path unavailable"))
                    closePeer(peer)
                }
            }
            networkCallbacks[peer] = callback
            connectivity?.requestNetwork(request, callback)
        } catch (error: Exception) {
            reportError(error)
            closePeer(peer)
        }
    }

    private fun registerSocket(peer: PeerHandle, socket: Socket) {
        socket.tcpNoDelay = true
        val linkRef = java.util.concurrent.atomic.AtomicReference<AwareSocketLink?>()
        val link = AwareSocketLink(socket, { bytes -> deliver(bytes, fromDataPath = true) }) {
            val current = linkRef.get()
            if (current != null && socketLinks.remove(peer, current)) {
                networkCallbacks.remove(peer)?.let { callback -> runCatching { connectivity?.unregisterNetworkCallback(callback) } }
                serverSockets.remove(peer)?.let { server -> runCatching { server.close() } }
                pendingDataPaths.remove(peer)
            }
        }
        linkRef.set(link)
        val old = socketLinks.put(peer, link)
        if (old != null) old.close()
        link.start(executor)
    }

    private fun closePeer(peer: PeerHandle) {
        networkCallbacks.remove(peer)?.let { callback -> runCatching { connectivity?.unregisterNetworkCallback(callback) } }
        serverSockets.remove(peer)?.let { runCatching { it.close() } }
        socketLinks.remove(peer)?.close()
        pendingDataPaths.remove(peer)
    }

    private fun effectiveFollowupLimit(): Int {
        val deviceLimit = manager?.characteristics?.maxServiceSpecificInfoLength ?: 0
        return if (deviceLimit > 0) minOf(MAX_FOLLOWUP_BYTES, deviceLimit) else MAX_FOLLOWUP_BYTES
    }

    private fun hasWifiAwareRuntimePermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        return ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun deliver(message: ByteArray, fromDataPath: Boolean) {
        if (!running.get()) return
        val maxBytes = if (fromDataPath) MAX_PACKET_BYTES else effectiveFollowupLimit()
        if (message.size !in MeshPacket.HEADER_SIZE..maxBytes) {
            reportError(IllegalArgumentException("Rejected Wi-Fi Aware message of ${message.size} bytes; limit is $maxBytes"))
            return
        }
        try { packetHandler?.invoke(message.copyOf()) } catch (error: Exception) { reportError(error) }
    }

    private fun isControlMessage(message: ByteArray): Boolean =
        message.contentEquals(CONNECT_REQUEST) || message.contentEquals(CONNECT_READY)

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        for (i in a.indices) {
            val diff = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (diff != 0) return diff
        }
        return 0
    }

    private fun reportError(error: Throwable) {
        if (running.get()) errorHandler?.invoke(error)
    }

    private class AwareSocketLink(
        private val socket: Socket,
        private val onPacket: (ByteArray) -> Unit,
        private val onClosed: () -> Unit
    ) {
        private val open = AtomicBoolean(true)
        private val output = DataOutputStream(socket.getOutputStream())

        fun isOpen(): Boolean = open.get() && socket.isConnected && !socket.isClosed

        @Synchronized fun send(packet: ByteArray) {
            check(isOpen()) { "Wi-Fi Aware data socket is closed" }
            require(packet.size in MeshPacket.HEADER_SIZE..MAX_PACKET_BYTES)
            output.writeInt(packet.size)
            output.write(packet)
            output.flush()
        }

        fun start(executor: java.util.concurrent.ExecutorService) {
            executor.execute {
                try {
                    val input = DataInputStream(socket.getInputStream())
                    while (isOpen()) {
                        val length = input.readInt()
                        if (length !in MeshPacket.HEADER_SIZE..MAX_PACKET_BYTES) throw IllegalArgumentException("Invalid Wi-Fi Aware frame length: $length")
                        val packet = ByteArray(length)
                        input.readFully(packet)
                        onPacket(packet)
                    }
                } catch (_: Exception) {
                    // Socket closure and link loss are expected during peer departure.
                } finally { close() }
            }
        }

        fun close() {
            if (!open.compareAndSet(true, false)) return
            runCatching { socket.close() }
            onClosed()
        }
    }

    companion object {
        const val MAX_FOLLOWUP_BYTES = 255
        const val MAX_PACKET_BYTES = 32 * 1024
        private val CONNECT_REQUEST = byteArrayOf(0x50, 0x4D, 0x57, 0x01)
        private val CONNECT_READY = byteArrayOf(0x50, 0x4D, 0x57, 0x02)
    }
}
