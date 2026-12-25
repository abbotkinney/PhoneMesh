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
import android.util.Base64
import org.json.JSONObject
import org.json.JSONArray
import org.lweb.phonemeshplus.audio.OpusResourceStore
import org.lweb.phonemeshplus.audio.OpusVmAudio
import java.security.MessageDigest
import java.util.UUID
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
        private const val VOICE_CHUNK_BYTES = 5000
        private const val USB_PERMISSION_ACTION = "org.lweb.phonemeshplus.USB_PERMISSION"
    }

    private lateinit var status: TextView
    private lateinit var hostInput: EditText
    private var ownTailnetAddress: String? = null
    private lateinit var opusAudio: OpusVmAudio
    private lateinit var opusStore: OpusResourceStore
    private lateinit var voiceStatus: TextView
    private var pendingVoiceBytes: ByteArray? = null
    private data class VoiceAssembly(val hash: String, val chunks: Array<String?>)
    private val voiceAssemblies = mutableMapOf<String, VoiceAssembly>()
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
            text = "Private two-phone resource and RP13 network"; textSize = 16f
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
            text = "Copy Canoe map address"
            setOnClickListener {
                val address = TailnetAddress.find()
                if (address != null) {
                    val mapUrl = "http://" + address + ":" + LWebHostService.PORT + "/map"
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("LWeb node map", mapUrl))
                    status.text = "Copied " + mapUrl + ". Open it in Canoe on the other phone."
                } else status.text = "No Tailscale IPv4 address detected."
            }
        })

        content.addView(Button(this).apply {
            text = "Connect USB LoRa / RP13 board"
            setOnClickListener { connectUsbBoard() }
        })
        content.addView(Button(this).apply {
            text = "Start LWeb Node + BLE + Wi-Fi Aware"
            setOnClickListener { requestBlePermissionsAndStart() }
        })

        content.addView(TextView(this).apply {
            text = "Nearby phones exchange canonical 13-byte RP13 HELLO frames over BLE and Wi-Fi Aware when supported by the device. BLE carries bounded LWeb application messages and Opus voice. Wi-Fi Aware currently provides discovery and RP13 frame messaging only; it does not yet carry the voice application channel. OSCAR and Sigil application state machines are not wired into this screen yet. The map is served privately over Tailscale."
            textSize = 13f
            setPadding(0, 18, 0, 0)
        })

        content.addView(TextView(this).apply {
            text = "Voice messages"; textSize = 20f
            setPadding(0, 28, 0, 8)
        })
        voiceStatus = TextView(this).apply {
            text = "Opus voice is local until the LWeb BLE node is running."
            textSize = 13f
        }
        content.addView(voiceStatus)
        content.addView(Button(this).apply {
            text = "Record voice message"
            setOnClickListener { requestVoicePermissionAndRecord() }
        })
        content.addView(Button(this).apply {
            text = "Stop recording and send"
            setOnClickListener { stopAndSendVoice() }
        })
        content.addView(Button(this).apply {
            text = "Check incoming voice messages"
            setOnClickListener { fetchIncomingVoice() }
        })
        content.addView(Button(this).apply {
            text = "Play received voice message"
            setOnClickListener {
                val bytes = pendingVoiceBytes
                if (bytes != null && opusAudio.playOggBytes(bytes)) voiceStatus.text = "Playing received Opus voice message."
                else voiceStatus.text = "No verified received voice message is ready."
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
            text = "Tailnet APIs are read-only. RP13 frame ingress is loopback-only for the native BLE adapter. A peer label is attribution, not authentication."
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
            val denied = grantResults.any { it != PackageManager.PERMISSION_GRANTED }
            if (denied) {
                status.text = "Bluetooth permissions are required for the LWeb BLE node. Grant them and start again."
                return
            }
            startLWebHost()
        }
    }

    private fun startLWebHost() {
        ownTailnetAddress = TailnetAddress.find()
        val serviceIntent = Intent(this, LWebHostService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)
        status.text = ownTailnetAddress?.let {
            "Starting this phone's LWeb node. Local RP13/resource services start independently; Tailscale access is available at " +
                it + ":" + LWebHostService.PORT + " when connected."
        } ?: "Starting this phone's LWeb node locally. Tailscale is optional; BLE, USB and supported Wi-Fi Aware transports can run without it."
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
        val address = TailnetAddress.find()
        if (address == null) {
            status.text = "USB board found, but LWeb host requires this phone's Tailscale IPv4 address."
            return
        }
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
                    if (bytes != null) persistAndSendVoice(bytes)
                    else voiceStatus.text = "Voice recording did not produce a valid Opus file."
                }
            }) voiceStatus.text = "Recording locally. Maximum 15 seconds."
        else voiceStatus.text = "Could not start Opus recording. Check microphone permission and device support."
    }

    private fun stopAndSendVoice() {
        val bytes = opusAudio.stopRecording()
        if (bytes == null) {
            voiceStatus.text = "No active recording to stop."
            return
        }
        persistAndSendVoice(bytes)
    }

    private fun persistAndSendVoice(bytes: ByteArray) {
        val hash = opusStore.saveVerifiedOgg(bytes, System.currentTimeMillis() / 1000L)
        if (hash == null) {
            voiceStatus.text = "Recording failed Opus/CID validation."
            return
        }
        voiceStatus.text = "Saved verified Opus resource " + hash.take(12) + "… Sending over BLE."
        thread(name = "lweb-voice-send") {
            val transferId = UUID.randomUUID().toString()
            val count = (bytes.size + VOICE_CHUNK_BYTES - 1) / VOICE_CHUNK_BYTES
            try {
                for (index in 0 until count) {
                    val start = index * VOICE_CHUNK_BYTES
                    val end = minOf(bytes.size, start + VOICE_CHUNK_BYTES)
                    val part = bytes.copyOfRange(start, end)
                    val message = JSONObject()
                        .put("schema", "lweb.app-message/1")
                        .put("type", "voice.audio")
                        .put("transfer_id", transferId)
                        .put("index", index)
                        .put("count", count)
                        .put("sha256", hash)
                        .put("data_b64", Base64.encodeToString(part, Base64.NO_WRAP))
                    postLocalApplicationMessage(message)
                }
                runOnUiThread { voiceStatus.text = "Voice message queued to connected BLE peers. CID " + hash.take(12) + "…" }
            } catch (error: Exception) {
                runOnUiThread { voiceStatus.text = "Voice send failed: " + (error.message ?: "BLE node unavailable") }
            }
        }
    }

    private fun postLocalApplicationMessage(message: JSONObject) {
        val bytes = message.toString().toByteArray(Charsets.UTF_8)
        var connection: HttpURLConnection? = null
        try {
            connection = URL("http://127.0.0.1:8766/v1/message/send").openConnection() as HttpURLConnection
            connection.connectTimeout = 3000
            connection.readTimeout = 5000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("local BLE bridge returned HTTP " + code)
        } finally { connection?.disconnect() }
    }

    private fun fetchIncomingVoice() {
        thread(name = "lweb-voice-receive") {
            var connection: HttpURLConnection? = null
            try {
                connection = URL("http://127.0.0.1:8766/v1/messages").openConnection() as HttpURLConnection
                connection.connectTimeout = 3000
                connection.readTimeout = 5000
                val root = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                val messages = root.optJSONArray("messages") ?: JSONArray()
                var completed = 0
                for (i in 0 until messages.length()) {
                    val message = messages.optJSONObject(i) ?: continue
                    if (message.optString("type") != "voice.audio") continue
                    val id = message.optString("transfer_id")
                    val hash = message.optString("sha256")
                    val index = message.optInt("index", -1)
                    val count = message.optInt("count", 0)
                    if (id.isBlank() || !hash.matches(Regex("^[0-9a-f]{64}$")) || count !in 1..8 || index !in 0 until count) continue
                    val assembly = voiceAssemblies.getOrPut(id) { VoiceAssembly(hash, arrayOfNulls(count)) }
                    if (assembly.hash != hash || assembly.chunks.size != count) {
                        voiceAssemblies.remove(id)
                        continue
                    }
                    assembly.chunks[index] = message.optString("data_b64")
                    if (assembly.chunks.all { it != null }) {
                        val decodedParts = assembly.chunks.map { Base64.decode(it!!, Base64.NO_WRAP) }
                        val totalBytes = decodedParts.sumOf { it.size }
                        val bytes = ByteArray(totalBytes)
                        var writeOffset = 0
                        decodedParts.forEach { part ->
                            part.copyInto(bytes, writeOffset)
                            writeOffset += part.size
                        }
                        val actual = MessageDigest.getInstance("SHA-256").digest(bytes)
                            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                        if (actual == hash && opusStore.saveVerifiedOgg(bytes, System.currentTimeMillis() / 1000L) == hash) {
                            pendingVoiceBytes = bytes
                            completed++
                        }
                        voiceAssemblies.remove(id)
                    }
                }
                runOnUiThread {
                    voiceStatus.text = if (completed > 0) "Received and verified " + completed + " Opus voice message(s). Tap Play."
                        else "No complete new voice messages received."
                }
            } catch (error: Exception) {
                runOnUiThread { voiceStatus.text = "Cannot read BLE voice inbox: " + (error.message ?: "node not running") }
            } finally { connection?.disconnect() }
        }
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
