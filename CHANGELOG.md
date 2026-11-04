# 

# Changelog

All notable changes to this project will be documented in this file.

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