package org.lweb.phonemeshplus.mesh

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySession
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Native Wi-Fi Aware follow-up-message transport.
 *
 * Carries opaque PhoneMesh bytes directly through Android's NAN discovery
 * message API. Android documents these messages as lightweight, potentially
 * lossy/out-of-order/duplicated, and limited to about 255 bytes. This adapter
 * is for small mesh packets/control traffic, not voice or bulk data. It does
 * not establish a Wi-Fi Aware data path/socket.
 */
class WifiAwareTransport(
    context: Context,
    private val serviceName: String = "com.lweb.phonemesh.native.v1"
) : MeshTransport {
    override val transportId: String = "android-wifi-aware"
    override fun estimateFanout(): Int = peers.size
    override fun supportsPayloadSize(bytes: Int): Boolean {
        val deviceLimit = manager?.characteristics?.maxServiceSpecificInfoLength ?: MAX_MESSAGE_BYTES
        return bytes in MeshPacket.HEADER_SIZE..minOf(MAX_MESSAGE_BYTES, deviceLimit)
    }

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(WifiAwareManager::class.java)
    private val running = AtomicBoolean(false)
    private val messageIds = AtomicInteger(1)
    private val peers = ConcurrentHashMap<PeerHandle, DiscoverySession>()
    @Volatile private var awareSession: WifiAwareSession? = null
    @Volatile private var publishSession: PublishDiscoverySession? = null
    @Volatile private var subscribeSession: SubscribeDiscoverySession? = null
    @Volatile private var packetHandler: ((ByteArray) -> Unit)? = null
    @Volatile private var errorHandler: ((Throwable) -> Unit)? = null

    override fun start(
        onRawPacketReceived: (ByteArray) -> Unit,
        onTransportError: (Throwable) -> Unit
    ) {
        check(running.compareAndSet(false, true)) { "Wi-Fi Aware transport already started" }
        packetHandler = onRawPacketReceived
        errorHandler = onTransportError

        if (!appContext.packageManager.hasSystemFeature("android.hardware.wifi.aware")) {
            running.set(false)
            throw UnsupportedOperationException("This device does not declare Wi-Fi Aware support")
        }
        if (manager == null || !manager.isAvailable) {
            running.set(false)
            throw IllegalStateException("Wi-Fi Aware is not currently available")
        }

        manager.attach(object : AttachCallback() {
            override fun onAttached(session: WifiAwareSession) {
                if (!running.get()) {
                    session.close()
                    return
                }
                awareSession = session
                startPublish(session)
                startSubscribe(session)
            }

            override fun onAttachFailed() {
                reportError(IllegalStateException("Wi-Fi Aware attach failed"))
            }
        }, null)
    }

    override fun send(rawPacket: ByteArray): TransportSendResult =
        sendPaced(rawPacket) {}

    override fun sendPaced(rawPacket: ByteArray, beforeEachDestination: () -> Unit): TransportSendResult {
        check(running.get()) { "Wi-Fi Aware transport is not running" }
        val deviceLimit = manager?.characteristics?.maxServiceSpecificInfoLength ?: MAX_MESSAGE_BYTES
        val effectiveLimit = minOf(MAX_MESSAGE_BYTES, deviceLimit)
        require(rawPacket.size in MeshPacket.HEADER_SIZE..effectiveLimit) {
            "Wi-Fi Aware follow-up message must be ${MeshPacket.HEADER_SIZE}..$effectiveLimit bytes on this device"
        }
        val destinations = peers.entries.toList()
        check(destinations.isNotEmpty()) { "No discovered Wi-Fi Aware peers" }
        val messageId = messageIds.getAndIncrement()
        var accepted = 0
        val failed = linkedMapOf<String, String>()
        destinations.forEach { (peer, session) ->
            try {
                beforeEachDestination()
                session.sendMessage(peer, messageId, rawPacket.copyOf())
                accepted++
            } catch (error: RuntimeException) {
                failed[peer.hashCode().toString()] = error.message ?: error.javaClass.simpleName
                reportError(error)
            }
        }
        return TransportSendResult(acceptedDestinations = accepted, failedDestinations = failed)
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        peers.clear()
        publishSession?.close()
        subscribeSession?.close()
        publishSession = null
        subscribeSession = null
        awareSession?.close()
        awareSession = null
        packetHandler = null
        errorHandler = null
    }

    @SuppressLint("MissingPermission")
    private fun startPublish(session: WifiAwareSession) {
        if (!hasWifiAwareRuntimePermission()) {
            reportError(SecurityException("Wi-Fi Aware runtime permission is not granted"))
            return
        }
        session.publish(
            PublishConfig.Builder().setServiceName(serviceName).build(),
            object : DiscoverySessionCallback() {
                override fun onPublishStarted(discoverySession: PublishDiscoverySession) {
                    publishSession = discoverySession
                }

                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                    publishSession?.let { peers[peerHandle] = it }
                    deliver(message)
                }

                override fun onMessageSendSucceeded(messageId: Int) = Unit

                override fun onMessageSendFailed(messageId: Int) {
                    reportError(IllegalStateException("Wi-Fi Aware publish message failed: $messageId"))
                }

                override fun onSessionConfigFailed() {
                    reportError(IllegalStateException("Wi-Fi Aware publish configuration failed"))
                }

                override fun onSessionTerminated() {
                    val old = publishSession
                    publishSession = null
                    if (old != null) peers.entries.removeIf { it.value === old }
                }
            },
            null
        )
    }

    @SuppressLint("MissingPermission")
    private fun startSubscribe(session: WifiAwareSession) {
        if (!hasWifiAwareRuntimePermission()) {
            reportError(SecurityException("Wi-Fi Aware runtime permission is not granted"))
            return
        }
        session.subscribe(
            SubscribeConfig.Builder().setServiceName(serviceName).build(),
            object : DiscoverySessionCallback() {
                override fun onSubscribeStarted(discoverySession: SubscribeDiscoverySession) {
                    subscribeSession = discoverySession
                }

                override fun onServiceDiscovered(
                    peerHandle: PeerHandle,
                    serviceSpecificInfo: ByteArray,
                    matchFilter: List<ByteArray>
                ) {
                    subscribeSession?.let { peers[peerHandle] = it }
                }

                override fun onServiceLost(peerHandle: PeerHandle, reason: Int) {
                    peers.remove(peerHandle)
                }

                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                    subscribeSession?.let { peers[peerHandle] = it }
                    deliver(message)
                }

                override fun onMessageSendSucceeded(messageId: Int) = Unit

                override fun onMessageSendFailed(messageId: Int) {
                    reportError(IllegalStateException("Wi-Fi Aware subscribe message failed: $messageId"))
                }

                override fun onSessionConfigFailed() {
                    reportError(IllegalStateException("Wi-Fi Aware subscribe configuration failed"))
                }

                override fun onSessionTerminated() {
                    val old = subscribeSession
                    subscribeSession = null
                    if (old != null) peers.entries.removeIf { it.value === old }
                }
            },
            null
        )
    }

    private fun hasWifiAwareRuntimePermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(appContext, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun deliver(message: ByteArray) {
        if (!running.get()) return
        val deviceLimit = manager?.characteristics?.maxServiceSpecificInfoLength ?: MAX_MESSAGE_BYTES
        val effectiveLimit = minOf(MAX_MESSAGE_BYTES, deviceLimit)
        if (message.size !in MeshPacket.HEADER_SIZE..effectiveLimit) {
            reportError(IllegalArgumentException("Rejected Wi-Fi Aware message of ${message.size} bytes; device limit is $effectiveLimit"))
            return
        }
        try {
            packetHandler?.invoke(message.copyOf())
        } catch (error: Exception) {
            reportError(error)
        }
    }

    private fun reportError(error: Throwable) {
        if (running.get()) errorHandler?.invoke(error)
    }

    companion object {
        const val MAX_MESSAGE_BYTES = 255
    }
}
