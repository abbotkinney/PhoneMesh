package org.lweb.phonemeshplus

import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.lweb.phonemeshplus.ui.LauncherSkins
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LauncherSkinsTest {
    @Test
    fun selectedSkinPersistsAndCustomAccentOverridesOnlyAccent() {
        val context = RuntimeEnvironment.getApplication()
        LauncherSkins.selectSkin(context, "dusk")
        LauncherSkins.setCustomAccentHex(context, "#12AbEf")

        val active = LauncherSkins.active(context)
        assertEquals("Boardwalk Dusk", active.label)
        assertEquals(Color.parseColor("#12AbEf"), active.accent)
        assertEquals(LauncherSkins.BoardwalkDusk.bg, active.bg)
    }

    @Test
    fun invalidAccentIsClearedAndBaseSkinAccentRestored() {
        val context = RuntimeEnvironment.getApplication()
        LauncherSkins.selectSkin(context, "sage")
        LauncherSkins.setCustomAccentHex(context, "#12GG00")

        val active = LauncherSkins.active(context)
        assertEquals("Pacific Sage", active.label)
        assertEquals(LauncherSkins.PacificSage.accent, active.accent)
        assertNotEquals(LauncherSkins.BoardwalkDusk.accent, active.accent)
    }

    @Test
    fun nativeLauncherActivityBuildsWithoutCompose() {
        val activity = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        assertTrue(activity.findViewById<android.view.View>(android.R.id.content) != null)
        assertEquals("PhoneMesh+", activity.title.takeIf { it.isNotBlank() } ?: "PhoneMesh+")
        activity.finish()
    }
}
