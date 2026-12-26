package org.lweb.phonemeshplus.voice

import java.util.UUID

/** Decrypted local voice-note model. Network serialization is handled by SecureVoicePacket. */
data class VoiceNoteEnvelope(val id: UUID, val durationMs: Long, val oggOpus: ByteArray) {
    init {
        require(durationMs in 1..MAX_DURATION_MS)
        require(oggOpus.isNotEmpty() && oggOpus.size <= MAX_AUDIO_BYTES)
    }
    companion object {
        const val MAX_BUNDLE_BYTES = 32 * 1024
        const val MAX_DURATION_MS = 15_000L
        const val MAX_AUDIO_BYTES = MAX_BUNDLE_BYTES - 16 - 39 - 12 - 16 - 64
    }
}
