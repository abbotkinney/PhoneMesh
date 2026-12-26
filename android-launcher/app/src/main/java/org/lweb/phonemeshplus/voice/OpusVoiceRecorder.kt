package org.lweb.phonemeshplus.voice

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File
import java.util.UUID

/** Native OGG/Opus capture at 16 kHz mono / 10 kbps, limited to 15 seconds. */
class OpusVoiceRecorder(context: Context) {
    private val appContext = context.applicationContext
    private var recorder: MediaRecorder? = null
    private var output: File? = null
    private var startedAtMs = 0L

    @Synchronized fun start() : Unit {
        check(recorder == null) { "Recording is already active" }
        val file = File(appContext.cacheDir, "voice-${UUID.randomUUID()}.ogg")
        val instance = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(appContext) else MediaRecorder()
        try {
            instance.setAudioSource(MediaRecorder.AudioSource.MIC)
            instance.setOutputFormat(MediaRecorder.OutputFormat.OGG)
            instance.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            instance.setAudioSamplingRate(16_000)
            instance.setAudioChannels(1)
            instance.setAudioEncodingBitRate(10_000)
            instance.setMaxDuration(VoiceNoteEnvelope.MAX_DURATION_MS.toInt())
            instance.setMaxFileSize(VoiceNoteEnvelope.MAX_AUDIO_BYTES.toLong())
            instance.setOutputFile(file.absolutePath)
            instance.prepare()
            instance.start()
            recorder = instance
            output = file
            startedAtMs = System.currentTimeMillis()
        } catch (error: Exception) {
            runCatching { instance.reset() }; instance.release(); file.delete()
            throw error
        }
    }

    @Synchronized fun stop(): VoiceNoteEnvelope {
        val active = checkNotNull(recorder) { "No recording is active" }
        val file = checkNotNull(output)
        val elapsed = (System.currentTimeMillis() - startedAtMs).coerceIn(1, VoiceNoteEnvelope.MAX_DURATION_MS)
        recorder = null; output = null
        try { active.stop() } catch (error: RuntimeException) {
            file.delete()
            throw IllegalStateException("Recording was too short or could not be finalized", error)
        } finally { active.reset(); active.release() }
        val bytes = file.readBytes()
        file.delete()
        require(bytes.size <= VoiceNoteEnvelope.MAX_AUDIO_BYTES) {
            "Voice note exceeds 32 KiB including PhoneMesh framing; shorten the recording"
        }
        return VoiceNoteEnvelope(UUID.randomUUID(), elapsed, bytes)
    }

    @Synchronized fun cancel() {
        val active = recorder ?: return
        val file = output
        recorder = null; output = null
        runCatching { active.stop() }; runCatching { active.reset() }; active.release()
        file?.delete()
    }

    @Synchronized fun isRecording(): Boolean = recorder != null
}
