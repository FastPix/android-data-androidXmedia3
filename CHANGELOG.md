# 

# Changelog

All notable changes to this project will be documented in this file.

## [1.2.10]
### Upgrade
- Updates Core SDK version to 1.3.4

### Fixed
- An ad's playing time (`view_ad_playing_time`) counts only the time the ad is on screen. It also counted the time the ad was loading and the whole time of an ad that never loaded

## [1.2.9]
### Upgrade
- Updates Core SDK version to 1.3.3
- Updates AndroidX Media3 to 1.11.1. Apps need core library desugaring (`isCoreLibraryDesugaringEnabled = true`), which Media3 1.11's IMA extension and the IMA SDK require below API 26

### Added
- `interstitialsAdsLoader`: set it to the `HlsInterstitialsAdsLoader`. A seek made while Media3 loads one asset list could leave the break it lands in waiting for its own list forever; the SDK now reloads that list and the break plays, reported as one break
- `skipCurrentAd()`: skips the playing HLS interstitial ad. An ad skipped while paused resumes playback, and the view reads `adSkipped`, `adBreakEnd`, `playing`
- `PlayedBreaksAdsLoader`: keeps watched ads from playing again when the player is prepared again after a fatal error, and `retryFailedBreaks()` loads failed ads again once the network is back. Pass `isBreakReportedFailed` to its `isFailureReported`
- `InterstitialSkip`: an HLS interstitial ad's skip window (its own skip settings, or 5 s), shared by your skip button and the reported skip offset
- `RequestTiming` and the `requestTiming` parameter: each request's response start on `requestCompleted`, besides its start, end, size and labelled bitrate
- HLS interstitial quartiles (`adFirstQuartile`, `adMidpoint`, `adThirdQuartile`), read from the player; IMA's quartiles, skips and clicks (`adClick`) from IMA
- `adSkipped` for a skip through the player and `adCanceled` for an ad left by a seek
- IMA's ad response (`adResponse`, with the number of ads when IMA knows it), and a failed IMA preroll request counts as a scheduled and requested preroll
- `playerPixelDensity()` and `adPlayheadTime()` for the core SDK

### Fixed
- An ad list that fails to load sends `requestFailed` with its URL, so every failed `adRequest` is closed
- A pre-roll whose ad list fails is one failed break (`adBreakStart`, `adError`, `adBreakEnd`), also when it fails before the player has its ad schedule. It was opened a second time as a played break, or showed as an `adPlay` with no `adError`
- A later break's ad failure is held until playback reaches the break, not reported at once in the middle of content. If the viewer leaves while content is stopped at that break, the failure is sent on `release()`, before the view ends
- A break's asset list loads before the break starts: `adRequest`, `adResponse`, then `adBreakStart`
- An ad's start (`adPlaying`, the impression) is sent once the ad is seen moving: Media3 calls an ad playing, and shows its first frame, before it plays
- An IMA ad's `adPlay` waits up to a second for IMA to describe that ad, so it carries the ad's VAST details. Only the IMA ad that is the one playing describes it
- Content resuming straight after a break sends `playing`; returning to the content's end after the postroll is not a stall or a play
- A player prepared again after an error or a stop sends `play` when it starts loading. A seek during playback carries on without `play`; after a seek made while paused it is the viewer's `play`
- A failed ad no longer sends `adEnded` or `adSkipped` after its `adError`, and ads already played are not requested again after a retry
- Seeked can be followed by `buffering` or `pause`, and the player pausing after `ended` is not a viewer pause
- The first rendition is reported even when the playlist declares no bitrate
- The source's MIME type comes from the media item or its URL (.m3u8, .mpd), not from the segments' container
- The content playhead is held at the content duration once content ends
- Request URLs come from the request's data spec, so a retry after a connection failure is not reported with an empty URL. A cancel is named for what was loading (`PlaylistLoadAborted`, `InitSegmentLoadAborted`, `FragLoadAborted`)
- Media3's repeat of a failed ad's error as a load of its own no longer sends a second `requestFailed`

### Changed
- `release()` reads the player's ad schedule, so release the SDK before the player
- `onAdsRequested` no longer sets the request ID to the ad tag

