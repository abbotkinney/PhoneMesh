package org.lweb.node

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import org.json.JSONObject
import org.lweb.phonemeshplus.audio.OpusResourceStore
import org.lweb.phonemeshplus.audio.OpusVmAudio
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class LWebNodeActivity : Activity() {
    companion object {
        private const val BLE_PERMISSION_REQUEST = 1302
        private const val VOICE_PERMISSION_REQUEST = 1303
        private const val USB_PERMISSION_ACTION = "org.lweb.phonemeshplus.USB_PERMISSION"
        private const val VOICE_PREFS = "phonemesh_local_voice"
        private const val LAST_LOCAL_VOICE_HASH = "last_local_voice_sha256"
    }

    private lateinit var status: TextView
    private lateinit var hostInput: EditText
    private var ownTailnetAddress: String? = null
    private lateinit var opusAudio: OpusVmAudio
    private lateinit var opusStore: OpusResourceStore
    private lateinit var voiceStatus: TextView
    private var pendingVoiceBytes: ByteArray? = null
    private val voicePrefs by lazy { getSharedPreferences(VOICE_PREFS, MODE_PRIVATE) }
    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != USB_PERMISSION_ACTION) return
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted && device != null) startUsbHost(device.deviceName)
            else status.text = "USB permission was not granted."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        opusAudio = OpusVmAudio(this)
        opusStore = OpusResourceStore(this)
        val usbFilter = IntentFilter(USB_PERMISSION_ACTION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbPermissionReceiver, usbFilter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(usbPermissionReceiver, usbFilter)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        val scroll = ScrollView(this).apply { addView(content) }
        content.addView(TextView(this).apply { text = "LWeb Node"; textSize = 28f })
        content.addView(TextView(this).apply {
            text = "RP13 discovery node · authenticated data transfer not enabled"; textSize = 16f
        })

        ownTailnetAddress = TailnetAddress.find()
        status = TextView(this).apply {
            textSize = 15f
            text = ownTailnetAddress?.let { "This phone's Tailscale IP: " + it }
                ?: "Tailscale IP not detected. Confirm Tailscale is connected and reopen this screen."
            setPadding(0, 24, 0, 16)
        }
        content.addView(status)

        content.addView(Button(this).apply {
            text = "Copy this phone's Tailscale IP"
            setOnClickListener {
                val address = ownTailnetAddress ?: TailnetAddress.find()
                if (address != null) {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Tailscale IP", address))
                    status.text = "Copied " + address + ". Enter it on the other phone."
                } else status.text = "No Tailscale IPv4 address detected."
            }
        })

        content.addView(Button(this).apply {
            text = "Copy private node map URL"
            setOnClickListener {
                val address = TailnetAddress.find()
                if (address != null) {
                    val mapUrl = "http://" + address + ":" + LWebHostService.PORT + "/map"
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Private LWeb node map", mapUrl))
                    status.text = "Copied private map URL. Open it in a browser connected to the same Tailscale network."
                } else status.text = "No Tailscale IPv4 address detected."
            }
        })

        content.addView(Button(this).apply {
            text = "Connect USB LoRa / RP13 board"
            setOnClickListener { connectUsbBoard() }
        })
        content.addView(Button(this).apply {
            text = "Start RP13 discovery transports"
            setOnClickListener { requestBlePermissionsAndStart() }
        })

        content.addView(TextView(this).apply {
            text = "Nearby phones can exchange canonical 13-byte RP13 HELLO frames over BLE and Wi-Fi Aware when supported. Peer authentication is not implemented, so untrusted application and MNP traffic is rejected. Voice recording and local playback are available; network voice delivery is disabled until signed peer authentication and durable transfer are implemented. OSCAR and Sigil state machines are not connected to this screen. The map is served privately over Tailscale."
            textSize = 13f
            setPadding(0, 18, 0, 0)
        })

        content.addView(TextView(this).apply {
            text = "Local Opus audio"; textSize = 20f
            setPadding(0, 28, 0, 8)
        })
        voiceStatus = TextView(this).apply {
            text = "Local Opus recording and playback only. Network delivery is disabled."
            textSize = 13f
        }
        content.addView(voiceStatus)
        content.addView(Button(this).apply {
            text = "Record voice message"
            setOnClickListener { requestVoicePermissionAndRecord() }
        })
        content.addView(Button(this).apply {
            text = "Stop recording and save locally"
            setOnClickListener { stopAndSaveVoice() }
        })
        content.addView(Button(this).apply {
            text = "Incoming voice delivery unavailable"
            isEnabled = false
        })
        content.addView(Button(this).apply {
            text = "Play saved local recording"
            setOnClickListener {
                val savedHash = voicePrefs.getString(LAST_LOCAL_VOICE_HASH, null)
                val bytes = if (savedHash != null) {
                    opusStore.loadVerifiedOgg(savedHash, System.currentTimeMillis() / 1000L)
                } else pendingVoiceBytes
                if (bytes != null && opusAudio.playOggBytes(bytes)) voiceStatus.text = "Playing saved local recording."
                else voiceStatus.text = "No unexpired verified local recording is ready."
            }
        })

        content.addView(TextView(this).apply {
            text = "Connect to the other phone"; textSize = 20f
            setPadding(0, 28, 0, 8)
        })
        hostInput = EditText(this).apply {
            hint = "Other phone's Tailscale IP (100.x.x.x)"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        content.addView(hostInput)
        content.addView(Button(this).apply {
            text = "Check LWeb Host"
            setOnClickListener { checkHost() }
        })
        content.addView(TextView(this).apply {
            text = "Tailnet APIs are read-only. Loopback RP13 ingress acknowledges HELLO discovery only; state-changing frames and application messages are rejected until signed peer authentication is connected."
            textSize = 13f
            setPadding(0, 24, 0, 0)
        })
        setContentView(scroll)
    }

    private fun requestBlePermissionsAndStart() {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            mutableListOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            ).also {
                if (Build.VERSION.SDK_INT >= 33) {
                    it.add(Manifest.permission.POST_NOTIFICATIONS)
                    it.add(Manifest.permission.NEARBY_WIFI_DEVICES)
                } else {
                    // Wi-Fi Aware requires location permission on Android 12/12L.
                    it.add(Manifest.permission.ACCESS_FINE_LOCATION)
                }
            }
        } else {
            mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = required.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), BLE_PERMISSION_REQUEST)
        } else {
            startLWebHost()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == VOICE_PERMISSION_REQUEST) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) beginVoiceRecording()
            else voiceStatus.text = "Microphone permission was not granted."
            return
        }
        if (requestCode == BLE_PERMISSION_REQUEST) {
            val deniedPermissions = permissions.zip(grantResults.toList())
                .filter { (_, result) -> result != PackageManager.PERMISSION_GRANTED }
                .map { (permission, _) -> permission }
            val note = if (deniedPermissions.isEmpty()) null else
                "Permission denied for " + deniedPermissions.joinToString() +
                    "; the node will still start and unavailable transports will report their own status."
            startLWebHost(note)
        }
    }

    private fun startLWebHost(permissionNote: String? = null) {
        ownTailnetAddress = TailnetAddress.find()
        val serviceIntent = Intent(this, LWebHostService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)
        val startupStatus = ownTailnetAddress?.let {
            "Starting this phone's LWeb node. Local RP13/resource services start independently; Tailscale access is available at " +
                it + ":" + LWebHostService.PORT + " when connected."
        } ?: "Starting this phone's LWeb node locally. Tailscale is optional; BLE, USB and supported Wi-Fi Aware transports can run without it."
        status.text = listOfNotNull(startupStatus, permissionNote).joinToString("\n")
    }

    private fun connectUsbBoard() {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val device = manager.deviceList.values.firstOrNull { candidate ->
            (0 until candidate.interfaceCount).any { candidate.getInterface(it).interfaceClass == 0x02 } &&
                (0 until candidate.interfaceCount).any { candidate.getInterface(it).interfaceClass == 0x0A }
        }
        if (device == null) {
            status.text = "No USB CDC ACM device detected. The board must expose the RP13 SLIP serial interface."
            return
        }
        if (manager.hasPermission(device)) startUsbHost(device.deviceName)
        else {
            val pending = PendingIntent.getBroadcast(
                this, 1304, Intent(USB_PERMISSION_ACTION).setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            manager.requestPermission(device, pending)
            status.text = "Waiting for Android USB permission for " + device.deviceName
        }
    }

    private fun startUsbHost(deviceName: String) {
        val serviceIntent = Intent(this, LWebHostService::class.java)
            .putExtra(LWebHostService.EXTRA_USB_DEVICE_NAME, deviceName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)
        status.text = "Starting RP13 SLIP over USB CDC for " + deviceName
    }

    private fun requestVoicePermissionAndRecord() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), VOICE_PERMISSION_REQUEST)
        } else beginVoiceRecording()
    }

    private fun beginVoiceRecording() {
        if (opusAudio.startRecording { bytes ->
                runOnUiThread {
                    if (bytes != null) persistLocalVoice(bytes)
                    else voiceStatus.text = "Voice recording did not produce a valid Opus file."
                }
            }) voiceStatus.text = "Recording locally. Maximum 15 seconds."
        else voiceStatus.text = "Could not start Opus recording. Check microphone permission and device support."
    }

    private fun stopAndSaveVoice() {
        val bytes = opusAudio.stopRecording()
        if (bytes == null) {
            voiceStatus.text = "No active recording to stop."
            return
        }
        persistLocalVoice(bytes)
    }

    private fun persistLocalVoice(bytes: ByteArray) {
        val hash = opusStore.saveVerifiedOgg(bytes, System.currentTimeMillis() / 1000L)
        if (hash == null) {
            voiceStatus.text = "Recording failed Opus/CID validation."
            return
        }
        pendingVoiceBytes = bytes.copyOf()
        voicePrefs.edit().putString(LAST_LOCAL_VOICE_HASH, hash).apply()
        voiceStatus.text = "Saved and verified locally. Network voice delivery is disabled. CID " + hash.take(12) + "…"
    }

    override fun onDestroy() {
        runCatching { opusAudio.release() }
        runCatching { opusStore.close() }
        runCatching { unregisterReceiver(usbPermissionReceiver) }
        super.onDestroy()
    }

    private fun isTailnetIpv4(value: String): Boolean {
        val parts = value.split(".")
        if (parts.size != 4 || parts.any { it.toIntOrNull() == null }) return false
        val nums = parts.map { it.toInt() }
        return nums.all { it in 0..255 } && nums[0] == 100 && nums[1] in 64..127
    }

    private fun checkHost() {
        val address = hostInput.text.toString().trim()
        if (!isTailnetIpv4(address)) {
            status.text = "Enter the other phone's Tailscale IPv4 address (100.64.0.0/10)."
            return
        }
        status.text = "Checking " + address + "…"
        thread(name = "lweb-health-check") {
            var connection: HttpURLConnection? = null
            val result = try {
                connection = URL("http://" + address + ":" + LWebHostService.PORT + "/v1/health")
                    .openConnection() as HttpURLConnection
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                connection.requestMethod = "GET"
                connection.inputStream.bufferedReader().use { it.readText() }
            } catch (error: Exception) {
                "Connection failed: " + (error.message ?: "unreachable")
            } finally {
                connection?.disconnect()
            }
            runOnUiThread { status.text = result }
        }
    }
}
