package org.lweb.phonemeshplus.mesh

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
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
    private val destinations = CopyOnWriteArrayList(peers)
    private val running = AtomicBoolean(false)
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var receiver: Thread? = null

    init {
        require(transportId.isNotBlank())
        require(bindPort in 1..65535)
        require(maxDatagramBytes in MeshPacket.HEADER_SIZE..65_507)
    }

    fun setPeers(peers: Collection<InetSocketAddress>) {
        destinations.clear()
        destinations.addAll(peers)
    }

    override fun start(onRawPacketReceived: (ByteArray) -> Unit) {
        if (!running.compareAndSet(false, true)) return
        val datagramSocket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(bindPort))
            }
        } catch (error: Exception) {
            running.set(false)
            throw error
        }
        socket = datagramSocket
        receiver = Thread({
            val buffer = ByteArray(maxDatagramBytes)
            while (running.get()) {
                try {
                    val datagram = DatagramPacket(buffer, buffer.size)
                    datagramSocket.receive(datagram)
                    onRawPacketReceived(datagram.data.copyOfRange(
                        datagram.offset, datagram.offset + datagram.length
                    ))
                } catch (error: SocketException) {
                    if (running.get()) {
                        running.set(false)
                        throw error
                    }
                }
            }
        }, "PhoneMesh-UDP-$transportId").apply {
            isDaemon = true
            start()
        }
    }

    override fun send(rawPacket: ByteArray) {
        require(rawPacket.size in MeshPacket.HEADER_SIZE..maxDatagramBytes)
        val datagramSocket = checkNotNull(socket) { "UDP transport is not started" }
        for (peer in destinations) {
            val datagram = DatagramPacket(rawPacket, rawPacket.size, peer)
            datagramSocket.send(datagram)
        }
    }

    override fun close() {
        running.set(false)
        socket?.close()
        socket = null
        receiver?.interrupt()
        receiver = null
    }
}
