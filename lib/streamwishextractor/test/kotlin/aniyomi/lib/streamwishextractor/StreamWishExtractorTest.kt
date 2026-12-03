package aniyomi.lib.streamwishextractor

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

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

    @Test
    fun usesThePackedPlayersSelectedRelativePlaylistInsteadOfTheFirstAbsoluteUrl() {
        val packedScript = """eval(function(p,a,c,k,e,r){return p}('0;1:{2:3.4||3.5||3.6}',10,7,'var links={"hls2":"https://cdn.example/broken.m3u8","hls3":"https://cdn.example/fallback.txt","hls4":"/stream/master.m3u8?token=example"}|sources|file|links|hls4|hls3|hls2'.split('|')))"""
        val playerScript = requireNotNull(StreamWishExtractor.extractPlayerScript(listOf(packedScript)))

        assertEquals(
            "https://effective.example/stream/master.m3u8?token=example",
            StreamWishExtractor.extractPlaylistUrls(playerScript, "https://effective.example/e/id".toHttpUrl()).first(),
        )
    }

    @Test
    fun prefersTheLegacyAbsolutePlaylistWhenHls4IsMissing() {
        val script = """var links={"hls2":"https://cdn.example/last.m3u8","hls3":"/fallback.txt","hls4":""};sources:[{file:links.hls4||links.hls3||links.hls2}]"""

        assertEquals(
            listOf("https://cdn.example/last.m3u8", "https://effective.example/fallback.txt"),
            StreamWishExtractor.extractPlaylistUrls(script, "https://effective.example/e/id".toHttpUrl()),
        )
    }

    @Test
    fun normalizesLegacyHostnameBeforeComparingPlaylistUrls() {
        val script = """var links={"hls2":"https://CDN.Example/legacy.m3u8","hls3":"https://other.example/blocked.txt"};sources:[{file:links.hls4||links.hls3||links.hls2}]"""

        assertEquals(
            listOf("https://cdn.example/legacy.m3u8", "https://other.example/blocked.txt"),
            StreamWishExtractor.extractPlaylistUrls(script, "https://effective.example/e/id".toHttpUrl()),
        )
    }

    @Test
    fun recognizesAPlayerWithOnlyARelativePlaylist() {
        val script = """var links={"hls4":"/stream/master.txt"};sources:[{file:links.hls4||links.hls3||links.hls2}]"""

        assertEquals(script, StreamWishExtractor.extractPlayerScript(listOf(script)))
        assertEquals(
            "https://effective.example/stream/master.txt",
            StreamWishExtractor.extractPlaylistUrls(script, "https://effective.example/e/id".toHttpUrl()).first(),
        )
    }

    @Test
    fun keepsGenericAbsolutePlaylistExtraction() {
        val script = """player.setup({file:"//cdn.example/master.m3u8?token=example"})"""

        assertEquals(
            "https://cdn.example/master.m3u8?token=example",
            StreamWishExtractor.extractPlaylistUrls(script, "https://effective.example/e/id".toHttpUrl()).single(),
        )
    }

    @Test
    fun triesTheAlternativePlaylistWhenTheLegacyPlaylistReturns403() {
        val script = """var links={"hls2":"https://cdn.example/working.m3u8","hls3":"https://other.example/blocked.txt"};sources:[{file:links.hls4||links.hls3||links.hls2}]"""
        val urls = StreamWishExtractor.extractPlaylistUrls(script, "https://effective.example/e/id".toHttpUrl())
        val attempted = mutableListOf<String>()

        val result = StreamWishExtractor.firstSuccessfulPlaylist(urls) { url ->
            attempted += url
            if (url.contains("working")) throw IOException("HTTP 403")
            "video"
        }

        assertEquals("video", result)
        assertEquals(listOf("https://cdn.example/working.m3u8", "https://other.example/blocked.txt"), attempted)
    }

    @Test
    fun preservesFailuresWhenEveryPlaylistFails() {
        val urls = listOf("first", "second")
        val failure = org.junit.Assert.assertThrows(IOException::class.java) {
            StreamWishExtractor.firstSuccessfulPlaylist(urls) { throw IOException(it) }
        }

        assertEquals("second", failure.message)
        assertEquals("first", failure.suppressed.single().message)
    }
}
