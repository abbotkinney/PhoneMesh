package org.lweb.phonemeshplus

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.media.ToneGenerator
import android.media.AudioManager
import org.lweb.phonemeshplus.mesh.HopRouter
import org.lweb.phonemeshplus.mesh.MeshQueueDispatcher
import org.lweb.phonemeshplus.mesh.MeshQueueStore
import org.lweb.phonemeshplus.mesh.QueueKind
import org.lweb.phonemeshplus.mesh.MeshPacket
import org.lweb.phonemeshplus.mesh.NearbyConnectionsTransport
import org.lweb.phonemeshplus.mesh.PacketType
import org.lweb.phonemeshplus.mesh.PhoneMeshTransportManager
import org.lweb.phonemeshplus.mesh.WifiAwareTransport
import org.lweb.phonemeshplus.security.ContactQr
import org.lweb.phonemeshplus.security.ContactStore
import org.lweb.phonemeshplus.security.DeliveryAck
import org.lweb.phonemeshplus.security.CryptoEngine
import org.lweb.phonemeshplus.security.IdentityKeys
import org.lweb.phonemeshplus.security.IdentityVault
import org.lweb.phonemeshplus.security.StoredContact
import org.lweb.phonemeshplus.security.VerifiedContact
import org.lweb.phonemeshplus.voice.OpusVoicePlayer
import org.lweb.phonemeshplus.voice.OpusVoiceRecorder
import org.lweb.phonemeshplus.voice.SecureVoicePacket
import org.lweb.phonemeshplus.voice.SecureSosPacket
import org.lweb.phonemeshplus.voice.VoiceNoteStore
import org.lweb.phonemeshplus.ui.PhoneMeshSkins
import java.security.MessageDigest
import java.util.concurrent.Executors

