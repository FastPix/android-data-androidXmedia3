package io.fastpix.exo

import android.os.Parcelable
import kotlinx.parcelize.Parcelize


/** Apple's HLS interstitials sample: a preroll, a two-ad pod at 0:25 and a midroll at 0:55 */
const val VIDEO_WITH_ADS_URL =
    "https://devstreaming-cdn.apple.com/videos/streaming/examples/interstitial-sample/mvp_interstitial_sample.m3u8"

/** The same content with a preroll and a midroll at 0:20 that both fail to load (HTTP 404) */
const val VIDEO_WITH_BROKEN_ADS_URL = "asset:///broken_ads.m3u8"

val dummyData = listOf<DummyData>(
    // For testing ad tracking
    DummyData(
        "apple-interstitial-sample",
        VIDEO_WITH_ADS_URL,
        title = "Video with Ads",
        hasAds = true,
    ),
    // For testing ad error tracking
    DummyData(
        "broken-ads-sample",
        VIDEO_WITH_BROKEN_ADS_URL,
        title = "Video with broken Ads",
        hasAds = true,
    ),
    DummyData(
        "Broken Video",
        "https://stream.fastpix.io/d81105da-c78a-482e-b1dc-d89e10d8d682.m3u8",
    ),
    DummyData(
        "1349e431-5f41-437b-b44a-25c098e6c1c4",
        "https://stream.fastpix.co/1349e431-5f41-437b-b44a-25c098e6c1c4.m3u8",
    ),
    DummyData(
        "d3fcdcdd-0608-4767-888d-c7dd5c077a04",
        "https://stream.fastpix.io/d3fcdcdd-0608-4767-888d-c7dd5c077a04.m3u8",
    ),
    DummyData(
        "Multiple Default Audio",
        "https://stream.fastpix.io/6a49da1a-6c3e-4c2b-96d2-a0606b8e252a.m3u8",
    ),
    DummyData(
        "Multiple Audio Tracks",
        "https://stream.fastpix.io/2125094c-db43-4748-90e1-18539f2ccf98.m3u8",
    ),
    DummyData(
        "Sprite Sheet",
        "https://stream.fastpix.io/ca854fd4-a3d0-4525-bd43-80de50887e1a.m3u8",
    ),
    DummyData(
        "Vertical Video",
        "https://stream.fastpix.io/b7aeedfa-715f-4cc8-b568-237dfb889131.m3u8",
    ),
    DummyData(
        "3ad91e5f-0f45-403f-bda0-2a668a3581ee",
        "https://stream.fastpix.io/3ad91e5f-0f45-403f-bda0-2a668a3581ee.m3u8",
    ),
    DummyData(
        "46c09d0c-d97a-44b2-9737-c5e6daf30a41",
        "https://stream.fastpix.io/46c09d0c-d97a-44b2-9737-c5e6daf30a41.m3u8",
    ),
    DummyData(
        "f19268f5-9719-403f-87c9-b604fb3bdce3",
        "https://stream.fastpix.io/f19268f5-9719-403f-87c9-b604fb3bdce3.m3u8",
    ),
)


@Parcelize
data class DummyData(
    var id: String,
    var url: String,
    /** Shown in the list and reported as the video title; the ID when null */
    var title: String? = null,
    /** The playlist carries HLS interstitials, played through HlsInterstitialsAdsLoader */
    var hasAds: Boolean = false,
) : Parcelable