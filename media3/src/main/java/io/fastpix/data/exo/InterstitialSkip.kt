package io.fastpix.data.exo

import androidx.media3.common.AdPlaybackState
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.HlsManifest

/** When an HLS interstitial's skip button shows, in ms into the ad, and for how long (null: to the end) */
data class AdSkipWindow(val offsetMs: Long, val durationMs: Long?)

/**
 * The skip window of an HLS interstitial ad, shared by the sample app's skip button and the
 * skip time offset reported to FastPix, so the two always agree
 */
@UnstableApi
object InterstitialSkip {

    /** HLS interstitials that declare no skip settings can be skipped after this, in the sample app */
    const val DEFAULT_SKIP_AFTER_MS = 5_000L

    /** The ad's own skip settings when it declares them, else [DEFAULT_SKIP_AFTER_MS] */
    fun window(group: AdPlaybackState.AdGroup, adIndex: Int, manifest: Any?): AdSkipWindow =
        declared(group, adIndex, manifest) ?: AdSkipWindow(DEFAULT_SKIP_AFTER_MS, null)

    /**
     * The skip settings the ad declares (X-SKIP-CONTROL-OFFSET and -DURATION, or an asset list's
     * SKIP-CONTROL). Media3 1.11 gives an asset list's ads only the list's own skip settings, so for
     * those the break's settings in the playlist apply. Null when the ad declares none
     */
    fun declared(group: AdPlaybackState.AdGroup, adIndex: Int, manifest: Any?): AdSkipWindow? {
        group.skipInfos.getOrNull(adIndex)?.let { info ->
            return AdSkipWindow(info.skipOffsetUs / 1000, info.skipDurationUs.takeIf { it != C.TIME_UNSET }?.div(1000))
        }
        val id = group.ids.getOrNull(adIndex) ?: return null
        val interstitial = (manifest as? HlsManifest)?.mediaPlaylist?.interstitials
            ?.firstOrNull { it.id == id } ?: return null
        if (interstitial.skipControlOffsetUs == C.TIME_UNSET && interstitial.skipControlDurationUs == C.TIME_UNSET) return null
        return AdSkipWindow(
            interstitial.skipControlOffsetUs.takeIf { it != C.TIME_UNSET }?.div(1000) ?: 0L,
            interstitial.skipControlDurationUs.takeIf { it != C.TIME_UNSET }?.div(1000),
        )
    }
}
