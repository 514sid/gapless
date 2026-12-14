package io.screenly.labs.gapless.internal

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class AssetChecksTest {

    @ParameterizedTest
    @ValueSource(
        strings = [
            "video/mp4",
            "Video/MP4",
            "video/mp4; codecs=avc1",
            "application/x-mpegURL",
            "application/vnd.apple.mpegurl",
            "application/dash+xml",
            "application/vnd.ms-sstr+xml",
            "application/x-rtsp",
        ]
    )
    fun `video and stream types`(mimeType: String) {
        assertTrue(isVideoMimeType(mimeType))
    }

    @ParameterizedTest
    @ValueSource(strings = ["image/jpeg", "text/html", "audio/mpeg", "application/pdf", ""])
    fun `other types aren't video`(mimeType: String) {
        assertFalse(isVideoMimeType(mimeType))
    }
}
