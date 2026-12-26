package org.lweb.phonemeshplus.mesh

import android.content.Context
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryCallback
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.google.android.gms.nearby.connection.AdvertisingOptions
import java.util.concurrent.ConcurrentHashMap

/**
 * Google Nearby Connections transport for native PhoneMesh packets.
 *
 * Nearby carries opaque byte arrays only. MeshPacket parsing, duplicate
 * suppression, local delivery and forwarding remain in HopRouter.
 *
 * Connections are not silently trusted: onConnectionInitiated is surfaced to
 * the app so a person can compare the authentication token before accepting.
 */
class NearbyConnectionsTransport(
    context: Context,
    private val serviceId: String,
    private val endpointName: String,
    private val onConnectionRequest: (endpointId: String, endpointName: String, authenticationToken: String) -> Unit,
    private val onConnectionChanged: (endpointId: String, connected: Boolean) -> Unit = { _, _ -> }
) : MeshTransport {
    override val transportId: String = "nearby-connections"

    private val client = Nearby.getConnectionsClient(context.applicationContext)
    private val connectedEndpoints = ConcurrentHashMap.newKeySet<String>()
    private val requestedEndpoints = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var rawPacketReceiver: ((ByteArray) -> Unit)? = null
    @Volatile private var transportErrorReceiver: ((Throwable) -> Unit)? = null
    @Volatile private var started = false

    init {
        require(serviceId.isNotBlank())
        require(endpointName.isNotBlank())
    }

    override fun start(
        onRawPacketReceived: (ByteArray) -> Unit,
        onTransportError: (Throwable) -> Unit
    ) {
        check(!started) { "Nearby Connections transport is already started" }
        rawPacketReceiver = onRawPacketReceived
        transportErrorReceiver = onTransportError
        started = true

        val strategy = Strategy.P2P_CLUSTER
        client.startAdvertising(
            endpointName,
            serviceId,
            lifecycleCallback,
            AdvertisingOptions.Builder().setStrategy(strategy).build()
        ).addOnFailureListener(::reportError)

        client.startDiscovery(
            serviceId,
            endpointDiscoveryCallback,
            DiscoveryOptions.Builder().setStrategy(strategy).build()
        ).addOnFailureListener(::reportError)
    }

    /** Accept only after the user has compared the Nearby authentication token. */
    fun acceptConnection(endpointId: String) {
        check(started) { "Nearby Connections transport is not started" }
        client.acceptConnection(endpointId, payloadCallback)
            .addOnFailureListener(::reportError)
    }

    fun rejectConnection(endpointId: String) {
        if (started) client.rejectConnection(endpointId).addOnFailureListener(::reportError)
        requestedEndpoints.remove(endpointId)
    }

    override fun send(rawPacket: ByteArray): TransportSendResult {
        check(started) { "Nearby Connections transport is not started" }
        require(rawPacket.size in MeshPacket.HEADER_SIZE..(MeshPacket.HEADER_SIZE + MeshPacket.MAX_PAYLOAD_BYTES))
        val endpoints = connectedEndpoints.toList()
        check(endpoints.isNotEmpty()) { "No Nearby Connections peers are connected" }

        val payload = Payload.fromBytes(rawPacket.copyOf())
        val failures = linkedMapOf<String, String>()
        var submitted = 0
        for (endpointId in endpoints) {
            client.sendPayload(endpointId, payload)
                .addOnFailureListener { error ->
                    transportErrorReceiver?.invoke(error)
                }
            submitted++
        }
        return TransportSendResult(acceptedDestinations = submitted, failedDestinations = failures)
    }

    override fun close() {
        if (!started) return
        started = false
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
        connectedEndpoints.toList().forEach { onConnectionChanged(it, false) }
        connectedEndpoints.clear()
        requestedEndpoints.clear()
        rawPacketReceiver = null
        transportErrorReceiver = null
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (!requestedEndpoints.add(endpointId)) return
            client.requestConnection(endpointName, endpointId, lifecycleCallback)
                .addOnFailureListener { error ->
                    requestedEndpoints.remove(endpointId)
                    reportError(error)
                }
        }

        override fun onEndpointLost(endpointId: String) {
            requestedEndpoints.remove(endpointId)
        }
    }

    private val lifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            onConnectionRequest(endpointId, info.endpointName, info.authenticationToken)
        }

        override fun onConnectionResult(endpointId: String, resolution: ConnectionResolution) {
            requestedEndpoints.remove(endpointId)
            if (resolution.status.statusCode == ConnectionsStatusCodes.STATUS_OK) {
                connectedEndpoints.add(endpointId)
                onConnectionChanged(endpointId, true)
            } else {
                connectedEndpoints.remove(endpointId)
                onConnectionChanged(endpointId, false)
                reportError(IllegalStateException(
                    "Nearby connection failed with status ${resolution.status.statusCode}"
                ))
            }
        }

        override fun onDisconnected(endpointId: String) {
            connectedEndpoints.remove(endpointId)
            requestedEndpoints.remove(endpointId)
            onConnectionChanged(endpointId, false)
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type != Payload.Type.BYTES) {
                reportError(IllegalArgumentException("PhoneMesh accepts byte payloads only"))
                return
            }
            val bytes = payload.asBytes() ?: return
            rawPacketReceiver?.invoke(bytes.copyOf())
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            // Byte payloads are delivered as one complete payload. The router
            // records ingress and forwarding; this callback is transport-level.
        }
    }

    private fun reportError(error: Exception) {
        transportErrorReceiver?.invoke(error)
    }
}
