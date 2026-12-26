package org.lweb.phonemeshplus

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.os.Build
import org.lweb.phonemeshplus.mesh.HopRouter
import org.lweb.phonemeshplus.mesh.MeshPacket
import org.lweb.phonemeshplus.mesh.PacketDiagnostic
import org.lweb.phonemeshplus.mesh.DiagnosticsStore
import org.lweb.phonemeshplus.mesh.TrafficBudget
import org.lweb.phonemeshplus.mesh.TrafficBudgetStore
import org.lweb.phonemeshplus.mesh.MeshQueueDispatcher
import org.lweb.phonemeshplus.mesh.MeshQueueStore
import org.lweb.phonemeshplus.mesh.NearbyConnectionsTransport
import org.lweb.phonemeshplus.mesh.PacketType
import org.lweb.phonemeshplus.mesh.PhoneMeshTransportManager
import org.lweb.phonemeshplus.mesh.QueueKind
import org.lweb.phonemeshplus.mesh.WifiAwareTransport
import org.lweb.phonemeshplus.security.ContactStore
import org.lweb.phonemeshplus.security.CryptoEngine
import org.lweb.phonemeshplus.security.DeliveryAck
import org.lweb.phonemeshplus.security.IdentityKeys
import org.lweb.phonemeshplus.security.IdentityVault
import org.lweb.phonemeshplus.security.VerifiedContact
import org.lweb.phonemeshplus.voice.OpusVoicePlayer
import org.lweb.phonemeshplus.voice.SecureSosPacket
import org.lweb.phonemeshplus.voice.SecureVoicePacket
import org.lweb.phonemeshplus.voice.VoiceNoteEnvelope
import org.lweb.phonemeshplus.voice.VoiceNoteStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

sealed class PhoneMeshEvent {
    data class Status(val message: String) : PhoneMeshEvent()
    data class ContactPending(val contact: VerifiedContact) : PhoneMeshEvent()
    data class VoiceReceived(val hops: Int) : PhoneMeshEvent()
    data class SosReceived(val senderAlias: String, val message: String, val hops: Int) : PhoneMeshEvent()
}

/** Process-wide mesh runtime owned by PhoneMeshService, not by the Activity lifecycle. */
class PhoneMeshRuntime private constructor(context: Context) {
    private val app = context.applicationContext
    @Volatile var identity: IdentityKeys = IdentityVault(app).getOrCreate()
        private set
    val alias: String
    val contacts = ContactStore(app)
    val voiceStore = VoiceNoteStore(app)
    private val queueStore = MeshQueueStore(app)
    private val trafficBudgetStore = TrafficBudgetStore(app)
    val diagnostics = DiagnosticsStore(app)
    private val transportPrefs = app.getSharedPreferences("phonemesh_transports", Context.MODE_PRIVATE)
    private val listeners = CopyOnWriteArrayList<(PhoneMeshEvent) -> Unit>()
    private lateinit var router: HopRouter
    private lateinit var transportManager: PhoneMeshTransportManager
    private lateinit var queueDispatcher: MeshQueueDispatcher
    @Volatile private var transportsStarted = false
    @Volatile private var heartbeatExecutor: ScheduledExecutorService = newHeartbeatExecutor()
    @Volatile private var heartbeatTask: ScheduledFuture<*>? = null

    init {
        val profile = app.getSharedPreferences("phonemesh_profile", Context.MODE_PRIVATE)
        alias = profile.getString("alias", null)
            ?: ("Venice-" + identity.nodeHash().take(2).joinToString("") { "%02x".format(it) })
        profile.edit().putString("alias", alias).apply()
        router = HopRouter(
            onLocalPacket = ::handleIncomingPacket,
            onReceiveResult = { transportId, result -> emit(PhoneMeshEvent.Status("$transportId • ${result.status}")) },
            trafficBudget = TrafficBudget(persistence = trafficBudgetStore, wallClock = { System.currentTimeMillis() }),
            onTransportError = { transportId, error -> emit(PhoneMeshEvent.Status("$transportId error • ${error.message ?: error.javaClass.simpleName}")) },
            onRelayDeferred = ::queueDeferredRelay,
            onDiagnosticEvent = diagnostics::append,
            onDuplicatePacket = ::handleDuplicatePacket
        )
        transportManager = PhoneMeshTransportManager(router)
        queueDispatcher = MeshQueueDispatcher(queueStore, router)
        queueDispatcher.start()
    }

