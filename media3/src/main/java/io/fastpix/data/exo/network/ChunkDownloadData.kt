package io.fastpix.data.exo.network

/** One rendition of the content's video track */
internal data class ChunkRendition(
    var bitrate: Long = 0,
    var width: Int = 0,
    var height: Int = 0,
    var codec: String? = null,
    var fps: Int = 0
)

/** One segment, manifest or init request, from its start to its completion, cancellation or failure */
internal data class ChunkDownloadData(
    var loadTaskId: Long = 0,
    /** When the load began: Media3 calls onLoadStarted as the download starts */
    var requestStart: Long = 0,
    /** When the response started arriving (its first byte), from RequestTiming; null without it */
    var requestResponseStart: Long? = null,
    var requestResponseEnd: Long = 0,
    var requestMediaStartTime: Long = 0,
    var requestMediaDuration: Long = 0,
    var requestVideoWidth: Int? = null,
    var requestVideoHeight: Int? = null,
    var requestUrl: String? = null,
    var requestType: String? = null,
    var requestHostName: String? = null,
    var requestBytesLoaded: Long = 0,
    var requestCurrentLevel: Int = 0,
    var requestLabeledBitrate: Int = 0,
    var requestError: String? = null,
    var requestErrorCode: Int = 0,
    var requestErrorText: String? = null,
    var requestCancel: String? = null,
    var requestId: String? = null,
    var requestResponseHeaders: Map<String, String>? = null,
    var requestRenditionLists: List<ChunkRendition>? = null
)
