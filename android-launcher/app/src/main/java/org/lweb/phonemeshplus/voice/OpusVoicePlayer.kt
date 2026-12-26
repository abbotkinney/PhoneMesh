package org.lweb.phonemeshplus.voice

import android.content.Context
import android.media.MediaPlayer
import java.io.File

class OpusVoicePlayer(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private var player: MediaPlayer? = null
    private var playbackFile: File? = null

    @Synchronized fun play(oggOpus: ByteArray, onComplete: () -> Unit = {}) {
        stop()
        val file = File(appContext.cacheDir, "playback-${System.nanoTime()}.ogg")
        file.writeBytes(oggOpus)
        val instance = MediaPlayer()
        player = instance; playbackFile = file
        instance.setOnCompletionListener {
            synchronized(this) { it.release(); if (player === it) player = null; playbackFile?.delete(); playbackFile = null }
            onComplete()
        }
        instance.setOnErrorListener { mp, _, _ ->
            synchronized(this) { mp.release(); if (player === mp) player = null; playbackFile?.delete(); playbackFile = null }
            true
        }
        try {
            instance.setDataSource(file.absolutePath)
            instance.setOnPreparedListener { it.start() }
            instance.prepareAsync()
        } catch (error: Exception) {
            player = null; playbackFile = null; instance.release(); file.delete(); throw error
        }
    }

    @Synchronized fun stop() {
        val old = player
        player = null
        runCatching { old?.stop() }; old?.release()
        playbackFile?.delete(); playbackFile = null
    }

    override fun close() = stop()
}
