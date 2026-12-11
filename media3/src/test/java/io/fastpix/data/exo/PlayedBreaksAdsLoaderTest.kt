package io.fastpix.data.exo

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.widget.FrameLayout
import androidx.media3.common.AdPlaybackState
import androidx.media3.common.AdViewProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsInterstitialsAdsLoader
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.test.utils.FakeClock
import androidx.media3.test.utils.robolectric.CapturingRenderersFactory
import androidx.media3.test.utils.robolectric.ShadowMediaCodecConfig
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The player loses the network after one break and is prepared again: the break already watched
 * does not play again, and the breaks still to come do. A real Media3 player, with 16 s of content
 * and asset-list breaks of two ads at 2 s and 12 s
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayedBreaksAdsLoaderTest {

    @get:Rule
    val mediaCodecConfig: ShadowMediaCodecConfig = ShadowMediaCodecConfig.withAllDefaultSupportedCodecs()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val server = MockWebServer()

    /** Content segments from this one on fail to load; null when online */
    @Volatile private var offlineFrom: Int? = null

    /** This file fails to load, from 5 s to 11.5 s of content: the second break (12 s) is loaded ahead in between */
    @Volatile private var failing: String? = null
    private var retryFailed = true

    /** Until the first error, ad streams fail, each only once the player is on it */
    @Volatile private var adsFailInBreak = false
    private val inBreak = CountDownLatch(1)
    private val inSecondAd = CountDownLatch(1)
    private var failureReported = false

    /** How long each break's second ad is: at 2 s, content's outage is met while that ad still plays */
    private var secondAdSeconds = 1

    /** Ads the player was on when they were marked watched, which the adapter reports as adSkipped */
    private val skipped = mutableListOf<Pair<Int, Int>>()

    /** Where the player was at each error */
    private val errorsAt = mutableListOf<String>()

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val name = url.pathSegments.last()
                if (name == failing) return MockResponse().setResponseCode(503)
                if (adsFailInBreak && (name == "ad.m3u8" || name == "ad2.m3u8")) {
                    (if (name == "ad.m3u8") inBreak else inSecondAd).await(10, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(503)
                }
                if (name == "long.m3u8") return MockResponse().setBody(playlist())
                if (name == "assets.json") {
                    return MockResponse().setBody(
                        "{\"ASSETS\":[{\"URI\":\"${base()}ad.m3u8\",\"DURATION\":1.0},{\"URI\":\"${base()}ad2.m3u8\",\"DURATION\":$secondAdSeconds}]}"
                    )
                }
                if (name == "ad2.m3u8") {
                    return MockResponse().setBody(
                        "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-PLAYLIST-TYPE:VOD\n" +
                            (0 until secondAdSeconds).joinToString("") { "#EXTINF:1.0,\nseg$it.ts\n" } + "#EXT-X-ENDLIST\n"
                    )
                }
                val segment = url.queryParameter("n")?.toInt()
                if (segment != null && offlineFrom?.let { segment >= it } == true) {
                    return MockResponse().setResponseCode(503)
                }
                val stream = PlayedBreaksAdsLoaderTest::class.java.classLoader!!.getResourceAsStream("ads/hls/$name")
                    ?: return MockResponse().setResponseCode(404)
                if (name.endsWith(".ts")) return MockResponse().setBody(Buffer().readFrom(stream))
                return MockResponse().setBody(stream.bufferedReader().readText().replace("{BASE}", base()))
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun base() = server.url("/hls/").toString()

    private fun playlist() = buildString {
        appendLine("#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-TARGETDURATION:2\n#EXT-X-PLAYLIST-TYPE:VOD")
        appendLine("#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00.000Z")
        listOf("02", "12").forEach {
            appendLine(
                "#EXT-X-DATERANGE:ID=\"mid$it\",CLASS=\"com.apple.hls.interstitial\"," +
                    "START-DATE=\"2026-01-01T00:00:$it.000Z\",X-ASSET-LIST=\"${base()}assets.json\""
            )
        }
        repeat(16) {
            if (it > 0 && it % 2 == 0) appendLine("#EXT-X-DISCONTINUITY")
            appendLine("#EXTINF:1.0,\nseg${it % 2}.ts?n=$it")
        }
        appendLine("#EXT-X-ENDLIST")
    }

    /** Plays to the end, losing the network at each of [outages] (a content second); returns the ads entered */
    private fun play(
        vararg outages: Int,
        wrap: Boolean = true,
        onLoader: (HlsInterstitialsAdsLoader) -> Unit = {},
    ): List<Pair<Int, Int>> {
        val loader = HlsInterstitialsAdsLoader(context).also(onLoader)
        val played = PlayedBreaksAdsLoader(loader)
        played.isFailureReported = { it == 0 && failureReported }
        val view = AdViewProvider { FrameLayout(context) }
        val content = DefaultMediaSourceFactory(context)
        val clock = FakeClock(/* isAutoAdvancing= */ true)
        val player = ExoPlayer.Builder(context, CapturingRenderersFactory(context, clock))
            .setClock(clock)
            .setMediaSourceFactory(
                if (wrap) played.mediaSourceFactory(view, content)
                else HlsInterstitialsAdsLoader.AdsMediaSourceFactory(loader, view, content)
            )
            .build()
        if (wrap) played.setPlayer(player) else loader.setPlayer(player)
        val ads = mutableListOf<Pair<Int, Int>>()
        var slot: Pair<Int, Int>? = null
        player.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (old.adGroupIndex < 0) return
                val group = player.currentTimeline.getPeriod(0, Timeline.Period()).adPlaybackState.getAdGroup(old.adGroupIndex)
                if (group.states[old.adIndexInAdGroup] == AdPlaybackState.AD_STATE_SKIPPED) skipped += old.adGroupIndex to old.adIndexInAdGroup
            }

            override fun onEvents(p: Player, events: Player.Events) {
                val now = if (p.isPlayingAd) p.currentAdGroupIndex to p.currentAdIndexInAdGroup else null
                // As the adapter: an ad of the open break that is not loaded has not started
                if (now != null && now.first == slot?.first) {
                    val state = p.currentTimeline.getPeriod(p.currentPeriodIndex, Timeline.Period()).adPlaybackState
                    if (state.getAdGroup(now.first).states.getOrNull(now.second) == AdPlaybackState.AD_STATE_UNAVAILABLE) return
                }
                if (now != slot) now?.let(ads::add)
                if (now != null) inBreak.countDown()
                if (now?.second == 1) inSecondAd.countDown()
                slot = now
            }
        })
        player.setMediaItem(
            MediaItem.Builder()
                .setUri(base() + "long.m3u8")
                .setAdsConfiguration(
                    MediaItem.AdsConfiguration.Builder(Uri.parse("hls://interstitials")).setAdsId("ads").build()
                )
                .build()
        )
        offlineFrom = outages.firstOrNull()
        player.prepare()
        player.play()
        if (failing != null) {
            // Set once the first break has played, so only the second is affected
            val file = failing
            failing = null
            player.createMessage { _, _ -> failing = file }.setPosition(5_000).setLooper(Looper.getMainLooper()).send()
            player.createMessage { _, _ ->
                failing = null
                if (retryFailed) played.retryFailedBreaks()
            }.setPosition(11_500).setLooper(Looper.getMainLooper()).send()
        }
        try {
            outages.indices.forEach { i ->
                TestPlayerRunHelper.run(player).untilPlayerError()
                errorsAt += if (player.isPlayingAd) "ad $slot" else "content ${player.currentPosition / 1000}"
                offlineFrom = outages.getOrNull(i + 1)
                adsFailInBreak = false
                player.prepare()
            }
            TestPlayerRunHelper.run(player).ignoringNonFatalErrors().untilState(Player.STATE_ENDED)
        } catch (e: Throwable) {
            throw AssertionError("errors $errorsAt, ads so far: $ads, position ${player.currentPosition}, in ad ${player.isPlayingAd}", e)
        } finally {
            player.release()
            loader.release()
        }
        return ads
    }

    private val bothBreaksOnce = listOf(0 to 0, 0 to 1, 1 to 0, 1 to 1)

    @Test
    fun `without an outage every break plays once`() = assertEquals(bothBreaksOnce, play())

    @Test
    fun `after a retry the watched break does not play again and the next one plays`() {
        assertEquals(bothBreaksOnce, play(6))
        assertEquals(listOf("content 4"), errorsAt)
    }

    @Test
    fun `a second outage, or a retry while still offline, keeps it so`() {
        assertEquals(bothBreaksOnce, play(6, 8))
        assertEquals(bothBreaksOnce, play(6, 6, 6))
    }

    @Test
    fun `a break cut short goes on with the ad it stopped in`() {
        secondAdSeconds = 2
        assertEquals(bothBreaksOnce, play(6))
        assertEquals(listOf("ad (0, 1)"), errorsAt)
    }

    @Test
    fun `an ad list that failed while offline loads again once the network is back`() {
        failing = "assets.json"
        assertEquals(bothBreaksOnce, play())
        failing = "assets.json"
        retryFailed = false
        assertEquals("without the retry the break is lost", listOf(0 to 0, 0 to 1), play())
    }

    @Test
    fun `an ad stream that failed while offline loads again once the network is back`() {
        failing = "ad.m3u8"
        assertEquals(bothBreaksOnce, play())
        failing = "ad.m3u8"
        retryFailed = false
        assertEquals("without the retry that ad is lost", listOf(0 to 0, 0 to 1, 1 to 1), play())
    }

    @Test
    fun `an ad that failed inside its break does not count as watched`() {
        adsFailInBreak = true
        assertEquals(listOf(0 to 0, 0 to 1) + bothBreaksOnce, play(6))
        assertEquals("both ads play on the retry", emptyList<Pair<Int, Int>>(), skipped)
        assertTrue("$errorsAt", errorsAt.single().startsWith("content"))
    }

    @Test
    fun `a break reported as failed does not start again after a retry`() {
        adsFailInBreak = true
        failureReported = true
        assertEquals(bothBreaksOnce, play(6))
        assertTrue("$errorsAt", errorsAt.single().startsWith("content"))
    }

    @Test
    fun `Media3 alone plays the watched break again`() {
        val ads = play(6, wrap = false)
        assertEquals(2, ads.count { it == 0 to 0 })
    }

    @Test
    fun `Media3's resumption state leaves the next break waiting for its ads forever`() {
        val stuck = assertThrows(AssertionError::class.java) {
            play(6, wrap = false) { loader ->
                loader.addListener(object : HlsInterstitialsAdsLoader.Listener {
                    override fun onStop(mediaItem: MediaItem, adsId: Any, adPlaybackState: AdPlaybackState) =
                        loader.addAdResumptionState(adsId, adPlaybackState)
                })
            }
        }
        assertTrue(stuck.message, stuck.message!!.contains("(1, 0)], position") && stuck.message!!.endsWith("in ad true"))
    }
}
