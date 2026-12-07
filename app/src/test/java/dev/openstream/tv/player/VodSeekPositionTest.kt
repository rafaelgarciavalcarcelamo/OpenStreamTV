package dev.openstream.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VodSeekPositionTest {
    @Test fun acceptsAnyPositionInsideTheMovie() {
        assertEquals(2_573_000L, VodSeekPosition.clamp(2_573_000L, 7_200_000L, true))
    }

    @Test fun clampsAtTheBeginningAndEnd() {
        assertEquals(0L, VodSeekPosition.clamp(-10_000L, 7_200_000L, true))
        assertEquals(7_200_000L, VodSeekPosition.clamp(7_201_000L, 7_200_000L, true))
    }

    @Test fun refusesUnseekableOrUnknownDuration() {
        assertNull(VodSeekPosition.clamp(30_000L, 7_200_000L, false))
        assertNull(VodSeekPosition.clamp(30_000L, -9223372036854775807L, true))
        assertNull(VodSeekPosition.clamp(30_000L, 0L, true))
    }
}
