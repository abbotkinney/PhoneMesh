package org.lweb.phonemeshplus.mesh

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Raw UDP LAN transport. Peer endpoints are configured by the caller; routing
 * and forwarding remain exclusively in HopRouter.
 */
class UdpLanTransport(
    override val transportId: String,
    private val bindPort: Int,
    peers: Collection<InetSocketAddress>,
    private val maxDatagramBytes: Int = 65_507
) : MeshTransport {
    @Volatile private var destinations: List<InetSocketAddress> = emptyList()
    private val running = AtomicBoolean(false)
    private val lifecycleLock = Any()
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var receiver: Thread? = null

    val isRunning: Boolean
        get() = running.get()

    override fun estimateFanout(): Int = destinations.size
    override fun supportsPayloadSize(bytes: Int): Boolean = bytes in MeshPacket.HEADER_SIZE..maxDatagramBytes

    init {
        require(transportId.isNotBlank())
        require(bindPort in 1..65535)
        require(maxDatagramBytes in MeshPacket.HEADER_SIZE..65_507)
        setPeers(peers)
    }

    fun setPeers(peers: Collection<InetSocketAddress>) {
        val validated = peers.map { peer ->
            require(!peer.isUnresolved) { "UDP peer must resolve: $peer" }
            require(peer.port in 1..65535) { "UDP peer port must be 1..65535: $peer" }
            peer
        }.distinct()
        // Publish a complete immutable snapshot; send() never observes a
        // partially-cleared or partially-populated peer list.
        destinations = validated.toList()
    }

    override fun start(
        onRawPacketReceived: (ByteArray) -> Unit,
        onTransportError: (Throwable) -> Unit
    ) {
        synchronized(lifecycleLock) {
            check(!running.get()) { "UDP transport is already started" }
            val datagramSocket = DatagramSocket(null)
            try {
                datagramSocket.reuseAddress = true
                datagramSocket.bind(InetSocketAddress(bindPort))
            } catch (failure: Throwable) {
                datagramSocket.close()
                throw failure
            }

            socket = datagramSocket
            running.set(true)
            val thread = Thread({
                // One extra byte lets us detect truncation instead of accepting a
                // silently truncated datagram as a valid complete packet.
                val buffer = ByteArray(maxDatagramBytes + 1)
                while (running.get()) {
                    try {
                        val datagram = DatagramPacket(buffer, buffer.size)
                        datagramSocket.receive(datagram)
                        if (datagram.length > maxDatagramBytes) {
                            notifyError(
                                onTransportError,
                                IOException("Rejected UDP datagram larger than $maxDatagramBytes bytes")
                            )
                            continue
                        }
                        try {
                            onRawPacketReceived(
                                datagram.data.copyOfRange(
                                    datagram.offset,
                                    datagram.offset + datagram.length
                                )
                            )
                        } catch (callbackFailure: Exception) {
                            notifyError(onTransportError, callbackFailure)
                        }
                    } catch (error: SocketException) {
                        if (running.get()) failTransport(datagramSocket, onTransportError, error)
                        break
                    } catch (error: IOException) {
                        if (running.get()) failTransport(datagramSocket, onTransportError, error)
                        break
                    } catch (error: Exception) {
                        if (running.get()) failTransport(datagramSocket, onTransportError, error)
                        break
                    }
                }
            }, "PhoneMesh-UDP-$transportId").apply { isDaemon = true }

            receiver = thread
            try {
                thread.start()
            } catch (failure: Throwable) {
                running.set(false)
                socket = null
                receiver = null
                datagramSocket.close()
                throw failure
            }
        }
    }

    override fun send(rawPacket: ByteArray): TransportSendResult =
        sendPaced(rawPacket) {}

    override fun sendPaced(rawPacket: ByteArray, beforeEachDestination: () -> Unit): TransportSendResult {
        require(rawPacket.size in MeshPacket.HEADER_SIZE..maxDatagramBytes)
        val packetSnapshot = rawPacket.copyOf()
        val datagramSocket = checkNotNull(socket) { "UDP transport is not started" }
        check(running.get()) { "UDP transport is not running" }
        val peers = destinations
        check(peers.isNotEmpty()) { "No UDP peers configured" }
        var successes = 0
        val failures = linkedMapOf<String, String>()
        for (peer in peers) {
            try {
                beforeEachDestination()
                datagramSocket.send(DatagramPacket(packetSnapshot, packetSnapshot.size, peer))
                successes++
            } catch (error: Exception) {
                failures[peer.toString()] = error.message ?: error.javaClass.simpleName
            }
        }
        return TransportSendResult(successes, failures)
    }

    override fun close() {
        synchronized(lifecycleLock) {
            running.set(false)
            socket?.close()
            socket = null
            receiver?.interrupt()
            receiver = null
        }
    }

    private fun failTransport(
        failedSocket: DatagramSocket,
        onTransportError: (Throwable) -> Unit,
        error: Throwable
    ) {
        running.set(false)
        failedSocket.close()
        synchronized(lifecycleLock) {
            if (socket === failedSocket) socket = null
            if (receiver === Thread.currentThread()) receiver = null
        }
        notifyError(onTransportError, error)
    }

    private fun notifyError(handler: (Throwable) -> Unit, error: Throwable) {
        try {
            handler(error)
        } catch (callbackFailure: Exception) {
            Thread.currentThread().uncaughtExceptionHandler
                ?.uncaughtException(Thread.currentThread(), callbackFailure)
        }
    }
}
