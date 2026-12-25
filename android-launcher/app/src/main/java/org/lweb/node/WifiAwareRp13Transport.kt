package org.lweb.node

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wi-Fi Aware discovery plus connectionless RP13 frame transport.
 * Only exact 13-byte RP13 frames are admitted here; MNP's additional bridge
 * byte is deliberately not interpreted by this transport. PeerHandle is
 * transient discovery attribution, never an authenticated node identity.
 */
class WifiAwareRp13Transport(
    private val context: Context,
    private val onFrame: (ByteArray) -> Unit
) {
    companion object {
        private const val TAG = "LWebAware"
        private const val SERVICE_NAME = "org.lweb.rp13.v1"
        private const val MAX_FRAME = 13
    }

    private val running = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    private var attachedSession: android.net.wifi.aware.WifiAwareSession? = null
    private var publish: PublishDiscoverySession? = null
    private var subscribe: SubscribeDiscoverySession? = null
    private val peers = java.util.concurrent.ConcurrentHashMap<Int, android.net.wifi.aware.PeerHandle>()

    fun hasPermissions(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return required.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!hasPermissions()) return false
        val aware = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager ?: return false
        if (!aware.isAvailable || !running.compareAndSet(false, true)) return false
        aware.attach(object : AttachCallback() {
            override fun onAttached(session: android.net.wifi.aware.WifiAwareSession) {
                if (!running.get()) { session.close(); return }
                attachedSession = session
                try {
                    session.publish(PublishConfig.Builder().setServiceName(SERVICE_NAME).build(),
                        publishCallback, handler)
                    session.subscribe(SubscribeConfig.Builder().setServiceName(SERVICE_NAME).build(),
                        subscribeCallback, handler)
                } catch (error: Exception) {
                    Log.w(TAG, "Could not open Wi-Fi Aware discovery sessions", error)
                    stop()
                }
            }

            override fun onAttachFailed() {
                Log.w(TAG, "Wi-Fi Aware attach failed")
                stop()
            }
        }, handler)
        return true
    }

    private val publishCallback = object : DiscoverySessionCallback() {
        override fun onPublishStarted(session: PublishDiscoverySession) {
            publish = session
        }
        override fun onMessageReceived(peerHandle: android.net.wifi.aware.PeerHandle, message: ByteArray) {
            handleMessage(message)
        }
        override fun onSessionConfigFailed() { Log.w(TAG, "Wi-Fi Aware publish configuration failed") }
    }

    private val subscribeCallback = object : DiscoverySessionCallback() {
        override fun onSubscribeStarted(session: SubscribeDiscoverySession) {
            subscribe = session
        }

        override fun onServiceDiscovered(
            peerHandle: android.net.wifi.aware.PeerHandle,
            serviceSpecificInfo: ByteArray?,
            matchFilter: List<ByteArray>
        ) {
            if (!running.get()) return
            peers[peerHandle.hashCode()] = peerHandle
            fetchLocalHello()?.let { frame ->
                try {
                    subscribe?.sendMessage(peerHandle, 1, frame)
                } catch (error: Exception) {
                    Log.w(TAG, "RP13 HELLO send over Wi-Fi Aware failed", error)
                }
            }
        }

        override fun onMessageReceived(peerHandle: android.net.wifi.aware.PeerHandle, message: ByteArray) {
            handleMessage(message)
        }

        override fun onSessionConfigFailed() { Log.w(TAG, "Wi-Fi Aware subscribe configuration failed") }
    }

    private fun handleMessage(message: ByteArray) {
        if (!running.get() || message.size != MAX_FRAME) {
            Log.w(TAG, "Dropped non-v1 RP13 payload over Wi-Fi Aware: ${message.size} bytes")
            return
        }
        onFrame(message.copyOf())
    }

    /** Send one canonical RP13 frame to every currently discovered Aware peer. */
    @SuppressLint("MissingPermission")
    fun sendFrame(frame: ByteArray): Int {
        require(frame.size == MAX_FRAME) { "Wi-Fi Aware accepts exactly 13-byte RP13 frames" }
        require((frame[0].toInt() and 0x3f) == 0x01) {
            "Wi-Fi Aware sends HELLO discovery only until peer authentication is implemented"
        }
        check(running.get()) { "Wi-Fi Aware transport is not running" }
        // PeerHandle values are learned by the subscribe session; send on that same session.
        val session = subscribe
            ?: throw IllegalStateException("Wi-Fi Aware subscribe session is not ready")
        val targets = peers.values.distinctBy { it.hashCode() }
        if (targets.isEmpty()) throw IllegalStateException("no Wi-Fi Aware peers discovered")
        var sent = 0
        targets.forEachIndexed { index, peer ->
            session.sendMessage(peer, (System.nanoTime().toInt() + index) and 0x7fffffff, frame.copyOf())
            sent++
        }
        return sent
    }

    fun statusJson(): org.json.JSONObject =
        org.json.JSONObject()
            .put("service", "lweb-wifi-aware")
            .put("running", running.get())
            .put("attached", attachedSession != null)
            .put("publish_ready", publish != null)
            .put("subscribe_ready", subscribe != null)
            .put("discovered_peers", peers.size)
            .put("authenticated_peers", 0)
            .put("authentication_ready", false)


    private fun fetchLocalHello(): ByteArray? {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL("http://127.0.0.1:8765/v1/hello").openConnection() as HttpURLConnection
            connection.connectTimeout = 1500
            connection.readTimeout = 1500
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val hex = org.json.JSONObject(body).getString("frame_hex")
            if (hex.length != 26 || hex.any { it.digitToIntOrNull(16) == null }) null
            else ByteArray(13) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
        } catch (error: Exception) {
            Log.w(TAG, "Could not obtain local RP13 HELLO", error)
            null
        } finally { connection?.disconnect() }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { publish?.close() } catch (_: Exception) { }
        try { subscribe?.close() } catch (_: Exception) { }
        publish = null
        subscribe = null
        peers.clear()
        try { attachedSession?.close() } catch (_: Exception) { }
        attachedSession = null
    }
}
