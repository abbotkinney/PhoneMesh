package org.lweb.phonemeshplus.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local OGG/Opus recording and playback. This class does not send audio over
 * the mesh; callers persist and transport returned bytes separately.
 */
class OpusVmAudio(context: Context) {
    private val ctx = context.applicationContext
    private val lock = Any()
    private var rec: MediaRecorder? = null
    private var recFile: File? = null
    private var recFinalized = AtomicBoolean(true)
    private var play: MediaPlayer? = null
    private var playFile: File? = null

    companion object {
        const val MAX_DURATION_MS = 15_000
        const val MAX_FILE_BYTES = 25_600
        const val SAMPLE_RATE_HZ = 16_000
        const val BIT_RATE_BPS = 10_000
    }

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** Returns false on API < 29, without runtime permission, or if already recording. */
    fun startRecording(onAutoStopped: (ByteArray?) -> Unit = {}): Boolean = synchronized(lock) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !hasRecordPermission() || rec != null) {
            return@synchronized false
        }
        val f = try { File.createTempFile("opus_", ".ogg", ctx.cacheDir) }
            catch (_: Exception) { return@synchronized false }
        var mr: MediaRecorder? = null
        val guard = AtomicBoolean(false)
        try {
            mr = MediaRecorder()
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.OGG)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            mr.setAudioSamplingRate(SAMPLE_RATE_HZ)
            mr.setAudioChannels(1)
            mr.setAudioEncodingBitRate(BIT_RATE_BPS)
            mr.setMaxDuration(MAX_DURATION_MS)
            mr.setMaxFileSize(MAX_FILE_BYTES.toLong())
            mr.setOutputFile(f.absolutePath)
            val activeRecorder = mr
            mr.setOnInfoListener { callbackRecorder, what, _ ->
                val limitReached =
                    what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                    what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED
                if (limitReached && guard.compareAndSet(false, true)) {
                    val finalized = synchronized(lock) {
                        if (rec !== callbackRecorder || rec !== activeRecorder || recFinalized !== guard) {
                            null
                        } else {
                            true to stopRecordingLocked()
                        }
                    }
                    if (finalized != null) runCatching { onAutoStopped(finalized.second) }
                }
            }
            mr.prepare()
            rec = mr
            recFile = f
            recFinalized = guard
            mr.start()
            true
        } catch (_: Exception) {
            if (rec === mr) { rec = null; recFile = null }
            guard.set(true)
            runCatching { mr?.release() }
            f.delete()
            false
        }
    }

    /** Manual stop. If the limit listener already claimed finalization, it owns the result. */
    fun stopRecording(): ByteArray? = synchronized(lock) {
        val active = rec ?: return@synchronized null
        if (!recFinalized.compareAndSet(false, true)) return@synchronized null
        if (rec !== active) return@synchronized null
        stopRecordingLocked()
    }

    /** Must be called with lock held; clears state before stopping the platform recorder. */
    private fun stopRecordingLocked(): ByteArray? {
        val mr = rec ?: return null
        val f = recFile
        rec = null
        recFile = null
        recFinalized.set(true)
        return try {
            mr.stop()
            f?.takeIf { it.isFile && it.length() in 1..MAX_FILE_BYTES.toLong() }?.readBytes()
        } catch (_: Exception) {
            null
        } finally {
            runCatching { mr.release() }
            f?.delete()
        }
    }

    fun playOggBytes(oggBytes: ByteArray, onDone: () -> Unit = {}): Boolean = synchronized(lock) {
        if (!isOggOpus(oggBytes)) return@synchronized false
        stopPlaybackLocked(null)
        val f = try { File.createTempFile("opus_play_", ".ogg", ctx.cacheDir) }
            catch (_: Exception) { return@synchronized false }
        var mp: MediaPlayer? = null
        val doneOnce = AtomicBoolean(false)
        try {
            f.writeBytes(oggBytes)
            val created = MediaPlayer()
            mp = created
            created.setDataSource(f.absolutePath)
            val finish = {
                if (doneOnce.compareAndSet(false, true)) {
                    val owned = synchronized(lock) {
                        if (play !== created) false
                        else { stopPlaybackLocked(created); true }
                    }
                    if (owned) runCatching { onDone() }
                }
            }
            created.setOnCompletionListener { finish() }
            created.setOnErrorListener { _, _, _ -> finish(); true }
            created.prepare()
            play = created
            playFile = f
            created.start()
            true
        } catch (_: Exception) {
            val failed = mp
            if (failed != null && play === failed) stopPlaybackLocked(failed)
            else runCatching { failed?.release() }
            f.delete()
            false
        }
    }

    private fun isOggOpus(bytes: ByteArray): Boolean {
        if (bytes.size < 36 || !bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(0x4f, 0x67, 0x67, 0x53))) {
            return false
        }
        val marker = "OpusHead".toByteArray(Charsets.US_ASCII)
        val end = minOf(bytes.size, 512)
        return (0..(end - marker.size)).any { offset ->
            bytes.copyOfRange(offset, offset + marker.size).contentEquals(marker)
        }
    }

    private fun stopPlaybackLocked(target: MediaPlayer?) {
        val current = play ?: return
        if (target != null && current !== target) return
        runCatching { current.stop() }
        runCatching { current.release() }
        play = null
        playFile?.delete()
        playFile = null
    }

    fun release() = synchronized(lock) {
        recFinalized.set(true)
        stopRecordingLocked()
        stopPlaybackLocked(null)
    }
}
