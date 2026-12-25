package org.lweb.phonemeshplus.audio

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class OpusVmAudioTest {
    @Test fun rejectsInvalidPlaybackPayloadWithoutCreatingPlayer() {
        val audio = OpusVmAudio(RuntimeEnvironment.getApplication())
        assertFalse(audio.playOggBytes(byteArrayOf(1, 2, 3, 4)))
        audio.release()
    }

    @Test fun rejectsOggSignatureAndOpusHeadWithoutValidPageCrc() {
        val fake = ByteArray(80)
        "OggS".toByteArray(Charsets.US_ASCII).copyInto(fake, 0)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(fake, 28)
        val audio = OpusVmAudio(RuntimeEnvironment.getApplication())
        assertFalse(audio.playOggBytes(fake))
        audio.release()
    }

    @Test fun reportsRecordPermissionSeparatelyFromStartingRecorder() {
        val audio = OpusVmAudio(RuntimeEnvironment.getApplication())
        assertFalse(audio.hasRecordPermission())
        assertFalse(audio.startRecording())
        audio.release()
    }
}
