package org.lweb.phonemeshplus

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.media.ToneGenerator
import android.media.AudioManager
import org.lweb.phonemeshplus.mesh.HopRouter
import org.lweb.phonemeshplus.mesh.NearbyConnectionsTransport
import org.lweb.phonemeshplus.mesh.PhoneMeshTransportManager
import org.lweb.phonemeshplus.mesh.WifiAwareTransport
import org.lweb.phonemeshplus.voice.OpusVoicePlayer
import org.lweb.phonemeshplus.voice.OpusVoiceRecorder
import org.lweb.phonemeshplus.voice.VoiceNoteEnvelope
import org.lweb.phonemeshplus.voice.VoiceNoteStore
import java.util.concurrent.Executors

/** Native PhoneMesh voice-note client over the native mesh router. */
class LauncherActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var voicemailList: LinearLayout
    private lateinit var router: HopRouter
    private lateinit var transportManager: PhoneMeshTransportManager
    private lateinit var recorder: OpusVoiceRecorder
    private lateinit var player: OpusVoicePlayer
    private lateinit var store: VoiceNoteStore
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private var recording = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        recorder = OpusVoiceRecorder(this)
        player = OpusVoicePlayer(this)
        store = VoiceNoteStore(this)
        router = HopRouter(
            onLocalPacket = { packet ->
                if (packet.type == org.lweb.phonemeshplus.mesh.PacketType.OPUS_VOICE) {
                    val note = VoiceNoteEnvelope.fromMeshPacket(packet)
                    store.save(note, packet.hopCount)
                    runOnUiThread {
                        if (isOffline()) playOfflineChime()
                        refreshVoicemail()
                        status.text = "Voice note received • ${packet.hopCount} hops"
                    }
                } else if (packet.type == org.lweb.phonemeshplus.mesh.PacketType.SOS) {
                    runOnUiThread { status.text = "SOS packet received • ${packet.hopCount} hops" }
                }
            },
            onReceiveResult = { transportId, result ->
                runOnUiThread { status.text = "$transportId • ${result.status}" }
            },
            onTransportError = { transportId, error ->
                runOnUiThread { status.text = "$transportId error • ${error.message ?: error.javaClass.simpleName}" }
            }
        )
        transportManager = PhoneMeshTransportManager(router)
        buildVoiceUi()
        refreshVoicemail()
        startTransportsWhenPermitted()
    }

    private fun buildVoiceUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 42, 36, 28)
            setBackgroundColor(0xFFF4F4F2.toInt())
        }
        root.addView(TextView(this).apply { text = "PhoneMesh"; textSize = 27f; setTextColor(0xFF202020.toInt()) })
        root.addView(TextView(this).apply { text = "Private voice notes • phone-to-phone mesh"; textSize = 13f; setTextColor(0xFF606060.toInt()) })
        status = TextView(this).apply { text = "Starting nearby transports…"; textSize = 13f; setPadding(0, 22, 0, 16) }
        root.addView(status)
        val recordButton = Button(this).apply {
            text = "Hold to record voice note"
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        if (!hasRecordPermission()) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_PERMISSION); return@setOnTouchListener true }
                        try { recorder.start(); recording = true; text = "Release to send voice note"; status.text = "Recording • up to 15 seconds" }
                        catch (error: Exception) { status.text = "Microphone unavailable • ${error.message}" }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (recording) {
                            recording = false
                            text = "Hold to record voice note"
                            try {
                                val note = recorder.stop()
                                status.text = "Voice note queued for mesh transmission"
                                sendExecutor.execute {
                                    val result = router.sendLocal(note.toMeshPacket())
                                    runOnUiThread {
                                        status.text = if (result.accepted) "Voice note submitted • ${result.sentOn.joinToString()}" else "Voice note not sent • ${result.error ?: result.failedOn}"
                                    }
                                }
                            } catch (error: Exception) { status.text = "Voice note not created • ${error.message}" }
                        }
                        true
                    }
                    else -> true
                }
            }
        }
        root.addView(recordButton)
        root.addView(TextView(this).apply { text = "Voicemail • automatic 7-day expiry"; textSize = 16f; setPadding(0, 24, 0, 8) })
        voicemailList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(voicemailList) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun refreshVoicemail() {
        if (!::voicemailList.isInitialized) return
        voicemailList.removeAllViews()
        val notes = store.list()
        if (notes.isEmpty()) {
            voicemailList.addView(TextView(this).apply { text = "No voice notes yet"; textSize = 13f; setPadding(0, 8, 0, 8) })
            return
        }
        notes.forEach { note ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 8, 0, 8) }
            row.addView(TextView(this).apply {
                text = "${note.durationMs / 1000}s • ${note.hops} hops"
                textSize = 14f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply {
                text = "Play"
                setOnClickListener { player.play(note.oggOpus) }
            })
            row.addView(Button(this).apply {
                text = "Delete"
                setOnClickListener { store.delete(note.id); refreshVoicemail() }
            })
            voicemailList.addView(row)
        }
    }

    private fun isOffline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return true
        val caps = cm.getNetworkCapabilities(network) ?: return true
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun playOfflineChime() {
        val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 65)
        tone.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
        window.decorView.postDelayed({ tone.release() }, 300)
    }

    private fun hasRecordPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requiredTransportPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            permissions += Manifest.permission.BLUETOOTH_ADVERTISE
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT <= 32) permissions += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 33) permissions += Manifest.permission.NEARBY_WIFI_DEVICES
        return permissions.distinct().toTypedArray()
    }

    private fun startTransportsWhenPermitted() {
        val missing = requiredTransportPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            status.text = "Grant nearby-device permissions to enable PhoneMesh"
            requestPermissions(missing.toTypedArray(), REQUEST_TRANSPORT_PERMISSIONS)
            return
        }
        try {
            if (transportManager.activeTransportIds().none { it == "google-nearby" }) {
                transportManager.attach(NearbyConnectionsTransport(applicationContext))
            }
            status.text = "Google Nearby Connections active • discovering nearby phones"
        } catch (error: Exception) { status.text = "Nearby could not start • ${error.message}" }
        if (packageManager.hasSystemFeature("android.hardware.wifi.aware")) {
            try {
                if (transportManager.activeTransportIds().none { it == "android-wifi-aware" }) {
                    transportManager.attach(WifiAwareTransport(applicationContext))
                }
            } catch (error: Exception) { status.text = "Wi-Fi Aware unavailable • ${error.message}" }
        }
    }

    @Deprecated("Permission callback compatibility")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_TRANSPORT_PERMISSIONS && requiredTransportPermissions().all {
                checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }) startTransportsWhenPermitted()
        if (requestCode == REQUEST_AUDIO_PERMISSION && hasRecordPermission()) {
            Toast.makeText(this, "Microphone permission granted. Hold the record button to begin.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        if (recording) recorder.cancel()
        if (::transportManager.isInitialized) transportManager.close()
        if (::player.isInitialized) player.close()
        if (::store.isInitialized) store.close()
        sendExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_TRANSPORT_PERMISSIONS = 4102
        private const val REQUEST_AUDIO_PERMISSION = 4103
    }
}
