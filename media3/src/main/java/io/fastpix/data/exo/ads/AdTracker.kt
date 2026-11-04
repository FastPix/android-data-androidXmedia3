package io.fastpix.data.exo.ads

import androidx.media3.common.AdPlaybackState
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsInterstitialsAdsLoader
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import com.google.ads.interactivemedia.v3.api.Ad
import com.google.ads.interactivemedia.v3.api.AdErrorEvent
import io.fastpix.data.domain.enums.PlayerEventType
import io.fastpix.data.domain.model.AdModel
import io.fastpix.data.exo.events.EventSink
import io.fastpix.data.exo.events.TAG
import io.fastpix.data.utils.Logger
import java.io.IOException
import com.google.ads.interactivemedia.v3.api.AdEvent as ImaAdEvent

/**
 * Ad tracking. Breaks and ads are read from the player's ad playback state, so IMA and HLS
 * interstitials are measured the same way; IMA adds its VAST metadata on top
 */
@UnstableApi
internal class AdTracker(
    private val exoPlayer: ExoPlayer,
    private val sink: EventSink,
    /** Called when the last ad of a break is left and content plays again */
    private val onContentResumed: () -> Unit,
) {
    private var currentImaAd: Ad? = null
    private var adTagUrl: String? = null
    /** Ad group and index being played, or null during content */
    private var currentAdSlot: Pair<Int, Int>? = null
    private var lastDiscontinuityReason: Int? = null
    private var prerollScheduledSignalled = false
    /** HLS interstitial ID to the asset list or asset it requests */
    private val interstitialUris = mutableMapOf<String, String>()
    /** Each interstitial's X-AD-SYSTEM, when the SSAI vendor writes one on its DATERANGE, by id */
    private val interstitialAdSystems = mutableMapOf<String, String>()
    /** The ad of the ad event being dispatched; read by currentAd() for the duration of that dispatch */
    private var dispatchingAd: AdModel? = null

    fun currentAd(): AdModel? = dispatchingAd

    fun onAdsRequested(tagUrl: String) {
        adTagUrl = tagUrl
        dispatchAdEvent(PlayerEventType.adRequest, AdModel(tagUrl = tagUrl, requestId = tagUrl))
    }

    fun onImaAdEvent(event: ImaAdEvent) {
        event.ad?.let { currentImaAd = it }
        when (event.type) {
            ImaAdEvent.AdEventType.STARTED ->
                dispatchAdEvent(PlayerEventType.adImpression, currentAdSlot?.let(::adModel))
            else -> Unit
        }
    }

    fun onImaAdError(event: AdErrorEvent) {
        val error = event.error
        val model = (currentAdSlot?.let(::adModel) ?: AdModel(tagUrl = adTagUrl)).copy(
            errorCode = error.errorCodeNumber.toString(),
            errorMessage = error.message,
            errorSource = "ima",
        )
        dispatchAdEvent(PlayerEventType.adError, model)
    }

    val hlsInterstitialsListener = object : HlsInterstitialsAdsLoader.Listener {
        override fun onContentTimelineChanged(mediaItem: MediaItem, adsId: Any, hlsContentTimeline: Timeline) {
            if (hlsContentTimeline.isEmpty) return
            val window = hlsContentTimeline.getWindow(0, Timeline.Window())
            val manifest = window.manifest as? HlsManifest ?: return
            manifest.mediaPlaylist.interstitials.forEach { interstitial ->
                (interstitial.assetListUri ?: interstitial.assetUri)?.let {
                    interstitialUris[interstitial.id] = it.toString()
                }
                // view_ad_system, read from the same attribute as the Web SDK
                interstitial.clientDefinedAttributes
                    .firstOrNull { it.name == "X-AD-SYSTEM" && it.type != HlsMediaPlaylist.ClientDefinedAttribute.TYPE_DOUBLE }
                    ?.textValue?.takeIf { it.isNotBlank() }
                    ?.let { interstitialAdSystems[interstitial.id] = it }
            }
        }

        override fun onAssetListLoadStarted(mediaItem: MediaItem, adsId: Any, adGroupIndex: Int, adIndexInAdGroup: Int) {
            val model = adModel(adGroupIndex to adIndexInAdGroup)?.let { it.copy(requestId = it.breakId) }
            dispatchAdEvent(PlayerEventType.adRequest, model)
            if (model?.breakPosition == "preroll") dispatchAdEvent(PlayerEventType.prerollRequested, model)
        }

        override fun onAssetListLoadCompleted(
            mediaItem: MediaItem,
            adsId: Any,
            adGroupIndex: Int,
            adIndexInAdGroup: Int,
            assetList: HlsInterstitialsAdsLoader.AssetList,
        ) {
            val model = adModel(adGroupIndex to adIndexInAdGroup)
            dispatchAdEvent(
                PlayerEventType.adResponse,
                model?.copy(requestId = model.breakId, responseCount = assetList.assets.size)
                    ?: AdModel(responseCount = assetList.assets.size),
            )
        }

        override fun onAssetListLoadFailed(
            mediaItem: MediaItem,
            adsId: Any,
            adGroupIndex: Int,
            adIndexInAdGroup: Int,
            ioException: IOException?,
            cancelled: Boolean,
        ) {
            if (cancelled) return
            dispatchAdError(adGroupIndex to adIndexInAdGroup, ioException, fatal = true)
        }

        override fun onPrepareError(
            mediaItem: MediaItem,
            adsId: Any,
            adGroupIndex: Int,
            adIndexInAdGroup: Int,
            exception: IOException,
        ) {
            dispatchAdError(adGroupIndex to adIndexInAdGroup, exception, fatal = false)
        }
    }

    fun onTimelineChanged() {
        signalPrerollScheduled()
        sync()
    }

    fun onPositionDiscontinuity(reason: Int) {
        lastDiscontinuityReason = reason
        sync()
    }

    /**
     * The ad reached the screen, for ads that start without a playing event of their own.
     * Between two ads of a pod the next ad's first frame is reported before the other
     * callbacks, so the ad position is brought up to date first: adPlay before the impression
     */
    fun onRenderedFirstFrame() {
        sync()
        if (exoPlayer.isPlayingAd) dispatchAdEvent(PlayerEventType.adImpression, currentAdSlot?.let(::adModel))
    }

    /**
     * Turns the player's ad position into ad events: a new ad group opens a break, each ad in it
     * is an attempt, and leaving the group closes the break. An ad that ran into the next period
     * played to its end; one left any other way (skipped, seeked past) did not
     */
    fun sync() {
        if (sink.isReleased) return
        val slot = if (exoPlayer.isPlayingAd) {
            exoPlayer.currentAdGroupIndex to exoPlayer.currentAdIndexInAdGroup
        } else {
            null
        }
        val previous = currentAdSlot
        if (slot == previous) return
        currentAdSlot = slot
        val reason = lastDiscontinuityReason
        lastDiscontinuityReason = null

        previous?.let { leaveAd(it, next = slot, reason = reason) }
        slot?.let { enterAd(it, previous = previous) }
    }

    /** Leaving the ad at [slot]: it ended if it ran out on its own, and the break closes unless [next] is in it */
    private fun leaveAd(slot: Pair<Int, Int>, next: Pair<Int, Int>?, reason: Int?) {
        if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
            dispatchAdEvent(PlayerEventType.adEnded, adModel(slot))
        }
        if (next?.first != slot.first) dispatchAdEvent(PlayerEventType.adBreakEnd, adModel(slot))
        if (next == null) onContentResumed()
    }

    /** Entering the ad at [slot]: a new ad group opens a break, and every ad is an attempt */
    private fun enterAd(slot: Pair<Int, Int>, previous: Pair<Int, Int>?) {
        val model = adModel(slot)
        if (previous?.first != slot.first) {
            dispatchAdEvent(PlayerEventType.adBreakStart, model)
            // A single-asset break makes no asset-list request, so the preroll request is signalled here too
            if (model?.breakPosition == "preroll") dispatchAdEvent(PlayerEventType.prerollRequested, model)
        }
        dispatchAdEvent(PlayerEventType.adPlay, model)
        // An ad that starts while playback is already running is on screen at once. Media3 rolls
        // from one ad of a pod into the next without a new playing event or a new first frame, so
        // this is the only impression signal the second and later ads of a pod get
        if (exoPlayer.isPlaying) dispatchAdEvent(PlayerEventType.adImpression, model)
    }

    /** The schedule has a preroll: known before it is requested, so a preroll that never fills still counts as requested */
    private fun signalPrerollScheduled() {
        if (prerollScheduledSignalled) return
        val state = currentAdPlaybackState() ?: return
        val hasPreroll = (0 until state.adGroupCount).any { state.getAdGroup(it).timeUs == 0L }
        if (!hasPreroll) return
        prerollScheduledSignalled = true
        dispatchAdEvent(PlayerEventType.prerollScheduled, null)
    }

    private fun dispatchAdError(slot: Pair<Int, Int>, exception: IOException?, fatal: Boolean) {
        val httpCode = (exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        val model = (adModel(slot) ?: AdModel()).copy(
            errorCode = httpCode?.toString() ?: exception?.javaClass?.simpleName,
            errorMessage = exception?.message,
            errorSource = "media3-hls",
            errorFatal = fatal,
        )
        dispatchAdEvent(PlayerEventType.adError, model)
    }

    private fun currentAdPlaybackState(): AdPlaybackState? {
        val timeline = exoPlayer.currentTimeline
        if (timeline.isEmpty) return null
        return timeline.getPeriod(exoPlayer.currentPeriodIndex, Timeline.Period()).adPlaybackState
    }

    /** The break and ad at [slot] as the player's ad playback state describes them, plus IMA's VAST metadata */
    private fun adModel(slot: Pair<Int, Int>): AdModel? {
        val state = currentAdPlaybackState() ?: return null
        val (groupIndex, adIndex) = slot
        if (groupIndex !in 0 until state.adGroupCount) return null
        val group = state.getAdGroup(groupIndex)
        val breakId = group.ids.firstOrNull { it != null } ?: "adgroup-$groupIndex"
        val contentDurationUs = state.contentDurationUs.takeIf { it != C.TIME_UNSET }
            ?: exoPlayer.contentDuration.takeIf { it != C.TIME_UNSET }?.times(1000)
        val position = when {
            group.timeUs == C.TIME_END_OF_SOURCE -> "postroll"
            group.timeUs <= 0L -> "preroll"
            else -> "midroll"
        }
        val offsetMs = if (group.timeUs == C.TIME_END_OF_SOURCE) contentDurationUs?.div(1000) else group.timeUs / 1000
        val durationsUs = group.durationsUs.take(group.count)
        val breakDurationMs = durationsUs
            .takeIf { it.isNotEmpty() && it.all { d -> d != C.TIME_UNSET && d > 0 } }
            ?.sum()?.div(1000)
        val ima = currentImaAd
        return AdModel(
            adId = ima?.adId,
            creativeId = ima?.creativeId,
            advertiserName = ima?.advertiserName,
            dealId = ima?.dealId,
            skipTimeOffset = ima?.skipTimeOffset?.takeIf { it >= 0 },
            wrapperAdIds = ima?.adWrapperIds?.toList(),
            wrapperCreativeIds = ima?.adWrapperCreativeIds?.toList(),
            wrapperSystems = ima?.adWrapperSystems?.toList(),
            adSystem = ima?.adSystem ?: interstitialAdSystems[breakId],
            breakId = breakId,
            breakPosition = position,
            timeOffset = offsetMs,
            breakDuration = breakDurationMs,
            tagUrl = interstitialUris[breakId] ?: adTagUrl,
            assetId = "$breakId:$adIndex",
            assetUrl = group.mediaItems.getOrNull(adIndex)?.localConfiguration?.uri?.toString(),
            assetIndex = adIndex,
            assetDuration = group.durationsUs.getOrNull(adIndex)
                ?.takeIf { it != C.TIME_UNSET && it > 0 }?.div(1000),
        )
    }

    private fun dispatchAdEvent(type: PlayerEventType, model: AdModel?) {
        if (!sink.canDispatch) return
        Logger.log(TAG, "PLAYER_EVENT: $type")
        dispatchingAd = model
        try {
            sink.dispatch(type)
        } finally {
            dispatchingAd = null
        }
    }
}