    fun addListener(listener: (PhoneMeshEvent) -> Unit) { listeners.addIfAbsent(listener) }
    fun removeListener(listener: (PhoneMeshEvent) -> Unit) { listeners.remove(listener) }

    fun startTransports() {
        queueDispatcher.start()
        val required = mutableListOf<String>()
        val nearbyEnabled = isTransportEnabled("google-nearby")
        val awareEnabled = isTransportEnabled("android-wifi-aware")
        if (nearbyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            required += Manifest.permission.BLUETOOTH_SCAN
            required += Manifest.permission.BLUETOOTH_ADVERTISE
            required += Manifest.permission.BLUETOOTH_CONNECT
        }
        if ((awareEnabled && Build.VERSION.SDK_INT <= 32) || (nearbyEnabled && Build.VERSION.SDK_INT <= 30)) required += Manifest.permission.ACCESS_FINE_LOCATION
        if (awareEnabled && Build.VERSION.SDK_INT >= 33) required += Manifest.permission.NEARBY_WIFI_DEVICES
        val missing = required.distinct().filter { app.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            emit(PhoneMeshEvent.Status("Waiting for nearby-device permissions"))
            return
        }
        if (nearbyEnabled) {
            try {
                if (transportManager.activeTransportIds().none { it == "google-nearby" }) {
                    transportManager.attach(NearbyConnectionsTransport(app, onPeerConnected = { sendContactIntroduction() }))
                }
                emit(PhoneMeshEvent.Status("Google Nearby Connections active • discovering nearby phones"))
            } catch (error: Exception) {
                emit(PhoneMeshEvent.Status("Nearby could not start • ${error.message}"))
            }
        } else emit(PhoneMeshEvent.Status("Google Nearby Connections disabled for this test run"))

        if (awareEnabled) {
            if (!app.packageManager.hasSystemFeature("android.hardware.wifi.aware")) {
                emit(PhoneMeshEvent.Status("This device does not support Wi-Fi Aware"))
            } else try {
                if (transportManager.activeTransportIds().none { it == "android-wifi-aware" }) {
                    transportManager.attach(WifiAwareTransport(app, localNodeHash = identity.nodeHash()))
                }
                emit(PhoneMeshEvent.Status("Wi-Fi Aware discovery/data path enabled"))
            } catch (error: Exception) {
                emit(PhoneMeshEvent.Status("Wi-Fi Aware unavailable • ${error.message}"))
            }
        } else emit(PhoneMeshEvent.Status("Wi-Fi Aware disabled for this test run"))
        transportsStarted = transportManager.activeTransportIds().isNotEmpty()
        if (transportsStarted) startHeartbeat() else stopHeartbeat()
    }

