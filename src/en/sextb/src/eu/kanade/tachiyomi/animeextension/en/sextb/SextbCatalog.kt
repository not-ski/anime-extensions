package eu.kanade.tachiyomi.animeextension.en.sextb

import android.util.Log
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.network.get
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal data class SextbAnimeEntry(
    val url: String,
    val title: String,
    val thumbnailUrl: String?,
    val fallbackThumbnailUrl: String? = null,
)

internal data class SextbListing(
    val animes: List<SextbAnimeEntry>,
    val hasNextPage: Boolean,
)

internal data class SextbGenre(
    val name: String,
    val value: String,
)

internal enum class SextbCatalogCategory(val slug: String, val actressGenre: String?) {
    CENSORED("censored", null),
    UNCENSORED("uncensored", "reducing-mosaic"),
    SUBBED("subtitle", "english-subtitle"),
}

internal data class SextbAnimeDetails(
    val title: String,
    val thumbnailUrl: String?,
    val description: String?,
    val genre: String,
    val director: String?,
    val actresses: String?,
    val studio: String?,
    val label: String?,
    val series: String?,
    val quality: String?,
    val releaseDate: String?,
    val runtime: String?,
) {
    fun formattedDescription(): String = buildString {
        description?.takeIf { it.isNotBlank() }?.let(::append)

        val metadata = buildList {
            director?.let { add("Director: $it") }
            label?.let { add("Label: $it") }
            studio?.let { add("Studio: $it") }
            actresses?.let { add("Cast: $it") }
            if (genre.isNotEmpty()) add("Genres: $genre")
            series?.let { add("Series: $it") }
            quality?.let { add("Quality: $it") }
            releaseDate?.let { add("Release date: $it") }
            runtime?.let { add("Runtime: $it") }
        }

        if (metadata.isNotEmpty()) {
            if (isNotEmpty()) append("\n\n")
            append(metadata.joinToString("\n"))
        }
    }
}

internal val SEXTB_HOSTER_CACHE_CONTROL = CacheControl.Builder()
    .noCache()
    .noStore()
    .build()

internal object SextbCatalog {
    private val genreCountRegex = Regex("""\d[\d,]*$""")
    private val genreIdSuffixRegex = Regex("-[a-z0-9]{8}$")
    private val searchSlugRegex = Regex("[^a-z0-9]+")

    fun listingUrl(baseUrl: String, page: Int, sort: String): HttpUrl = filteredListingUrl(
        baseUrl,
        page,
        sort,
        emptyList(),
        "genre/uncensored",
    )

    fun latestUrl(baseUrl: String, page: Int): HttpUrl = baseUrl.toHttpUrl()
        .newBuilder()
        .addPathSegments("genre/uncensored")
        .addQueryParameter("sort", "release")
        .apply {
            if (page > 1) addQueryParameter("pg", page.toString())
        }
        .build()

    private fun filteredListingUrl(
        baseUrl: String,
        page: Int,
        sort: String,
        selectedGenres: List<String>,
        path: String,
    ): HttpUrl = baseUrl.toHttpUrl()
        .newBuilder()
        .addPathSegments(path)
        .addQueryParameter(
            "genre",
            selectedGenres.takeIf { it.isNotEmpty() }
                ?.joinToString(",", transform = ::genreQueryValue)
                ?: "all",
        )
        .addQueryParameter("studio", "all")
        .addQueryParameter("version", "all")
        .addQueryParameter("quality", "all")
        .addQueryParameter("year", "all")
        .addQueryParameter("sort", sort)
        .apply {
            if (page > 1) addQueryParameter("pg", page.toString())
        }
        .build()

