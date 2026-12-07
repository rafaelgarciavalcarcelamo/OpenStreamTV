package dev.openstream.tv.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodAudioPolicyTest {
    @Test fun prefersPcmForDecodableDolbyFormats() {
        for (mime in listOf("audio/ac3", "audio/eac3", "audio/eac3-joc")) {
            assertTrue(VodAudioPolicy.shouldPreferPcm(mime, false) { true })
        }
    }

    @Test fun keepsDirectOutputWhenNoDecoderCanHandleDolby() {
        assertFalse(VodAudioPolicy.shouldPreferPcm("audio/eac3", false) { false })
    }

    @Test fun leavesOtherFormatsAndProtectedTracksUnchanged() {
        for (mime in listOf(null, "audio/mp4a-latm", "audio/vnd.dts", "audio/raw")) {
            assertFalse(VodAudioPolicy.shouldPreferPcm(mime, false) { error("Unexpected decoder query") })
        }
        assertFalse(VodAudioPolicy.shouldPreferPcm("audio/eac3", true) { error("Unexpected decoder query") })
    }
}
