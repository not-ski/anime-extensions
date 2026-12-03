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

    @Test
    fun usesThePackedPlayersSelectedRelativePlaylistInsteadOfTheFirstAbsoluteUrl() {
        val packedScript = """eval(function(p,a,c,k,e,r){return p}('0;1:{2:3.4||3.5||3.6}',10,7,'var links={"hls2":"https://cdn.example/broken.m3u8","hls3":"https://cdn.example/fallback.txt","hls4":"/stream/master.m3u8?token=example"}|sources|file|links|hls4|hls3|hls2'.split('|')))"""
        val playerScript = requireNotNull(StreamWishExtractor.extractPlayerScript(listOf(packedScript)))

        assertEquals(
            "https://effective.example/stream/master.m3u8?token=example",
            StreamWishExtractor.extractPlaylistUrl(playerScript, "https://effective.example/e/id".toHttpUrl()),
        )
    }

    @Test
    fun followsThePlayersFallbackOrderAndAcceptsRelativeTxtPlaylists() {
        val script = """var links={"hls2":"https://cdn.example/last.m3u8","hls3":"/fallback.txt","hls4":""};sources:[{file:links.hls4||links.hls3||links.hls2}]"""

        assertEquals(
            "https://effective.example/fallback.txt",
            StreamWishExtractor.extractPlaylistUrl(script, "https://effective.example/e/id".toHttpUrl()),
        )
    }

    @Test
    fun recognizesAPlayerWithOnlyARelativePlaylist() {
        val script = """var links={"hls4":"/stream/master.txt"};sources:[{file:links.hls4||links.hls3||links.hls2}]"""

        assertEquals(script, StreamWishExtractor.extractPlayerScript(listOf(script)))
        assertEquals(
            "https://effective.example/stream/master.txt",
            StreamWishExtractor.extractPlaylistUrl(script, "https://effective.example/e/id".toHttpUrl()),
        )
    }

    @Test
    fun keepsGenericAbsolutePlaylistExtraction() {
        val script = """player.setup({file:"//cdn.example/master.m3u8?token=example"})"""

        assertEquals(
            "https://cdn.example/master.m3u8?token=example",
            StreamWishExtractor.extractPlaylistUrl(script, "https://effective.example/e/id".toHttpUrl()),
        )
    }
}
