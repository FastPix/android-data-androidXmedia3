package io.fastpix.data.exo.ads

import android.net.Uri
import androidx.media3.common.AdPlaybackState
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import com.google.ads.interactivemedia.v3.api.Ad
import com.google.ads.interactivemedia.v3.api.AdError
import com.google.ads.interactivemedia.v3.api.AdErrorEvent
import io.fastpix.data.domain.enums.PlayerEventType
import io.fastpix.data.domain.model.AdModel
import io.fastpix.data.exo.RecordingSdk
import io.fastpix.data.exo.SinglePeriodTimeline
import io.fastpix.data.exo.events.PlaybackEventDispatcher
import io.fastpix.data.exo.network.BandwidthMetricDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import com.google.ads.interactivemedia.v3.api.AdEvent as ImaAdEvent

class AdTrackerTest {
    /** A preroll pod of two ads, an unnamed midroll at 30s and a postroll, over 60s of content */
    private val schedule = AdPlaybackState("ads", 0L, 30_000_000L, C.TIME_END_OF_SOURCE)
        .withContentDurationUs(60_000_000L)
        .withAdCount(0, 2)
        .withAdDurationsUs(0, 10_000_000L, 5_000_000L)
        .withAdId(0, 0, "break-a")
        // The pod's ads are ready to play, as they are once their list or VAST has loaded
        .withAvailableAdMediaItem(0, 0, MediaItem.Builder().setUri(mockk<Uri>(relaxed = true)).build())
        .withAvailableAdMediaItem(0, 1, MediaItem.Builder().setUri(mockk<Uri>(relaxed = true)).build())
        .withAdCount(1, 1)
        .withAdCount(2, 1)

    private val main = StandardTestDispatcher()
    private val recording = RecordingSdk()
    private val exoPlayer = mockk<ExoPlayer>(relaxed = true)
    private var contentResumed = 0
    private val playback = mockk<PlaybackEventDispatcher>(relaxed = true)
    private val bandwidth = mockk<BandwidthMetricDispatcher>(relaxed = true)
    private val tracker = AdTracker(exoPlayer, recording.sink, playback, bandwidth, onContentResumed = { contentResumed++ })

    /** The position a discontinuity lands on; only its ad group is read, during a recovery */
    private val landed = Player.PositionInfo(null, 0, MediaItem.EMPTY, null, 0, 0, 0, -1, -1)

