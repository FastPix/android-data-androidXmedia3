package io.fastpix.data.exo.media

import androidx.media3.common.C

/**
 * The content playhead to report: Media3's content position, which runs a little past the end once
 * content ends (98,533 for a 98,431 ms source), held at the duration. A live stream or an unknown
 * duration has no end to hold it at
 */
internal fun contentPlayhead(positionMs: Long, durationMs: Long, isLive: Boolean): Int {
    val known = durationMs != C.TIME_UNSET && durationMs > 0 && !isLive
    return (if (known) minOf(positionMs, durationMs) else positionMs).toInt()
}
