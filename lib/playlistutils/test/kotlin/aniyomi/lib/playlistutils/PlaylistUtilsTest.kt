package aniyomi.lib.playlistutils

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class PlaylistUtilsTest {

    @Test
    fun rejectsAnUnsuccessfulHlsMasterPlaylistResponse() {
        val response = Response.Builder()
            .request(Request.Builder().url("https://cdn.example/master.m3u8").build())
            .protocol(Protocol.HTTP_1_1)
            .code(502)
            .message("Bad Gateway")
            .body("upstream failed".toResponseBody("text/plain".toMediaType()))
            .build()

        try {
            response.readSuccessfulHlsPlaylist()
            fail("Expected the failed playlist response to be rejected")
        } catch (error: IOException) {
            assertEquals("HLS playlist request failed with HTTP 502", error.message)
        } finally {
            response.close()
        }
    }

    @Test
    fun rejectsAnErrorPageReturnedWithHttp200() {
        val response = Response.Builder()
            .request(Request.Builder().url("https://cdn.example/master.m3u8").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("<html>Unavailable</html>".toResponseBody("text/html".toMediaType()))
            .build()

        try {
            response.readSuccessfulHlsPlaylist()
            fail("Expected the error page to be rejected")
        } catch (error: IOException) {
            assertEquals("HLS playlist response is not a valid playlist", error.message)
        } finally {
            response.close()
        }
    }

    @Test
    fun resolvesRelativeVariantsAgainstTheEffectivePlaylistUrl() {
        val body = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=100000,RESOLUTION=640x360
            ../video/720/index.m3u8
        """.trimIndent()
        val response = Response.Builder()
            .request(Request.Builder().url("https://cdn.example/redirected/master.m3u8").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
            .build()

        try {
            val playlist = response.readSuccessfulHlsPlaylist()
            val variant = parseHlsMasterPlaylist(playlist.url, playlist.body)?.single()

            assertEquals("https://cdn.example/video/720/index.m3u8", variant?.url)
        } finally {
            response.close()
        }
    }
}
