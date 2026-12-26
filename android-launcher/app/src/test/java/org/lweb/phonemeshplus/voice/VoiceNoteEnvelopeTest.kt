package org.lweb.phonemeshplus.voice

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class VoiceNoteEnvelopeTest {
    @Test fun acceptsVoiceNoteWithinSecurePacketBudget() {
        val note = VoiceNoteEnvelope(UUID.randomUUID(), 12_000, ByteArray(15_000))
        assertEquals(12_000L, note.durationMs)
        assertEquals(15_000, note.oggOpus.size)
        assertEquals(VoiceNoteEnvelope.MAX_BUNDLE_BYTES - 16 - 39 - 12 - 16 - 64, VoiceNoteEnvelope.MAX_AUDIO_BYTES)
    }
    @Test fun rejectsAudioThatWouldExceedEncryptedBundleLimit() {
        try { VoiceNoteEnvelope(UUID.randomUUID(), 12_000, ByteArray(VoiceNoteEnvelope.MAX_AUDIO_BYTES + 1)); fail("Expected size limit rejection") }
        catch (_: IllegalArgumentException) { }
    }
}
