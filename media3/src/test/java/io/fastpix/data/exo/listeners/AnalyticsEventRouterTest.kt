package io.fastpix.data.exo.listeners

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import io.fastpix.data.exo.events.PlaybackEventDispatcher
import io.fastpix.data.exo.media.ContentMediaTracker
import io.fastpix.data.exo.network.BandwidthMetricDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import java.io.IOException

class AnalyticsEventRouterTest {
    private val media = mockk<ContentMediaTracker>(relaxed = true)
    private val playback = mockk<PlaybackEventDispatcher>(relaxed = true)
    private val bandwidth = mockk<BandwidthMetricDispatcher>(relaxed = true)
    private val router = AnalyticsEventRouter(media, playback, bandwidth, requestTiming = null)

    private val content = eventTime(MediaPeriodId(Any()))
    private val ad = eventTime(MediaPeriodId(Any(), 0, 0, 0))
    private val noPeriod = eventTime(null)

    private val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setPeakBitrate(3_000_000).build()
    private val uri = mockk<Uri>(relaxed = true)
    private val loadEventInfo = LoadEventInfo(1, DataSpec(uri), uri, emptyMap(), 0, 0, 1_024)
    private val mediaLoadData = MediaLoadData(C.DATA_TYPE_MEDIA)

    private fun eventTime(periodId: MediaPeriodId?) =
        EventTime(0, Timeline.EMPTY, 0, periodId, 0, Timeline.EMPTY, 0, periodId, 0, 0)

    @Test
    fun `the video decoder's name is the player codec`() {
        router.onVideoDecoderInitialized(content, "c2.qti.avc.decoder", 0, 0)
        verify { media.playerCodec = "c2.qti.avc.decoder" }
    }

    @Test
    fun `a content rendition switch is a variant change`() {
        every { media.onContentVideoFormat(format) } returns true
        router.onVideoInputFormatChanged(content, format, null)
        verify { playback.contentVariantChanged() }
    }

    @Test
    fun `a content format that is no switch is not a variant change`() {
        every { media.onContentVideoFormat(format) } returns false
        router.onVideoInputFormatChanged(content, format, null)
        verify(exactly = 0) { playback.contentVariantChanged() }
    }

    @Test
    fun `an ad's video format is not a content rendition`() {
        router.onVideoInputFormatChanged(ad, format, null)
        verify(exactly = 0) { media.onContentVideoFormat(any()) }
    }

    @Test
    fun `a format without a period counts as content`() {
        every { media.onContentVideoFormat(format) } returns true
        router.onVideoInputFormatChanged(noPeriod, format, null)
        verify { media.onContentVideoFormat(format) }
    }

    @Test
    fun `content audio formats are recorded and ad audio is not`() {
        router.onAudioInputFormatChanged(ad, format, null)
        verify(exactly = 0) { media.onContentAudioFormat(any()) }
        router.onAudioInputFormatChanged(content, format, null)
        verify { media.onContentAudioFormat(format) }
    }

    @Test
    fun `a load start reaches the source url and request tracking`() {
        router.onLoadStarted(content, loadEventInfo, mediaLoadData)
        verify { media.onSegmentLoadStarted(uri) }
        verify { bandwidth.onLoadStarted(loadEventInfo, mediaLoadData) }
    }

    @Test
    fun `a content segment feeds the media tracker and request tracking`() {
        router.onLoadCompleted(content, loadEventInfo, mediaLoadData)
        verify { media.onContentSegmentLoaded(loadEventInfo, mediaLoadData) }
        verify { bandwidth.onLoadCompleted(loadEventInfo, mediaLoadData) }
    }

    @Test
    fun `an ad segment is a request but not content media`() {
        router.onLoadCompleted(ad, loadEventInfo, mediaLoadData)
        verify(exactly = 0) { media.onContentSegmentLoaded(any(), any()) }
        verify { bandwidth.onLoadCompleted(loadEventInfo, mediaLoadData) }
    }

    @Test
    fun `cancelled and failed loads reach request tracking`() {
        val error = IOException("timeout")
        router.onLoadCanceled(content, loadEventInfo, mediaLoadData)
        router.onLoadError(content, loadEventInfo, mediaLoadData, error, false)
        verify { bandwidth.onLoadCanceled(loadEventInfo) }
        verify { bandwidth.onLoadError(loadEventInfo, error) }
    }
}
