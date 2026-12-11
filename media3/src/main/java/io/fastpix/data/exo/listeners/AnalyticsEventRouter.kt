package io.fastpix.data.exo.listeners

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import io.fastpix.data.exo.RequestTiming
import io.fastpix.data.exo.events.PlaybackEventDispatcher
import io.fastpix.data.exo.media.ContentMediaTracker
import io.fastpix.data.exo.network.BandwidthMetricDispatcher
import java.io.IOException

/**
 * Routes ExoPlayer's decoder, format and load callbacks to the trackers. Load URLs come from the
 * data spec, the URL that was requested: LoadEventInfo.uri is the last URL the source opened, which
 * on a retry after a connection failure (DNS, no network) is empty
 */
@UnstableApi
internal class AnalyticsEventRouter(
    private val media: ContentMediaTracker,
    private val playback: PlaybackEventDispatcher,
    private val bandwidth: BandwidthMetricDispatcher,
    /** Each request's response start (time to first byte); null when the app attached none */
    private val requestTiming: RequestTiming?,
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
        if (loadEventInfo.dataSpec.uri == null) return
        media.onSegmentLoadStarted(loadEventInfo.dataSpec.uri)
        bandwidth.onLoadStarted(loadEventInfo, mediaLoadData)
    }

    override fun onLoadCompleted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) {
        // Ad segments are loaded ahead of the break too; only content segments count
        if (eventTime.mediaPeriodId?.isAd != true) media.onContentSegmentLoaded(loadEventInfo, mediaLoadData)
        bandwidth.onLoadCompleted(loadEventInfo, mediaLoadData, requestTiming?.takeResponseStart(loadEventInfo.dataSpec))
    }

    override fun onLoadCanceled(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) {
        requestTiming?.takeResponseStart(loadEventInfo.dataSpec)
        if (loadEventInfo.dataSpec.uri != null) bandwidth.onLoadCanceled(loadEventInfo)
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean
    ) {
        requestTiming?.takeResponseStart(loadEventInfo.dataSpec)
        // Media3 repeats a failed ad's last error as a load of its own (DATA_TYPE_AD, a new load ID,
        // AdLoadException). The failed requests were reported already, and the failure itself is the adError
        if (mediaLoadData.dataType == C.DATA_TYPE_AD) return
        bandwidth.onLoadError(loadEventInfo, error)
    }
}