/** Native PhoneMesh client: verified contacts, encrypted voice notes, and automatic mesh relay. */
class LauncherActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var contactList: LinearLayout
    private lateinit var voicemailList: LinearLayout
    private lateinit var router: HopRouter
    private lateinit var transportManager: PhoneMeshTransportManager
    private lateinit var recorder: OpusVoiceRecorder
    private lateinit var player: OpusVoicePlayer
    private lateinit var voiceStore: VoiceNoteStore
    private lateinit var contacts: ContactStore
    private lateinit var queueStore: MeshQueueStore
    private lateinit var queueDispatcher: MeshQueueDispatcher
    private lateinit var identity: IdentityKeys
    private lateinit var alias: String
    private val selectedRecipients = linkedSetOf<String>()
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private var recording = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        identity = IdentityVault(this).getOrCreate()
        val profile = getSharedPreferences("phonemesh_profile", MODE_PRIVATE)
        alias = profile.getString("alias", null) ?: "Venice-" + identity.nodeHash().take(2).joinToString("") { "%02x".format(it) }
        profile.edit().putString("alias", alias).apply()
        recorder = OpusVoiceRecorder(this)
        player = OpusVoicePlayer(this)
        voiceStore = VoiceNoteStore(this)
        contacts = ContactStore(this)
        queueStore = MeshQueueStore(this)

        router = HopRouter(
            onLocalPacket = { packet -> handleIncomingPacket(packet) },
            onReceiveResult = { transportId, result ->
                runOnUiThread { status.text = "$transportId • ${result.status}" }
            },
            onTransportError = { transportId, error ->
                runOnUiThread { status.text = "$transportId error • ${error.message ?: error.javaClass.simpleName}" }
            },
            onRelayDeferred = { packet ->
                val messageId = when (packet.type) {
                    PacketType.OPUS_VOICE -> runCatching { SecureVoicePacket.messageId(packet).toString() }.getOrNull()
                    PacketType.SOS -> runCatching { SecureSosPacket.messageId(packet).toString() }.getOrNull()
                    else -> null
                }
                val recipientHash = when (packet.type) {
                    PacketType.OPUS_VOICE -> runCatching { SecureVoicePacket.recipientHash(packet).joinToString("") { "%02x".format(it) } }.getOrNull()
                    PacketType.SOS -> runCatching { SecureSosPacket.recipientHash(packet).joinToString("") { "%02x".format(it) } }.getOrNull()
                    else -> null
                }
                queueDispatcher.enqueue(packet, QueueKind.RELAY, messageId, recipientHash)
            }
        )
        transportManager = PhoneMeshTransportManager(router)
        queueDispatcher = MeshQueueDispatcher(queueStore, router)
        queueDispatcher.start()
        buildVoiceUi()
        refreshContacts()
        refreshVoicemail()
        handleJoinIntent(intent)
        startTransportsWhenPermitted()
        if (!getSharedPreferences("phonemesh_tutorial", MODE_PRIVATE).getBoolean("complete", false)) {
            showTutorialStep(0)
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
        status = TextView(this).apply { text = "Starting nearby transports…"; textSize = 13f; setTextColor(skin.ink); setPadding(0, 18, 0, 12) }
        root.addView(status)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(Button(this).apply {
            text = "Share QR"
            setOnClickListener { showMyContactQr() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "Pair nearby"
            setOnClickListener {
                sendExecutor.execute { sendContactIntroduction() }
                status.text = "Exchanging signed contact cards with nearby peers"
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "Appearance"
            setOnClickListener { showSkinEditor() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(actions)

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
        root.addView(ScrollView(this).apply { addView(contactList) }, LinearLayout.LayoutParams(-1, 110))

        val recordButton = Button(this).apply {
            text = "Hold to record voice note"
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        if (!hasRecordPermission()) {
                            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_PERMISSION)
                            return@setOnTouchListener true
                        }
                        if (selectedRecipients.isEmpty()) {
                            status.text = "Select an approved contact before recording"
                            return@setOnTouchListener true
                        }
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
                                val recipients = contacts.trustedContacts().filter { it.nodeHashHex in selectedRecipients }
                                sendExecutor.execute {
                                    var accepted = 0
                                    val failures = mutableListOf<String>()
                                    recipients.forEach { recipient ->
                                        try {
                                            val packet = SecureVoicePacket.create(note, identity, recipient)
                                            queueDispatcher.enqueue(packet, QueueKind.OUTBOUND, note.id.toString(), recipient.nodeHashHex)
                                            accepted++
                                        } catch (error: Exception) { failures += (error.message ?: error.javaClass.simpleName) }
                                    }
                                    runOnUiThread {
                                        status.text = if (accepted > 0) "Encrypted voice note queued for $accepted contact(s) • awaiting delivery receipt" else "Voice note not queued • ${failures.firstOrNull() ?: "No active route"}"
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
        recordButton.backgroundTintList = ColorStateList.valueOf(skin.accent)
        recordButton.setTextColor(Color.WHITE)
        root.addView(recordButton)
        root.addView(TextView(this).apply { text = "Voicemail • automatic 7-day expiry"; textSize = 16f; setPadding(0, 20, 0, 6) })
        voicemailList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(voicemailList) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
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
            "Create your contact card with Share contact QR, or meet another PhoneMesh phone nearby. Your identity and routing hash are initialized automatically.",
            "Approve a nearby contact only after comparing the safety code. Select trusted contacts, then hold the voice button to record an encrypted note.",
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

    private fun handleIncomingPacket(packet: MeshPacket) {
        when (packet.type) {
            PacketType.CONTACT_INTRO -> {
                try {
                    val contact = CryptoEngine.verifyContactArtifact(packet.payload)
                    if (!MessageDigest.isEqual(contact.nodeHash, identity.nodeHash())) {
                        if (contacts.find(contact.nodeHash) == null) {
                            contacts.savePending(contact)
                            runOnUiThread { promptForNearbyContact(contact) }
                        }
                    }
                } catch (error: Exception) {
                    runOnUiThread { status.text = "Rejected invalid contact introduction" }
                }
            }
            PacketType.OPUS_VOICE -> {
                try {
                    val recipientHash = SecureVoicePacket.recipientHash(packet)
                    if (!MessageDigest.isEqual(recipientHash, identity.nodeHash())) return
                    val senderHash = SecureVoicePacket.senderHash(packet)
                    val sender = contacts.find(senderHash) ?: return
                    if (!sender.trusted) return
                    val note = SecureVoicePacket.open(packet, identity, sender) ?: return
                    voiceStore.save(note, packet.hopCount)
                    queueDispatcher.enqueue(
                        DeliveryAck.create(note.id, identity, senderHash),
                        QueueKind.ACK,
                        note.id.toString(),
                        senderHash.joinToString("") { "%02x".format(it) }
                    )
                    runOnUiThread {
                        if (isOffline()) playOfflineChime()
                        refreshVoicemail()
                        status.text = "Verified encrypted voice note received • ${packet.hopCount} hops"
                    }
                } catch (error: Exception) {
                    runOnUiThread { status.text = "Rejected invalid or unauthenticated voice note" }
                }
            }
            PacketType.DELIVERY_ACK -> {
                val ack = DeliveryAck.verify(packet, identity, contacts)
                if (ack != null) {
                    queueDispatcher.acknowledge(ack.messageId.toString(), ack.senderHash.joinToString("") { "%02x".format(it) })
                    runOnUiThread { status.text = "Voice note delivery confirmed" }
                }
            }
            PacketType.SOS -> {
                try {
                    val recipientHash = SecureSosPacket.recipientHash(packet)
                    if (!MessageDigest.isEqual(recipientHash, identity.nodeHash())) return
                    val senderHash = SecureSosPacket.senderHash(packet)
                    val sender = contacts.find(senderHash) ?: return
                    val sos = SecureSosPacket.open(packet, identity, sender) ?: return
                    if (queueStore.recordSosOnce(sos.id, sos.timestampMs)) {
                        queueDispatcher.enqueue(
                            DeliveryAck.create(sos.id, identity, senderHash),
                            QueueKind.ACK, sos.id.toString(), senderHash.joinToString("") { "%02x".format(it) }
                        )
                        runOnUiThread { showIncomingSos(sender.alias, sos.message, packet.hopCount) }
                    }
                } catch (_: Exception) {
                    runOnUiThread { status.text = "Rejected unauthenticated SOS packet" }
                }
            }
            else -> Unit
        }
    }

    private fun confirmSendSos() {
        val recipients = contacts.trustedContacts().filter { it.nodeHashHex in selectedRecipients }
        if (recipients.isEmpty()) {
            status.text = "Select at least one trusted contact before sending a private SOS"
            return
        }
        val prefs = getSharedPreferences("phonemesh_sos", MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong("last_sent_ms", 0L)
        if (now - last < 30_000L) {
            status.text = "SOS rate limit active • wait before sending another alert"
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
                prefs.edit().putLong("last_sent_ms", now).apply()
                val id = java.util.UUID.randomUUID()
                val text = message.text.toString().trim().ifEmpty { "I need help. Please contact me." }
                sendExecutor.execute {
                    recipients.forEach { recipient ->
                        runCatching {
                            val packet = SecureSosPacket.create(id, text, identity, recipient)
                            queueDispatcher.enqueue(packet, QueueKind.OUTBOUND, id.toString(), recipient.nodeHashHex)
                        }
                    }
                    runOnUiThread { status.text = "Private SOS queued for ${recipients.size} trusted contact(s)" }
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

    private fun sendContactIntroduction() {
        val artifact = CryptoEngine.createContactArtifact(alias, identity)
        queueDispatcher.enqueue(MeshPacket.create(PacketType.CONTACT_INTRO, artifact, ttl = 4), QueueKind.RELAY)
        runOnUiThread { status.text = "Signed contact card queued for nearby mesh peers" }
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
            .setNeutralButton("Share link") { _, _ ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, uri)
                }
                startActivity(Intent.createChooser(share, "Share PhoneMesh contact"))
            }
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
            contacts.saveTrusted(contact)
            refreshContacts()
            status.text = "Contact added from signed QR • ${contact.alias}"
        } catch (error: Exception) {
            status.text = "Contact QR rejected • ${error.message ?: "invalid artifact"}"
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleJoinIntent(intent)
    }

    private fun refreshContacts() {
        if (!::contactList.isInitialized) return
        contactList.removeAllViews()
        val trusted = contacts.trustedContacts()
        if (trusted.isEmpty()) {
            contactList.addView(TextView(this).apply { text = "No trusted contacts. Share or scan a contact QR."; textSize = 12f })
            return
        }
        trusted.forEach { contact ->
            val checkbox = CheckBox(this).apply {
                text = "${contact.alias} • ${contact.safetyCode}"
                isChecked = contact.nodeHashHex in selectedRecipients
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedRecipients.add(contact.nodeHashHex) else selectedRecipients.remove(contact.nodeHashHex)
                }
            }
            contactList.addView(checkbox)
        }
    }

    private fun refreshVoicemail() {
        if (!::voicemailList.isInitialized) return
        voicemailList.removeAllViews()
        val notes = voiceStore.list()
        if (notes.isEmpty()) {
            voicemailList.addView(TextView(this).apply { text = "No voice notes yet"; textSize = 13f; setPadding(0, 8, 0, 8) })
            return
        }
        notes.forEach { note ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 6, 0, 6) }
            val hoursLeft = ((note.createdAtMs + VoiceNoteStore.RETENTION_MS - System.currentTimeMillis()).coerceAtLeast(0) / 3_600_000L)
            row.addView(TextView(this).apply { text = "${note.durationMs / 1000}s • ${note.hops} hops • ${hoursLeft}h left"; textSize = 13f },
                LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply { text = "Play"; setOnClickListener { player.play(note.oggOpus) } })
            row.addView(Button(this).apply { text = "Delete"; setOnClickListener { voiceStore.delete(note.id); refreshVoicemail() } })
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
                transportManager.attach(NearbyConnectionsTransport(applicationContext, onPeerConnected = {
                    sendExecutor.execute { sendContactIntroduction() }
                }))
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
        if (::queueDispatcher.isInitialized) queueDispatcher.close()
        if (::queueStore.isInitialized) queueStore.close()
        if (::transportManager.isInitialized) transportManager.close()
        if (::player.isInitialized) player.close()
        if (::voiceStore.isInitialized) voiceStore.close()
        if (::contacts.isInitialized) contacts.close()
        sendExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_TRANSPORT_PERMISSIONS = 4102
        private const val REQUEST_AUDIO_PERMISSION = 4103
    }
}