## [1.2.8]
### Upgrade
- Updates Core SDK version to 1.3.2
- Adds the Media3 IMA extension (`media3-exoplayer-ima` 1.8.0) as a dependency
- Builds with Gradle 9.7.1, Android Gradle Plugin 9.4.1 and Kotlin 2.3.21 (JDK 17 to 25)

### Added
- **Ad tracking**:
  - Google IMA ads: forward IMA events with `onImaAdEvent` and `onImaAdError`, and call `onAdsRequested` with the ad tag
  - HLS interstitials: register `hlsInterstitialsListener` on `HlsInterstitialsAdsLoader` to track asset-list requests, responses and failures
  - Ad breaks, ads and ad errors are read from the player, so ad time is kept out of content metrics
  - New `adDataDetails` parameter for the view's ad details from your ad server or VAST
- **Playback and rendition fields**: rendition name, dynamic range (SDR, PQ, HLG), audio codec and bitrate, program date time for live streams, subtitle and audio language, picture-in-picture, fullscreen, mute, volume, playback rate and looping
- **Request fields**: CMCD data from each request (when CMCD is enabled on the player) and the CDN edge PoP from response headers
- **Error classification**: new `errorClassifier` parameter to mark a playback error as a business rule (for example geo-blocking) or a technical fault
- New `controlsEnabled` and `autoPlay` parameters for apps that draw their own controls or start playback themselves

### Changed
- Restructures `FastPixBaseMedia3Player` into internal components for events, media, ads and network tracking. The public API is unchanged, so existing integrations keep working
- Adds unit tests for every component

## [1.2.7]
### Upgrade
- Updates Core SDK version to 1.3.1

## [1.2.6]
### Upgrade
- Updates Core SDK version to 1.3.0

## [1.2.5]
### Upgrade
- Version Upgrade to 1.2.9
- Updates Core SDK version to 1.2.9
- Adds unique player instance ID and enhanced logging for session tracking and release events
- Refines pulse event scheduling logic across player states (play, seeked, buffering)
- Optimizes event dispatching by adjusting pulse event triggers for improved session monitoring

## [1.2.4]
### Changes
- Version Upgrade to 1.2.4
- Updates Core SDK version to 1.2.7
- Refactors SDK initialization to use `FastPixAnalytics` singleton
- Adds unique player instance ID and enhanced logging for session tracking
- Improves lifecycle management with better null safety and coroutine cancellation
- Updates event dispatching logic to check initialization state and include session details in logs

## [1.2.3]
### Fix
- **Sdk Upgrade**:
- Sdk Version Update
- Bug Fixes
- Upgraded Core SDK version to 1.2.6

## [1.2.2]
### Fix
- **Sdk Version Upgrade**:
- Sdk Version Update

## [1.2.1]
### Fix
- **Major Bug Fixes**:
- Major Bug Fixes
- Adds Missing Fields

## [1.2.0]
### Improved
- **Major Code Optimization and Refactoring**:
- Version Compatibility Update
- Code Refactoring
- Library Upgrade

## [1.1.0]
### Changed
- **Major Code Optimization and Refactoring**:
- Comprehensive code refactoring for improved maintainability and performance.
- Optimized internal components and dependencies for better efficiency.
- Enhanced code structure and organization across the SDK.
- Improved overall stability and reduced technical debt.

## [1.0.1]
### Added
- **Code Update**:
  - Variable types are improved. 
  - Bugs are fixed. 
  - Events work better now. 
    
## [1.0.0]
### Added
- **Integration with Media3 ExoPlayer**:
    - Enabled video performance tracking using FastPix Data SDK, supporting Media3 ExoPlayer streams with user engagement metrics, playback quality monitoring, and real-time diagnostics.
    - Provides robust error management and reporting capabilities for seamless Media3 ExoPlayer video performance tracking.
    - Allows customizable behavior, including options to disable data collection, respect Do Not Track settings, and configure advanced error tracking with automatic error handling.
    - Includes support for custom metadata, enabling users to pass optional fields such as video_id, video_title, video_duration, and more.
    - Introduced event tracking for onPlayerStateChanged and onTracksChanged to handle seamless metadata updates during playback transitions.