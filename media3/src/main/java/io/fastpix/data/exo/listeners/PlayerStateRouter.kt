package io.fastpix.data.exo.listeners

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.TrackGroupArray
import io.fastpix.data.exo.PlayerEvent
import io.fastpix.data.exo.ads.AdTracker
import io.fastpix.data.exo.events.PlaybackEventDispatcher
import io.fastpix.data.exo.media.ContentMediaTracker
import io.fastpix.data.exo.network.BandwidthMetricDispatcher

/**
 * Turns ExoPlayer's state callbacks into playback events. Every callback brings the ad position up
 * to date first, so play, pause and buffering inside an ad break are marked as ad time
 */
@UnstableApi
internal class PlayerStateRouter(
    private val exoPlayer: ExoPlayer,
    private val media: ContentMediaTracker,
    private val playback: PlaybackEventDispatcher,
    private val ads: AdTracker,
    private val bandwidth: BandwidthMetricDispatcher,
) : Player.Listener {
    /** The playback state before the current one, to tell a retry's prepare from a stall */
    private var lastPlaybackState = Player.STATE_IDLE

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        media.onMediaItemTransition(mediaItem)
        playback.onMediaItemChanged()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        ads.onTimelineChanged()
        media.onTimelineChanged()
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        media.onVideoSizeChanged(videoSize)
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        // The player's brief stop on content while a stuck break is reloaded is not reported
        if (ads.isRecovering) {
            lastPlaybackState = playbackState
            ads.onPlaybackStateWhileRecovering(playbackState)
            return
        }
        ads.sync()
        when (playbackState) {
            Player.STATE_READY -> {
                media.onReady()
                if (playback.isBuffering) {
                    playback.isBuffering = false
                    // Content that stalled after a break resumes here, with buffered then playing
                    ads.cancelContentResume()
                    playback.buffered()
                    // An ad that loaded after a stall is playing once its frames move
                    ads.whenAdMoves(playback::playing)
                }
                if (playback.isSeeking) {
                    playback.isSeeking = false
                    playback.seeked()
                }
            }

            Player.STATE_BUFFERING -> {
                // Prepared again to play after an error or a stop (the app retrying once the
                // network is back): that is the play. Waiting for isPlaying would send it only once
                // a frame renders, inside the preroll the retry starts with, where it is not sent,
                // and the time spent loading would count as paused
                if (exoPlayer.playWhenReady &&
                    (playback.currentEventState == PlayerEvent.ERROR || playback.currentEventState == PlayerEvent.PAUSE) &&
                    lastPlaybackState == Player.STATE_IDLE
                ) {
                    playback.play()
                } else if (!playback.isSeeking && !playback.isBuffering && !ads.endingAfterPostroll) {
                    playback.isBuffering = true
                    playback.buffering()
                }
            }

            Player.STATE_IDLE -> playback.pause()

            Player.STATE_ENDED -> {
                ads.onEnded()
                playback.pause(exoPlayer.duration.toInt())
                playback.ended(exoPlayer.duration.toInt())
            }
        }
        lastPlaybackState = playbackState
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        ads.sync()
        if (!playWhenReady) playback.pause()
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int
    ) {
        if (ads.onPositionDiscontinuity(newPosition, reason)) return
        if (!playback.isSeeking && reason == Player.DISCONTINUITY_REASON_SEEK) {
            playback.isSeeking = true
            // A seek is not a pause: dispatch seeking only, so paused time stays accurate
            playback.seeking(oldPosition.positionMs.toInt())
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (ads.isRecovering) return
        // Play, pause and buffering inside an ad break are sent as usual; the SDK marks
        // them as ad time, and a playing inside the break is the ad's impression
        ads.sync()
        // Returning to the content's end after the postroll: it stops and starts only to end
        if (ads.endingAfterPostroll) return
        if (isPlaying) {
            // A seek during playback carries on without a play; after a seek made while paused,
            // playing again is the viewer pressing play
            if (playback.currentEventState != PlayerEvent.SEEKED || playback.pausedByViewer) playback.play()
            if (playback.isSeeking) playback.seeked()
            if (playback.isBuffering) {
                playback.isBuffering = false
                playback.buffered()
            }
            ads.whenAdMoves(playback::playing)
        } else {
            ads.cancelAdStart()
            // Playback stopping because it ended is not the viewer pausing; ended already sent its own pause
            if (exoPlayer.playbackState != Player.STATE_ENDED) playback.pause()
        }
    }

    override fun onRenderedFirstFrame() {
        ads.onRenderedFirstFrame()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        ads.sync()
    }

    override fun onTracksChanged(tracks: Tracks) {
        try {
            val trackGroups = TrackGroupArray(*tracks.groups.map { it.mediaTrackGroup }.toTypedArray())
            media.onTracksChanged(trackGroups)
            bandwidth.onTracksChanged(trackGroups)
        } catch (ex: Exception) {
            media.onTracksUnreadable()
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        // The error ended any seek in progress; the retry's ready is not its seeked
        playback.isSeeking = false
        // An error can happen from any state
        if (playback.currentEventState != PlayerEvent.ERROR) playback.error(error)
    }
}
