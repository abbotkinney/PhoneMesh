package org.lweb.phonemeshplus.mesh

import android.content.Context
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Google Nearby Connections adapter for native PhoneMesh packets.
 *
 * Only opaque BYTES payloads cross this boundary. This class does not parse,
 * wrap, or translate PhoneMesh packets. Nearby connection acceptance is not
 * cryptographic peer authentication; applications must establish their own
 * trust policy before treating a connected endpoint as an authorized node.
 */
class NearbyConnectionsTransport(
    context: Context,
    private val serviceId: String = context.packageName,
    private val endpointName: String = android.os.Build.MODEL ?: "PhoneMesh device",
    private val strategy: Strategy = Strategy.P2P_CLUSTER,
    private val onPeerConnected: (() -> Unit)? = null
) : MeshTransport {
    override val transportId: String = "google-nearby"
    override fun estimateFanout(): Int = endpoints.size
    override fun supportsPayloadSize(bytes: Int): Boolean =
        bytes in MeshPacket.HEADER_SIZE..minOf(32 * 1024, ConnectionsClient.MAX_BYTES_DATA_SIZE)

    private val client: ConnectionsClient = Nearby.getConnectionsClient(context.applicationContext)
    private val running = AtomicBoolean(false)
    private val endpoints = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var packetHandler: ((ByteArray) -> Unit)? = null
    @Volatile private var errorHandler: ((Throwable) -> Unit)? = null

    override fun start(
        onRawPacketReceived: (ByteArray) -> Unit,
        onTransportError: (Throwable) -> Unit
    ) {
        check(running.compareAndSet(false, true)) { "Nearby transport already started" }
        packetHandler = onRawPacketReceived
        errorHandler = onTransportError

        client.startAdvertising(
            endpointName,
            serviceId,
            connectionLifecycleCallback,
            AdvertisingOptions.Builder().setStrategy(strategy).build()
        ).addOnFailureListener(::reportError)

        client.startDiscovery(
            serviceId,
            endpointDiscoveryCallback,
            DiscoveryOptions.Builder().setStrategy(strategy).build()
        ).addOnFailureListener(::reportError)
    }

    override fun send(rawPacket: ByteArray): TransportSendResult =
        sendPaced(rawPacket) {}

    override fun sendPaced(rawPacket: ByteArray, beforeEachDestination: () -> Unit): TransportSendResult {
        check(running.get()) { "Nearby transport is not running" }
        require(rawPacket.isNotEmpty()) { "Nearby byte payload must not be empty" }
        require(rawPacket.size <= minOf(32 * 1024, ConnectionsClient.MAX_BYTES_DATA_SIZE)) {
            "Packet exceeds PhoneMesh Nearby BYTES limit (32 KiB)"
        }
        val destinations = endpoints.toList()
        check(destinations.isNotEmpty()) { "No connected Nearby endpoints" }
        var accepted = 0
        val failed = linkedMapOf<String, String>()
        destinations.forEach { endpointId ->
            try {
                beforeEachDestination()
                client.sendPayload(endpointId, Payload.fromBytes(rawPacket.copyOf()))
                    .addOnFailureListener(::reportError)
                accepted++
            } catch (error: Exception) {
                failed[endpointId] = error.message ?: error.javaClass.simpleName
                reportError(error)
            }
        }
        return TransportSendResult(acceptedDestinations = accepted, failedDestinations = failed)
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
        endpoints.clear()
        packetHandler = null
        errorHandler = null
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: com.google.android.gms.nearby.connection.DiscoveredEndpointInfo) {
            if (!running.get()) return
            client.requestConnection(endpointName, endpointId, connectionLifecycleCallback)
                .addOnFailureListener(::reportError)
        }

        override fun onEndpointLost(endpointId: String) {
            endpoints.remove(endpointId)
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            if (!running.get()) return
            // The SDK's authentication token is intentionally not treated as
            // verified identity here. This first transport slice accepts the
            // Nearby session so packet plumbing can be exercised; authorization
            // belongs in the later peer-trust layer.
            client.acceptConnection(endpointId, payloadCallback)
                .addOnFailureListener(::reportError)
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            if (!running.get()) return
            if (result.status.isSuccess) {
                endpoints.add(endpointId)
                onPeerConnected?.invoke()
            } else {
                endpoints.remove(endpointId)
                reportError(IllegalStateException("Nearby connection failed: ${result.status.statusCode}"))
            }
        }

        override fun onDisconnected(endpointId: String) {
            endpoints.remove(endpointId)
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (!running.get()) return
            if (payload.type != Payload.Type.BYTES) {
                reportError(IllegalArgumentException("PhoneMesh Nearby accepts BYTES payloads only"))
                return
            }
            val bytes = payload.asBytes() ?: run {
                reportError(IllegalArgumentException("Nearby delivered an empty BYTES payload"))
                return
            }
            try {
                packetHandler?.invoke(bytes.copyOf())
            } catch (error: Exception) {
                reportError(error)
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            if (update.status == PayloadTransferUpdate.Status.FAILURE) {
                reportError(IllegalStateException("Nearby payload transfer failed: ${update.payloadId}"))
            }
        }
    }

    private fun reportError(error: Exception) {
        if (running.get()) errorHandler?.invoke(error)
    }
}
