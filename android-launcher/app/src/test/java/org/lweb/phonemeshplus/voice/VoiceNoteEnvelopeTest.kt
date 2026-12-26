package org.lweb.phonemeshplus.voice

import org.junit.Assert.*
import org.junit.Test
import org.lweb.phonemeshplus.mesh.MeshPacketCodec
import java.util.UUID

class VoiceNoteEnvelopeTest {
    @Test fun roundTripsInsideMeshPacket() {
        val source = VoiceNoteEnvelope(UUID.randomUUID(), 12_000, ByteArray(15_000) { (it % 127).toByte() })
        val raw = source.toMeshPacket().encode()
        assertTrue(raw.size <= VoiceNoteEnvelope.MAX_BUNDLE_BYTES)
        val decoded = VoiceNoteEnvelope.fromMeshPacket(MeshPacketCodec.decode(raw))
        assertEquals(source.id, decoded.id); assertEquals(source.durationMs, decoded.durationMs)
        assertArrayEquals(source.oggOpus, decoded.oggOpus)
    }
    @Test fun rejectsOversizedAudio() {
        try { VoiceNoteEnvelope(UUID.randomUUID(), 12_000, ByteArray(VoiceNoteEnvelope.MAX_AUDIO_BYTES + 1)); fail("Expected rejection") }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun rejectsWrongPacketType() {
        val packet = org.lweb.phonemeshplus.mesh.MeshPacket.create(org.lweb.phonemeshplus.mesh.PacketType.TEXT, byteArrayOf(1))
        try { VoiceNoteEnvelope.fromMeshPacket(packet); fail("Expected rejection") } catch (_: IllegalArgumentException) { }
    }
}
