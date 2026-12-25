package org.lweb.phonemeshplus

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.lweb.phonemeshplus.adapters.MeshSqliteStore
import org.lweb.phonemeshplus.ui.LauncherSkins
import org.lweb.phonemeshplus.ui.ViewSkin

/**
 * Lightweight, platform-View PhoneMesh+ home shell.
 *
 * This screen reports only local persistence state. It does not imply that a
 * radio link, live RP13 runtime, TUN route, or audio path is active.
 */
class LauncherActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var header: TextView
    private lateinit var subtitle: TextView
    private lateinit var skinLabel: TextView
    private lateinit var accentInput: EditText
    private lateinit var statsText: TextView
    private lateinit var adapterText: TextView
    private lateinit var cards: List<View>
    private lateinit var textViews: List<TextView>
    private lateinit var buttons: List<Button>
    private var store: MeshSqliteStore? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Attach the native UI before touching persistent storage so a store
        // initialization failure cannot leave the Activity showing a blank window.
        buildLauncher()
        applyCurrentSkin()

        try {
            store = MeshSqliteStore(this)
            refreshLocalStatus()
        } catch (e: Exception) {
            statsText.text = "Local store unavailable: ${e.javaClass.simpleName}: ${e.message ?: "no detail"}"
        }
    }

    override fun onResume() {
        super.onResume()
        if (::root.isInitialized) {
            applyCurrentSkin()
            try {
                refreshLocalStatus()
            } catch (e: Exception) {
                statsText.text = "Local store unavailable: ${e.javaClass.simpleName}: ${e.message ?: "no detail"}"
            }
        }
    }

    override fun onDestroy() {
        store?.close()
        store = null
        super.onDestroy()
    }

    private fun buildLauncher() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }

        header = text("PhoneMesh+", 30f, bold = true)
        subtitle = text("LOCAL MESH HOME", 12f, bold = true)
        root.addView(header)
        root.addView(subtitle)

        val statusCard = card()
        statusCard.addView(text("Node status", 18f, bold = true))
        statusCard.addView(text("Local adapter store", 13f, bold = true))
        statsText = text("Reading local store…", 14f)
        statusCard.addView(statsText)
        root.addView(statusCard)

        val transportCard = card()
        transportCard.addView(text("Transport readiness", 18f, bold = true))
        adapterText = text("", 14f)
        transportCard.addView(adapterText)
        transportCard.addView(actionButton("Open LWeb Node · start RP13 + BLE") {
            startActivity(Intent().setClassName(this, "org.lweb.node.LWebNodeActivity"))
        })
        root.addView(transportCard)

        val skinCard = card()
        skinCard.addView(text("Appearance", 18f, bold = true))
        skinLabel = text("Active skin", 13f)
        skinCard.addView(skinLabel)
        val skinRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        skinRow.addView(actionButton("Venice Sand") { selectSkin("sand") }, weighted())
        skinRow.addView(actionButton("Boardwalk Dusk") { selectSkin("dusk") }, weighted())
        skinRow.addView(actionButton("Pacific Sage") { selectSkin("sage") }, weighted())
        skinCard.addView(skinRow)

        accentInput = EditText(this).apply {
            hint = "Custom accent #RRGGBB"
            isSingleLine = true
            setTextColor(0xff202428.toInt())
            setHintTextColor(0xff687078.toInt())
            textSize = 14f
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        skinCard.addView(accentInput, matchWrap())
        skinCard.addView(actionButton("Apply custom accent") {
            val value = accentInput.text.toString().trim()
            if (value.removePrefix("#").matches(Regex("^[0-9a-fA-F]{6}$"))) {
                LauncherSkins.setCustomAccentHex(this, value)
                applyCurrentSkin()
                accentInput.error = null
            } else {
                accentInput.error = "Enter a six-digit #RRGGBB color"
            }
        })
        skinCard.addView(actionButton("Clear custom accent") {
            LauncherSkins.setCustomAccentHex(this, "")
            accentInput.setText("")
            applyCurrentSkin()
        })
        root.addView(skinCard)

        val safetyCard = card()
        safetyCard.addView(text("Quick actions", 18f, bold = true))
        safetyCard.addView(actionButton("Emergency call — open dialer") {
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:911")))
        })
        safetyCard.addView(text("Opens the system dialer. PhoneMesh+ does not place the call.", 12f))
        root.addView(safetyCard)

        val footer = text("PhoneMesh+ • local-first • hardware status is reported honestly", 11f)
        root.addView(footer)

        cards = listOf(statusCard, transportCard, skinCard, safetyCard)
        textViews = collectTextViews(root)
        buttons = collectButtons(root)
        setContentView(scroll)
    }

    private fun refreshLocalStatus() {
        val db = store ?: return
        val peers = countRows(db, "peers")
        val queued = countRows(db, "frame_queue")
        val ledger = countRows(db, "hop_ledger")
        statsText.text = "Stored peer-key records (not used for admission): $peers\nQueued frames (not transmitted): $queued\nHop-ledger entries (not forwarding): $ledger\nStorage: app-private SQLite"
        adapterText.text = listOf(
            "Pinned RP13 codec/engine and resource/map runtime are packaged. Incoming HELLO is discovery-only and is not admitted as a peer or topology node until authenticated.",
            "BLE GATT: advertising, scanning and HELLO receipt only. Claimed node IDs are not bound to peer identities or added to topology. State-changing frames and application messages are rejected pending signed peer authentication.",
            "MNP: hop ledger and queue code exist, but forwarding is disabled until authenticated peer identity and authoritative route/resource bindings are available.",
            "USB CDC: SLIP-framed 13-byte RP13 serial transport is implemented; live attachment is shown in transport health. Unauthenticated ingress is limited to HELLO discovery; state-changing frames are rejected.",
            "Opus voice: local recording, CID storage, and playback are implemented. Phone-to-phone delivery is disabled pending authenticated application messaging and durable transfer recovery.",
            "Wi-Fi Aware: discovery and outbound/inbound 13-byte HELLO transport are implemented when supported and permissioned. State-changing RP13 and application traffic is rejected pending peer authentication.",
            "VPN/TUN forwarding: not yet connected.",
            "Peer authentication: no verified Ed25519 handshake is connected to radio ingress. Unauthenticated HELLO frames are discovery only; other RP13 operations are rejected. Resource publishing/resolution is fail-closed until a publisher verifier and slot bindings are configured."
        ).joinToString("\n\n")
    }

    private fun countRows(db: MeshSqliteStore, table: String): Long {
        require(table in setOf("peers", "frame_queue", "hop_ledger")) {
            "Unsupported local status table"
        }
        return db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { c ->
            check(c.moveToFirst()) { "Could not read local status count for $table" }
            c.getLong(0)
        }
    }

    private fun selectSkin(id: String) {
        LauncherSkins.selectSkin(this, id)
        applyCurrentSkin()
    }

    private fun applyCurrentSkin() {
        val skin = LauncherSkins.active(this)
        root.setBackgroundColor(skin.bg)
        header.setTextColor(skin.textPrimary)
        subtitle.setTextColor(skin.accent)
        skinLabel.text = "Active skin: ${skin.label}"
        cards.forEach { LauncherSkins.applyCardStyle(it, skin) }
        textViews.forEach { it.setTextColor(if (it === subtitle) skin.accent else skin.textPrimary) }
        buttons.forEach { button ->
            button.setTextColor(skin.accent)
            button.background = LauncherSkins.cardBackground(skin, 7f)
        }
        accentInput.setBackground(LauncherSkins.cardBackground(skin, 7f))
        accentInput.setTextColor(skin.textPrimary)
        accentInput.setHintTextColor(skin.textMuted)
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(14)
        layoutParams = lp
    }

    private fun text(value: String, size: Float, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(5), 0, dp(5))
        }

    private fun actionButton(label: String, action: () -> Unit) =
        Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setOnClickListener { action() }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(6)
            layoutParams = lp
        }

    private fun collectTextViews(view: View): List<TextView> {
        val found = mutableListOf<TextView>()
        if (view is TextView && view !is Button && view !is EditText) found.add(view)
        if (view is LinearLayout) for (i in 0 until view.childCount) {
            found.addAll(collectTextViews(view.getChildAt(i)))
        }
        return found
    }

    private fun collectButtons(view: View): List<Button> {
        val found = mutableListOf<Button>()
        if (view is Button) found.add(view)
        if (view is LinearLayout) for (i in 0 until view.childCount) {
            found.addAll(collectButtons(view.getChildAt(i)))
        }
        return found
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun matchWrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    )
    private fun weighted() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
}
