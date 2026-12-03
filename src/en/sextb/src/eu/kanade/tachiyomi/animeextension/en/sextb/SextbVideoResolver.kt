package eu.kanade.tachiyomi.animeextension.en.sextb

import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.lib.jsunpacker.JsUnpacker
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parseAs
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.Response
import okio.ByteString.Companion.decodeBase64
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

internal enum class SextbVideoProvider {
    F4,
    DOOD,
    MIXDROP,
    STREAMTAPE,
    STREAMWISH,
    FILELIONS,
    DIRECT,
    UNSUPPORTED,
}

internal class SextbVideoResolver(
    private val client: OkHttpClient,
    private val baseUrl: String,
    private val sourceHeaders: Headers,
    private val json: Json = jsonInstance,
    private val getResponse: suspend (String, Headers) -> Response = { url, requestHeaders ->
        client.get(url, requestHeaders, cacheControl = NO_VIDEO_CACHE)
    },
    private val postResponse: suspend (String, Headers, RequestBody) -> Response = { url, requestHeaders, body ->
        client.post(url, requestHeaders, body)
    },
    private val parseDocument: (Response) -> Document = { it.asJsoup() },
    private val extractStreamWishVideos: (suspend (String, String, Headers) -> List<Video>)? = null,
    private val extractFileLionsPlaylist: ((String, String, Headers, String) -> List<Video>)? = null,
) {
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val providerClient by lazy { client.newBuilder().callTimeout(20, TimeUnit.SECONDS).build() }
    private val playerTokens = mutableMapOf<String, PlayerTokens>()
    private val playerTokenMutex = Mutex()

    suspend fun fetch(hoster: Hoster): List<Video> {
        val parts = hoster.internalData.split("|", limit = 2)
        if (parts.size != 2) return emptyList()

        val decrypted = fetchPlayerMarkup(hoster, parts[0], parts[1])
        val player = Jsoup.parseBodyFragment(decrypted, baseUrl)
        val videoHeaders = sourceHeaders.newBuilder()
            .set("Referer", hoster.hosterUrl)
            .build()
        val videos = buildList {
            for (element in player.select("iframe[src], video[src], source[src]")) {
                val rawUrl = element.attr("src").takeIf { it.isNotEmpty() } ?: continue
                val url = element.absUrl("src").takeIf { it.isNotEmpty() } ?: rawUrl
                val provider = if (url.isDirectStreamUrl()) {
                    SextbVideoProvider.DIRECT
                } else {
                    providerFor(hoster.hosterName, url.toHttpUrlOrNull()?.host)
                }
                addAll(
                    when (provider) {
                        SextbVideoProvider.F4,
                        SextbVideoProvider.MIXDROP,
                        SextbVideoProvider.STREAMWISH,
                        SextbVideoProvider.FILELIONS,
                        -> resolveDeferredVideos(
                            pendingVideo(url, hoster, provider, videoHeaders),
                        )

                        SextbVideoProvider.DOOD ->
                            doodExtractor.videosFromUrl(url, quality = hoster.hosterName)
                        SextbVideoProvider.STREAMTAPE ->
                            streamTapeExtractor.videosFromUrl(url, quality = hoster.hosterName)
                        SextbVideoProvider.DIRECT ->
                            listOf(
                                Video(
                                    videoUrl = url,
                                    videoTitle = hoster.hosterName,
                                    headers = videoHeaders,
                                    initialized = true,
                                ),
                            )
                        SextbVideoProvider.UNSUPPORTED -> emptyList()
                    },
                )
            }
        }

        if (videos.isEmpty()) throw IOException("No playable stream found for ${hoster.hosterName}")
        return videos.distinctBy { it.videoUrl }
    }

    suspend fun resolve(video: Video): Video? {
        if (!video.internalData.startsWith(LAZY_VIDEO_PREFIX)) return video

        return resolveDeferredVideos(video).firstOrNull()
    }

    private suspend fun resolveDeferredVideos(video: Video): List<Video> {
        val parts = video.internalData.removePrefix(LAZY_VIDEO_PREFIX).split("|", limit = 4)
        if (parts.size != 4) throw IOException("Invalid deferred video data")
        val provider = runCatching { SextbVideoProvider.valueOf(parts[0]) }
            .getOrElse { throw IOException("Unknown deferred video provider", it) }
        val referer = parts[1]
        val embedUrl = parts[2]
        val title = parts[3]
        val videoHeaders = sourceHeaders.newBuilder()
            .set("Referer", referer)
            .build()

        val videos = try {
            withTimeout(PROVIDER_RESOLUTION_TIMEOUT) {
                when (provider) {
                    SextbVideoProvider.F4 -> listOf(resolveF4Video(embedUrl, title, videoHeaders))
                    SextbVideoProvider.MIXDROP -> resolveMixDropVideo(embedUrl, title)
                    SextbVideoProvider.STREAMWISH -> resolveStreamWishVideos(embedUrl, title, videoHeaders)
                    SextbVideoProvider.FILELIONS -> resolveFileLionsVideos(embedUrl, title, videoHeaders)
                    else -> throw IOException("Unsupported deferred video provider: $provider")
                }
            }
        } catch (error: TimeoutCancellationException) {
            throw IOException("Timed out resolving $title", error)
        }
        if (videos.isEmpty()) throw IOException("No playable stream found for $title")
        return videos.mapIndexed { index, resolved ->
            resolved.copy(
                preferred = video.preferred && index == 0,
                initialized = true,
            )
        }
    }

    private suspend fun resolveStreamWishVideos(embedUrl: String, title: String, videoHeaders: Headers): List<Video> = extractStreamWishVideos?.invoke(embedUrl, title, videoHeaders)
        ?: StreamWishExtractor(providerClient, videoHeaders).videosFromUrl(embedUrl, prefix = title)

    private suspend fun resolveFileLionsVideos(
        embedUrl: String,
        title: String,
        videoHeaders: Headers,
    ): List<Video> {
        val (script, pageUrl) = getResponse(embedUrl, videoHeaders).use { response ->
            val playerScript = parseDocument(response)
                .selectFirst("script:containsData(m3u8)")
                ?.data()
                ?: throw IOException("FileLions player script not found")
            playerScript to response.request.url
        }
        val unpacked = (JsUnpacker.unpackAndCombine(script) ?: script).replace("\\/", "/")
        val playbackReferer = pageUrl.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
            .toString()
        val links = FILELIONS_LINKS_REGEX.find(unpacked)
        if (links != null && FILELIONS_HLS4_SOURCE_REGEX.containsMatchIn(unpacked)) {
            val hls4 = json.decodeFromString<FileLionsPlayerLinks>(links.groupValues[1]).hls4
            if (!hls4.isNullOrEmpty()) {
                val playlistUrl = pageUrl.resolve(hls4)?.toString()
                    ?: throw IOException("Invalid FileLions playlist URL")
                return extractFileLionsPlaylist?.invoke(playlistUrl, title, videoHeaders, playbackReferer)
                    ?: PlaylistUtils(providerClient, videoHeaders).extractFromHls(
                        playlistUrl = playlistUrl,
                        referer = playbackReferer,
                        videoNameGen = { "$title - $it" },
                    )
            }
        }
        val playlistUrl = FILELIONS_M3U8_REGEX.find(unpacked)?.value
            ?: FILELIONS_RELATIVE_M3U8_REGEX.find(unpacked)?.groupValues?.get(1)
                ?.let(pageUrl::resolve)
                ?.toString()
            ?: throw IOException("FileLions player script contained no HLS playlist")

        return listOf(
            Video(
                videoUrl = playlistUrl,
                videoTitle = title,
                headers = videoHeaders.newBuilder()
                    .set("Referer", playbackReferer)
                    .build(),
            ),
        )
    }

    private suspend fun resolveMixDropVideo(embedUrl: String, title: String): List<Video> {
        val mixDropHeaders = sourceHeaders.newBuilder()
            .set("Referer", MIXDROP_REFERER)
            .set("User-Agent", MIXDROP_USER_AGENT)
            .build()
        val (unpacked, pageUrl) = getResponse(embedUrl, mixDropHeaders).use { response ->
            val script = parseDocument(response)
                .selectFirst("script:containsData(eval):containsData(MDCore)")
                ?.data()
                ?: throw IOException("MixDrop player script not found")
            (
                JsUnpacker.unpackAndCombine(script)
                    ?: throw IOException("MixDrop player script could not be unpacked")
                ) to response.request.url
        }
        val rawStreamUrl = MIXDROP_STREAM_REGEX.find(unpacked)?.groupValues?.get(1)
            ?: throw IOException("MixDrop player script contained no stream URL")
        val streamUrl = when {
            rawStreamUrl.startsWith("//") -> "https:$rawStreamUrl"
            rawStreamUrl.startsWith("http://") || rawStreamUrl.startsWith("https://") -> rawStreamUrl
            else -> pageUrl.resolve(rawStreamUrl)?.toString()
                ?: throw IOException("Invalid MixDrop stream URL")
        }
        if (streamUrl.toHttpUrlOrNull() == null) throw IOException("Invalid MixDrop stream URL")

        val subtitles = MIXDROP_SUBTITLE_REGEX.find(unpacked)?.groupValues?.get(1)
            ?.takeIf(String::isNotBlank)
            ?.let { listOf(Track(URLDecoder.decode(it, Charsets.UTF_8.name()), "sub")) }
            .orEmpty()

        return listOf(
            Video(
                videoUrl = streamUrl,
                videoTitle = title,
                headers = mixDropHeaders,
                subtitleTracks = subtitles,
            ),
        )
    }

    private fun pendingVideo(
        embedUrl: String,
        hoster: Hoster,
        provider: SextbVideoProvider,
        videoHeaders: Headers,
    ) = Video(
        videoTitle = hoster.hosterName,
        headers = videoHeaders,
        internalData = "$LAZY_VIDEO_PREFIX${provider.name}|${hoster.hosterUrl}|$embedUrl|${hoster.hosterName}",
        preferred = true,
        initialized = false,
    )

    private suspend fun fetchPlayerMarkup(hoster: Hoster, filmId: String, episodeId: String): String {
        playerTokenMutex.lock()
        try {
            val tokens = playerTokens[hoster.hosterUrl] ?: run {
                val embedHtml = getResponse(hoster.hosterUrl, sourceHeaders).use { it.body.string() }
                val tokenMatch = PLAYER_TOKEN_REGEX.find(embedHtml)
                    ?: throw IOException("Could not find player tokens")
                val (pt, pk) = tokenMatch.destructured
                PlayerTokens(pt, pk).also { playerTokens[hoster.hosterUrl] = it }
            }
            val responsePk = tokens.pk

            val body = FormBody.Builder()
                .add("episode", episodeId)
                .add("filmId", filmId)
                .add("pt", tokens.pt)
                .add("ts", "")
                .build()
            val playerHeaders = sourceHeaders.newBuilder()
                .set("Referer", hoster.hosterUrl)
                .set("X-Requested-With", "XMLHttpRequest")
                .build()

            val playerResponse = postResponse("$baseUrl/ajax/player", playerHeaders, body)
            val playerJson = playerResponse.parseAs<JsonObject>(json)
            val nextPt = playerJson["next_pt"]?.jsonPrimitive?.contentOrNull
            val nextPk = playerJson["next_pk"]?.jsonPrimitive?.contentOrNull
            if (!nextPt.isNullOrEmpty() && !nextPk.isNullOrEmpty()) {
                tokens.advance(nextPt, nextPk)
            }
            if (playerJson["code"]?.jsonPrimitive?.content == "E_HUMAN") {
                throw IOException("The server requires a Cloudflare Turnstile verification")
            }
            val playerError = playerJson["error"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotEmpty() && it != "false" }
            if (playerError != null) {
                val message = if (playerJson["code"]?.jsonPrimitive?.content == "E_RATE") {
                    "SEXTb is rate-limiting video requests; wait a few minutes and try again"
                } else {
                    "SEXTb could not load this video: $playerError"
                }
                throw IOException(message)
            }
            val encoded = playerJson["player_enc"]?.jsonPrimitive?.content
                ?: throw IOException("No player data returned")

            return xorDecrypt(encoded, responsePk)
        } finally {
            playerTokenMutex.unlock()
        }
    }

    private suspend fun resolveF4Video(
        embedUrl: String,
        title: String,
        videoHeaders: Headers,
    ): Video {
        val (document, pageUrl) = getResponse(embedUrl, videoHeaders).use { response ->
            parseDocument(response) to response.request.url
        }
        val apiElement = document.selectFirst("[data-api]")
            ?: throw IOException("F4 player API URL not found")
        val apiUrl = pageUrl.resolve(apiElement.attr("data-api"))
            ?: throw IOException("Invalid F4 player API URL")
        val apiHeaders = sourceHeaders.newBuilder()
            .set("Referer", pageUrl.toString())
            .set("Origin", pageUrl.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().trimEnd('/'))
            .build()
        val resolvedUrl = apiUrl.newBuilder()
            .addQueryParameter("ab", "0")
            .addQueryParameter("sb", "1")
            .addQueryParameter("r", pageUrl.toString())
            .build()

        val response = getResponse(resolvedUrl.toString(), apiHeaders).parseAs<JsonObject>(json)
        val mediaType = response["type"]?.jsonPrimitive?.contentOrNull
        val streamUrl = response["src"]?.jsonPrimitive?.content
            ?: response["url"]?.jsonPrimitive?.content
            ?: throw IOException("F4 player API returned no stream URL")
        val absoluteStreamUrl = if (streamUrl.startsWith("http://") || streamUrl.startsWith("https://")) {
            streamUrl
        } else {
            resolvedUrl.resolve(streamUrl)?.toString()
                ?: throw IOException("Invalid F4 stream URL")
        }

        return Video(
            videoUrl = absoluteStreamUrl,
            videoTitle = title,
            headers = apiHeaders,
            mpvArgs = if (mediaType.equals("hls", ignoreCase = true)) {
                listOf("demuxer-lavf-format" to "hls")
            } else {
                emptyList()
            },
        )
    }

    private fun xorDecrypt(encoded: String, key: String): String {
        val bytes = encoded.filterNot { it.isWhitespace() }
            .decodeBase64()
            ?.toByteArray()
            ?: throw IOException("Invalid Base64 player data")
        if (key.isEmpty()) return bytes.toString(Charsets.UTF_8)

        val keyBytes = key.toByteArray(Charsets.UTF_8)
        val output = ByteArray(bytes.size) { index ->
            (bytes[index].toInt() xor keyBytes[index % keyBytes.size].toInt()).toByte()
        }
        return output.toString(Charsets.UTF_8)
    }

    companion object {
        private val NO_VIDEO_CACHE = CacheControl.Builder()
            .noCache()
            .noStore()
            .build()
        private const val LAZY_VIDEO_PREFIX = "sextb-lazy:"
        private const val MIXDROP_REFERER = "https://mixdrop.co/"
        private const val MIXDROP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Safari/537.36"
        private val PROVIDER_RESOLUTION_TIMEOUT = 30.seconds

        private val PLAYER_TOKEN_REGEX = Regex("""var\s+pt\s*=\s*"([^"]+)"\s*,\s*pk\s*=\s*"([^"]+)"""")
        private val MIXDROP_STREAM_REGEX = Regex("""(?:Core|MDCore)\.(?:wurl|v2)\s*=\s*["']([^"']+)["']""")
        private val MIXDROP_SUBTITLE_REGEX = Regex("""(?:Core|MDCore)\.remotesub\s*=\s*["']([^"']+)["']""")
        private val FILELIONS_M3U8_REGEX = Regex("""https?://[^"'\\\s<>]+\.m3u8[^"'\\\s<>]*""", RegexOption.IGNORE_CASE)
        private val FILELIONS_RELATIVE_M3U8_REGEX =
            Regex("""["'](/[^"'\\\s<>]+\.m3u8[^"'\\\s<>]*)["']""", RegexOption.IGNORE_CASE)
        private val FILELIONS_LINKS_REGEX = Regex("""\bvar\s+links\s*=\s*(\{[^}]*})""")
        private val FILELIONS_HLS4_SOURCE_REGEX = Regex("""\bfile\s*:\s*links\.hls4\b""")
        private val DIRECT_STREAM_EXTENSIONS = setOf(".m3u8", ".mp4", ".mpd", ".m4v", ".webm")

        private data class PlayerTokens(
            var pt: String,
            var pk: String,
        ) {
            fun advance(nextPt: String, nextPk: String) {
                pt = nextPt
                pk = nextPk
            }
        }

        @Serializable
        private class FileLionsPlayerLinks(val hls4: String? = null)

        fun providerFor(hosterName: String, host: String?): SextbVideoProvider = when {
            hosterName == "F4" || host.isF4Host() -> SextbVideoProvider.F4
            hosterName == "DoodStream" || host.orEmpty().contains("dood") -> SextbVideoProvider.DOOD
            hosterName == "MD" || hosterName == "MixDrop" || host.orEmpty().contains("mixdrop") ->
                SextbVideoProvider.MIXDROP
            hosterName == "StreamTape" || host.orEmpty().contains("streamtape") -> SextbVideoProvider.STREAMTAPE
            hosterName == "FileLions" || host.orEmpty().contains("lion") -> SextbVideoProvider.FILELIONS
            hosterName == "StreamWish" || host.orEmpty().contains("wish") ->
                SextbVideoProvider.STREAMWISH
            host == null -> SextbVideoProvider.UNSUPPORTED
            else -> SextbVideoProvider.DIRECT
        }

        private fun String?.isF4Host(): Boolean = this == "f4scdn.com" ||
            this == "f4splay.vip" ||
            this == "f4s.top" ||
            this?.endsWith(".f4s.top") == true

        private fun String.isDirectStreamUrl(): Boolean {
            val path = toHttpUrlOrNull()?.encodedPath ?: return false
            return DIRECT_STREAM_EXTENSIONS.any { path.endsWith(it, ignoreCase = true) }
        }
    }
}