    /** Each event with the ad the SDK would read for it */
    private val sent = mutableListOf<Pair<PlayerEventType, AdModel?>>()
    private val sentTypes get() = sent.map { it.first }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        // The tracker's timed checks (quartiles, an ad starting to move, content resuming) run on
        // Main; here they wait for a test to advance the clock, which these tests don't
        Dispatchers.setMain(main)
        useSchedule(schedule)
        every { exoPlayer.currentPeriodIndex } returns 0
        every { exoPlayer.contentDuration } returns C.TIME_UNSET
        every { exoPlayer.isPlaying } returns false
        playContent()
        recording.onDispatch = { sent += it to tracker.currentAd() }
    }

    private fun useSchedule(state: AdPlaybackState) {
        every { exoPlayer.currentTimeline } returns SinglePeriodTimeline(state)
    }

    private fun playAd(group: Int, index: Int) {
        every { exoPlayer.isPlayingAd } returns true
        every { exoPlayer.currentAdGroupIndex } returns group
        every { exoPlayer.currentAdIndexInAdGroup } returns index
    }

    private fun playContent() {
        every { exoPlayer.isPlayingAd } returns false
    }

    private fun enterFirstPrerollAd() {
        playAd(0, 0)
        tracker.sync()
        sent.clear()
    }

    private fun ad(type: PlayerEventType): AdModel? = sent.single { it.first == type }.second

    /** The ad plays on: its position moves and the tracker's next checks run */
    private fun adMoves(toMs: Long = 100) {
        every { exoPlayer.currentPosition } returns toMs
        main.scheduler.advanceTimeBy(50)
        main.scheduler.runCurrent()
    }

    // Schedule

    @Test
    fun `a schedule with a preroll is signalled once`() {
        tracker.onTimelineChanged()
        tracker.onTimelineChanged()
        assertEquals(listOf(PlayerEventType.prerollScheduled), sentTypes)
        assertNull(ad(PlayerEventType.prerollScheduled))
    }

    @Test
    fun `a schedule without a preroll is not signalled`() {
        useSchedule(AdPlaybackState("ads", 30_000_000L))
        tracker.onTimelineChanged()
        assertTrue(sent.isEmpty())
    }

    // Breaks and ads

    @Test
    fun `entering the preroll opens the break and plays its first ad`() {
        playAd(0, 0)
        tracker.sync()
        assertEquals(
            listOf(PlayerEventType.adBreakStart, PlayerEventType.prerollRequested, PlayerEventType.adPlay),
            sentTypes,
        )
    }

    @Test
    fun `an ad that starts while playback runs is an impression once it moves`() {
        every { exoPlayer.isPlaying } returns true
        playAd(0, 0)
        tracker.sync()
        // Media3 calls an ad playing before its frames move
        assertFalse(PlayerEventType.adImpression in sentTypes)

        adMoves()
        assertEquals(PlayerEventType.adImpression, sentTypes.last())
    }

    @Test
    fun `an ad that ran out rolls into the next ad of the pod`() {
        enterFirstPrerollAd()
        playAd(0, 1)
        tracker.onPositionDiscontinuity(landed, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)

        assertEquals(listOf(PlayerEventType.adEnded, PlayerEventType.adPlay), sentTypes)
        assertEquals(0, ad(PlayerEventType.adEnded)?.assetIndex)
        assertEquals(1, ad(PlayerEventType.adPlay)?.assetIndex)
    }

    @Test
    fun `leaving the last ad closes the break and resumes content`() {
        enterFirstPrerollAd()
        playContent()
        tracker.onPositionDiscontinuity(landed, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)

        assertEquals(listOf(PlayerEventType.adEnded, PlayerEventType.adBreakEnd), sentTypes)
        assertEquals(1, contentResumed)
    }

    @Test
    fun `an ad skipped through the player is skipped, not ended`() {
        enterFirstPrerollAd()
        playContent()
        tracker.onPositionDiscontinuity(landed, Player.DISCONTINUITY_REASON_SKIP)
        assertEquals(listOf(PlayerEventType.adSkipped, PlayerEventType.adBreakEnd), sentTypes)
    }

    @Test
    fun `an ad left by a seek is cancelled`() {
        enterFirstPrerollAd()
        playContent()
        tracker.onPositionDiscontinuity(landed, Player.DISCONTINUITY_REASON_SEEK)
        assertEquals(listOf(PlayerEventType.adCanceled, PlayerEventType.adBreakEnd), sentTypes)
    }

    @Test
    fun `moving to the next ad of the pod does not resume content`() {
        enterFirstPrerollAd()
        playAd(0, 1)
        tracker.onPositionDiscontinuity(landed, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        assertEquals(0, contentResumed)
    }

    @Test
    fun `nothing changes while the ad position stays the same`() {
        enterFirstPrerollAd()
        tracker.sync()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `nothing is tracked once released`() {
        recording.sink.isReleased = true
        playAd(0, 0)
        tracker.sync()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `the ad is only readable during its own dispatch`() {
        playAd(0, 0)
        tracker.sync()
        assertNull(tracker.currentAd())
    }

    @Test
    fun `a first frame during an ad is its impression once the ad moves`() {
        enterFirstPrerollAd()
        every { exoPlayer.isPlaying } returns true
        tracker.onRenderedFirstFrame()
        assertTrue(sent.isEmpty())

        adMoves()
        assertEquals(listOf(PlayerEventType.adImpression), sentTypes)
    }

    @Test
    fun `a first frame while the ad is still loading is not an impression`() {
        enterFirstPrerollAd()
        tracker.onRenderedFirstFrame()
        adMoves()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a first frame during content is not an impression`() {
        tracker.onRenderedFirstFrame()
        assertTrue(sent.isEmpty())
    }

    // The ad model

    @Test
    fun `a preroll ad describes its break and asset`() {
        playAd(0, 1)
        tracker.sync()
        val model = ad(PlayerEventType.adPlay)!!

        assertEquals("break-a", model.breakId)
        assertEquals("preroll", model.breakPosition)
        assertEquals(0L, model.timeOffset)
        assertEquals(15_000L, model.breakDuration)
        assertEquals("break-a:1", model.assetId)
        assertEquals(1, model.assetIndex)
        assertEquals(5_000L, model.assetDuration)
    }

    @Test
    fun `a break without ids is named by its group, and unknown durations are left out`() {
        playAd(1, 0)
        tracker.sync()
        val model = ad(PlayerEventType.adPlay)!!

        assertEquals("adgroup-1", model.breakId)
        assertEquals("midroll", model.breakPosition)
        assertEquals(30_000L, model.timeOffset)
        assertNull(model.breakDuration)
        assertNull(model.assetDuration)
    }

    @Test
    fun `a postroll sits at the end of the content`() {
        playAd(2, 0)
        tracker.sync()
        val model = ad(PlayerEventType.adPlay)!!

        assertEquals("postroll", model.breakPosition)
        assertEquals(60_000L, model.timeOffset)
    }

    @Test
    fun `a midroll break does not count as a preroll request`() {
        playAd(1, 0)
        tracker.sync()
        assertFalse(PlayerEventType.prerollRequested in sentTypes)
    }

    // IMA

    @Test
    fun `an ads request carries its tag, which later ads inherit`() {
        tracker.onAdsRequested("https://ads.example.com/vmap")
        val request = ad(PlayerEventType.adRequest)!!
        assertEquals("https://ads.example.com/vmap", request.tagUrl)

        playAd(1, 0)
        tracker.sync()
        // IMA's adPlay waits for IMA to describe the ad, at most a second
        assertFalse(PlayerEventType.adPlay in sentTypes)
        main.scheduler.advanceTimeBy(1_001)
        main.scheduler.runCurrent()
        assertEquals("https://ads.example.com/vmap", ad(PlayerEventType.adPlay)?.tagUrl)
    }

    @Test
    fun `an IMA ad's adPlay is sent as soon as IMA describes that ad`() {
        tracker.onAdsRequested("https://ads.example.com/vmap")
        playAd(0, 0)
        tracker.sync()
        tracker.onImaAdEvent(imaEvent(ImaAdEvent.AdEventType.LOADED, imaAd()))
        assertEquals("ad-1", ad(PlayerEventType.adPlay)?.adId)
    }

    @Test
    fun `IMA's started event is the impression and carries the VAST metadata`() {
        enterFirstPrerollAd()
        tracker.onImaAdEvent(imaEvent(ImaAdEvent.AdEventType.STARTED, imaAd()))

        assertEquals(listOf(PlayerEventType.adImpression), sentTypes)
        val model = ad(PlayerEventType.adImpression)!!
        assertEquals("ad-1", model.adId)
        assertEquals("creative-1", model.creativeId)
        assertEquals("GDFP", model.adSystem)
        assertEquals(5.0, model.skipTimeOffset!!, 0.0)
        assertEquals(listOf("wrapper-ad"), model.wrapperAdIds)
    }

    @Test
    fun `other IMA events only update the VAST metadata`() {
        enterFirstPrerollAd()
        tracker.onImaAdEvent(imaEvent(ImaAdEvent.AdEventType.LOADED, imaAd(position = 2)))
        assertTrue(sent.isEmpty())

        playAd(0, 1)
        tracker.onPositionDiscontinuity(landed, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        assertEquals("ad-1", ad(PlayerEventType.adPlay)?.adId)
    }

    @Test
    fun `an unskippable ad reports no skip offset`() {
        tracker.onAdsRequested("https://ads.example.com/vmap")
        enterFirstPrerollAd()
        tracker.onImaAdEvent(imaEvent(ImaAdEvent.AdEventType.STARTED, imaAd(skipTimeOffset = -1.0)))
        assertNull(ad(PlayerEventType.adImpression)?.skipTimeOffset)
    }

    @Test
    fun `an IMA error outside a break reports the ad tag`() {
        tracker.onAdsRequested("https://ads.example.com/vmap")
        sent.clear()
        val error = mockk<AdError> {
            every { errorType } returns AdError.AdErrorType.PLAY
            every { errorCodeNumber } returns 1009
            every { message } returns "VAST response was empty"
        }
        tracker.onImaAdError(mockk<AdErrorEvent> { every { this@mockk.error } returns error })

        val model = ad(PlayerEventType.adError)!!
        assertEquals("1009", model.errorCode)
        assertEquals("VAST response was empty", model.errorMessage)
        assertEquals("ima", model.errorSource)
        assertEquals(true, model.errorFatal)
        assertEquals("https://ads.example.com/vmap", model.tagUrl)
    }

    // HLS interstitials

    @Test
    fun `an asset list request for the preroll is also the preroll request`() {
        tracker.hlsInterstitialsListener.onAssetListLoadStarted(MediaItem.EMPTY, "ads", 0, 0)
        assertEquals(listOf(PlayerEventType.adRequest, PlayerEventType.prerollRequested), sentTypes)
        assertEquals("break-a", ad(PlayerEventType.adRequest)?.requestId)
    }

    @Test
    fun `a failed preroll asset list is a fatal ad error with its HTTP status`() {
        tracker.hlsInterstitialsListener.onAssetListLoadFailed(MediaItem.EMPTY, "ads", 0, 0, notFound(), false)

        val model = ad(PlayerEventType.adError)!!
        assertEquals("404", model.errorCode)
        assertEquals("media3-hls", model.errorSource)
        assertEquals(true, model.errorFatal)
        assertEquals("break-a", model.breakId)
    }

    @Test
    fun `a failed asset list closes its request with requestFailed`() {
        tracker.hlsInterstitialsListener.onAssetListLoadFailed(MediaItem.EMPTY, "ads", 1, 0, notFound(), false)
        verify { bandwidth.onAssetListFailed(any(), any(), any()) }
    }

    @Test
    fun `a failed preroll is one failed break, not opened again as played`() {
        tracker.hlsInterstitialsListener.onAssetListLoadFailed(MediaItem.EMPTY, "ads", 0, 0, notFound(), false)
        // For a moment the player still shows itself in the preroll
        playAd(0, 0)
        tracker.sync()
        assertEquals(listOf(PlayerEventType.adError), sentTypes)
    }

    @Test
    fun `a midroll's failure is held until content reaches the break`() {
        useSchedule(schedule.withAdLoadError(1, 0))
        tracker.hlsInterstitialsListener.onAssetListLoadFailed(MediaItem.EMPTY, "ads", 1, 0, notFound(), false)
        assertFalse(PlayerEventType.adError in sentTypes)
    }

    @Test
    fun `a held failure of the break content stopped at is sent when the player is released`() {
        useSchedule(schedule.withAdLoadError(1, 0))
        tracker.hlsInterstitialsListener.onAssetListLoadFailed(MediaItem.EMPTY, "ads", 1, 0, notFound(), false)
        // Content stopped with an error right at the 30 s cue
        every { exoPlayer.contentPosition } returns 30_020L
        tracker.onRelease()

        assertEquals(listOf(PlayerEventType.adError), sentTypes)
        assertEquals("adgroup-1", ad(PlayerEventType.adError)?.breakId)
        assertTrue(tracker.isBreakReportedFailed(1))
    }

    @Test
    fun `a held failure is dropped once the loader starts over`() {
        useSchedule(schedule.withAdLoadError(1, 0))
        tracker.hlsInterstitialsListener.onAssetListLoadFailed(MediaItem.EMPTY, "ads", 1, 0, notFound(), false)
        tracker.hlsInterstitialsListener.onStart(MediaItem.EMPTY, "ads", mockk(relaxed = true))
        every { exoPlayer.contentPosition } returns 30_020L
        tracker.onRelease()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a cancelled asset list is not an error`() {
        tracker.hlsInterstitialsListener.onAssetListLoadFailed(MediaItem.EMPTY, "ads", 1, 0, null, true)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `an asset that fails to prepare is a non-fatal ad error named by its exception`() {
        tracker.hlsInterstitialsListener.onPrepareError(MediaItem.EMPTY, "ads", 0, 0, IOException("bad segment"))

        val model = ad(PlayerEventType.adError)!!
        assertEquals("IOException", model.errorCode)
        assertEquals("bad segment", model.errorMessage)
        assertEquals(false, model.errorFatal)
    }

    private fun notFound() = HttpDataSource.InvalidResponseCodeException(
        404, "Not Found", null, emptyMap(), DataSpec(mockk<Uri>(relaxed = true)), ByteArray(0),
    )

    /** An IMA ad of the preroll pod, at [position] (from 1) */
    private fun imaAd(skipTimeOffset: Double = 5.0, position: Int = 1): Ad = mockk {
        every { adPodInfo } returns mockk {
            every { adPosition } returns position
            every { timeOffset } returns 0.0
        }
        every { adId } returns "ad-1"
        every { creativeId } returns "creative-1"
        every { advertiserName } returns "Acme"
        every { dealId } returns ""
        every { this@mockk.skipTimeOffset } returns skipTimeOffset
        every { adWrapperIds } returns arrayOf("wrapper-ad")
        every { adWrapperCreativeIds } returns emptyArray()
        every { adWrapperSystems } returns emptyArray()
        every { adSystem } returns "GDFP"
    }

    private fun imaEvent(type: ImaAdEvent.AdEventType, ad: Ad): ImaAdEvent = mockk {
        every { this@mockk.type } returns type
        every { this@mockk.ad } returns ad
    }
}
