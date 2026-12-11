package io.fastpix.data.exo

import androidx.media3.common.AdPlaybackState
import androidx.media3.common.AdViewProvider
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.HlsInterstitialsAdsLoader
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ads.AdsLoader
import androidx.media3.exoplayer.source.ads.AdsMediaSource

/**
 * Keeps ads already watched from playing again when the player is prepared again after a fatal
 * error, such as a network loss. The error releases the media source, and [loader] forgets what was
 * played; the retry would go back into the last break before the resume position.
 *
 * Media3's own way to keep that (addAdResumptionState) is not enough here: given a saved state, the
 * loader does not read the playlist's interstitials, so the asset list of a break still to come
 * never loads and its ads never play. So [loader] rebuilds every break as usual, and the watched
 * ads are marked skipped in what the player is given. A break the error cut short goes on with the
 * ad it stopped in.
 *
 * A break whose ads all failed is given another chance by the retry, unless [isFailureReported] says
 * it was already reported as failed, at its cue. If playback never stopped, call
 * [retryFailedBreaks] once the network is back: Media3 does not try a failed ad again by itself.
 *
 * Create the media sources with [mediaSourceFactory] and set the player here; everything else still
 * goes through [loader]
 */
@UnstableApi
class PlayedBreaksAdsLoader(private val loader: HlsInterstitialsAdsLoader) : AdsLoader by loader {

    /** Whether the viewer has gone past this ad group and it was reported as failed */
    var isFailureReported: (adGroupIndex: Int) -> Boolean = { false }

    /** The ads of one break watched so far, out of [count]; [complete] when none is left to play */
    private class Watched(val count: Int, val ads: Set<Int>, val complete: Boolean)

    /** By ads ID, then ad group. An ads ID is unique to a media item, so a replay starts clean */
    private val watched = mutableMapOf<Any, MutableMap<Int, Watched>>()

    init {
        loader.addListener(object : HlsInterstitialsAdsLoader.Listener {
            override fun onStop(mediaItem: MediaItem, adsId: Any, adPlaybackState: AdPlaybackState) {
                // Live groups are removed as the window moves, so their indices do not last
                if (adPlaybackState.endsWithLivePostrollPlaceHolder()) return
                for (index in adPlaybackState.removedAdGroupCount until adPlaybackState.adGroupCount) {
                    add(adsId, index, adPlaybackState.getAdGroup(index))
                }
            }
        })
    }

    private var player: Player? = null

