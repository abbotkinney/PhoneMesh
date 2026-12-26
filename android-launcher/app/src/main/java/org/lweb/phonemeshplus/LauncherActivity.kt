package org.lweb.phonemeshplus

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.BitmapFactory
import android.content.res.ColorStateList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import org.lweb.phonemeshplus.security.ContactQr
import org.lweb.phonemeshplus.security.ContactStore
import org.lweb.phonemeshplus.security.IdentityKeys
import org.lweb.phonemeshplus.security.VerifiedContact
import org.lweb.phonemeshplus.voice.OpusVoicePlayer
import org.lweb.phonemeshplus.voice.OpusVoiceRecorder
import org.lweb.phonemeshplus.voice.VoiceNoteStore
import org.lweb.phonemeshplus.ui.PhoneMeshSkins
import java.security.MessageDigest
import java.util.concurrent.Executors

/** Native PhoneMesh client: verified contacts, encrypted voice notes, and automatic mesh relay. */
class LauncherActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var contactList: LinearLayout
    private lateinit var voicemailList: LinearLayout
    private lateinit var runtime: PhoneMeshRuntime
    private lateinit var recorder: OpusVoiceRecorder
    private lateinit var player: OpusVoicePlayer
    private val identity: IdentityKeys get() = runtime.identity
    private val alias: String get() = runtime.alias
    private val contacts: ContactStore get() = runtime.contacts
    private val voiceStore: VoiceNoteStore get() = runtime.voiceStore
    private val selectedRecipients = linkedSetOf<String>()
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val runtimeListener: (PhoneMeshEvent) -> Unit = { onRuntimeEvent(it) }
    private var recording = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recordingTimeout: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = PhoneMeshRuntime.get(this)
        recorder = OpusVoiceRecorder(this)
        player = OpusVoicePlayer(this)
        buildVoiceUi()
        refreshContacts()
        refreshVoicemail()
        handleJoinIntent(intent)
        if (!getSharedPreferences("phonemesh_tutorial", MODE_PRIVATE).getBoolean("complete", false)) showTutorialStep(0)
    }

    override fun onStart() {
        super.onStart()
        if (::runtime.isInitialized) {
            runtime.addListener(runtimeListener)
            refreshContacts()
            refreshVoicemail()
        }
    }

    override fun onStop() {
        if (::runtime.isInitialized) runtime.removeListener(runtimeListener)
        super.onStop()
    }

    private fun onRuntimeEvent(event: PhoneMeshEvent) {
        runOnUiThread {
            when (event) {
                is PhoneMeshEvent.Status -> status.text = event.message
                is PhoneMeshEvent.ContactPending -> promptForNearbyContact(event.contact)
                is PhoneMeshEvent.VoiceReceived -> {
                    refreshVoicemail()
                    status.text = "Verified encrypted voice note received • ${event.hops} hops"
                }
                is PhoneMeshEvent.SosReceived -> showIncomingSos(event.senderAlias, event.message, event.hops)
            }
        }
    }

    private fun buildVoiceUi() {
        val skin = PhoneMeshSkins.load(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 36, 32, 24)
            setBackgroundColor(skin.background)
        }
        root.addView(TextView(this).apply { text = "PhoneMesh"; textSize = 27f; setTextColor(skin.ink) })
        root.addView(TextView(this).apply { text = "Private voice notes • phone-to-phone mesh"; textSize = 13f; setTextColor(skin.muted) })
        status = TextView(this).apply { text = "Add a contact, then enable mesh to send voice notes."; textSize = 13f; setTextColor(skin.ink); setPadding(0, 18, 0, 12) }
        root.addView(status)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(Button(this).apply {
            text = "Share QR"
            setOnClickListener { showMyContactQr() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "Add QR"
            setOnClickListener { chooseContactQrImage() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "Pair nearby"
            setOnClickListener {
                startTransportsWhenPermitted()
                sendExecutor.execute { runtime.sendContactIntroduction() }
                status.text = "Starting nearby pairing…"
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "Appearance"
            setOnClickListener { showSkinEditor() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(actions)
        root.addView(Button(this).apply {
            text = "Enable mesh transports"
            setOnClickListener { startTransportsWhenPermitted() }
        })
        root.addView(Button(this).apply {
            text = "Diagnostics / world test"
            setOnClickListener { showDiagnostics() }
        })

        val safetyActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        safetyActions.addView(Button(this).apply {
            text = "Send private SOS"
            setOnClickListener { confirmSendSos() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        safetyActions.addView(Button(this).apply {
            text = "Call 911"
            setOnClickListener { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:911"))) }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(safetyActions)

        root.addView(TextView(this).apply { text = "Send voice note to"; textSize = 16f; setPadding(0, 18, 0, 6) })
        contactList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(contactList) }, LinearLayout.LayoutParams(-1, 160))

        val recordButton = Button(this).apply {
            text = "Tap to record voice note"
            setOnClickListener {
                if (!recording) {
                    if (!hasRecordPermission()) {
                        status.text = "PhoneMesh needs microphone access only to record a voice note."
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_PERMISSION)
                        return@setOnClickListener
                    }
                    if (selectedRecipients.isEmpty()) {
                        status.text = "Add and select a trusted contact before recording."
                        return@setOnClickListener
                    }
                    try {
                        recorder.start()
                        recording = true
                        text = "Tap to send voice note"
                        status.text = "Recording • tap again to finish and send"
                        recordingTimeout = Runnable { finishVoiceRecording(this) }
                        mainHandler.postDelayed(recordingTimeout!!, 14_500L)
                    } catch (error: Exception) {
                        recording = false
                        text = "Tap to record voice note"
                        status.text = "Microphone could not start • ${error.message}"
                    }
                } else {
                    finishVoiceRecording(this)
                }
            }
        }
        recordButton.backgroundTintList = ColorStateList.valueOf(skin.accent)
        recordButton.setTextColor(Color.WHITE)
        root.addView(recordButton)
        root.addView(TextView(this).apply { text = "Voicemail • automatic 7-day expiry"; textSize = 16f; setPadding(0, 20, 0, 6) })
        voicemailList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(voicemailList) }, LinearLayout.LayoutParams(-1, 240))
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        })
    }
 
    private fun finishVoiceRecording(button: Button) {
        if (!recording) return
        recording = false
        recordingTimeout?.let(mainHandler::removeCallbacks)
        recordingTimeout = null
        button.text = "Tap to record voice note"
        try {
            val note = recorder.stop()
            val recipients = selectedRecipients.toSet()
            status.text = "Preparing encrypted voice note…"
            sendExecutor.execute {
                try {
                    val queued = runtime.sendVoice(note, recipients)
                    runOnUiThread {
                        status.text = if (queued > 0) "Voice note queued for $queued contact(s)" else "No selected trusted recipients; voice note was not sent."
                    }
                } catch (error: Exception) {
                    runOnUiThread { status.text = "Voice note not queued • ${error.message}" }
                }
            }
        } catch (error: Exception) {
            status.text = "Voice note could not be finalized • ${error.message}"
        }
    }

    private fun showDiagnostics() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 8)
        }
        panel.addView(TextView(this).apply {
            text = "Run ID: ${runtime.diagnostics.runId}\nNode: ${identity.nodeHash().joinToString("") { "%02x".format(it) }}\nQueue: ${runtime.pendingQueueCount()} pending packet(s)"
            textSize = 12f
        })
        val nearby = CheckBox(this).apply {
            text = "Google Nearby Connections"
            isChecked = runtime.isTransportEnabled("google-nearby")
        }
        nearby.setOnCheckedChangeListener { _, enabled ->
            runtime.setTransportEnabled("google-nearby", enabled)
            if (enabled) startTransportsWhenPermitted()
        }
        panel.addView(nearby)
        val aware = CheckBox(this).apply {
            text = "Wi-Fi Aware data path"
            isChecked = runtime.isTransportEnabled("android-wifi-aware")
            isEnabled = packageManager.hasSystemFeature("android.hardware.wifi.aware")
        }
        aware.setOnCheckedChangeListener { _, enabled ->
            runtime.setTransportEnabled("android-wifi-aware", enabled)
            if (enabled) startTransportsWhenPermitted()
        }
        panel.addView(aware)
        panel.addView(Button(this).apply {
            text = "Rotate this phone's identity…"
            setOnClickListener { confirmIdentityRotation() }
        })
        panel.addView(TextView(this).apply {
            text = "Active: ${runtime.activeTransportIds().joinToString().ifEmpty { "none" }}\n\nRecent evidence:"
            textSize = 12f
            setPadding(0, 10, 0, 4)
        })
        val log = TextView(this).apply {
            text = runtime.exportDiagnostics().takeLast(6000)
            textSize = 10f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        panel.addView(ScrollView(this).apply { addView(log) }, LinearLayout.LayoutParams(-1, 360))
        AlertDialog.Builder(this)
            .setTitle("Physical test diagnostics")
            .setView(panel)
            .setNegativeButton("New test run") { _, _ ->
                runtime.newDiagnosticRun()
                showDiagnostics()
            }
            .setNeutralButton("Share evidence") { _, _ ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "PhoneMesh test run ${runtime.diagnostics.runId}")
                    putExtra(Intent.EXTRA_TEXT, runtime.exportDiagnostics())
                }
                startActivity(Intent.createChooser(share, "Share PhoneMesh test evidence"))
            }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun confirmIdentityRotation() {
        AlertDialog.Builder(this)
            .setTitle("Rotate this phone's identity?")
            .setMessage("This replaces this phone's signing and encryption keys. Contacts must scan the new QR and approve the new safety code before they can verify new voice notes from this phone. Existing saved voicemail is retained. Rotation does not remotely revoke the old identity on other phones.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rotate identity") { _, _ ->
                sendExecutor.execute {
                    try {
                        val newHash = runtime.rotateIdentity()
                        runOnUiThread {
                            status.text = "New PhoneMesh identity: $newHash"
                            showMyContactQr()
                        }
                    } catch (error: Exception) {
                        runOnUiThread { status.text = "Identity rotation failed • ${error.message}" }
                    }
                }
            }.show()
    }


    private fun showSkinEditor() {
        val choices = PhoneMeshSkins.names() + "Custom accent color…"
        AlertDialog.Builder(this)
            .setTitle("Appearance")
            .setItems(choices) { _, which ->
                if (which < PhoneMeshSkins.names().size) {
                    PhoneMeshSkins.savePreset(this, choices[which])
                    buildVoiceUi(); refreshContacts(); refreshVoicemail()
                } else {
                    val field = android.widget.EditText(this).apply {
                        hint = "#RRGGBB"
                        setText(String.format("#%06X", 0xFFFFFF and PhoneMeshSkins.load(this@LauncherActivity).accent))
                    }
                    AlertDialog.Builder(this).setTitle("Custom accent").setView(field)
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Save") { _, _ ->
                            try {
                                PhoneMeshSkins.saveAccent(this, field.text.toString())
                                buildVoiceUi(); refreshContacts(); refreshVoicemail()
                            } catch (_: Exception) {
                                status.text = "Enter a valid color such as #426B78"
                            }
                        }.show()
                }
            }.show()
    }

    private fun showTutorialStep(step: Int) {
        val pages = arrayOf(
            "Share your QR image or choose another person's QR image with Add QR. Pair nearby is available when both phones are close and mesh permissions are enabled.",
            "Add a contact by choosing their QR image or pairing nearby, then compare the safety code and approve them. Select the contact, tap Record, then tap Send.",
            "Phones relay packets automatically. Received notes appear in the seven-day voicemail box. SOS is private to selected contacts; use the 911 dialer for emergency services."
        )
        AlertDialog.Builder(this)
            .setTitle("PhoneMesh quick setup • ${step + 1}/3")
            .setMessage(pages[step])
            .setNegativeButton("Skip") { _, _ ->
                getSharedPreferences("phonemesh_tutorial", MODE_PRIVATE).edit().putBoolean("complete", true).apply()
            }
            .setPositiveButton(if (step == pages.lastIndex) "Finish" else "Next") { _, _ ->
                if (step == pages.lastIndex) {
                    getSharedPreferences("phonemesh_tutorial", MODE_PRIVATE).edit().putBoolean("complete", true).apply()
                } else showTutorialStep(step + 1)
            }.show()
    }


    private fun confirmSendSos() {
        if (selectedRecipients.isEmpty()) {
            status.text = "Select at least one trusted contact before sending a private SOS"
            return
        }
        val message = android.widget.EditText(this).apply {
            hint = "Optional short message"
            setText("I need help. Please contact me.")
            minLines = 2
        }
        AlertDialog.Builder(this)
            .setTitle("Send private SOS?")
            .setMessage("This encrypted alert will go only to the selected trusted contacts. It does not contact emergency services.")
            .setView(message)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Send SOS") { _, _ ->
                val text = message.text.toString().trim().ifEmpty { "I need help. Please contact me." }
                sendExecutor.execute {
                    try {
                        val queued = runtime.sendSos(text, selectedRecipients)
                        runOnUiThread { status.text = "Private SOS queued for $queued trusted contact(s)" }
                    } catch (error: Exception) {
                        runOnUiThread { status.text = "SOS not queued • ${error.message}" }
                    }
                }
            }.show()
    }

    private fun showIncomingSos(senderAlias: String, message: String, hops: Int) {
        AlertDialog.Builder(this)
            .setTitle("Private SOS from $senderAlias")
            .setMessage("$message\n\nRelayed across $hops hop(s). This is a PhoneMesh alert, not an emergency-service dispatch.")
            .setPositiveButton("Call 911") { _, _ ->
                startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:911")))
            }
            .setNegativeButton("Close", null)
            .show()
    }


    private fun promptForNearbyContact(contact: VerifiedContact) {
        val fingerprint = contact.nodeHash.take(8).joinToString("") { "%02X".format(it) }.chunked(4).joinToString(" ")
        AlertDialog.Builder(this)
            .setTitle("Nearby contact: ${contact.alias}")
            .setMessage("Verify this safety code with your friend before trusting this contact:\n\n$fingerprint\n\nAdd this signed identity?")
            .setNegativeButton("Not now", null)
            .setPositiveButton("Add contact") { _, _ ->
                contacts.approve(contact.nodeHash)
                refreshContacts()
                status.text = "Trusted contact added • ${contact.alias}"
            }
            .show()
    }

    private fun showMyContactQr() {
        val uri = ContactQr.createJoinUri(alias, identity)
        val bitmap = ContactQr.createBitmap(uri)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 12, 24, 12)
            addView(ImageView(this@LauncherActivity).apply {
                setImageBitmap(bitmap)
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(-1, 520))
            addView(TextView(this@LauncherActivity).apply { text = "Scan to add $alias"; textSize = 13f })
        }
        AlertDialog.Builder(this).setTitle("Your PhoneMesh contact card").setView(content)
            .setNeutralButton("Share QR image") { _, _ -> shareContactQr(bitmap, uri) }
            .setPositiveButton("Close", null).show()
    }

    private fun handleJoinIntent(intent: android.content.Intent?) {
        val uri = intent?.data ?: return
        try {
            val contact = ContactQr.parseJoinUri(uri)
            if (MessageDigest.isEqual(contact.nodeHash, identity.nodeHash())) {
                status.text = "This QR code belongs to this device"
                return
            }
            contacts.savePending(contact)
            promptForNearbyContact(contact)
        } catch (error: Exception) {
            status.text = "Contact QR rejected • ${error.message ?: "invalid artifact"}"
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleJoinIntent(intent)
    }

    private fun chooseContactQrImage() {
        val pick = Intent(Intent.ACTION_GET_CONTENT).apply { type = "image/*" }
        startActivityForResult(Intent.createChooser(pick, "Choose a PhoneMesh QR image"), REQUEST_QR_IMAGE)
    }

    @Deprecated("Legacy activity result used for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_QR_IMAGE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            val bitmap = contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Could not open selected image" }
                BitmapFactory.decodeStream(input) ?: error("Selected file is not a readable image")
            }
            val joinUri = ContactQr.decodeJoinUri(bitmap)
            val contact = ContactQr.parseJoinUri(joinUri)
            require(!MessageDigest.isEqual(contact.nodeHash, identity.nodeHash())) { "This is your own contact QR" }
            contacts.savePending(contact)
            promptForNearbyContact(contact)
        } catch (error: Exception) {
            status.text = "Could not import contact QR • ${error.message ?: "unsupported image"}"
        }
    }

    private fun shareContactQr(bitmap: android.graphics.Bitmap, joinUri: String) {
        try {
            val directory = File(cacheDir, "shared-contact").apply { mkdirs() }
            val image = File(directory, "phonemesh-contact.png")
            FileOutputStream(image).use { out ->
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)) { "Could not encode QR image" }
            }
            val contentUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", image)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_TEXT, joinUri)
                clipData = ClipData.newUri(contentResolver, "PhoneMesh contact QR", contentUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "Share PhoneMesh contact QR"))
        } catch (error: Exception) {
            status.text = "QR could not be shared • ${error.message}"
        }
    }

    private fun refreshContacts() {
        if (!::contactList.isInitialized) return
        contactList.removeAllViews()
        val trusted = runtime.trustedContacts()
        if (trusted.isEmpty()) {
            contactList.addView(TextView(this).apply { text = "No trusted contacts. Share or scan a contact QR."; textSize = 12f })
            return
        }
        trusted.forEach { contact ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val checkbox = CheckBox(this).apply {
                text = "${contact.alias} • ${contact.safetyCode}"
                isChecked = contact.nodeHashHex in selectedRecipients
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedRecipients.add(contact.nodeHashHex) else selectedRecipients.remove(contact.nodeHashHex)
                }
            }
            row.addView(checkbox, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply {
                text = "Remove"
                setOnClickListener {
                    runtime.revokeContact(contact.nodeHash)
                    selectedRecipients.remove(contact.nodeHashHex)
                    refreshContacts()
                }
            })
            contactList.addView(row)
        }
    }

    private fun refreshVoicemail() {
        if (!::voicemailList.isInitialized) return
        voicemailList.removeAllViews()
        val notes = runtime.voicemailNotes()
        if (notes.isEmpty()) {
            voicemailList.addView(TextView(this).apply { text = "No voice notes yet"; textSize = 13f; setPadding(0, 8, 0, 8) })
            return
        }
        notes.forEach { note ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 6, 0, 6) }
            val hoursLeft = ((note.createdAtMs + VoiceNoteStore.RETENTION_MS - System.currentTimeMillis()).coerceAtLeast(0) / 3_600_000L)
            row.addView(TextView(this).apply { text = "${note.durationMs / 1000}s • ${note.hops} hops • ${hoursLeft}h left"; textSize = 13f },
                LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply {
                text = "Play"
                setOnClickListener {
                    runCatching { player.play(note.oggOpus) }
                        .onFailure { status.text = "Voice note could not play • ${it.message}" }
                }
            })
            row.addView(Button(this).apply { text = "Delete"; setOnClickListener { runtime.deleteVoicemail(note.id); refreshVoicemail() } })
            voicemailList.addView(row)
        }
    }


    private fun hasRecordPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requiredTransportPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        val nearbyEnabled = runtime.isTransportEnabled("google-nearby")
        val awareEnabled = runtime.isTransportEnabled("android-wifi-aware")
        if (nearbyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            permissions += Manifest.permission.BLUETOOTH_ADVERTISE
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        }
        if ((awareEnabled && Build.VERSION.SDK_INT <= 32) || (nearbyEnabled && Build.VERSION.SDK_INT <= 30)) permissions += Manifest.permission.ACCESS_FINE_LOCATION
        if (awareEnabled && Build.VERSION.SDK_INT >= 33) permissions += Manifest.permission.NEARBY_WIFI_DEVICES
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
            val serviceIntent = Intent(this, PhoneMeshService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent) else startService(serviceIntent)
            status.text = "Starting PhoneMesh background mesh service…"
        } catch (error: Exception) {
            status.text = "PhoneMesh service could not start • ${error.message}"
        }
    }

    @Deprecated("Permission callback compatibility")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_TRANSPORT_PERMISSIONS && requiredTransportPermissions().all {
                checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }) startTransportsWhenPermitted()
        if (requestCode == REQUEST_AUDIO_PERMISSION) {
            status.text = if (hasRecordPermission()) "Microphone ready. Tap the voice button to start recording."
            else "Microphone access was not granted. Voice recording is unavailable until you allow it."
        }
    }

    override fun onDestroy() {
        recordingTimeout?.let(mainHandler::removeCallbacks)
        recordingTimeout = null
        if (recording) recorder.cancel()
        if (::player.isInitialized) player.close()
        sendExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_TRANSPORT_PERMISSIONS = 4102
        private const val REQUEST_AUDIO_PERMISSION = 4103
        private const val REQUEST_QR_IMAGE = 4105
    }
}
