package org.lweb.node

import android.content.Context
import org.json.JSONObject
import org.lweb.phonemeshplus.adapters.*
import org.lweb.phonemeshplus.audio.CidResourceStore
import java.net.HttpURLConnection
import java.net.URL

/** Conservative Android MNP route: admitted frames relay only within the local BLE piconet. */
class Rp13MnpBleRouter(private val context: Context, private val ble: BleRp13Transport) {
    private val store = MeshSqliteStore(context)
    private val cids = CidResourceStore(context)
    private val hopEngine: Rp13HopReceiver = Rp13HopEngine(store)
    private val ingress = Rp13TransportIngress(
        runtime = object : LWebRuntimeBridge {
            override fun onRp13FrameReceived(rp13Frame: ByteArray, transportName: String, peerLinkId: String, rssi: Int?) =
                admitWithAuthoritativeEngine(rp13Frame, peerLinkId)
            override fun onMnpBridgeByteReceived(bridgeByte: Byte, transportName: String, peerLinkId: String) {
                android.util.Log.d("LWebMNP", "Admitted MNP metadata from peer " + peerLinkId)
            }
            override fun onPeerLinkStateChanged(peerLinkId: String, connected: Boolean) = Unit
            override fun sendTransportFrame(frame: ByteArray, transportName: String, peerLinkId: String) {
                peerLinkId.toIntOrNull()?.let { ble.sendFrameToNode(it, frame) }
            }
        },
        hopReceiver = hopEngine,
        admission = { _, sourcePeer, _ ->
            val targets = ble.connectedNodeIds().filter { it.toString() != sourcePeer }
                .map { Rp13HopEngine.HopTarget(it.toString(), "ble-gatt") }
            Rp13HopAdmission(
                nowUnix = System.currentTimeMillis() / 1000L,
                ledgerTtlSeconds = 3600L,
                targets = targets,
                shouldForward = { it == Rp13MnpContract.HopClass.LOCAL_PICONET_FLOOD },
                cidReady = { cid -> cids.hasVerifiedCid(cid, System.currentTimeMillis() / 1000L) }
            )
        }
    )

    fun receive(frame: ByteArray, sourceNodeId: Int?) {
        require(frame.size == Rp13MnpContract.RP13_MNP_LEN)
        val source = sourceNodeId?.toString() ?: return
        val result = ingress.receive(frame, "ble-gatt", source)
        android.util.Log.i("LWebMNP", "MNP " + result.status + "; relays=" + result.queuedTargets)
        drainForwardQueue()
    }

    private fun admitWithAuthoritativeEngine(frame: ByteArray, peerId: String): Rp13FrameAdmission {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL("http://127.0.0.1:8765/v1/rp13/frame").openConnection() as HttpURLConnection
            connection.connectTimeout = 2500
            connection.readTimeout = 2500
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty("X-LWeb-Transport-Peer", peerId)
            connection.setFixedLengthStreamingMode(frame.size)
            connection.outputStream.use { it.write(frame) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                android.util.Log.w("LWebMNP", "RP13 engine rejected frame: HTTP " + code)
                return Rp13FrameAdmission(false)
            }
            val json = JSONObject(response)
            val storedCid = CidResourceStore.persistVerifiedResponse(context, response)
            val declaredCid = json.optString("expected_resource_cid").takeIf { it.isNotBlank() }
            if (declaredCid != null && storedCid != declaredCid.lowercase()) {
                android.util.Log.w("LWebMNP", "Resource CID was not independently stored and verified")
            }
            Rp13FrameAdmission(
                json.optBoolean("accepted", false),
                json.optString("expected_resource_cid").takeIf { it.isNotBlank() }
            )
        } catch (error: Exception) {
            android.util.Log.w("LWebMNP", "RP13 engine admission failed", error)
            Rp13FrameAdmission(false)
        } finally {
            connection?.disconnect()
        }
    }

    private fun drainForwardQueue() {
        store.nextQueued("ble-gatt", 64).forEach { queued ->
            val nodeId = queued.peerId.toIntOrNull() ?: return@forEach
            try {
                ble.sendFrameToNode(nodeId, queued.frame)
                store.removeQueued(queued.id)
            } catch (_: Exception) {
                // Keep queued frames until a later peer/frame event.
            }
        }
    }

    fun close() {
        cids.close()
        store.close()
    }
}
