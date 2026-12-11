package io.fastpix.data.exo

import androidx.media3.common.AdPlaybackState
import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InterstitialSkipTest {

    private val state = AdPlaybackState("ads", 0L).withAdCount(0, 2)

    @Test
    fun `an ad's own skip settings come first`() {
        // Apple's ads.json: skippable from 2 s, for 8 s
        val group = state
            .withAdSkipInfo(0, 0, AdPlaybackState.SkipInfo(2_000_000L, 8_000_000L, null))
            .getAdGroup(0)
        assertEquals(AdSkipWindow(2_000L, 8_000L), InterstitialSkip.window(group, 0, manifest = null))
    }

    @Test
    fun `an ad that declares no skip settings gets the default`() {
        val group = state.getAdGroup(0)
        assertNull(InterstitialSkip.declared(group, 1, manifest = null))
        assertEquals(AdSkipWindow(5_000L, null), InterstitialSkip.window(group, 1, manifest = null))
    }

    @Test
    fun `a skip offset alone is skippable to the end`() {
        val group = state
            .withAdSkipInfo(0, 1, AdPlaybackState.SkipInfo(3_000_000L, C.TIME_UNSET, null))
            .getAdGroup(0)
        assertEquals(AdSkipWindow(3_000L, null), InterstitialSkip.window(group, 1, manifest = null))
    }
}
