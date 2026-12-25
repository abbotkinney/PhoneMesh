package org.lweb.phonemeshplus.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View

data class ViewSkin(
    val id: String,
    val label: String,
    val bg: Int,
    val card: Int,
    val textPrimary: Int,
    val textMuted: Int,
    val border: Int,
    val accent: Int
)

object LauncherSkins {
    private const val PREFS_NAME = "pmplus_view_skins"
    private const val KEY_SKIN_ID = "skin_id"
    private const val KEY_CUSTOM_ACCENT = "custom_accent_hex"

    val VeniceSand = ViewSkin(
        id = "sand",
        label = "Venice Sand",
        bg = Color.parseColor("#F7F7F5"),
        card = Color.parseColor("#FFFFFF"),
        textPrimary = Color.parseColor("#1C1E21"),
        textMuted = Color.parseColor("#687078"),
        border = Color.parseColor("#E2E5E8"),
        accent = Color.parseColor("#2B5B6C")
    )

    val BoardwalkDusk = ViewSkin(
        id = "dusk",
        label = "Boardwalk Dusk",
        bg = Color.parseColor("#121518"),
        card = Color.parseColor("#1B2024"),
        textPrimary = Color.parseColor("#E8ECEF"),
        textMuted = Color.parseColor("#8C969E"),
        border = Color.parseColor("#2A3137"),
        accent = Color.parseColor("#5FA8B8")
    )

    val PacificSage = ViewSkin(
        id = "sage",
        label = "Pacific Sage",
        bg = Color.parseColor("#F1F4F1"),
        card = Color.parseColor("#FAFDF9"),
        textPrimary = Color.parseColor("#1A241E"),
        textMuted = Color.parseColor("#5E6E64"),
        border = Color.parseColor("#D8E2DC"),
        accent = Color.parseColor("#3A6B56")
    )

    fun active(context: Context): ViewSkin {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val base = when (prefs.getString(KEY_SKIN_ID, "sand")) {
            "dusk" -> BoardwalkDusk
            "sage" -> PacificSage
            else -> VeniceSand
        }
        val hex = prefs.getString(KEY_CUSTOM_ACCENT, "").orEmpty().trim()
        val parsedAccent = parseHexOrNull(hex)
        return if (parsedAccent != null) base.copy(accent = parsedAccent) else base
    }

    fun selectSkin(context: Context, skinId: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_SKIN_ID, skinId).apply()
    }

    fun setCustomAccentHex(context: Context, hexInput: String) {
        val clean = hexInput.trim()
        val valid = parseHexOrNull(clean) != null
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_CUSTOM_ACCENT, if (valid) clean else "").apply()
    }

    fun cardBackground(skin: ViewSkin, radiusDp: Float = 8f): GradientDrawable =
        GradientDrawable().apply {
            setColor(skin.card)
            cornerRadius = radiusDp * 2.5f
            setStroke(2, skin.border)
        }

    fun applyCardStyle(view: View, skin: ViewSkin) {
        view.background = cardBackground(skin)
    }

    private fun parseHexOrNull(raw: String): Int? {
        val clean = raw.removePrefix("#")
        if (clean.length != 6) return null
        return try {
            Color.parseColor("#$clean")
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
