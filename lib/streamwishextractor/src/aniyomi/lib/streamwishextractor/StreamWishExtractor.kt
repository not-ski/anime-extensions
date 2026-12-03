package aniyomi.lib.streamwishextractor

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.lib.jsunpacker.JsUnpacker
import keiyoushi.lib.synchrony.Deobfuscator
import keiyoushi.utils.UrlUtils
import keiyoushi.utils.bodyString
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import java.io.IOException

class StreamWishExtractor(private val client: OkHttpClient, private val headers: Headers) {
    private val dmcaServersRegex = """dmca\s*=\s*\[(.*?)]""".toRegex(RegexOption.DOT_MATCHES_ALL)
    private val mainServersRegex = """main\s*=\s*\[(.*?)]""".toRegex(RegexOption.DOT_MATCHES_ALL)
    private val rulesServersRegex = """rules\s*=\s*\[(.*?)]""".toRegex(RegexOption.DOT_MATCHES_ALL)

    suspend fun videosFromUrl(url: String, prefix: String) = videosFromUrl(url) { "$prefix - $it" }

    suspend fun videosFromUrl(url: String, videoNameGen: (String) -> String = { quality -> "StreamWish - $quality" }): List<Video> {
        val embedUrl = getEmbedUrl(url).toHttpUrl()
        val id = getEmbedId(url)
        val isAbsoluteId = id.startsWith("https://") || id.startsWith("http://")
        var lastFailure: Exception? = null

        for (fullUrl in candidateUrls(url)) {
            try {
                val response = client.newCall(GET(fullUrl, headers)).await()
                if (!response.isSuccessful) {
                    val error = IOException("StreamWish embed returned HTTP ${response.code}")
                    lastFailure?.let(error::addSuppressed)
                    lastFailure = error
                    response.close()
                    continue
                }

                var pageUrl = response.request.url
                val responseContentType = response.body.contentType()?.toString().orEmpty()
                val responseHeaders = headersForEmbed(headers, fullUrl)
                if (isHlsResponse(pageUrl, responseContentType)) {
                    response.close()
                    val playlistUtils = PlaylistUtils(client, responseHeaders)
                    return playlistUtils.extractFromHls(
                        playlistUrl = pageUrl.toString(),
                        referer = refererForEmbed(fullUrl),
                        videoNameGen = videoNameGen,
                    )
                }
                if (isDirectMediaResponse(pageUrl, responseContentType, fullUrl.toHttpUrl())) {
                    response.close()
                    return listOf(
                        Video(
                            videoUrl = pageUrl.toString(),
                            videoTitle = videoNameGen("Video"),
                            headers = responseHeaders,
                            initialized = true,
                        ),
                    )
                }

                var pageHeaders = headersForEmbed(headers, pageUrl.toString())
                val body = response.bodyString()
                if (body.isBlank()) continue
                var doc = Jsoup.parse(body, pageUrl.toString())

                val scriptElement = doc.selectFirst("body > script[src*=/main.js]")
                if (scriptElement != null) {
                    val scriptUrl = scriptElement.absUrl("src")
                    val scriptContent = client.newCall(GET(scriptUrl, pageHeaders)).awaitSuccess().bodyString()

                    val deobfuscatedScript = Deobfuscator.deobfuscateScript(scriptContent)
                        ?: throw IOException("Could not decode StreamWish redirect script")

                    val dmcaServers = extractServerList(dmcaServersRegex, deobfuscatedScript)

                    val mainServers = extractServerList(mainServersRegex, deobfuscatedScript)

                    val rulesServers = extractServerList(rulesServersRegex, deobfuscatedScript)

                    val destination = serversForHost(
                        pageUrl.host,
                        rulesServers,
                        mainServers,
                        dmcaServers,
                    ).randomOrNull() ?: throw IOException("No StreamWish redirect server found")

                    val redirectedUrl = embedUrl.newBuilder()
                        .host(destination)
                        .build()
                        .toString()

                    val redirectedPageUrl = getEmbedUrl(redirectedUrl)
                    val redirectedResponse = client.newCall(
                        GET(redirectedPageUrl, headersForEmbed(headers, redirectedPageUrl)),
                    ).awaitSuccess()
                    doc = redirectedResponse.useAsJsoup()
                    pageUrl = redirectedResponse.request.url
                    pageHeaders = headersForEmbed(headers, pageUrl.toString())
                }

                val scriptBody = extractPlayerScript(doc.select("script").map { it.data() })
                val masterUrls = scriptBody?.let { extractPlaylistUrls(it, pageUrl) }.orEmpty()

                if (scriptBody != null && masterUrls.isNotEmpty()) {
                    val subtitleList = extractSubtitles(scriptBody)
                    val playlistUtils = PlaylistUtils(client, pageHeaders)

                    return firstSuccessfulPlaylist(masterUrls) { masterUrl ->
                        playlistUtils.extractFromHls(
                            playlistUrl = masterUrl,
                            referer = refererForEmbed(pageUrl.toString()),
                            videoNameGen = videoNameGen,
                            subtitleList = playlistUtils.fixSubtitles(subtitleList),
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                lastFailure?.let(error::addSuppressed)
                lastFailure = error
                if (isAbsoluteId) break
            }
        }

        lastFailure?.let { throw IOException("Failed to load StreamWish: ${it.message}", it) }
        return emptyList()
    }

    private fun extractServerList(regex: Regex, script: String): List<String> = regex.find(script)?.groupValues?.get(1)
        ?.split(",")
        ?.map { it.trim().removeSurrounding("\"").removeSurrounding("'") }
        ?.filter { it.isNotEmpty() }
        ?: emptyList()

    private fun extractSubtitles(script: String): List<Track> = try {
        val subtitleStr = script
            .substringAfter("tracks")
            .substringAfter("[")
            .substringBefore("]")
        val fixedSubtitleStr = FIX_TRACKS_REGEX.replace(subtitleStr) { match ->
            "\"${match.value}\""
        }

        json.decodeFromString<List<TrackDto>>("[$fixedSubtitleStr]")
            .filter { it.kind.equals("captions", true) }
            .map { Track(it.file, it.label ?: "") }
    } catch (_: SerializationException) {
        emptyList()
    }

    @Serializable
    private data class TrackDto(val file: String, val kind: String, val label: String? = null)

    @Serializable
    private class PlayerLinks(
        val hls2: String? = null,
        val hls3: String? = null,
        val hls4: String? = null,
    )

    companion object {
        private val json = Json {
            isLenient = true
            ignoreUnknownKeys = true
        }
        private val M3U8_REGEX by lazy {
            Regex("""(?:https?:)?//[^"'\\\s<>]+?\.m3u8(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
        }
        private val PLAYER_LINKS_REGEX by lazy { Regex("""\bvar\s+links\s*=\s*(\{[^}]*})""") }
        private val PLAYER_SOURCE_REGEX by lazy {
            Regex("""\bfile\s*:\s*links\.hls[234](?:\s*\|\|\s*links\.hls[234])*""")
        }
        private val PLAYER_LINK_REFERENCE_REGEX by lazy { Regex("""links\.(hls[234])""") }
        private val FIX_TRACKS_REGEX by lazy { Regex("""(?<!")(file|kind|label)(?!")""") }
        private val DOMAINS = listOf(
            "streamwish.com",
            "niramirus.com",
            "medixiru.com",
            "streamwish.to",
            "audinifer.com",
        )
        private val DIRECT_MEDIA_EXTENSIONS = setOf(".mp4", ".m4v", ".webm", ".mpd")

        internal fun candidateUrls(url: String): List<String> {
            val embedUrl = getEmbedUrl(url).toHttpUrl()
            val id = getEmbedId(url)

            if (id.startsWith("https://") || id.startsWith("http://")) return listOf(id)

            return listOf(embedUrl.toString()) + DOMAINS.filterNot { it == embedUrl.host }
                .mapNotNull { domain -> UrlUtils.fixUrl(id, "https://$domain") }
        }

        internal fun headersForEmbed(headers: Headers, url: String): Headers {
            val referer = refererForEmbed(url)
            val origin = referer.trimEnd('/')
            return headers.newBuilder().apply {
                if (headers["Origin"] != null) set("Origin", origin)
                if (headers["Referer"] != null) set("Referer", referer)
            }.build()
        }

        internal fun refererForEmbed(url: String): String = url.toHttpUrl()
            .newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
            .toString()

        internal fun serversForHost(
            host: String,
            rulesServers: List<String>,
            mainServers: List<String>,
            dmcaServers: List<String>,
        ): List<String> = if (host in rulesServers) mainServers else dmcaServers

        internal fun isHlsResponse(url: okhttp3.HttpUrl, contentType: String): Boolean = url.encodedPath.endsWith(".m3u8", ignoreCase = true) ||
            contentType.contains("mpegurl", ignoreCase = true)

        internal fun isDirectMediaResponse(
            url: okhttp3.HttpUrl,
            contentType: String,
            originalUrl: okhttp3.HttpUrl,
        ): Boolean {
            val isKnownMediaUrl = DIRECT_MEDIA_EXTENSIONS.any { url.encodedPath.endsWith(it, ignoreCase = true) }
            val isMediaContentType = contentType.startsWith("video/", ignoreCase = true) ||
                contentType.contains("dash+xml", ignoreCase = true) ||
                (url != originalUrl && contentType.contains("application/octet-stream", ignoreCase = true))
            return isKnownMediaUrl || isMediaContentType
        }

        internal fun extractPlayerScript(scripts: List<String>): String? = scripts.firstNotNullOfOrNull { script ->
            if (script.isBlank()) return@firstNotNullOfOrNull null

            val unpacked = if (JsUnpacker.detect(script)) {
                JsUnpacker.unpackAndCombine(script) ?: script
            } else {
                script
            }
            unpacked.replace("\\/", "/")
                .takeIf {
                    M3U8_REGEX.containsMatchIn(it) ||
                        (PLAYER_LINKS_REGEX.containsMatchIn(it) && PLAYER_SOURCE_REGEX.containsMatchIn(it))
                }
        }

        internal fun extractPlaylistUrls(script: String, pageUrl: HttpUrl): List<String> {
            val declaration = PLAYER_LINKS_REGEX.find(script)
            val source = PLAYER_SOURCE_REGEX.find(script)
            if (declaration != null && source != null) {
                val links = json.decodeFromString<PlayerLinks>(declaration.groupValues[1])
                val urls = PLAYER_LINK_REFERENCE_REGEX.findAll(source.value)
                    .mapNotNull { match ->
                        when (match.groupValues[1]) {
                            "hls2" -> links.hls2
                            "hls3" -> links.hls3
                            "hls4" -> links.hls4
                            else -> null
                        }?.takeIf { it.isNotEmpty() }
                    }
                    .map { requireNotNull(pageUrl.resolve(it)) { "Invalid StreamWish playlist URL" }.toString() }
                    .distinct()
                    .toList()

                if (links.hls4.isNullOrEmpty()) {
                    val legacyUrl = M3U8_REGEX.find(script)?.value
                        ?.let { match -> if (match.startsWith("//")) "https:$match" else match }
                        ?.let(pageUrl::resolve)
                        ?.toString()
                    if (legacyUrl != null && legacyUrl in urls) return listOf(legacyUrl) + urls.filterNot { it == legacyUrl }
                }
                return urls
            }

            return listOfNotNull(
                M3U8_REGEX.find(script)?.value
                    ?.let { match -> if (match.startsWith("//")) "https:$match" else match },
            )
        }

        internal fun <T> firstSuccessfulPlaylist(urls: List<String>, fetch: (String) -> T): T {
            var failure: IOException? = null
            for (url in urls) {
                try {
                    return fetch(url)
                } catch (error: IOException) {
                    failure?.let(error::addSuppressed)
                    failure = error
                }
            }
            throw failure ?: IOException("No StreamWish playlists found")
        }

        private fun getEmbedUrl(url: String): String = if (url.contains("/f/")) {
            val videoId = url.substringAfter("/f/")
            "https://streamwish.com/$videoId"
        } else {
            url
        }

        private fun getEmbedId(url: String): String {
            val regex = Regex(""".*/[efd]/([a-zA-Z0-9]+)""")
            return regex.find(url)?.groupValues?.get(1) ?: url
        }
    }
}