    /**
     * An ad that played out, from the player itself: an error right as a break ends stops the loader
     * before it has marked the last ad played
     */
    private val playerListener = object : Player.Listener {
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION || oldPosition.adGroupIndex == C.INDEX_UNSET) return
            val timeline = player?.currentTimeline?.takeIf { oldPosition.periodIndex < it.periodCount } ?: return
            val state = timeline.getPeriod(oldPosition.periodIndex, Timeline.Period()).adPlaybackState
            val adsId = state.adsId ?: return
            if (state.endsWithLivePostrollPlaceHolder() || oldPosition.adGroupIndex >= state.adGroupCount) return
            val group = state.getAdGroup(oldPosition.adGroupIndex)
            // The player leaves an ad that failed to load the same way, but nobody watched it
            if (group.states.getOrNull(oldPosition.adIndexInAdGroup) == AdPlaybackState.AD_STATE_ERROR) return
            add(adsId, oldPosition.adGroupIndex, group, oldPosition.adIndexInAdGroup)
        }
    }

    override fun setPlayer(player: Player?) {
        loader.setPlayer(player)
        this.player?.removeListener(playerListener)
        this.player = player
        player?.addListener(playerListener)
    }

    /** Makes the failed ads of the breaks still to come load again */
    fun retryFailedBreaks() {
        val player = player ?: return
        val timeline = player.currentTimeline
        if (timeline.isEmpty || player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) return
        val period = timeline.getPeriod(player.currentPeriodIndex, Timeline.Period())
        val state = period.adPlaybackState
        val adsId = state.adsId ?: return
        val positionUs = Util.msToUs(player.contentPosition) - period.positionInWindowUs
        for (index in state.removedAdGroupCount until state.adGroupCount) {
            val group = state.getAdGroup(index)
            if (group.timeUs != C.TIME_END_OF_SOURCE && group.timeUs <= positionUs) continue
            val failed = group.states.indices.filter { group.states[it] == AdPlaybackState.AD_STATE_ERROR }
            if (failed.isEmpty()) continue
            // An ad with no stream is an asset list that did not load; otherwise its stream did not
            if (failed.any { group.mediaItems[it] == null }) loader.setWithAssetListReset(adsId, index)
            else failed.forEach { loader.setWithAvailableAdMediaItem(index, it, null) }
        }
    }

    private fun add(adsId: Any, index: Int, group: AdPlaybackState.AdGroup, playedAd: Int? = null) {
        val groups = watched.getOrPut(adsId) { mutableMapOf() }
        merge(groups[index], group, playedAd, isFailureReported(index))?.let { groups[index] = it }
    }

    override fun start(
        adsMediaSource: AdsMediaSource,
        adTagDataSpec: DataSpec,
        adsId: Any,
        adViewProvider: AdViewProvider,
        eventListener: AdsLoader.EventListener,
    ) {
        val groups = watched[adsId]?.toMap().orEmpty()
        val listener = if (groups.isEmpty()) eventListener else SkipWatched(eventListener, groups)
        loader.start(adsMediaSource, adTagDataSpec, adsId, adViewProvider, listener)
    }

    // A default method of the Java interface, which "by loader" does not forward
    override fun handleContentTimelineChanged(adsMediaSource: AdsMediaSource, timeline: Timeline): Boolean =
        loader.handleContentTimelineChanged(adsMediaSource, timeline)

    /** As HlsInterstitialsAdsLoader.AdsMediaSourceFactory, which takes only Media3's own loader */
    fun mediaSourceFactory(adViewProvider: AdViewProvider, content: MediaSource.Factory): MediaSource.Factory =
        Factory(adViewProvider, content)

    private inner class Factory(
        private val adViewProvider: AdViewProvider,
        private val content: MediaSource.Factory,
    ) : MediaSource.Factory by content {
        override fun getSupportedTypes(): IntArray = intArrayOf(C.CONTENT_TYPE_HLS)

        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val source = content.createMediaSource(mediaItem)
            val ads = mediaItem.localConfiguration?.adsConfiguration ?: return source
            return AdsMediaSource(
                source,
                DataSpec(ads.adTagUri),
                requireNotNull(ads.adsId) { "HLS interstitials need an ads ID" },
                content,
                this@PlayedBreaksAdsLoader,
                adViewProvider,
                /* useLazyContentSourcePreparation= */ false,
                /* useAdMediaSourceClipping= */ true,
            )
        }
    }

    private class SkipWatched(
        private val player: AdsLoader.EventListener,
        private val groups: Map<Int, Watched>,
    ) : AdsLoader.EventListener {
        override fun onAdPlaybackState(adPlaybackState: AdPlaybackState) = player.onAdPlaybackState(
            groups.filterKeys { it < adPlaybackState.adGroupCount }.entries.fold(adPlaybackState) { state, (group, watched) ->
                when {
                    watched.complete -> state.withSkippedAdGroup(group)
                    // Until its asset list is back, the group is one ad that stands for the whole list
                    state.getAdGroup(group).count != watched.count -> state
                    else -> watched.ads
                        .filter { state.getAdGroup(group).states[it] == AdPlaybackState.AD_STATE_AVAILABLE }
                        .fold(state) { s, ad -> s.withSkippedAd(group, ad) }
                }
            }
        )

        override fun onAdLoadError(error: AdsMediaSource.AdLoadException, dataSpec: DataSpec) =
            player.onAdLoadError(error, dataSpec)

        override fun onAdClicked() = player.onAdClicked()

        override fun onAdTapped() = player.onAdTapped()
    }

    private companion object {
        /**
         * What is watched of [group] now, given what was [before] and the ad that just played out. Added to, not replaced: after a
         * retry the loader itself has the ads watched before it as unplayed
         */
        fun merge(before: Watched?, group: AdPlaybackState.AdGroup, playedAd: Int?, failed: Boolean): Watched? {
            if (before?.complete == true) return before
            val now = group.states.indices.filter {
                it == playedAd || group.states[it] == AdPlaybackState.AD_STATE_PLAYED || group.states[it] == AdPlaybackState.AD_STATE_SKIPPED
            }
            if (now.isEmpty()) return if (failed) Watched(group.count, emptySet(), complete = true) else before
            val ads = now.toSet() + before?.takeIf { it.count == group.count }?.ads.orEmpty()
            val complete = group.states.indices.all { it in ads || group.states[it] == AdPlaybackState.AD_STATE_ERROR }
            return Watched(group.count, ads, complete)
        }
    }
}
