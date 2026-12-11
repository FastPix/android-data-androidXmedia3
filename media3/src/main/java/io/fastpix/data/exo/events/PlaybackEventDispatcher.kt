package io.fastpix.data.exo.events

import android.util.Log
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import io.fastpix.data.domain.enums.PlayerEventType
import io.fastpix.data.domain.model.ErrorModel
import io.fastpix.data.domain.model.ErrorSeverity
import io.fastpix.data.exo.PlayerEvent
import io.fastpix.data.exo.validTransitions
import io.fastpix.data.utils.Logger

/**
 * Playback events (view, play, pause, seek, buffer, end, rendition, error), each sent only when
 * [validTransitions] allows it from the last one sent
 */
@UnstableApi
internal class PlaybackEventDispatcher(
    private val sink: EventSink,
    private val pulse: PulseScheduler,
    private val exoPlayer: ExoPlayer,
    private val enableLogging: Boolean,
    private val errorClassifier: ((PlaybackException) -> Boolean?)?,
) {
    /** The last playback event sent. variantChanged is not a state and never becomes it */
    var currentEventState: PlayerEvent? = null
        private set

    /** A variantChanged refused by the state machine, sent after the next play */
    private var variantChangePending = false

    /** Content's rendition arrived during an ad; its variantChanged waits for content to resume */
    private var variantChangeAfterAd = false

    /** A seek is in progress: seeking was sent and its seeked is not yet */
    var isSeeking = false

    /** A stall is in progress: buffering was sent and its buffered is not yet */
    var isBuffering = false

    /** A pause was sent and no play since: a seek made now does not resume playback by itself */
    var pausedByViewer = false
        private set

    /**
     * Runs before every playback event is sent. The ad tracker sends an IMA ad's held adPlay here,
     * so it is never sent after the events that follow it
     */
    var beforeEvent: () -> Unit = {}

    private var errorCode: String? = null
    private var errorMessage: String? = null
    private var errorContext: String? = null
    private var errorIsBusinessException: Boolean? = null

    fun viewBegin() {
        if (!sink.canDispatch) return
        Logger.log(TAG, "PLAYER_EVENT: viewBegin")
        debug("Dispatching ViewBegin event")
        pulse.schedule()
        sink.dispatch(PlayerEventType.viewBegin)
    }

    fun playerReady() {
        if (!sink.canDispatch) return
        Logger.log(TAG, "PLAYER_EVENT: playerReady")
        debug("Dispatching Play Ready event")
        sink.dispatch(PlayerEventType.playerReady)
    }

    fun play() {
        if (!sink.canDispatch || !transitionTo(PlayerEvent.PLAY)) return
        Logger.log(TAG, "PLAYER_EVENT: play")
        debug("Dispatching Play event")
        pausedByViewer = false
        pulse.schedule()
        beforeEvent()
        sink.dispatch(PlayerEventType.play)
        if (variantChangePending) {
            variantChangePending = false
            variantChanged()
        }
    }

    fun playing() {
        if (!sink.canDispatch || !transitionTo(PlayerEvent.PLAYING)) return
        Logger.log(TAG, "PLAYER_EVENT: playing")
        debug("Dispatching Playing event")
        pulse.schedule()
        beforeEvent()
        sink.dispatch(PlayerEventType.playing)
    }

    fun pause(position: Int? = null) {
        if (!sink.canDispatch || !transitionTo(PlayerEvent.PAUSE)) return
        Logger.log(TAG, "PLAYER_EVENT: pause position=${position ?: "none"}")
        debug("Dispatching Pause event")
        pausedByViewer = true
        pulse.cancel()
        beforeEvent()
        sink.dispatch(PlayerEventType.pause, position)
    }

    /** [position] is where the seek started */
    fun seeking(position: Int? = null) {
        if (!sink.canDispatch || !transitionTo(PlayerEvent.SEEKING)) return
        debug("Dispatching Seeking event")
        beforeEvent()
        sink.dispatch(PlayerEventType.seeking, position)
    }

    fun seeked() {
        if (!sink.canDispatch || !transitionTo(PlayerEvent.SEEKED)) return
        debug("Dispatching Seeked event")
        if (exoPlayer.isPlaying) pulse.schedule() else pulse.cancel()
        beforeEvent()
        sink.dispatch(PlayerEventType.seeked)
    }

    fun buffering() {
        if (!sink.canDispatch || !transitionTo(PlayerEvent.BUFFERING)) return
        Logger.log(TAG, "PLAYER_EVENT: buffering_start")
        debug("Dispatching Buffering event")
        pulse.schedule()
        beforeEvent()
        sink.dispatch(PlayerEventType.buffering)
    }

    fun buffered() {
        if (!sink.canDispatch || !transitionTo(PlayerEvent.BUFFERED)) return
        Logger.log(TAG, "PLAYER_EVENT: buffering_end")
        debug("Dispatching Buffered event")
        beforeEvent()
        sink.dispatch(PlayerEventType.buffered)
    }

    fun ended(position: Int? = null) {
        if (!sink.canDispatch || !transitionTo(PlayerEvent.ENDED)) return
        Logger.log(TAG, "PLAYER_EVENT: ended position=${position ?: "none"}")
        debug("Dispatching Ended event")
        pulse.cancel()
        beforeEvent()
        sink.dispatch(PlayerEventType.ended, position)
    }

    fun error(error: PlaybackException) {
        if (!sink.canDispatch || !transitionTo(PlayerEvent.ERROR)) return
        debug("Dispatching Error event: ${error.message}")
        pulse.cancel()
        errorCode = error.errorCode.toString()
        errorMessage = "${error.cause}"
        errorContext = describeError(error)
        errorIsBusinessException = errorClassifier?.invoke(error)
        beforeEvent()
        sink.dispatch(PlayerEventType.error)
    }

    /**
     * Content switched rendition. One read ahead while an ad still plays is sent once content is
     * on screen, so its audio fields describe the content too
     */
    fun contentVariantChanged() {
        if (exoPlayer.isPlayingAd) variantChangeAfterAd = true else variantChanged()
    }

    /**
     * Content plays again straight after an ad break. The last event sent is still the ad's playing,
     * so the transition guard would refuse this one: it is sent as content's playing regardless
     */
    fun contentResumed() {
        if (!sink.canDispatch) return
        currentEventState = PlayerEvent.PLAYING
        Logger.log(TAG, "PLAYER_EVENT: playing (content resumed after the ad break)")
        pulse.schedule()
        beforeEvent()
        sink.dispatch(PlayerEventType.playing)
    }

    /** The last ad break ended and content plays again */
    fun onContentResumed() {
        if (variantChangeAfterAd) {
            variantChangeAfterAd = false
            variantChanged()
        }
    }

    fun onMediaItemChanged() {
        variantChangeAfterAd = false
    }

    // ExoPlayer's onPlayerError means playback stopped, so every player error is fatal
    fun playerError(): ErrorModel = ErrorModel(
        errorCode = errorCode,
        errorMessage = errorMessage,
        errorContext = errorContext,
        severity = if (errorCode != null) ErrorSeverity.FATAL else null,
        isBusinessException = errorIsBusinessException,
    )

    fun reset() {
        currentEventState = null
        variantChangePending = false
        pausedByViewer = false
        isSeeking = false
        isBuffering = false
        errorCode = null
        errorMessage = null
        errorContext = null
        errorIsBusinessException = null
    }

    private fun variantChanged() {
        if (!sink.canDispatch) return
        if (transitionTo(PlayerEvent.VARIANT_CHANGED)) {
            debug("Dispatching VariantChange event")
            sink.dispatch(PlayerEventType.variantChanged)
        } else {
            variantChangePending = true
        }
    }

    private fun transitionTo(event: PlayerEvent): Boolean {
        if (event !in validTransitions[currentEventState].orEmpty()) return false
        if (event != PlayerEvent.VARIANT_CHANGED) currentEventState = event
        return true
    }

    private fun debug(message: String) {
        if (enableLogging) Log.d(TAG, message)
    }

    /** player_error_context: the Media3 error name, its cause chain and the failing URL, one per line as on Web */
    private fun describeError(error: PlaybackException): String = buildList {
        add("error code: ${error.errorCodeName}")
        error.message?.let { add("error message: $it") }
        generateSequence(error.cause) { it.cause }.take(5).forEach { cause ->
            add("cause: ${cause.javaClass.simpleName}" + (cause.message?.let { ": $it" } ?: ""))
        }
        (error.cause as? HttpDataSource.HttpDataSourceException)?.let { add("url: ${it.dataSpec.uri}") }
    }.joinToString("\n")
}