    fun searchUrl(
        baseUrl: String,
        page: Int,
        query: String,
        selectedGenres: List<String>,
        actress: String?,
        category: SextbCatalogCategory?,
        sort: String,
    ): HttpUrl? {
        val actressSlug = actress.orEmpty().trim().lowercase()
            .replace(searchSlugRegex, "-")
            .trim('-')
        val searchSlug = query.trim().lowercase()
            .replace(searchSlugRegex, "-")
            .trim('-')

        if (actressSlug.isNotEmpty()) {
            val genres = (selectedGenres.map(::genreQueryValue) + listOfNotNull(category?.actressGenre)).distinct()
            return baseUrl.toHttpUrl().newBuilder()
                .addPathSegments("actress/$actressSlug")
                .apply {
                    if (page > 1) addQueryParameter("pg", page.toString())
                    addQueryParameter("studio", "all")
                    addQueryParameter("version", "all")
                    addQueryParameter("quality", "all")
                    addQueryParameter("year", "all")
                    if (genres.isNotEmpty()) {
                        addQueryParameter("genre", genres.joinToString(","))
                    }
                    addQueryParameter("sort", sort)
                }
                .build()
        }

        if (searchSlug.isEmpty()) {
            if (!query.isBlank() && selectedGenres.isEmpty()) return null

            val categoryPath = category?.let { "genre/${it.slug}" }
            val path = categoryPath ?: selectedGenres.firstOrNull()?.let { "genre/${genrePathValue(it)}" }
                ?: return null
            val remainingGenres = if (categoryPath == null) selectedGenres.drop(1) else selectedGenres

            return filteredListingUrl(baseUrl, page, sort, remainingGenres, path)
        }

        return baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegments("search/$searchSlug")
            if (page > 1) addPathSegment("pg-$page")
            if (selectedGenres.isNotEmpty()) {
                addQueryParameter("genre", selectedGenres.joinToString(",", transform = ::genreQueryValue))
            }
            addQueryParameter("sort", sort)
        }
            .build()
    }

    private fun genrePathValue(value: String): String = if (value == SextbCatalogCategory.SUBBED.actressGenre) {
        value
    } else {
        genreIdSuffixRegex.replace(value, "")
    }

    private fun genreQueryValue(value: String): String = when (value) {
        "uncensored-dc02d84q" -> "jav-uncensored"
        else -> genrePathValue(value)
    }

    fun parseListing(document: Document): SextbListing {
        val animes = document.select("div.tray-item.movie-card:not(.ad-card) > a[href]")
            .mapNotNull(::parseAnime)
            .distinctBy { it.url }

        val hasNextPage = document.select("a[rel=next], a.next, .page-nav .pagination a[href]")
            .any { link ->
                link.attr("rel").split(' ').any { it.equals("next", ignoreCase = true) } ||
                    link.hasClass("next") ||
                    link.text().trim().startsWith("next", ignoreCase = true)
            }

        return SextbListing(animes, hasNextPage)
    }

    fun parseGenres(document: Document, baseUrl: String): List<SextbGenre> = document
        .select("a[href^=/genre/]")
        .mapNotNull { element ->
            val path = baseUrl.toHttpUrl()
                .resolve(element.attr("href"))
                ?.pathSegments
                ?.takeIf { it.size == 2 && it.first() == "genre" }
                ?.lastOrNull()
                ?: return@mapNotNull null
            val title = element.attr("title")
            val name = if (title.startsWith("Genre ")) {
                title.removePrefix("Genre ")
            } else {
                element.text().replace(genreCountRegex, "").trim()
            }
            if (name.isEmpty()) return@mapNotNull null
            SextbGenre(name, path)
        }
        .distinctBy { it.value }
        .sortedBy { it.name.lowercase() }

    fun parseAnimeDetails(document: Document): SextbAnimeDetails {
        val title = document.selectFirst("meta[property=og:title]")?.attr("content")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("h1.film-info-title")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst(".e-code")?.text()
            ?: document.selectFirst(".tray-item-code")?.text()
            ?: throw IOException("Could not find title")

        fun detailsBlock(label: String): Element? = document.select("div.description")
            .firstOrNull { it.ownText().trimStart().startsWith("$label:", ignoreCase = true) }

        fun value(label: String): String? {
            val block = detailsBlock(label) ?: return null
            val strong = block.selectFirst("strong")?.text().orEmpty()
            val trailingText = block.ownText().substringAfter(':').trim()
            return listOf(strong, trailingText)
                .filter { it.isNotEmpty() }
                .joinToString(" ")
                .ifEmpty { null }
        }

        fun linkedValues(label: String, hrefPrefix: String): String? = detailsBlock(label)
            ?.select("a[href^=$hrefPrefix]")
            ?.eachText()
            ?.distinct()
            ?.joinToString()
            ?.ifEmpty { null }

        val seriesBlock = detailsBlock("Series")
        val seriesLink = seriesBlock?.selectFirst("a[href^=/series/]")
        val series = seriesLink?.selectFirst(".series-full")?.text()
            ?: seriesLink?.attr("title")?.removePrefix("Series ")?.takeIf { it.isNotEmpty() }
            ?: seriesLink?.text()?.takeIf { it.isNotEmpty() }

        return SextbAnimeDetails(
            title = title,
            thumbnailUrl = parseLandscapeThumbnail(document),
            description = document.selectFirst("meta[name=description]")?.attr("content")
                ?.takeIf { it.isNotEmpty() },
            genre = linkedValues("Genre(s)", "/genre/").orEmpty(),
            director = linkedValues("Director", "/director/"),
            actresses = linkedValues("Cast(s)", "/actress/"),
            studio = linkedValues("Studio", "/studio/"),
            label = linkedValues("Label", "/label/"),
            series = series,
            quality = value("Quality"),
            releaseDate = value("Release Date"),
            runtime = value("Runtimes"),
        )
    }

    fun parseLandscapeThumbnail(document: Document): String? = document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf(String::isNotEmpty)
        ?: document.selectFirst("img[data-src*=/thumb/]")?.absUrl("data-src")?.takeIf(String::isNotEmpty)
        ?: document.selectFirst("img[data-src*=/webp/poster/]")?.absUrl("data-src")
        ?: document.selectFirst("img.e-info img, img.poster")?.absUrl("src")

    fun episodeName(document: Document, animeTitle: String): String = document.selectFirst(".e-code")?.text()
        ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" ")
        ?: animeTitle

    fun parseHosters(document: Document, embedUrl: String): List<Hoster> {
        val player = document.selectFirst("#player") ?: return emptyList()
        val filmId = player.attr("data-film").takeIf { it.isNotEmpty() } ?: return emptyList()

        val buttons = document.select(".e-servers .btn-player[data-id]")
        val servers = buttons.mapNotNull { button ->
            val episodeId = button.attr("data-id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val name = when (button.text().trim().uppercase()) {
                "MD" -> "MixDrop"
                "SW" -> "StreamWish"
                "DD" -> "DoodStream"
                "FL" -> "FileLions"
                "ST" -> "StreamTape"
                else -> button.text().trim().uppercase().ifEmpty { "Server" }
            }
            Hoster(
                hosterUrl = embedUrl,
                hosterName = name,
                internalData = "$filmId|$episodeId",
            )
        }

        val defaultId = player.attr("data-episode")
        if (servers.isEmpty() && defaultId.isNotEmpty() && defaultId != "0") {
            return listOf(
                Hoster(
                    hosterUrl = embedUrl,
                    hosterName = "Server",
                    internalData = "$filmId|$defaultId",
                ),
            )
        }
        return servers
    }

    private fun parseAnime(element: Element): SextbAnimeEntry? {
        val href = element.attr("abs:href").takeIf { it.isNotEmpty() } ?: return null
        val landscapeThumbnail = element.parent()
            ?.selectFirst(".tray-item-trailer[data-poster]")
            ?.absUrl("data-poster")
            ?.takeIf(String::isNotEmpty)
        val posterThumbnail = element.selectFirst("img.tray-item-thumbnail")?.let {
            val lazySource = it.attr("data-src")
            (if (lazySource.isNotEmpty()) it.absUrl("data-src") else it.absUrl("src"))
                .takeIf(String::isNotEmpty)
        }
        val thumbnail = landscapeThumbnail ?: posterThumbnail?.let(::landscapePosterUrl)
        val title = element.selectFirst(".tray-item-title")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: element.attr("title").substringAfter(" - ").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val code = element.selectFirst(".tray-item-code")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
        val displayTitle = if (code != null && !title.startsWith(code, ignoreCase = true)) {
            "$code $title"
        } else {
            title
        }

        return SextbAnimeEntry(
            url = href,
            title = displayTitle,
            thumbnailUrl = thumbnail,
            fallbackThumbnailUrl = posterThumbnail.takeIf { landscapeThumbnail == null },
        )
    }

    private fun landscapePosterUrl(url: String): String = if (url.contains("/webp/poster/") && url.endsWith(".webp")) {
        url.replace("/webp/poster/", "/thumb/").removeSuffix(".webp") + ".jpg"
    } else {
        url
    }
}

