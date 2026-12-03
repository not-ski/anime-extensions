package aniyomi.lib.streamwishextractor

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamWishExtractorTest {

    @Test
    fun triesTheProvidedMirrorBeforeFallbackDomains() {
        val embedUrl = "https://vibuxer.com/e/wish-id"

        val candidateUrls = StreamWishExtractor.candidateUrls(embedUrl)

        assertEquals(embedUrl, candidateUrls.first())
        assertTrue(candidateUrls.drop(1).any { it.startsWith("https://streamwish.com/") })
    }

    @Test
    fun refreshesOriginAndRefererAfterRedirect() {
        val initialHeaders = Headers.headersOf(
            "Origin",
            "https://vibuxer.com",
            "Referer",
            "https://vibuxer.com/",
        )

        val redirectedHeaders = StreamWishExtractor.headersForEmbed(
            initialHeaders,
            "https://audinifer.com/e/wish-id",
        )

        assertEquals("https://audinifer.com", redirectedHeaders["Origin"])
        assertEquals("https://audinifer.com/", redirectedHeaders["Referer"])
    }

    @Test
    fun usesTheEffectiveEmbedHostAsPlaylistReferer() {
        assertEquals(
            "https://audinifer.com/",
            StreamWishExtractor.refererForEmbed("https://audinifer.com/e/wish-id?token=example"),
        )
    }

    @Test
    fun usesTheEffectiveHostToChooseTheRedirectServerList() {
        assertEquals(
            listOf("main.example"),
            StreamWishExtractor.serversForHost(
                host = "redirected.example",
                rulesServers = listOf("redirected.example"),
                mainServers = listOf("main.example"),
                dmcaServers = listOf("dmca.example"),
            ),
        )
    }

    @Test
    fun recognizesRedirectedDirectVideoResponses() {
        val originalUrl = "https://hglink.to/watch".toHttpUrl()
        val finalUrl = "https://cdn.example/stream".toHttpUrl()

        assertTrue(StreamWishExtractor.isDirectMediaResponse(finalUrl, "video/mp4", originalUrl))
    }

    @Test
    fun recognizesHlsResponsesWithRedirectedUrls() {
        val finalUrl = "https://cdn.example/stream".toHttpUrl()

        assertTrue(StreamWishExtractor.isHlsResponse(finalUrl, "application/vnd.apple.mpegurl"))
    }

    @Test
    fun findsPlaylistUrlAfterUnpackingInlinePlayerScript() {
        val packedScript =
            """eval(function(p,a,c,k,e,r){return p}('0',2,1,'https://cdn.example/master.m3u8'.split('|')))"""

        assertEquals(
            "https://cdn.example/master.m3u8",
            StreamWishExtractor.extractPlayerScript(listOf(packedScript)),
        )
    }
}
