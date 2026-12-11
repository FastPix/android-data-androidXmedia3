package io.fastpix.data.exo.ads

import android.net.Uri
import android.util.Log
import androidx.media3.common.AdPlaybackState
import androidx.media3.common.AdViewProvider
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
import com.google.ads.interactivemedia.v3.api.AdError
import com.google.ads.interactivemedia.v3.api.AdErrorEvent
import io.fastpix.data.domain.enums.PlayerEventType
import io.fastpix.data.domain.model.AdModel
import io.fastpix.data.exo.InterstitialSkip
import io.fastpix.data.exo.events.EventSink
import io.fastpix.data.exo.events.PlaybackEventDispatcher
import io.fastpix.data.exo.events.TAG
import io.fastpix.data.exo.network.BandwidthMetricDispatcher
import io.fastpix.data.utils.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.math.abs
import com.google.ads.interactivemedia.v3.api.AdEvent as ImaAdEvent

/**
 * Ad tracking. Breaks and ads are read from the player's ad playback state, so IMA and HLS
 * interstitials are measured the same way; IMA adds its VAST metadata on top
 */
@UnstableApi
internal class AdTracker(
    private val exoPlayer: ExoPlayer,
    private val sink: EventSink,
    private val playback: PlaybackEventDispatcher,
    private val bandwidth: BandwidthMetricDispatcher,
    /** Called when the last ad of a break is left and content plays again */
    private val onContentResumed: () -> Unit,
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var currentImaAd: Ad? = null
    private var adTagUrl: String? = null
    /** Ad group and index being played, or null during content */
    private var currentAdSlot: Pair<Int, Int>? = null
    private var lastDiscontinuityReason: Int? = null
    private var prerollScheduledSignalled = false
    /** IMA's ad response (its schedule) has been reported for the current ad tag request */
    private var imaResponseSignalled = false
    /** HLS interstitial ID to the asset list it requests */
    private val interstitialUris = mutableMapOf<String, String>()
    /** Each interstitial's X-AD-SYSTEM, when the SSAI vendor writes one on its DATERANGE, by id */
    private val interstitialAdSystems = mutableMapOf<String, String>()
    /** The ad of the ad event being dispatched; read by currentAd() for the duration of that dispatch */
    private var dispatchingAd: AdModel? = null

    /** Watches an HLS interstitial's progress for its quartiles; IMA reports its own */
    private var quartileJob: Job? = null
    /** Back from an ad break; sends content's playing if it resumes without a stall */
    private var contentResumeJob: Job? = null
    /**
     * An ad the player calls playing whose position has not moved yet: its start (adPlaying, the
     * impression) waits in [pendingAdStart] until it does
     */
    private var adStartJob: Job? = null
    private val pendingAdStart = mutableListOf<() -> Unit>()
    /**
     * An IMA ad's adPlay, held until IMA describes that ad (its LOADED event, which comes just after
     * Media3 starts the ad), so the row carries the ad's VAST details. Any other event sends it first
     */
    private var heldImaPlay: Pair<Int, Int>? = null
    private var heldImaPlayJob: Job? = null
    /** The ad IMA already reported skipped, so the player's skip transition out of it isn't sent again */
    private var skipReportedFor: Pair<Int, Int>? = null

    /**
     * The postroll ended and Media3 is returning to the content's end only to finish it: its load
     * there is not a stall, and the content does not play again
     */
    var endingAfterPostroll = false

    /**
     * The playlist's interstitials by ad group, in Media3's order: one group per distinct start
     * (HlsInterstitialsAdsLoader.mapInterstitialsForVod), each with its break position and offset.
     * An asset list can start loading before the player's ad schedule exists, so its request is
     * described from these
     */
    private val interstitialGroups = mutableListOf<AdModel>()

    /** Ad groups whose asset list is loading: the break starts once the list has come back */
    private val pendingAssetLists = mutableSetOf<Int>()

    /** Asset lists Media3 is loading now, whichever break they belong to (it loads one at a time) */
    private var assetListsLoading = 0

    /**
     * The HlsInterstitialsAdsLoader the [hlsInterstitialsListener] is registered on. Set it so a
     * break stuck after a seek (see [recoverUnresolvedAd]) can be loaded and played
     */
    var interstitialsAdsLoader: HlsInterstitialsAdsLoader? = null

    /** The ad skipped while paused, which resumes playback once it is left: see [skipCurrentAd] */
    private var resumeAfterSkip: Pair<Int, Int>? = null

    /** The ads id of the HLS interstitials content, from the loader's callbacks */
    private var interstitialsAdsId: Any? = null

    /**
     * Failures of ads whose break the viewer has not reached. Media3 loads a break's ads well ahead
     * of it, so reporting them at once put adBreakStart, adError and adBreakEnd in the middle of
     * content (at 0:05, for the 0:20 break). They are sent at the cue, and not at all if the ad
     * loaded on a later try or the viewer never got there
     */
    private val heldAdErrors = linkedMapOf<Pair<Int, Int>, AdModel>()
    private var heldAdErrorsJob: Job? = null
    private val failedAdGroups = mutableSetOf<Int>()

    /**
     * Breaks whose asset list failed before the break was opened here, already reported as a failed
     * break of their own (adBreakStart, adError, adBreakEnd). For a moment after the failure the
     * player still shows itself in the break, which opened it a second time with an adPlay and
     * nothing else. Cleared when the list is loaded again
     */
    private val failedBeforeOpened = mutableSetOf<Int>()

    /** The ad group [recoverUnresolvedAd] is loading; its break stays open meanwhile */
    private var recoveringGroup: Int? = null
    private val recoveryTries = mutableMapOf<Int, Int>()
    /** Ad groups whose asset list Media3 has started loading: those are not stuck, only loading or loaded */
    private val listStartedGroups = mutableSetOf<Int>()
    private var recoveryJob: Job? = null

    /** The seek [recoverUnresolvedAd] makes, which is the player's own and not the viewer's */
    private var recoverySeek = false
    /** Where the viewer's seek landed, to return to once the recovered break has played */
    var recoveryResumeMs: Long? = null
        private set
    /** The recovery's last step: the seek from the break's cue back to [recoveryResumeMs] */
    private var recoveryResuming = false

    /**
     * Asset-list requests that started before the playlist was known: Media3 starts loading the
     * first list (a preroll's) and only then reports the content timeline, in the same call
     */
    private val requestsAwaitingPlaylist = mutableListOf<Pair<Int, Int>>()

    /**
     * Ad groups whose break has played. When the player is prepared again after an error, Media3
     * loads their asset lists again; that is no ad request of this view, so it is not reported
     */
    private val playedAdGroups = mutableSetOf<Int>()

    /** A stuck break is being reloaded: the player's own moves meanwhile are not playback events */
    val isRecovering: Boolean get() = recoveringGroup != null

    fun currentAd(): AdModel? = dispatchingAd

    /** Whether the break of [adGroupIndex] was reported as failed, at its cue or while in it */
    fun isBreakReportedFailed(adGroupIndex: Int): Boolean = adGroupIndex in failedAdGroups

    /**
     * Skips the ad that is playing through [interstitialsAdsLoader]. Skipping means carry on, as on
     * YouTube and in IMA: an ad skipped while paused resumes playback with what comes next. Media3
     * alone would leave the player paused. The resume is reported as the skipped ad is left, after
     * adSkipped and before adBreakEnd, so content is never reported paused: adSkipped, adBreakEnd,
     * playing
     */
    fun skipCurrentAd() {
        val loader = interstitialsAdsLoader ?: return
        resumeAfterSkip = currentAdSlot?.takeIf { !exoPlayer.playWhenReady }
        loader.skipCurrentAd()
    }

    fun onAdsRequested(tagUrl: String) {
        adTagUrl = tagUrl
        imaResponseSignalled = false
        dispatchAdEvent(PlayerEventType.adRequest, AdModel(tagUrl = tagUrl))
    }

    fun onImaAdEvent(event: ImaAdEvent) {
        event.ad?.let { currentImaAd = it }
        heldImaPlay?.let { slot -> if (imaAdFor(slot) != null) flushImaPlay() }
        when (event.type) {
            ImaAdEvent.AdEventType.STARTED ->
                dispatchAdEvent(PlayerEventType.adImpression, currentAdSlot?.let(::adModel))
            ImaAdEvent.AdEventType.FIRST_QUARTILE ->
                dispatchAdEvent(PlayerEventType.adFirstQuartile, currentAdSlot?.let(::adModel))
            ImaAdEvent.AdEventType.MIDPOINT ->
                dispatchAdEvent(PlayerEventType.adMidpoint, currentAdSlot?.let(::adModel))
            ImaAdEvent.AdEventType.THIRD_QUARTILE ->
                dispatchAdEvent(PlayerEventType.adThirdQuartile, currentAdSlot?.let(::adModel))
            ImaAdEvent.AdEventType.SKIPPED -> {
                skipReportedFor = currentAdSlot
                dispatchAdEvent(PlayerEventType.adSkipped, currentAdSlot?.let(::adModel))
            }
            // The viewer tapped "Learn more" (the click-through); a tap elsewhere on the ad is TAPPED
            ImaAdEvent.AdEventType.CLICKED ->
                dispatchAdEvent(PlayerEventType.adClick, currentAdSlot?.let(::adModel))
            else -> Unit
        }
    }

    fun onImaAdError(event: AdErrorEvent) {
        val error = event.error
        // The ad request itself failed before content played: IMA requests ads before content
        // starts, so this was the preroll request, and there is no ad schedule to signal it from
        val prerollRequestFailed = error.errorType == AdError.AdErrorType.LOAD &&
            currentAdSlot == null && !prerollScheduledSignalled &&
            (currentAdPlaybackState()?.adGroupCount ?: 0) == 0 && exoPlayer.contentPosition <= 0L
        if (prerollRequestFailed) {
            prerollScheduledSignalled = true
            val preroll = AdModel(tagUrl = adTagUrl, breakPosition = "preroll")
            dispatchAdEvent(PlayerEventType.prerollScheduled, preroll)
            dispatchAdEvent(PlayerEventType.prerollRequested, preroll)
        }
        val fallback = AdModel(tagUrl = adTagUrl, breakPosition = if (prerollRequestFailed) "preroll" else null)
        val model = (currentAdSlot?.let(::adModel) ?: fallback).copy(
            errorCode = error.errorCodeNumber.toString(),
            errorMessage = error.message,
            errorSource = "ima",
            errorFatal = true, // an IMA ad error ends that ad by contract
        )
        dispatchAdEvent(PlayerEventType.adError, model)
    }

    val hlsInterstitialsListener = object : HlsInterstitialsAdsLoader.Listener {
        override fun onStop(mediaItem: MediaItem, adsId: Any, adPlaybackState: AdPlaybackState) {
            // Prepared again, the loader starts over: no list has loaded, and none is loading
            listStartedGroups.clear()
            pendingAssetLists.clear()
            assetListsLoading = 0
        }

        override fun onStart(mediaItem: MediaItem, adsId: Any, adViewProvider: AdViewProvider) {
            // Prepared again, the loader tries the failed breaks again. Not in onStop: that also runs
            // when content stops with an error at a failed break, and the viewer who then leaves
            // must still get its adError
            heldAdErrors.clear()
        }

        override fun onContentTimelineChanged(mediaItem: MediaItem, adsId: Any, hlsContentTimeline: Timeline) {
            if (hlsContentTimeline.isEmpty) return
            val window = hlsContentTimeline.getWindow(0, Timeline.Window())
            val manifest = window.manifest as? HlsManifest ?: return
            mapInterstitialGroups(manifest.mediaPlaylist)
            requestsAwaitingPlaylist.toList().also { requestsAwaitingPlaylist.clear() }
                .forEach { (group, index) -> dispatchAssetListRequest(group, index) }
            manifest.mediaPlaylist.interstitials.forEach { interstitial ->
                // Only an asset list is requested like an ad tag; an ad stream URI is the asset itself
                interstitial.assetListUri?.let {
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
            assetListsLoading++
            interstitialsAdsId = adsId
            listStartedGroups += adGroupIndex
            failedBeforeOpened -= adGroupIndex
            if (adGroupIndex in playedAdGroups) return
            // The break the player is already in (its list loads once the player is there) stays
            // open: holding it now would close it as if its ad had played
            if (currentAdSlot?.first != adGroupIndex) pendingAssetLists += adGroupIndex
            // A preroll's list starts loading before the playlist is reported: sent once it is
            if (assetListBreak(adGroupIndex, adIndexInAdGroup) == null) {
                requestsAwaitingPlaylist += adGroupIndex to adIndexInAdGroup
                return
            }
            dispatchAssetListRequest(adGroupIndex, adIndexInAdGroup)
        }

        override fun onAssetListLoadCompleted(
            mediaItem: MediaItem,
            adsId: Any,
            adGroupIndex: Int,
            adIndexInAdGroup: Int,
            assetList: HlsInterstitialsAdsLoader.AssetList,
            assetListJson: org.json.JSONObject,
        ) {
            assetListLoadEnded(adGroupIndex)
            if (adGroupIndex in playedAdGroups) return
            val adsReturned = assetList.assets.size
            val response = when (val model = assetListBreak(adGroupIndex, adIndexInAdGroup)) {
                null -> AdModel(responseCount = adsReturned)
                else -> model.copy(requestId = model.breakId, responseCount = adsReturned)
            }
            dispatchAdEvent(PlayerEventType.adResponse, response)
            assetListSettled(adGroupIndex)
        }

        override fun onAssetListLoadFailed(
            mediaItem: MediaItem,
            adsId: Any,
            adGroupIndex: Int,
            adIndexInAdGroup: Int,
            ioException: IOException?,
            cancelled: Boolean,
        ) {
            assetListLoadEnded(adGroupIndex)
            if (adGroupIndex in playedAdGroups) return
            if (!cancelled) {
                reportAssetListFailed(adGroupIndex, adIndexInAdGroup, ioException)
                reportAdError(adGroupIndex to adIndexInAdGroup, ioException, fatal = true)
            }
            assetListSettled(adGroupIndex)
        }

        override fun onPrepareError(
            mediaItem: MediaItem,
            adsId: Any,
            adGroupIndex: Int,
            adIndexInAdGroup: Int,
            exception: IOException,
        ) {
            reportAdError(adGroupIndex to adIndexInAdGroup, exception, fatal = false)
        }
    }

    fun onTimelineChanged() {
        signalImaResponse()
        signalPrerollScheduled()
        sync()
    }

    /**
     * The player's position jumped. True when the move is the recovery's own (see
     * [recoverUnresolvedAd]), which is then not reported
     */
    fun onPositionDiscontinuity(newPosition: Player.PositionInfo, reason: Int): Boolean {
        lastDiscontinuityReason = reason
        if (recoveringGroup != null) {
            continueRecovery(newPosition, reason)
            return true
        }
        // The viewer seeking away from the end plays on as usual
        if (reason == Player.DISCONTINUITY_REASON_SEEK) endingAfterPostroll = false
        sync()
        return false
    }

    /** The player's state changed while a stuck break is reloaded */
    fun onPlaybackStateWhileRecovering(playbackState: Int) {
        // Content ready at the viewer's target after a recovered break: playing follows
        if (recoveryResuming && !recoverySeek && playbackState == Player.STATE_READY) endRecovery(null)
    }

    /** Content ended: the held failure of a postroll it reached is sent now */
    fun onEnded() {
        endingAfterPostroll = false
        reportReachedFailures(ended = true)
    }

    /**
     * The ad reached the screen, for ads that start without a playing event of their own.
     * Between two ads of a pod the next ad's first frame is reported before the other
     * callbacks, so the ad position is brought up to date first: adPlay before the impression
     */
    fun onRenderedFirstFrame() {
        sync()
        // Media3 shows an ad's first frame while it is still loading, before playback starts
        // (a preroll most of all). That is not the ad playing: the playing sent once it
        // starts is the impression then
        if (exoPlayer.isPlayingAd && exoPlayer.isPlaying) {
            whenAdMoves { dispatchAdEvent(PlayerEventType.adImpression, currentAdSlot?.let(::adModel)) }
        }
    }

    /** The ad's own position, during an ad */
    fun adPlayheadTime(): Long? = exoPlayer.takeIf { it.isPlayingAd }?.currentPosition

    /**
     * Turns the player's ad position into ad events: a new ad group opens a break, each ad in it
     * is an attempt, and leaving the group closes the break. An ad that ran into the next period
     * played to its end; one left any other way (skipped, seeked past) did not
     */
    fun sync() {
        if (sink.isReleased || recoveringGroup != null) return
        // A break whose asset list is still loading has not started: Media3 moves onto it while it
        // waits, but the ads are not known until the list comes back (Web: adRequest, adResponse,
        // then adBreakStart)
        val slot = if (exoPlayer.isPlayingAd && exoPlayer.currentAdGroupIndex !in pendingAssetLists &&
            exoPlayer.currentAdGroupIndex !in failedBeforeOpened
        ) {
            exoPlayer.currentAdGroupIndex to exoPlayer.currentAdIndexInAdGroup
        } else {
            null
        }
        val previous = currentAdSlot
        if (slot == previous) return
        // Prepared again after an error inside this break: the player sits on its first ad until the
        // asset list is back, then goes on with the ad it stopped in (see PlayedBreaksAdsLoader)
        if (slot != null && slot.first == previous?.first && adState(slot) == AdPlaybackState.AD_STATE_UNAVAILABLE) return
        currentAdSlot = slot
        val reason = lastDiscontinuityReason
        lastDiscontinuityReason = null

        previous?.let { leaveAd(it, next = slot, reason = reason) }
        slot?.let { enterAd(it, previous = previous) }
    }

    /**
     * Runs [action] once the ad now playing is seen moving. Media3 reports an ad playing, and its
     * first frame, before its position starts to advance: about 100 ms on most devices, but 0.5 to
     * 0.9 s on some, and the ad's frames start moving only then. Outside an ad it runs at once. If
     * the ad stops (paused, stalled) or is left first, it never runs: the next playing brings the
     * ad's start again
     */
    fun whenAdMoves(action: () -> Unit) {
        val slot = currentAdSlot
        if (slot == null || !exoPlayer.isPlayingAd) {
            action()
            return
        }
        pendingAdStart += action
        if (adStartJob?.isActive == true) return
        val from = exoPlayer.currentPosition
        val startedAt = System.currentTimeMillis()
        adStartJob = scope.launch(Dispatchers.Main) {
            while (true) {
                delay(AD_MOVE_CHECK_MS)
                if (sink.isReleased || currentAdSlot != slot || !exoPlayer.isPlaying) {
                    pendingAdStart.clear()
                    return@launch
                }
                // Past the limit it is sent anyway, rather than never
                if (exoPlayer.currentPosition > from || System.currentTimeMillis() - startedAt >= AD_MOVE_MAX_WAIT_MS) break
            }
            val actions = pendingAdStart.toList()
            pendingAdStart.clear()
            actions.forEach { it() }
        }
    }

    fun cancelAdStart() {
        adStartJob?.cancel()
        adStartJob = null
        pendingAdStart.clear()
    }

    fun cancelContentResume() {
        contentResumeJob?.cancel()
        contentResumeJob = null
    }

    /** Sends the held adPlay, with whatever IMA has described by now */
    fun flushImaPlay() {
        val slot = heldImaPlay ?: return
        heldImaPlay = null
        heldImaPlayJob?.cancel()
        heldImaPlayJob = null
        dispatchAdEvent(PlayerEventType.adPlay, adModel(slot))
    }

    /**
     * The player is being released. Content reached a break whose ads failed to load and stopped
     * there (the network was off), and the viewer left before a retry could play it: the break
     * failed, so it is reported now, before viewCompleted. A retry that loaded it would have cleared
     * the held failure. Needs the player's ad schedule, so release FastPix before the player
     */
    fun onRelease() {
        try {
            reportReachedFailures(ended = false, pastCueMs = 0L)
        } catch (e: Exception) {
            Log.e(TAG, "Held ad failures not reported: ${e.message}")
        }
    }

    /** Stops every pending check, once the view has ended */
    fun reset() {
        recoveryJob?.cancel()
        heldAdErrorsJob?.cancel()
        heldAdErrors.clear()
        failedBeforeOpened.clear()
        recoveringGroup = null
        stopQuartiles()
        cancelContentResume()
        cancelAdStart()
        heldImaPlayJob?.cancel()
        heldImaPlay = null
    }

    /** adRequest for an asset list, described by the ad schedule or, before it exists, the playlist */
    private fun dispatchAssetListRequest(adGroupIndex: Int, adIndexInAdGroup: Int) {
        val request = when (val model = assetListBreak(adGroupIndex, adIndexInAdGroup)) {
            null -> null
            else -> model.copy(requestId = model.breakId)
        }
        dispatchAdEvent(PlayerEventType.adRequest, request)
        if (request?.breakPosition == "preroll") dispatchAdEvent(PlayerEventType.prerollRequested, request)
    }

    /**
     * requestFailed for an asset list, so its adRequest does not stay open. Media3 loads these lists
     * outside the player's own load events. The adError can come much later, at the break's cue, or
     * never, when a later try loads the list. The URL has no query, like the other ad URLs
     */
    private fun reportAssetListFailed(adGroupIndex: Int, adIndexInAdGroup: Int, exception: IOException?) {
        val uri = assetListBreak(adGroupIndex, adIndexInAdGroup)?.tagUrl?.let(Uri::parse)
        bandwidth.onAssetListFailed(uri?.host, uri?.encodedPath, exception)
    }

    /** The break an asset list belongs to: from the ad schedule, or from the playlist before the schedule exists */
    private fun assetListBreak(adGroupIndex: Int, adIndexInAdGroup: Int): AdModel? =
        adModel(adGroupIndex to adIndexInAdGroup) ?: interstitialGroups.getOrNull(adGroupIndex)

    private fun assetListLoadEnded(adGroupIndex: Int) {
        assetListsLoading = (assetListsLoading - 1).coerceAtLeast(0)
        // Only another break's list can leave this one stuck: this break's own list just came
        // back, and the player's timeline shows it for a moment after this callback
        if (adGroupIndex == exoPlayer.currentAdGroupIndex) return
        // Once Media3's loader is idle again: a seek made while it still counts the ended load as
        // running schedules nothing, which is how the break got stuck in the first place
        scope.launch(Dispatchers.Main) {
            delay(AD_RECOVERY_START_DELAY_MS)
            recoverUnresolvedAd()
        }
    }

    /**
     * Media3 loads one asset list at a time. A seek made while one loads (the next break's,
     * prefetched) can land in a later break whose list then never loads: when the load ends,
     * Media3 only looks for lists after the content position, which is the seek target, past that
     * break. The player then waits on the break's ad forever. Seeking to the same position again
     * runs Media3's seek path, which does load the list of the break the player sits in
     */
    private fun recoverUnresolvedAd() {
        if (sink.isReleased || recoveringGroup != null || assetListsLoading > 0 || !exoPlayer.isPlayingAd) return
        val loader = interstitialsAdsLoader ?: return
        val state = currentAdPlaybackState() ?: return
        val group = exoPlayer.currentAdGroupIndex
        val ad = exoPlayer.currentAdIndexInAdGroup
        if (group !in 0 until state.adGroupCount) return
        val states = state.getAdGroup(group).states
        if (ad !in states.indices || states[ad] != AdPlaybackState.AD_STATE_UNAVAILABLE) return
        // Stuck only if Media3 never started its list. One that loaded may still show unavailable in
        // the player's timeline for a moment (a list reloaded for nothing)
        if (group in listStartedGroups) return
        // A few tries per break; after that the SDK's 30 s timeout reports the ad as failed to start
        val tries = recoveryTries.getOrElse(group) { 0 }
        if (tries >= AD_RECOVERY_MAX_TRIES) return
        recoveryTries[group] = tries + 1
        // ExoPlayer ignores a seek while an ad plays, and Media3 resets only a skipped group. So:
        // skip the group (the player steps onto content at the seek target), reset its asset list,
        // and seek to the break's cue. Media3 finds the reset list by position from there; a seek
        // to the target would be judged on the player's timeline, which still shows the group
        // skipped, and load nothing. After the break, one more seek returns to the target. The
        // break stays open throughout, as one break, and neither seek is reported
        Logger.log(TAG, "AD_RECOVERY: break at group $group has no asset list loading; reloading it")
        if (recoveryResumeMs == null) recoveryResumeMs = exoPlayer.contentPosition
        recoveringGroup = group
        recoveryJob = scope.launch(Dispatchers.Main) {
            delay(AD_RECOVERY_MAX_MS)
            endRecovery("timed out")
        }
        loader.setWithSkippedAdGroup(group)
    }

    /** The recovery's next step, on each position change it causes */
    private fun continueRecovery(newPosition: Player.PositionInfo, reason: Int) {
        val group = recoveringGroup ?: return
        when {
            // On the viewer's target after the recovered break; it ends once content is ready
            recoveryResuming && recoverySeek && reason == Player.DISCONTINUITY_REASON_SEEK -> recoverySeek = false
            // The seek to the cue, before the player moves into the break
            recoverySeek && reason == Player.DISCONTINUITY_REASON_SEEK -> recoverySeek = false
            // Back in the break, its asset list now loading
            !recoveryResuming && newPosition.adGroupIndex == group -> endRecovery(null)
            // Stepped onto content: reset the group's asset list and seek to its cue
            !recoverySeek && !recoveryResuming && newPosition.adGroupIndex == C.INDEX_UNSET -> {
                val adsId = interstitialsAdsId
                val cueMs = breakCueMs(group)
                if (adsId == null || cueMs == null || interstitialsAdsLoader?.setWithAssetListReset(adsId, group) != true) {
                    endRecovery("asset list could not be reset")
                    return
                }
                recoverySeek = true
                exoPlayer.seekTo(cueMs)
            }
        }
    }

    /** Where break [group]'s cue sits in the content, in ms */
    private fun breakCueMs(group: Int): Long? {
        val timeline = exoPlayer.currentTimeline
        if (timeline.isEmpty) return null
        val period = timeline.getPeriod(exoPlayer.currentPeriodIndex, Timeline.Period())
        val state = period.adPlaybackState
        if (group !in 0 until state.adGroupCount) return null
        val timeUs = state.getAdGroup(group).timeUs
        if (timeUs == C.TIME_END_OF_SOURCE) return null
        return (timeUs + period.positionInWindowUs) / 1000
    }

    /**
     * The recovered break ended: content would resume at its cue, behind where the viewer seeked
     * to, so seek on to that point. True when that seek was made
     */
    private fun resumeAfterRecovery(group: Int): Boolean {
        val resumeMs = recoveryResumeMs ?: return false
        recoveryResumeMs = null
        if (recoveryTries[group] == null) return false
        recoveringGroup = group
        recoveryResuming = true
        recoverySeek = true
        recoveryJob?.cancel()
        recoveryJob = scope.launch(Dispatchers.Main) {
            delay(AD_RECOVERY_MAX_MS)
            endRecovery("content still loading after the break")
        }
        exoPlayer.seekTo(resumeMs)
        return true
    }

    /** Ends the recovery; [failure] says why it did not return into the break, which then closes */
    private fun endRecovery(failure: String?) {
        if (recoveringGroup == null) return
        failure?.let { Logger.log(TAG, "AD_RECOVERY: $it") }
        val group = recoveringGroup
        val resumed = recoveryResuming
        recoveringGroup = null
        recoverySeek = false
        recoveryResuming = false
        recoveryJob?.cancel()
        recoveryJob = null
        sync()
        // Back on content after the break, by the resume seek or because it timed out
        if (resumed) {
            if (exoPlayer.playbackState == Player.STATE_BUFFERING && exoPlayer.playWhenReady) {
                // Still loading at the viewer's target: a stall like any other from here, so that
                // buffered and playing follow once it loads
                playback.isBuffering = true
                playback.buffering()
            } else {
                watchContentResume()
            }
            return
        }
        // Back in the break: check its list really started, or try again
        if (failure == null && group != null) {
            recoveryJob = scope.launch(Dispatchers.Main) {
                delay(AD_RECOVERY_VERIFY_MS)
                if (!sink.isReleased && group !in listStartedGroups) recoverUnresolvedAd()
            }
        }
    }

    /** The asset list for [adGroupIndex] came back or failed: a break held for it can start now */
    private fun assetListSettled(adGroupIndex: Int) {
        pendingAssetLists -= adGroupIndex
        sync()
    }

    /** Fills [interstitialGroups] from the playlist the way Media3 builds its ad groups */
    private fun mapInterstitialGroups(playlist: HlsMediaPlaylist) {
        val startUs = playlist.startTimeUs
        val endUs = startUs + playlist.durationUs
        fun resolvedStartUs(interstitial: HlsMediaPlaylist.Interstitial) = when {
            interstitial.cue.contains(HlsMediaPlaylist.Interstitial.CUE_TRIGGER_PRE) -> startUs
            interstitial.cue.contains(HlsMediaPlaylist.Interstitial.CUE_TRIGGER_POST) -> endUs
            else -> interstitial.startDateUnixUs
        }
        interstitialGroups.clear()
        playlist.interstitials
            .groupBy(::resolvedStartUs)
            .toSortedMap()
            .forEach { (groupStartUs, interstitials) ->
                val first = interstitials.first()
                val position = when {
                    groupStartUs <= startUs -> "preroll"
                    groupStartUs >= endUs -> "postroll"
                    else -> "midroll"
                }
                interstitialGroups += AdModel(
                    breakId = first.id,
                    breakPosition = position,
                    timeOffset = ((groupStartUs - startUs) / 1000).coerceAtLeast(0),
                    tagUrl = first.assetListUri?.toString(),
                    adSystem = first.clientDefinedAttributes
                        .firstOrNull { it.name == "X-AD-SYSTEM" && it.type != HlsMediaPlaylist.ClientDefinedAttribute.TYPE_DOUBLE }
                        ?.textValue?.takeIf { it.isNotBlank() },
                )
            }
    }

    private fun reportAdError(slot: Pair<Int, Int>, exception: IOException?, fatal: Boolean) {
        val httpCode = (exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        // From the playlist when the player has no ad schedule yet: offline, a pre-roll's list fails
        // before it does, and held as a break of unknown position it was later dropped, the break
        // then showing as an adPlay with no adError
        val model = (assetListBreak(slot.first, slot.second) ?: AdModel()).copy(
            errorCode = httpCode?.toString() ?: exception?.javaClass?.simpleName,
            errorMessage = exception?.message,
            errorSource = "media3-hls",
            errorFatal = fatal,
        )
        val reached = exoPlayer.isPlayingAd && exoPlayer.currentAdGroupIndex == slot.first
        if (reached || currentAdSlot?.first == slot.first || model.breakPosition == "preroll") {
            // The asset list failed for a break not opened yet: the SDK reports it as a failed break
            if (fatal && currentAdSlot?.first != slot.first) failedBeforeOpened += slot.first
            dispatchAdEvent(PlayerEventType.adError, model)
            return
        }
        Logger.log(TAG, "AD_ERROR_HELD: ${model.breakId} failed before its cue")
        heldAdErrors[slot] = model
        if (heldAdErrorsJob?.isActive == true) return
        heldAdErrorsJob = scope.launch(Dispatchers.Main) {
            while (heldAdErrors.isNotEmpty() && !sink.isReleased) {
                delay(HELD_AD_ERROR_CHECK_MS)
                if (exoPlayer.isPlaying && !exoPlayer.isPlayingAd && !playback.isSeeking) reportReachedFailures(ended = false)
            }
        }
    }

    /**
     * Sends the held failure of the break content has just gone past. Only the last break crossed
     * counts, as the player plays only that one. A moment past the cue, because content that also
     * failed to load stops right at it, and the retry then plays the break
     */
    private fun reportReachedFailures(ended: Boolean, pastCueMs: Long = HELD_AD_ERROR_PAST_CUE_MS) {
        if (heldAdErrors.isEmpty()) return
        val state = currentAdPlaybackState() ?: return
        val position = exoPlayer.contentPosition
        val last = (0 until state.adGroupCount).lastOrNull { group ->
            val cue = breakCueMs(group)
            if (cue == null) ended else cue + pastCueMs <= position
        } ?: return
        val failed = heldAdErrors.entries.firstOrNull { (slot, _) ->
            slot.first == last && state.getAdGroup(last).states.all { it == AdPlaybackState.AD_STATE_ERROR }
        }?.value
        heldAdErrors.keys.removeAll { it.first <= last }
        if (failed == null) return
        failedAdGroups += last
        dispatchAdEvent(PlayerEventType.adError, failed)
    }

    /** Leaving the ad at [slot]: it ended if it ran out on its own, and the break closes unless [next] is in it */
    private fun leaveAd(slot: Pair<Int, Int>, next: Pair<Int, Int>?, reason: Int?) {
        stopQuartiles()
        cancelAdStart()
        // Already reported with adError. The player leaves a failed ad as if it had played out or been skipped
        val failed = adState(slot) == AdPlaybackState.AD_STATE_ERROR
        // Skipped through the player (HLS interstitials: HlsInterstitialsAdsLoader.skipCurrentAd).
        // Media3 can leave the ad before it reports the skip transition, so the ad's own state is read too
        val skipped = !failed &&
            (reason == Player.DISCONTINUITY_REASON_SKIP || adState(slot) == AdPlaybackState.AD_STATE_SKIPPED)
        if (skipped) {
            // IMA reports its own skip, already sent
            if (skipReportedFor != slot) dispatchAdEvent(PlayerEventType.adSkipped, adModel(slot))
            if (resumeAfterSkip == slot) {
                // Skipped while paused: playback resumes. play is sent now, inside the break, so
                // the break does not end paused; the player's own play that follows is a repeat
                playback.play()
                exoPlayer.play()
            }
        } else if (!failed && reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
            dispatchAdEvent(PlayerEventType.adEnded, adModel(slot))
        } else if (!failed && reason != null) {
            // Left by a seek or a skip; an ad the source already reported as skipped is unaffected
            dispatchAdEvent(PlayerEventType.adCanceled, adModel(slot))
        }
        if (resumeAfterSkip == slot) resumeAfterSkip = null
        if (next?.first != slot.first) {
            val model = adModel(slot)
            dispatchAdEvent(PlayerEventType.adBreakEnd, model)
            playedAdGroups += slot.first
            // Every ad failed and was reported: a retry after a playback error must not start it again
            val states = currentAdPlaybackState()?.takeIf { slot.first < it.adGroupCount }?.getAdGroup(slot.first)?.states
            if (states != null && states.isNotEmpty() && states.all { it == AdPlaybackState.AD_STATE_ERROR }) failedAdGroups += slot.first
            // After a finished or skipped postroll only the content's ended is left; a seek out of
            // it is the viewer moving, and plays on as usual
            endingAfterPostroll = next == null && model?.breakPosition == "postroll" &&
                (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION || skipped || failed)
        }
        if (next == null) onContentResumed()
        // A break the recovery reloaded: return to where the viewer seeked to
        if (next == null && resumeAfterRecovery(slot.first)) return
        if (next == null && !endingAfterPostroll) watchContentResume()
    }

    /**
     * Content is back after an ad break. If it stalls first, buffered then playing follow as usual;
     * if Media3 rolls straight into it, the player's state never changes and nothing would mark
     * content as playing again, so playing is sent once content is seen running
     */
    private fun watchContentResume() {
        cancelContentResume()
        contentResumeJob = scope.launch(Dispatchers.Main) {
            delay(CONTENT_RESUME_CHECK_MS)
            val running = exoPlayer.isPlaying && !exoPlayer.isPlayingAd &&
                exoPlayer.playbackState == Player.STATE_READY
            if (!sink.isReleased && running && !playback.isBuffering && !playback.isSeeking) playback.contentResumed()
        }
    }

    /** Seconds into an HLS interstitial ad after which it can be skipped; null for IMA (it reports its own) */
    private fun interstitialSkipOffsetSec(group: AdPlaybackState.AdGroup, adIndex: Int): Double? {
        if (adTagUrl != null) return null
        return InterstitialSkip.window(group, adIndex, exoPlayer.currentManifest).offsetMs / 1000.0
    }

    /** The ad's state in the player's ad schedule (AdPlaybackState.AD_STATE_*), or null when unknown */
    private fun adState(slot: Pair<Int, Int>): Int? {
        val adPlaybackState = currentAdPlaybackState() ?: return null
        if (slot.first >= adPlaybackState.adGroupCount) return null
        return adPlaybackState.getAdGroup(slot.first).states.getOrNull(slot.second)
    }

    /** Entering the ad at [slot]: a new ad group opens a break, and every ad is an attempt */
    private fun enterAd(slot: Pair<Int, Int>, previous: Pair<Int, Int>?) {
        val model = adModel(slot)
        if (previous?.first != slot.first) {
            dispatchAdEvent(PlayerEventType.adBreakStart, model)
            // A single-asset break makes no asset-list request, so the preroll request is signalled here too
            if (model?.breakPosition == "preroll") dispatchAdEvent(PlayerEventType.prerollRequested, model)
            // Ads of this break that failed while it was loading ahead, unless a later try loaded them
            heldAdErrors.filterKeys { it.first == slot.first && adState(it) == AdPlaybackState.AD_STATE_ERROR }
                .values.forEach { dispatchAdEvent(PlayerEventType.adError, it) }
            heldAdErrors.keys.removeAll { it.first <= slot.first }
        }
        if (adTagUrl != null && imaAdFor(slot) == null) holdImaPlay(slot) else dispatchAdEvent(PlayerEventType.adPlay, model)
        watchQuartiles(slot)
        // A seek that lands in a break (Media3 plays the midroll it skipped) ends here, as the SDK
        // ends it at adBreakStart. Left open, the ad loading would go unreported (no buffering is
        // sent during a seek), and an ad that never loads would leave the view looking like playback
        if (playback.isSeeking) {
            playback.isSeeking = false
            playback.seeked()
            // Only while it is set to play: after a seek made while paused, the viewer's play is next
            if (exoPlayer.playWhenReady && exoPlayer.playbackState == Player.STATE_BUFFERING && !playback.isBuffering) {
                playback.isBuffering = true
                playback.buffering()
            }
        }
        // An ad that starts while playback is already running is on screen at once. Media3 rolls
        // from one ad of a pod into the next without a new playing event or a new first frame, so
        // this is the only impression signal the second and later ads of a pod get
        if (exoPlayer.isPlaying) whenAdMoves { dispatchAdEvent(PlayerEventType.adImpression, model) }
    }

    /** IMA's ad for [slot]: its pod at the same break time, and its position in that pod */
    private fun imaAdFor(slot: Pair<Int, Int>): Ad? {
        val ad = currentImaAd ?: return null
        val info = ad.adPodInfo ?: return null
        val state = currentAdPlaybackState() ?: return null
        if (slot.first !in 0 until state.adGroupCount || info.adPosition - 1 != slot.second) return null
        val timeUs = state.getAdGroup(slot.first).timeUs
        // IMA's pod time offset is in seconds, -1 for the postroll
        val samePod = if (timeUs == C.TIME_END_OF_SOURCE) info.timeOffset < 0 else
            info.timeOffset >= 0 && abs(info.timeOffset * 1_000_000 - timeUs) < 1_000_000
        return ad.takeIf { samePod }
    }

    private fun holdImaPlay(slot: Pair<Int, Int>) {
        flushImaPlay()
        heldImaPlay = slot
        heldImaPlayJob = scope.launch(Dispatchers.Main) {
            delay(IMA_DETAILS_MAX_WAIT_MS)
            flushImaPlay()
        }
    }

    /**
     * IMA's ad response: Media3 builds the ad schedule from it, so the first schedule with breaks
     * after the request is the response arriving (Web's adResponse; IMA's AdsManagerLoadedEvent is
     * not exposed by ImaAdsLoader). The count is the ads it returned, when IMA knows them all;
     * with VMAP each break's ads are fetched later, so it is left out. HLS interstitials report
     * theirs from the asset list instead
     */
    private fun signalImaResponse() {
        if (adTagUrl == null || imaResponseSignalled) return
        val state = currentAdPlaybackState()?.takeIf { it.adGroupCount > 0 } ?: return
        imaResponseSignalled = true
        val counts = (0 until state.adGroupCount).map { state.getAdGroup(it).count }
        val adsReturned = counts.takeIf { c -> c.all { it >= 0 } }?.sum()
        dispatchAdEvent(PlayerEventType.adResponse, AdModel(tagUrl = adTagUrl, responseCount = adsReturned))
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
        // IMA leaves the count unset (-1) until it knows the pod's size
        val durationsUs = group.durationsUs.take(group.count.coerceAtLeast(0))
        val breakDurationMs = durationsUs
            .takeIf { it.isNotEmpty() && it.all { d -> d != C.TIME_UNSET && d > 0 } }
            ?.sum()?.div(1000)
        // Only the IMA ad that is this one: IMA describes the next ad before Media3 reaches it
        val ima = imaAdFor(slot)
        return AdModel(
            adId = ima?.adId,
            creativeId = ima?.creativeId,
            advertiserName = ima?.advertiserName,
            dealId = ima?.dealId,
            // IMA's from the VAST; an HLS interstitial's is when its skip button appears
            skipTimeOffset = ima?.skipTimeOffset?.takeIf { it >= 0 }
                ?: interstitialSkipOffsetSec(group, adIndex),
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

    /**
     * HLS interstitials have no ad SDK to report quartiles, so they are read from the player: while
     * the ad at [slot] plays, its position against its own duration crosses 25, 50 and 75%, and
     * each is sent once. With IMA (an ad tag was requested) IMA's own quartile events are used
     */
    private fun watchQuartiles(slot: Pair<Int, Int>) {
        stopQuartiles()
        if (adTagUrl != null) return
        quartileJob = scope.launch(Dispatchers.Main) {
            var sent = 0
            while (sent < AD_QUARTILES.size && !sink.isReleased && currentAdSlot == slot) {
                val durationMs = exoPlayer.duration.takeIf { exoPlayer.isPlayingAd && it != C.TIME_UNSET && it > 0 }
                    ?: adModel(slot)?.assetDuration
                var waitMs = QUARTILE_CHECK_INTERVAL_MS
                if (durationMs != null && exoPlayer.isPlayingAd) {
                    val positionMs = exoPlayer.currentPosition
                    val fraction = positionMs.toDouble() / durationMs
                    while (sent < AD_QUARTILES.size && fraction >= AD_QUARTILES[sent].first) {
                        dispatchAdEvent(AD_QUARTILES[sent].second, adModel(slot))
                        sent++
                    }
                    // Wake exactly when the next quartile is due, not on the next fixed tick, which
                    // sent every quartile up to a tick late
                    AD_QUARTILES.getOrNull(sent)?.let { (next, _) ->
                        val dueInMs = (next * durationMs).toLong() - positionMs
                        if (exoPlayer.isPlaying) waitMs = dueInMs.coerceIn(QUARTILE_MIN_WAIT_MS, QUARTILE_CHECK_INTERVAL_MS)
                    }
                }
                delay(waitMs)
            }
        }
    }

    private fun stopQuartiles() {
        quartileJob?.cancel()
        quartileJob = null
    }

    private fun dispatchAdEvent(type: PlayerEventType, model: AdModel?) {
        if (!sink.canDispatch) return
        flushImaPlay()
        Logger.log(TAG, "PLAYER_EVENT: $type")
        dispatchingAd = model
        try {
            sink.dispatch(type)
        } finally {
            dispatchingAd = null
        }
    }

    private companion object {
        /**
         * The longest wait between checks of an interstitial's progress. Close to a quartile the check
         * is timed to it instead, so a quartile is sent within a few ms
         */
        const val QUARTILE_CHECK_INTERVAL_MS = 250L
        const val QUARTILE_MIN_WAIT_MS = 5L
        /** How often a playing ad is checked for its position starting to move */
        const val AD_MOVE_CHECK_MS = 15L
        /** An ad still not moving after this long has its start sent anyway */
        const val AD_MOVE_MAX_WAIT_MS = 3_000L
        /** How long reloading a stuck break's asset list may take to return into the break */
        const val AD_RECOVERY_MAX_MS = 3_000L
        /** Wait after another break's list ends before checking for a stuck break, for Media3's loader to go idle */
        const val AD_RECOVERY_START_DELAY_MS = 300L
        /** How long after a recovery its break's asset list must have started loading */
        const val AD_RECOVERY_VERIFY_MS = 1_000L
        const val AD_RECOVERY_MAX_TRIES = 3
        const val HELD_AD_ERROR_CHECK_MS = 100L
        const val HELD_AD_ERROR_PAST_CUE_MS = 500L
        /** IMA describes its ad within ~50 ms of Media3 starting it; an adPlay is not held longer than this */
        const val IMA_DETAILS_MAX_WAIT_MS = 1_000L
        /**
         * Media3 reports a stall on returning to content within a few ms; this is past it, and short
         * enough that playing lands when content resumes (at 300 ms the playhead was ~500 ms on)
         */
        const val CONTENT_RESUME_CHECK_MS = 100L
        val AD_QUARTILES = listOf(
            0.25 to PlayerEventType.adFirstQuartile,
            0.50 to PlayerEventType.adMidpoint,
            0.75 to PlayerEventType.adThirdQuartile,
        )
    }
}