internal class SextbCatalogClient(
    private val client: OkHttpClient,
    private val baseUrl: String,
    private val headers: Headers,
    private val waitBeforeRetry: suspend (Long) -> Unit = { delay(it) },
    private val fetchResponse: suspend (HttpUrl, Headers) -> okhttp3.Response = { url, requestHeaders ->
        client.get(url, requestHeaders, ensureSuccess = false)
    },
    private val fetchHosterResponse: suspend (HttpUrl, Headers) -> okhttp3.Response = { url, requestHeaders ->
        client.get(url, requestHeaders, SEXTB_HOSTER_CACHE_CONTROL)
    },
    private val parseDocument: (okhttp3.Response) -> Document = { it.asJsoup() },
    private val fetchLandscapeThumbnail: suspend (String, Headers) -> String? = { url, requestHeaders ->
        client.get(url, requestHeaders, ensureSuccess = false).use { response ->
            if (!response.isSuccessful) {
                throw IOException("Thumbnail metadata request failed with HTTP ${response.code}")
            }
            SextbCatalog.parseLandscapeThumbnail(parseDocument(response))
        }
    },
) {
    private val thumbnailFetchSemaphore = Semaphore(4)
    private val landscapeThumbnailCache = ConcurrentHashMap<String, String>()

    suspend fun fetchHosters(url: String): List<Hoster> {
        val response = fetchHosterResponse(url.toHttpUrl(), headers)
        return response.use {
            if (!it.isSuccessful) {
                throw IOException("Host list request failed with HTTP ${it.code}")
            }
            SextbCatalog.parseHosters(parseDocument(it), url)
        }
    }

    suspend fun fetchListing(url: HttpUrl, retry429: Boolean = false): SextbListing {
        var response = fetchResponse(url, headers)
        if (retry429 && response.code == 429) {
            val retryAfterSeconds = response.header("Retry-After")
                ?.toLongOrNull()
                ?.coerceIn(1L, 30L)
                ?: 5L
            response.close()
            waitBeforeRetry(retryAfterSeconds * 1_000)
            response = fetchResponse(url, headers)
        }

        val listing = response.use {
            if (!it.isSuccessful) {
                throw IOException("Listing request failed with HTTP ${it.code}")
            }
            SextbCatalog.parseListing(parseDocument(it))
        }

        return resolveLandscapeThumbnails(listing)
    }

    private suspend fun resolveLandscapeThumbnails(listing: SextbListing): SextbListing {
        if (listing.animes.none { it.fallbackThumbnailUrl != null }) return listing

        val animes = coroutineScope {
            listing.animes.map { anime ->
                async {
                    val fallbackThumbnail = anime.fallbackThumbnailUrl ?: return@async anime
                    val landscapeThumbnail = landscapeThumbnailCache[anime.url] ?: try {
                        thumbnailFetchSemaphore.withPermit {
                            fetchLandscapeThumbnail(anime.url, headers)?.also {
                                landscapeThumbnailCache[anime.url] = it
                            }
                        }
                    } catch (error: IOException) {
                        Log.w("SEXTB", "Failed to fetch landscape thumbnail for ${anime.url}", error)
                        null
                    }
                    anime.copy(
                        thumbnailUrl = landscapeThumbnail ?: fallbackThumbnail,
                        fallbackThumbnailUrl = null,
                    )
                }
            }.awaitAll()
        }

        return listing.copy(animes = animes)
    }

    suspend fun fetchGenres(): List<SextbGenre> = client.get("$baseUrl/genres", headers).use { response ->
        SextbCatalog.parseGenres(parseDocument(response), baseUrl)
    }
}