    private fun startHeartbeat() {
        if (heartbeatExecutor.isShutdown) heartbeatExecutor = newHeartbeatExecutor()
        if (heartbeatTask?.isCancelled != false && heartbeatTask?.isDone != false) {
            heartbeatTask = heartbeatExecutor.scheduleAtFixedRate({
                if (transportsStarted) runCatching {
                    router.sendLocal(MeshPacket.create(PacketType.HEARTBEAT, byteArrayOf(), ttl = 1))
                }
            }, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun newHeartbeatExecutor(): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "PhoneMesh-heartbeat").apply { isDaemon = true } }

    fun isTransportEnabled(transportId: String): Boolean = transportPrefs.getBoolean(transportId, true)

    fun activeTransportIds(): List<String> = transportManager.activeTransportIds()

    fun setTransportEnabled(transportId: String, enabled: Boolean) {
        require(transportId == "google-nearby" || transportId == "android-wifi-aware")
        transportPrefs.edit().putBoolean(transportId, enabled).apply()
        if (!enabled) {
            transportManager.detach(transportId)
            transportsStarted = transportManager.activeTransportIds().isNotEmpty()
            if (transportsStarted) startHeartbeat() else stopHeartbeat()
            emit(PhoneMeshEvent.Status("$transportId disabled"))
        } else {
            startTransports()
        }
    }

    fun newDiagnosticRun(): String = diagnostics.newRun()
    fun exportDiagnostics(): String = diagnostics.exportText()
    fun diagnosticCount(): Int = diagnostics.count()
    fun pendingQueueCount(): Int = queueDispatcher.pendingCount()

    fun sendContactIntroduction() {
        val artifact = CryptoEngine.createContactArtifact(alias, identity)
        queueDispatcher.enqueue(MeshPacket.create(PacketType.CONTACT_INTRO, artifact, ttl = 4), QueueKind.RELAY)
        emit(PhoneMeshEvent.Status("Signed contact card queued for nearby mesh peers"))
    }

    fun sendVoice(note: VoiceNoteEnvelope, recipientHashes: Set<String>): Int {
        val recipients = contacts.trustedContacts().filter { it.nodeHashHex in recipientHashes }
        recipients.forEach { recipient ->
            val packet = SecureVoicePacket.create(note, identity, recipient)
            queueDispatcher.enqueue(packet, QueueKind.OUTBOUND, note.id.toString(), recipient.nodeHashHex)
        }
        return recipients.size
    }

    fun sendSos(message: String, recipientHashes: Set<String>): Int {
        val recipients = contacts.trustedContacts().filter { it.nodeHashHex in recipientHashes }
        require(recipients.isNotEmpty()) { "Select at least one trusted contact" }
        val prefs = app.getSharedPreferences("phonemesh_sos", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong("last_sent_ms", 0L)
        require(now - last >= 30_000L) { "SOS rate limit active; wait before sending another alert" }
        prefs.edit().putLong("last_sent_ms", now).apply()
        val id = UUID.randomUUID()
        recipients.forEach { recipient ->
            val packet = SecureSosPacket.create(id, message.ifBlank { "I need help. Please contact me." }, identity, recipient)
            queueDispatcher.enqueue(packet, QueueKind.OUTBOUND, id.toString(), recipient.nodeHashHex)
        }
        return recipients.size
    }

    @Synchronized fun rotateIdentity(): String {
        identity = IdentityVault(app).rotate()
        if (transportManager.activeTransportIds().contains("android-wifi-aware")) {
            runCatching {
                transportManager.detach("android-wifi-aware")
                transportManager.attach(WifiAwareTransport(app, localNodeHash = identity.nodeHash()))
            }.onFailure { emit(PhoneMeshEvent.Status("Identity rotated; Wi-Fi Aware restart failed • ${it.message}")) }
        }
        sendContactIntroduction()
        val hash = identity.nodeHash().hex()
        emit(PhoneMeshEvent.Status("Identity rotated. Share the new contact QR and ask contacts to approve the new safety code."))
        return hash
    }

    fun revokeContact(nodeHash: ByteArray) {
        val hash = nodeHash.hex()
        queueStore.cancelForContact(hash)
        contacts.revoke(nodeHash)
        emit(PhoneMeshEvent.Status("Contact revoked; pending outbound messages and acknowledgements cancelled"))
    }

    fun addTrustedContact(contact: VerifiedContact) = contacts.saveTrusted(contact)
    fun addPendingContact(contact: VerifiedContact) {
        contacts.savePending(contact)
        emit(PhoneMeshEvent.ContactPending(contact))
    }
    fun trustedContacts() = contacts.trustedContacts()
    fun voicemailNotes() = voiceStore.list()
    fun deleteVoicemail(id: UUID) { voiceStore.delete(id) }

    private fun handleIncomingPacket(packet: MeshPacket) {
        when (packet.type) {
            PacketType.CONTACT_INTRO -> runCatching {
                val contact = CryptoEngine.verifyContactArtifact(packet.payload)
                if (!MessageDigest.isEqual(contact.nodeHash, identity.nodeHash()) && contacts.find(contact.nodeHash) == null) {
                    contacts.savePending(contact)
                    emit(PhoneMeshEvent.ContactPending(contact))
                }
            }.onFailure { emit(PhoneMeshEvent.Status("Rejected invalid contact introduction")) }

            PacketType.OPUS_VOICE -> runCatching {
                val destination = SecureVoicePacket.recipientHash(packet)
                if (!MessageDigest.isEqual(destination, identity.nodeHash())) return
                val senderHash = SecureVoicePacket.senderHash(packet)
                val sender = contacts.find(senderHash) ?: return
                if (!sender.trusted) return
                val note = SecureVoicePacket.open(packet, identity, sender) ?: return
                voiceStore.save(note, packet.hopCount)
                queueDispatcher.enqueue(
                    DeliveryAck.create(note.id, identity, senderHash), QueueKind.ACK,
                    note.id.toString(), senderHash.hex()
                )
                if (isOffline()) offlineVoicemailChime()
                emit(PhoneMeshEvent.VoiceReceived(packet.hopCount))
            }.onFailure { emit(PhoneMeshEvent.Status("Rejected invalid or unauthenticated voice note")) }

            PacketType.DELIVERY_ACK -> runCatching {
                val ack = DeliveryAck.verify(packet, identity, contacts) ?: return
                queueDispatcher.acknowledge(ack.messageId.toString(), ack.senderHash.hex())
                emit(PhoneMeshEvent.Status("Voice note delivery confirmed"))
            }

            PacketType.SOS -> runCatching {
                val destination = SecureSosPacket.recipientHash(packet)
                if (!MessageDigest.isEqual(destination, identity.nodeHash())) return
                val senderHash = SecureSosPacket.senderHash(packet)
                val sender = contacts.find(senderHash) ?: return
                val sos = SecureSosPacket.open(packet, identity, sender) ?: return
                if (!queueStore.recordSosOnce(sos.id, sos.timestampMs)) return
                queueDispatcher.enqueue(
                    DeliveryAck.create(sos.id, identity, senderHash), QueueKind.ACK,
                    sos.id.toString(), senderHash.hex()
                )
                emit(PhoneMeshEvent.SosReceived(sender.alias, sos.message, packet.hopCount))
            }.onFailure { emit(PhoneMeshEvent.Status("Rejected unauthenticated SOS packet")) }

            else -> Unit
        }
    }


    private fun handleDuplicatePacket(packet: MeshPacket) {
        when (packet.type) {
            PacketType.OPUS_VOICE -> runCatching {
                val destination = SecureVoicePacket.recipientHash(packet)
                if (!MessageDigest.isEqual(destination, identity.nodeHash())) return
                val senderHash = SecureVoicePacket.senderHash(packet)
                val sender = contacts.find(senderHash) ?: return
                if (!sender.trusted) return
                val messageId = SecureVoicePacket.messageId(packet)
                queueDispatcher.enqueue(
                    DeliveryAck.create(messageId, identity, senderHash), QueueKind.ACK,
                    messageId.toString(), senderHash.hex()
                )
            }
            PacketType.SOS -> runCatching {
                val destination = SecureSosPacket.recipientHash(packet)
                if (!MessageDigest.isEqual(destination, identity.nodeHash())) return
                val senderHash = SecureSosPacket.senderHash(packet)
                val sender = contacts.find(senderHash) ?: return
                if (!sender.trusted) return
                val messageId = SecureSosPacket.messageId(packet)
                queueDispatcher.enqueue(
                    DeliveryAck.create(messageId, identity, senderHash), QueueKind.ACK,
                    messageId.toString(), senderHash.hex()
                )
            }
            else -> Unit
        }
    }

    private fun queueDeferredRelay(packet: MeshPacket) {
        val messageId = when (packet.type) {
            PacketType.OPUS_VOICE -> runCatching { SecureVoicePacket.messageId(packet).toString() }.getOrNull()
            PacketType.SOS -> runCatching { SecureSosPacket.messageId(packet).toString() }.getOrNull()
            else -> null
        }
        val recipientHash = when (packet.type) {
            PacketType.OPUS_VOICE -> runCatching { SecureVoicePacket.recipientHash(packet).hex() }.getOrNull()
            PacketType.SOS -> runCatching { SecureSosPacket.recipientHash(packet).hex() }.getOrNull()
            else -> null
        }
        queueDispatcher.enqueue(packet, QueueKind.RELAY, messageId, recipientHash)
    }

    private fun isOffline(): Boolean {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return true
        val caps = cm.getNetworkCapabilities(network) ?: return true
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun offlineVoicemailChime() {
        val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 65)
        tone.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
        Handler(Looper.getMainLooper()).postDelayed({ tone.release() }, 300)
    }

    private fun emit(event: PhoneMeshEvent) {
        if (event is PhoneMeshEvent.Status) {
            val emptyHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
            runCatching { diagnostics.append(PacketDiagnostic(System.currentTimeMillis(), System.nanoTime(),
                "status", null, null, null, null, 0, 0, null, event.message, emptyHash)) }
        }
        listeners.forEach { listener -> runCatching { listener(event) } }
    }

    private fun stopHeartbeat() {
        heartbeatTask?.cancel(true)
        heartbeatTask = null
    }

    fun stop() {
        transportManager.stop()
        transportsStarted = false
        stopHeartbeat()
        heartbeatExecutor.shutdownNow()
        queueDispatcher.close()
        queueStore.close()
        contacts.close()
        voiceStore.close()
        diagnostics.close()
        trafficBudgetStore.close()
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    companion object {
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        @Volatile private var instance: PhoneMeshRuntime? = null
        fun get(context: Context): PhoneMeshRuntime =
            instance ?: synchronized(this) {
                instance ?: PhoneMeshRuntime(context.applicationContext).also { instance = it }
            }
    }
}
