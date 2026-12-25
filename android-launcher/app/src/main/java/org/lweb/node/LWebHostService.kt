package org.lweb.node

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import org.lweb.phonemeshplus.audio.CidResourceStore
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform

class LWebHostService : Service() {
    companion object {
        const val CHANNEL_ID = "lweb-node"
        const val NOTIFICATION_ID = 1301
        const val PORT = 8765
        const val EXTRA_USB_DEVICE_NAME = "org.lweb.node.USB_DEVICE_NAME"
    }

    private var bleTransport: BleRp13Transport? = null
    private var localBridge: LocalRp13BridgeServer? = null
    private var mnpRouter: Rp13MnpBleRouter? = null
    private var usbTransport: UsbCdcRp13Transport? = null
    private var wifiAwareTransport: WifiAwareRp13Transport? = null
    private var cidResourceStore: CidResourceStore? = null
    private val healthHandler = Handler(Looper.getMainLooper())
    private val healthReporter = object : Runnable {
        override fun run() {
            publishTransportStatus()
            healthHandler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "LWeb private node",
                NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, notification("Starting private LWeb node…"))
        if (cidResourceStore == null) cidResourceStore = CidResourceStore(this)
        val address = TailnetAddress.find()
        try {
            if (!Python.isStarted()) Python.start(AndroidPlatform(this))
            val result = Python.getInstance().getModule("lweb_android_host").callAttr(
                "start_server", filesDir.absolutePath, address ?: "", PORT
            ).toString()
            intent?.getStringExtra(EXTRA_USB_DEVICE_NAME)?.let { deviceName ->
                try {
                    usbTransport?.stop()
                    val serial = UsbCdcRp13Transport(this, deviceName, ::postUsbFrame)
                    serial.start()
                    usbTransport = serial
                } catch (usbError: Exception) {
                    usbTransport = null
                    updateNotification("LWeb node " + result + " · USB CDC unavailable: " + (usbError.message ?: "device error"))
                }
            }
            try {
                bleTransport?.stop()
                val transport = BleRp13Transport(this)
                try {
                    transport.start()
                    bleTransport = transport
                    mnpRouter?.close()
                    val router = Rp13MnpBleRouter(this, transport)
                    mnpRouter = router
                    transport.onMnpFrameReceived = { frame, peer -> router.receive(frame, peer) }
                    updateNotification("LWeb node " + result + " · BLE transport active")
                } catch (bleError: Exception) {
                    transport.stop()
                    throw bleError
                }
            } catch (bleError: Exception) {
                bleTransport = null
                updateNotification("LWeb node " + result + " · BLE unavailable: " +
                    (bleError.message ?: "permission or adapter unavailable"))
            }
            // The local bridge is independent of BLE: USB CDC outbound remains
            // available even when the phone's Bluetooth adapter cannot start.
            try {
                localBridge?.stop()
                val bridge = LocalRp13BridgeServer(
                    transport = bleTransport,
                    usbSend = usbTransport?.let { serial -> { frame -> serial.sendFrame(frame) } }
                )
                bridge.start()
                localBridge = bridge
            } catch (bridgeError: Exception) {
                localBridge = null
                android.util.Log.w("LWebBridge", "Local transport bridge startup failed", bridgeError)
            }
            try {
                wifiAwareTransport?.stop()
                val aware = WifiAwareRp13Transport(this, ::postWifiAwareFrame)
                if (aware.start()) {
                    wifiAwareTransport = aware
                    updateNotification("LWeb node " + result + " · BLE + Wi-Fi Aware discovery starting")
                } else {
                    wifiAwareTransport = null
                    updateNotification("LWeb node " + result + " · Wi-Fi Aware unsupported, unavailable, or permission denied")
                }
            } catch (awareError: Exception) {
                wifiAwareTransport = null
                android.util.Log.w("LWebAware", "Wi-Fi Aware startup failed", awareError)
            }
            publishTransportStatus()
            healthHandler.removeCallbacks(healthReporter)
            healthHandler.postDelayed(healthReporter, 10_000)
        } catch (error: Exception) {
            publishTransportStatus()
            updateNotification("LWeb host failed: " + (error.message ?: "startup error"))
            stopSelf(startId)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        healthHandler.removeCallbacks(healthReporter)
        try { localBridge?.stop() } catch (_: Exception) { }
        localBridge = null
        bleTransport?.onMnpFrameReceived = null
        try { mnpRouter?.close() } catch (_: Exception) { }
        mnpRouter = null
        try { usbTransport?.stop() } catch (_: Exception) { }
        usbTransport = null
        try { wifiAwareTransport?.stop() } catch (_: Exception) { }
        wifiAwareTransport = null
        publishTransportStatus()
        try { bleTransport?.stop() } catch (_: Exception) { }
        bleTransport = null
        try { cidResourceStore?.close() } catch (_: Exception) { }
        cidResourceStore = null
        try {
            if (Python.isStarted()) {
                Python.getInstance().getModule("lweb_android_host").callAttr("stop_server")
            }
        } catch (_: Exception) { }
        super.onDestroy()
    }


    private fun publishTransportStatus() {
        val ble = try {
            val status = bleTransport?.statusJson()
            when {
                status == null -> "inactive"
                status.optBoolean("running", false) -> "active"
                else -> "inactive"
            }
        } catch (_: Exception) { "unknown" }
        val usb = if (usbTransport?.isRunning() == true) "active" else "inactive"
        val aware = if (wifiAwareTransport?.isRunning() == true) "starting" else "inactive"
        val bleStatus = try { bleTransport?.statusJson() } catch (_: Exception) { null }
        val report = org.json.JSONObject()
            .put("ble", ble)
            .put("usb_cdc", usb)
            .put("wifi_aware", aware)
            .put("ble_connected_peers", bleStatus?.optInt("connected_peers", 0) ?: 0)
            .put("ble_pending_frames", bleStatus?.optInt("pending_frames", 0) ?: 0)
        var connection: HttpURLConnection? = null
        try {
            connection = URL("http://127.0.0.1:8765/v1/transport/status").openConnection() as HttpURLConnection
            connection.connectTimeout = 1500
            connection.readTimeout = 1500
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val bytes = report.toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            if (connection.responseCode !in 200..299) {
                android.util.Log.w("LWebHealth", "Transport status rejected: HTTP " + connection.responseCode)
            }
        } catch (error: Exception) {
            android.util.Log.w("LWebHealth", "Could not publish transport status", error)
        } finally { connection?.disconnect() }
    }

    private fun acceptPublishedResource(response: String) {
        val blob = JSONObject(response).optJSONObject("resource_blob") ?: return
        val expectedCid = blob.optString("cid").lowercase()
        if (!expectedCid.matches(Regex("^[0-9a-f]{64}$"))) return
        val encoded = blob.optString("body_b64")
        if (encoded.isBlank() || encoded.length > 44_000) return
        val bytes = try { Base64.decode(encoded, Base64.DEFAULT) } catch (_: IllegalArgumentException) { return }
        if (bytes.isEmpty() || bytes.size > CidResourceStore.MAX_BLOB_BYTES) return
        val store = cidResourceStore ?: return
        // Verify before storage; putByCid computes its own key and never trusts
        // the peer/host-supplied CID as the content address.
        if (store.cidFor(bytes) != expectedCid) {
            android.util.Log.e("LWebResource", "Rejected published resource: CID does not match body")
            return
        }
        val storedCid = store.putByCid(bytes, System.currentTimeMillis() / 1000L)
        if (storedCid != expectedCid || !store.hasVerifiedCid(expectedCid, System.currentTimeMillis() / 1000L)) {
            android.util.Log.e("LWebResource", "Published resource failed local CID-store verification")
        }
    }

    private fun postFrame(frame: ByteArray, tag: String) {
        var connection: HttpURLConnection? = null
        try {
            connection = URL("http://127.0.0.1:8765/v1/rp13/frame").openConnection() as HttpURLConnection
            connection.connectTimeout = 2500
            connection.readTimeout = 2500
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setFixedLengthStreamingMode(frame.size)
            connection.outputStream.use { it.write(frame) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code in 200..299) acceptPublishedResource(response)
            else android.util.Log.w(tag, "RP13 frame rejected: HTTP " + code)
        } catch (error: Exception) {
            android.util.Log.w(tag, "Could not submit RP13 frame", error)
        } finally { connection?.disconnect() }
    }

    private fun postWifiAwareFrame(frame: ByteArray) {
        if (frame.size != 13) return
        postFrame(frame, "LWebAware")
    }

    private fun postUsbFrame(frame: ByteArray) {
        postFrame(frame, "LWebUSB")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(message: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setContentTitle("LWeb Node").setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true).build()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification(message))
    }
}
