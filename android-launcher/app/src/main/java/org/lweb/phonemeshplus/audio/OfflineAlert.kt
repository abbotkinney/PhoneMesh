package org.lweb.phonemeshplus.audio

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper

/** Internet-validation alert only; this does not measure PhoneMesh peer reachability. */
object OfflineAlert {
    fun isOffGrid(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return true
        val caps = cm.getNetworkCapabilities(network) ?: return true
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun alertIfOffGrid(ctx: Context): Boolean {
        if (!isOffGrid(ctx)) return false
        val tone = runCatching {
            ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
        }.getOrNull() ?: return false
        val started = runCatching {
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 300)
        }.getOrDefault(false)
        val released = runCatching {
            Handler(Looper.getMainLooper()).postDelayed({ runCatching { tone.release() } }, 400L)
        }.getOrDefault(false)
        if (!released) runCatching { tone.release() }
        return started
    }
}
