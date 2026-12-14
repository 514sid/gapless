package io.screenly.labs.gapless.internal

private val STREAMING_MIMES = setOf(
    "application/x-mpegurl",
    "application/vnd.apple.mpegurl",
    "application/dash+xml",
    "application/vnd.ms-sstr+xml",
    "application/x-rtsp",
)

/**
 * Whether [mimeType] is a `video/` type or an HLS, DASH, SmoothStreaming or RTSP stream type.
 * Matching ignores case and parameters such as `; codecs=...`.
 */
internal fun isVideoMimeType(mimeType: String): Boolean {
    val base = mimeType.substringBefore(';').trim().lowercase()
    return base.startsWith("video/") || base in STREAMING_MIMES
}

/**
 * Checks request headers that [owner] (such as `Asset "intro"`) carries. A line break would let a
 * value add headers or a body of its own to the request.
 */
internal fun requireValidHeaders(owner: String, headers: Map<String, String>) {
    for ((name, value) in headers) {
        require(name.isNotBlank() && name.none { it.isWhitespace() || it == ':' }) {
            "$owner has an invalid request header name \"$name\""
        }
        require(value.none { it == '\r' || it == '\n' }) {
            "$owner request header \"$name\" has a line break in its value"
        }
    }
}
