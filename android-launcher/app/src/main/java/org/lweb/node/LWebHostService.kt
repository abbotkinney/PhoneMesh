package org.lweb.node

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.net.HttpURLConnection
import java.net.URL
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
    private var usbTransport: UsbCdcRp13Transport? = null
    private var wifiAwareTransport: WifiAwareRp13Transport? = null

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
                    updateNotification("LWeb node " + result + " · BLE start requested; radio state in transport health")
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
                    usbSend = usbTransport?.let { serial -> { frame -> serial.sendFrame(frame) } },
                    wifiAwareSend = { frame ->
                        wifiAwareTransport?.sendFrame(frame)
                            ?: throw IllegalStateException("wifi_aware_unavailable")
                    },
                    wifiAwareStatus = { wifiAwareTransport?.statusJson()
                        ?: org.json.JSONObject().put("running", false).put("unavailable_reason", "wifi_aware_unavailable") },
                    usbStatus = { usbTransport?.statusJson()
                        ?: org.json.JSONObject().put("running", false).put("unavailable_reason", "usb_cdc_unavailable") }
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
                    updateNotification("LWeb node " + result + " · Wi-Fi Aware attach requested; discovery pending")
                } else {
                    wifiAwareTransport = null
                    updateNotification("LWeb node " + result + " · Wi-Fi Aware unsupported, unavailable, or permission denied")
                }
            } catch (awareError: Exception) {
                wifiAwareTransport = null
                android.util.Log.w("LWebAware", "Wi-Fi Aware startup failed", awareError)
            }
        } catch (error: Exception) {
            updateNotification("LWeb host failed: " + (error.message ?: "startup error"))
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try { localBridge?.stop() } catch (error: Exception) { android.util.Log.w("LWebService", "Failed to stop local bridge", error) }
        localBridge = null
        try { usbTransport?.stop() } catch (error: Exception) { android.util.Log.w("LWebService", "Failed to stop USB transport", error) }
        usbTransport = null
        try { wifiAwareTransport?.stop() } catch (error: Exception) { android.util.Log.w("LWebService", "Failed to stop Wi-Fi Aware transport", error) }
        wifiAwareTransport = null
        try { bleTransport?.stop() } catch (error: Exception) { android.util.Log.w("LWebService", "Failed to stop BLE transport", error) }
        bleTransport = null
        try {
            if (Python.isStarted()) {
                Python.getInstance().getModule("lweb_android_host").callAttr("stop_server")
            }
        } catch (error: Exception) {
            android.util.Log.w("LWebService", "Failed to stop Python host", error)
        }
        super.onDestroy()
    }

    private fun postWifiAwareFrame(frame: ByteArray) {
        if (frame.size != 13) return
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
            if (code !in 200..299) android.util.Log.w("LWebAware", "RP13 Aware frame rejected: HTTP " + code)
        } catch (error: Exception) {
            android.util.Log.w("LWebAware", "Could not submit Wi-Fi Aware RP13 frame", error)
        } finally { connection?.disconnect() }
    }

    private fun postUsbFrame(frame: ByteArray) {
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
            if (code !in 200..299) android.util.Log.w("LWebUSB", "RP13 serial frame rejected: HTTP " + code)
        } catch (error: Exception) {
            android.util.Log.w("LWebUSB", "Could not submit USB CDC RP13 frame", error)
        } finally { connection?.disconnect() }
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
