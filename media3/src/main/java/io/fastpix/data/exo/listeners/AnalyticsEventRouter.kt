package io.fastpix.data.exo.listeners

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import io.fastpix.data.exo.events.PlaybackEventDispatcher
import io.fastpix.data.exo.media.ContentMediaTracker
import io.fastpix.data.exo.network.BandwidthMetricDispatcher
import java.io.IOException

/** Routes ExoPlayer's decoder, format and load callbacks to the trackers */
@UnstableApi
internal class AnalyticsEventRouter(
    private val media: ContentMediaTracker,
    private val playback: PlaybackEventDispatcher,
    private val bandwidth: BandwidthMetricDispatcher,
) : AnalyticsListener {

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long
    ) {
        media.playerCodec = decoderName
    }

    override fun onVideoInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?
    ) {
        // Ad media formats are not content renditions. Decided by the period the format
        // belongs to, not the player's position: the next period's format is read ahead,
        // so content's first format arrives while the player is still in the preroll
        if (eventTime.mediaPeriodId?.isAd == true) return
        if (media.onContentVideoFormat(format)) playback.contentVariantChanged()
    }

    override fun onAudioInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?
    ) {
        if (eventTime.mediaPeriodId?.isAd != true) media.onContentAudioFormat(format)
    }

    override fun onLoadStarted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) {
        if (loadEventInfo.uri == null) return
        media.onSegmentLoadStarted(loadEventInfo.uri)
        bandwidth.onLoadStarted(loadEventInfo, mediaLoadData)
    }

    override fun onLoadCompleted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) {
        // Ad segments are loaded ahead of the break too; only content segments count
        if (eventTime.mediaPeriodId?.isAd != true) media.onContentSegmentLoaded(loadEventInfo, mediaLoadData)
        bandwidth.onLoadCompleted(loadEventInfo, mediaLoadData)
    }

    override fun onLoadCanceled(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) {
        if (loadEventInfo.uri != null) bandwidth.onLoadCanceled(loadEventInfo)
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean
    ) {
        bandwidth.onLoadError(loadEventInfo, error)
    }
}
