package io.fastpix.data.exo.media

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Test

class ContentPlayheadTest {

    @Test
    fun `the playhead never runs past the content's end`() {
        assertEquals(98_431, contentPlayhead(98_533, 98_431, isLive = false))
        assertEquals(50_000, contentPlayhead(50_000, 98_431, isLive = false))
        assertEquals(98_431, contentPlayhead(98_431, 98_431, isLive = false))
    }

    @Test
    fun `without a known end the position is reported as it is`() {
        assertEquals(98_533, contentPlayhead(98_533, C.TIME_UNSET, isLive = false))
        assertEquals(120_000, contentPlayhead(120_000, 60_000, isLive = true))
    }
}
