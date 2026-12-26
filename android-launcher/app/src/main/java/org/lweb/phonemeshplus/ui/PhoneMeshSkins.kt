package org.lweb.phonemeshplus.ui

import android.content.Context
import android.graphics.Color

data class PhoneMeshSkin(
    val name: String,
    val background: Int,
    val surface: Int,
    val ink: Int,
    val muted: Int,
    val accent: Int
)

object PhoneMeshSkins {
    private const val PREFS = "phonemesh_appearance"
    private const val KEY_SKIN = "skin"
    private const val KEY_ACCENT = "custom_accent"

    private val presets = listOf(
        PhoneMeshSkin("Venice Sand", Color.rgb(244, 244, 242), Color.WHITE, Color.rgb(32, 32, 32), Color.rgb(96, 96, 96), Color.rgb(48, 91, 103)),
        PhoneMeshSkin("Boardwalk Dusk", Color.rgb(31, 35, 43), Color.rgb(43, 49, 59), Color.rgb(239, 239, 235), Color.rgb(174, 181, 190), Color.rgb(221, 169, 105)),
        PhoneMeshSkin("Pacific Sage", Color.rgb(231, 237, 229), Color.rgb(248, 250, 246), Color.rgb(35, 52, 43), Color.rgb(92, 111, 98), Color.rgb(70, 112, 91))
    )

    fun names(): Array<String> = presets.map { it.name }.toTypedArray()

    fun load(context: Context): PhoneMeshSkin {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val base = presets.firstOrNull { it.name == prefs.getString(KEY_SKIN, "Venice Sand") } ?: presets.first()
        val custom = prefs.getString(KEY_ACCENT, null) ?: return base
        val accent = runCatching { Color.parseColor(custom) }.getOrNull() ?: return base
        return base.copy(accent = accent)
    }

    fun savePreset(context: Context, name: String) {
        require(presets.any { it.name == name })
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SKIN, name).apply()
    }

    fun saveAccent(context: Context, hex: String) {
        val color = Color.parseColor(hex.trim())
        require(color ushr 24 == 0xff || hex.trim().length == 7)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ACCENT, String.format("#%06X", 0xFFFFFF and color)).apply()
    }
}
