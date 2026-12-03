package eu.kanade.tachiyomi.animeextension.en.sextb

import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.Video
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SextbTest {

    @Test
    fun streamWishProxyStripsPngHeadersFromRegisteredSegments() {
        val interceptor = StreamWishStreamInterceptor()
        val playlistUrl = "https://player.example/stream/token/index.m3u8"
        val segmentUrl = "https://p16-ad-site-sign-sg.tiktokcdn.com/ad-site-i18n-sg/segment.image?token=abc"
        val prepared = interceptor.prepare(Video(videoUrl = playlistUrl))
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) + ByteArray(62)
        val transport = ByteArray(188 * 3).apply {
            this[0] = 0x47
            this[188] = 0x47
            this[376] = 0x47
        }
        var forwardedRange: String? = "not called"
        val client = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .addInterceptor { chain ->
                val request = chain.request()
                val body = if (request.url.toString() == playlistUrl) {
                    "#EXTM3U\n#EXTINF:10,\n$segmentUrl\n".toResponseBody("application/vnd.apple.mpegurl".toMediaType())
                } else {
                    forwardedRange = request.header("Range")
                    (png + transport).toResponseBody("image/png".toMediaType())
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(body).build()
            }
            .build()

        assertTrue(interceptor.handles(Request.Builder().url(prepared.videoUrl).build().url))
        client.newCall(Request.Builder().url(playlistUrl).build()).execute().close()
        assertTrue(interceptor.handles(Request.Builder().url(segmentUrl).build().url))
        client.newCall(Request.Builder().url(segmentUrl).header("Range", "bytes=0-10").build()).execute().use { response ->
            assertEquals("video/mp2t", response.header("Content-Type"))
            assertArrayEquals(transport, response.body.bytes())
        }
        assertEquals(null, forwardedRange)
        assertFalse(interceptor.handles(Request.Builder().url("https://example.com/image").build().url))
    }

    @Test
    fun streamWishProxyLeavesOtherPlaylistsUnchanged() {
        val interceptor = StreamWishStreamInterceptor()
        val video = Video(videoUrl = "https://cdn.example/hls2/master.m3u8")
        assertEquals(video, interceptor.prepare(video))
        assertFalse(interceptor.handles(Request.Builder().url(video.videoUrl).build().url))
    }

    @Test
    fun streamWishProxyRejectsPngWithoutTransportStream() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) + ByteArray(500)
        assertThrows(IOException::class.java) { StreamWishStreamInterceptor.pngTransportOffset(png) }
    }

    @Test
    fun streamWishProxyRejectsUnexpectedPartialResponses() {
        val interceptor = StreamWishStreamInterceptor()
        val url = "https://player.example/stream/token/index.m3u8"
        interceptor.prepare(Video(videoUrl = url))
        val client = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(206).message("Partial Content").body("#EXTM3U".toResponseBody()).build()
            }
            .build()

        assertThrows(IOException::class.java) { client.newCall(Request.Builder().url(url).build()).execute() }
    }

    @Test
    fun sortFilterMapsLatestToLastUpdatedAndNewReleaseSeparately() {
        val filter = Sextb.SortFilter()
        val expectedValues = listOf(
            "desc",
            "release",
            "viewed-day",
            "viewed-week",
            "viewed-month",
            "viewed",
            "liked",
            "favorite",
        )

        expectedValues.forEachIndexed { index, value ->
            filter.state = index
            assertEquals(value, filter.selectedValue())
        }
    }

    @Test
    fun contentTypeFilterDefaultsToAllAndSelectsGenreRoutes() {
        val filter = ContentTypeFilter()

        assertEquals("All", filter.values[filter.state])
        assertEquals(null, filter.selectedCategory())
        filter.state = 0
        assertEquals(SextbCatalogCategory.CENSORED, filter.selectedCategory())
        filter.state = 1
        assertEquals(SextbCatalogCategory.UNCENSORED, filter.selectedCategory())
        filter.state = 2
        assertEquals(null, filter.selectedCategory())
        filter.state = 3
        assertEquals("Subbed", filter.values[filter.state])
        assertEquals(SextbCatalogCategory.SUBBED, filter.selectedCategory())
    }

    @Test
    fun listingParsesCardsDeduplicatesAndDetectsNextPage() {
        val document = Jsoup.parse(
            """
                <div class="tray-item movie-card"><a href="/abc-123" title="SEXTB - Anime">
                    <img class="tray-item-thumbnail" data-src="/covers/abc.jpg">
                    <div class="tray-item-description">
                        <div class="tray-item-title">Anime</div>
                        <div class="tray-item-meta-info"><div class="tray-item-code">ABC-123</div></div>
                    </div>
                </a><div class="tray-item-actions">
                    <div class="tray-item-trailer" data-poster="/covers/abc-landscape.jpg"></div>
                </div></div>
                <div class="tray-item movie-card"><a href="/abc-123" title="SEXTB - Duplicate">
                    <span class="tray-item-title">Duplicate</span>
                </a></div>
                <div class="tray-item movie-card ad-card"><a href="/advert">
                    <span class="tray-item-title">Advertisement</span>
                </a></div>
                <div class="center page-nav"><ul class="pagination">
                    <li><a class="current">1</a></li>
                    <li><a href="?pg=2">2</a></li>
                    <li><a href="?pg=2">Next &rsaquo;</a></li>
                </ul></div>
            """.trimIndent(),
            BASE_URL,
        )

        val listing = SextbCatalog.parseListing(document)

        assertEquals(1, listing.animes.size)
        assertEquals("$BASE_URL/abc-123", listing.animes.single().url)
        assertEquals("ABC-123 Anime", listing.animes.single().title)
        assertEquals("$BASE_URL/covers/abc-landscape.jpg", listing.animes.single().thumbnailUrl)
        assertTrue(listing.hasNextPage)

        val lastPage = Jsoup.parse(
            """<div class="page-nav"><ul class="pagination"><li><a class="current">2</a></li><li><a href="?pg=1">Previous</a></li></ul></div>""",
            BASE_URL,
        )
        assertFalse(SextbCatalog.parseListing(lastPage).hasNextPage)
    }

    @Test
    fun listingDerivesLandscapeThumbnailWhenCardHasNoTrailerPoster() {
        val document = Jsoup.parse(
            """
                <div class="tray-item movie-card"><a href="/zepe-99">
                    <img class="tray-item-thumbnail" data-src="https://cdn001.imggle.net/webp/poster/10232025/1764232469.webp">
                    <div class="tray-item-title">Giant Heroine</div>
                    <div class="tray-item-code">ZEPE-99</div>
                </a></div>
            """.trimIndent(),
            BASE_URL,
        )

        val anime = SextbCatalog.parseListing(document).animes.single()

        assertEquals("ZEPE-99 Giant Heroine", anime.title)
        assertEquals(
            "https://cdn001.imggle.net/thumb/10232025/1764232469.jpg",
            anime.thumbnailUrl,
        )
    }

    @Test
    fun listingFetchesLandscapeMetadataOnlyForCardsWithoutLandscapePosters() = runBlocking {
        val listingHtml =
            """
                <div class="tray-item movie-card"><a href="/stars-762">
                    <img class="tray-item-thumbnail" data-src="https://cdn001.imggle.net/webp/poster/20233001/1675095076.webp">
                    <div class="tray-item-title">Stars title</div><div class="tray-item-code">STARS-762</div>
                </a></div>
                <div class="tray-item movie-card"><a href="/nsps-196">
                    <img class="tray-item-thumbnail" data-src="https://cdn001.imggle.net/webp/poster/20221904/1652916475.webp">
                    <div class="tray-item-title">NSPS title</div><div class="tray-item-code">NSPS-196</div>
                </a></div>
                <div class="tray-item movie-card"><a href="/other">
                    <img class="tray-item-thumbnail" data-src="/poster.webp">
                    <div class="tray-item-title">Other title</div>
                </a><div class="tray-item-actions">
                    <div class="tray-item-trailer" data-poster="/landscape.jpg"></div>
                </div></div>
            """.trimIndent()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain -> chain.request().response(200, listingHtml) }
            .build()
        val requestedUrls = ConcurrentHashMap.newKeySet<String>()
        val landscapeImages = mapOf(
            "$BASE_URL/stars-762" to "https://pics.example/stars-landscape.jpg",
            "$BASE_URL/nsps-196" to "https://pics.example/nsps-landscape.jpg",
        )
        val catalog = SextbCatalogClient(
            client = client,
            baseUrl = BASE_URL,
            headers = Headers.headersOf("User-Agent", "test"),
            fetchResponse = { url, headers ->
                client.newCall(Request.Builder().url(url).headers(headers).build()).execute()
            },
            parseDocument = { response -> Jsoup.parse(response.body.string(), response.request.url.toString()) },
            fetchLandscapeThumbnail = { url, _ ->
                requestedUrls += url
                landscapeImages[url]
            },
        )

        val listing = catalog.fetchListing(SextbCatalog.listingUrl(BASE_URL, 1, "viewed-month"))

        assertEquals(2, requestedUrls.size)
        assertEquals(landscapeImages.keys, requestedUrls)
        assertEquals(
            listOf(
                "https://pics.example/stars-landscape.jpg",
                "https://pics.example/nsps-landscape.jpg",
                "$BASE_URL/landscape.jpg",
            ),
            listing.animes.map { it.thumbnailUrl },
        )
    }

    @Test
    fun catalogBuildsPageTwoManualSearchAndGenreSearchUrls() {
        val popularPageTwo = SextbCatalog.listingUrl(BASE_URL, page = 2, sort = "viewed-month")
        val latestPageTwo = SextbCatalog.latestUrl(BASE_URL, page = 2)
        val manualSearch = SextbCatalog.searchUrl(
            BASE_URL,
            2,
            "My Anime! 2024",
            emptyList(),
            null,
            SextbCatalogCategory.CENSORED,
            "release",
        )
        val emptySearch = SextbCatalog.searchUrl(
            BASE_URL,
            2,
            "",
            emptyList(),
            null,
            SextbCatalogCategory.CENSORED,
            "desc",
        )
        val uncategorizedEmptySearch = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "",
            emptyList(),
            null,
            null,
            "desc",
        )
        val uncategorizedGenreSearch = SextbCatalog.searchUrl(
            BASE_URL,
            2,
            "",
            listOf("ltx-encode-s69gd8nr", "drama-77m63t0l"),
            null,
            null,
            "desc",
        )
        val genreSearch = SextbCatalog.searchUrl(
            BASE_URL,
            3,
            "",
            listOf("anal-i110qb2f", "drama-77m63t0l"),
            null,
            SextbCatalogCategory.CENSORED,
            "liked",
        )
        val actressSearch = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "",
            listOf("anal-i110qb2f", "drama-77m63t0l"),
            "Yuri Oshikawa",
            SextbCatalogCategory.CENSORED,
            "release",
        )
        val actressOnlySearch = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "",
            emptyList(),
            "Yuri Oshikawa",
            SextbCatalogCategory.UNCENSORED,
            "release",
        )
        val ltxGenreSearch = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "",
            listOf("ltx-encode-s69gd8nr"),
            null,
            SextbCatalogCategory.UNCENSORED,
            "desc",
        )
        val ltxActressSearch = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "",
            listOf("ltx-encode-s69gd8nr"),
            "Yuri Oshikawa",
            SextbCatalogCategory.UNCENSORED,
            "release",
        )
        val uncensoredSearch = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "",
            listOf("uncensored-dc02d84q"),
            null,
            SextbCatalogCategory.CENSORED,
            "release",
        )
        val punctuationSearchWithGenre = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "!!!",
            listOf("ltx-encode-s69gd8nr"),
            null,
            SextbCatalogCategory.CENSORED,
            "desc",
        )

        assertEquals("/genre/uncensored", popularPageTwo.encodedPath)
        assertEquals("2", popularPageTwo.queryParameter("pg"))
        assertEquals("viewed-month", popularPageTwo.queryParameter("sort"))
        assertEquals("/genre/uncensored", latestPageTwo.encodedPath)
        assertEquals("2", latestPageTwo.queryParameter("pg"))
        assertEquals("release", latestPageTwo.queryParameter("sort"))
        assertEquals("/genre/censored", emptySearch?.encodedPath)
        assertEquals("all", emptySearch?.queryParameter("genre"))
        assertEquals("2", emptySearch?.queryParameter("pg"))
        assertEquals(null, uncategorizedEmptySearch)
        assertEquals("/genre/ltx-encode", uncategorizedGenreSearch?.encodedPath)
        assertEquals("drama", uncategorizedGenreSearch?.queryParameter("genre"))
        assertEquals("2", uncategorizedGenreSearch?.queryParameter("pg"))
        assertEquals("/search/my-anime-2024/pg-2", manualSearch?.encodedPath)
        assertEquals("release", manualSearch?.queryParameter("sort"))
        assertEquals("/genre/censored", genreSearch?.encodedPath)
        assertEquals("anal,drama", genreSearch?.queryParameter("genre"))
        assertEquals("3", genreSearch?.queryParameter("pg"))
        assertEquals("liked", genreSearch?.queryParameter("sort"))
        assertEquals("all", genreSearch?.queryParameter("version"))
        assertEquals("/actress/yuri-oshikawa", actressSearch?.encodedPath)
        assertEquals("anal,drama", actressSearch?.queryParameter("genre"))
        assertEquals("release", actressSearch?.queryParameter("sort"))
        assertEquals("/actress/yuri-oshikawa", actressOnlySearch?.encodedPath)
        assertEquals("reducing-mosaic", actressOnlySearch?.queryParameter("genre"))
        assertEquals("/genre/uncensored", ltxGenreSearch?.encodedPath)
        assertEquals("ltx-encode", ltxGenreSearch?.queryParameter("genre"))
        assertEquals("desc", ltxGenreSearch?.queryParameter("sort"))
        assertEquals("all", ltxGenreSearch?.queryParameter("version"))
        assertEquals("/actress/yuri-oshikawa", ltxActressSearch?.encodedPath)
        assertEquals("ltx-encode,reducing-mosaic", ltxActressSearch?.queryParameter("genre"))
        assertEquals("/genre/censored", uncensoredSearch?.encodedPath)
        assertEquals("jav-uncensored", uncensoredSearch?.queryParameter("genre"))
        assertEquals("/genre/censored", punctuationSearchWithGenre?.encodedPath)
        assertEquals(
            null,
            SextbCatalog.searchUrl(
                BASE_URL,
                1,
                "!!!",
                emptyList(),
                null,
                SextbCatalogCategory.CENSORED,
                "release",
            ),
        )
    }

    @Test
    fun subbedContentTypeUsesSubtitleGenrePath() {
        val subbedOnly = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "",
            emptyList(),
            null,
            SextbCatalogCategory.SUBBED,
            "release",
        )
        val url = SextbCatalog.searchUrl(
            BASE_URL,
            2,
            "",
            listOf("drama-77m63t0l"),
            null,
            SextbCatalogCategory.SUBBED,
            "liked",
        )

        assertEquals("/genre/subtitle", subbedOnly?.encodedPath)
        assertEquals("all", subbedOnly?.queryParameter("genre"))
        assertEquals("/genre/subtitle", url?.encodedPath)
        assertEquals("drama", url?.queryParameter("genre"))
        assertEquals("2", url?.queryParameter("pg"))
        assertEquals("liked", url?.queryParameter("sort"))
    }

    @Test
    fun actressSearchCombinesContentTypeWithSelectedGenres() {
        val cases = listOf(
            SextbCatalogCategory.UNCENSORED to "drama,reducing-mosaic",
            SextbCatalogCategory.SUBBED to "drama,english-subtitle",
            SextbCatalogCategory.CENSORED to "drama",
            null to "drama",
        )
        cases.forEach { (category, expectedGenres) ->
            val url = SextbCatalog.searchUrl(
                BASE_URL,
                2,
                "",
                listOf("drama-77m63t0l"),
                "Yuri Oshikawa",
                category,
                "liked",
            )
            assertEquals("/actress/yuri-oshikawa", url?.encodedPath)
            assertEquals(expectedGenres, url?.queryParameter("genre"))
            assertEquals("2", url?.queryParameter("pg"))
            assertEquals("liked", url?.queryParameter("sort"))
        }

        val duplicate = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "",
            listOf("english-subtitle", "english-subtitle-77m63t0l"),
            "Yuri Oshikawa",
            SextbCatalogCategory.SUBBED,
            "release",
        )
        assertEquals("english-subtitle", duplicate?.queryParameter("genre"))

        val genreOnly = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "",
            listOf("english-subtitle"),
            null,
            null,
            "release",
        )
        assertEquals("/genre/english-subtitle", genreOnly?.encodedPath)

        val subbedOnly = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "title",
            emptyList(),
            "Yuri Oshikawa",
            SextbCatalogCategory.SUBBED,
            "release",
        )
        assertEquals("/actress/yuri-oshikawa", subbedOnly?.encodedPath)
        assertEquals("english-subtitle", subbedOnly?.queryParameter("genre"))

        val censoredOnly = SextbCatalog.searchUrl(
            BASE_URL,
            1,
            "",
            emptyList(),
            "Yuri Oshikawa",
            SextbCatalogCategory.CENSORED,
            "release",
        )
        assertEquals(null, censoredOnly?.queryParameter("genre"))
    }

    @Test
    fun genresAreScrapedDeduplicatedAndSorted() {
        val document = Jsoup.parse(
            """
                <a href="/genre/drama" title="Genre Drama">Drama 4,200</a>
                <a href="/genre/action">Action 18</a>
                <a href="/genre/action">Duplicate Action</a>
                <a href="/not-a-genre">Ignore</a>
            """.trimIndent(),
            BASE_URL,
        )

        val genres = SextbCatalog.parseGenres(document, BASE_URL)

        assertEquals(listOf("Action", "Drama"), genres.map { it.name })
        assertEquals(listOf("action", "drama"), genres.map { it.value })
    }

    @Test
    fun genreFiltersAreAlphabeticalCollapsibleGroupsByInitial() {
        val filters = GenresFilter(
            createGenreFilters(
                listOf(
                    SextbGenre("Romance", "romance"),
                    SextbGenre("Adventure", "adventure"),
                    SextbGenre("Action", "action"),
                    SextbGenre("Drama", "drama"),
                    SextbGenre("4K", "4k"),
                ),
            ),
        )

        assertEquals("Genres", filters.name)
        assertEquals(listOf("#", "A", "D", "R"), filters.state.map { it.name })
        val actionFilter = filters.state.filterIsInstance<GenreFilter>().first { it.name == "A" }
        assertEquals(listOf("Action", "Adventure"), actionFilter.state.map { it.name })
        assertEquals(emptyList<String>(), actionFilter.selectedGenres())

        actionFilter.state.first().state = AnimeFilter.TriState.STATE_INCLUDE
        actionFilter.state.last().state = AnimeFilter.TriState.STATE_INCLUDE
        assertEquals(listOf("action", "adventure"), actionFilter.selectedGenres())

        filters.state.filterIsInstance<GenreFilter>()
            .first { it.name == "D" }
            .state
            .first()
            .state = AnimeFilter.TriState.STATE_INCLUDE
        assertEquals(listOf("action", "adventure", "drama"), filters.selectedGenres())
    }

    @Test
    fun detailsAndEveryAvailableServerAreParsed() {
        val detailsDocument = Jsoup.parse(
            """
                <meta property="og:title" content="ABC-123 Full Anime Title">
                <meta property="og:image" content="https://img.example/landscape-cover.jpg">
                <img class="lazy" data-src="https://img.example/webp/poster/cover.webp" alt="ABC-123 Full Anime Title">
                <meta name="description" content="Description">
                <div class="description">Director: <a href="/director/director"><strong>Director Name</strong></a></div>
                <div class="description">Label: <a href="/label/label"><strong>Label Name</strong></a></div>
                <div class="description">Studio: <a href="/studio/studio"><strong>Studio Name</strong></a></div>
                <div class="description">Cast(s): <a href="/actress/actress"><strong>Actress Name</strong></a></div>
                <div class="description">Genre(s):
                    <a href="/genre/drama"><strong>Drama</strong></a>
                    <a href="/genre/romance"><strong>Romance</strong></a>
                </div>
                <div class="description">Series:
                    <span class="series-item">
                        <a href="/series/series" title="Series Series Name">
                            <strong class="series-short">Series</strong>
                            <strong class="series-full" style="display:none">Series Name</strong>
                        </a>
                    </span>
                </div>
                <div class="description">Quality: <strong>HD</strong></div>
                <div class="description">Release Date: <strong>May 27, 2025</strong></div>
                <div class="description">Runtimes: <strong>120</strong> minutes</div>
            """.trimIndent(),
            BASE_URL,
        )
        val hostersDocument = Jsoup.parse(
            """
                <div id="player" data-film="film-1" data-episode="ep-1"></div>
                <div class="e-servers">
                    <button class="btn-player active" data-id="f4">F4</button>
                    <button class="btn-player" data-id="md">MD</button>
                    <button class="btn-player" data-id="sw">SW</button>
                    <button class="btn-player" data-id="dd">DD</button>
                    <button class="btn-player" data-id="fl">FL</button>
                    <button class="btn-player" data-id="st">ST</button>
                </div>
            """.trimIndent(),
        )

        val details = SextbCatalog.parseAnimeDetails(detailsDocument)
        val hosters = SextbCatalog.parseHosters(hostersDocument, "$BASE_URL/e/abc-123")

        assertEquals("ABC-123 Full Anime Title", details.title)
        assertEquals("https://img.example/landscape-cover.jpg", details.thumbnailUrl)
        assertEquals("Description", details.description)
        assertEquals("Drama, Romance", details.genre)
        assertEquals("Director Name", details.director)
        assertEquals("Actress Name", details.actresses)
        assertEquals("Studio Name", details.studio)
        assertEquals("Label Name", details.label)
        assertEquals("Series Name", details.series)
        assertEquals("HD", details.quality)
        assertEquals("May 27, 2025", details.releaseDate)
        assertEquals("120 minutes", details.runtime)
        assertTrue(details.formattedDescription().contains("Series: Series Name"))
        assertEquals("ABC-123", SextbCatalog.episodeName(detailsDocument, "fallback"))
        assertEquals(listOf("F4", "MixDrop", "StreamWish", "DoodStream", "FileLions", "StreamTape"), hosters.map { it.hosterName })
        assertEquals(
            listOf("film-1|f4", "film-1|md", "film-1|sw", "film-1|dd", "film-1|fl", "film-1|st"),
            hosters.map { it.internalData },
        )
        assertEquals(List(hosters.size) { false }, hosters.map { it.lazy })
    }

    @Test
    fun listingClientRetries429OnceThenParsesResponse() = runBlocking {
        var requestCount = 0
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requestCount++
                if (requestCount == 1) {
                    chain.request().response(429, "", Headers.headersOf("Retry-After", "1"))
                } else {
                    chain.request().response(
                        200,
                        """<a class="next" href="?page=2"></a>""",
                        Headers.headersOf("Content-Type", "text/html; charset=utf-8"),
                    )
                }
            }
            .build()
        val catalog = SextbCatalogClient(
            client = client,
            baseUrl = BASE_URL,
            headers = Headers.headersOf("User-Agent", "test"),
            waitBeforeRetry = {},
            fetchResponse = { url, headers ->
                client.newCall(Request.Builder().url(url).headers(headers).build()).execute()
            },
            parseDocument = { response -> Jsoup.parse(response.body.string(), response.request.url.toString()) },
        )

        val result = catalog.fetchListing(SextbCatalog.listingUrl(BASE_URL, 2, "release"), retry429 = true)

        assertEquals(2, requestCount)
        assertTrue(result.hasNextPage)
    }

    @Test
    fun hosterListIsRefetchedWithoutCacheForEveryPlayback() = runBlocking {
        val pages = listOf(
            """<div id="player" data-film="film-1"></div><div class="e-servers"><button class="btn-player" data-id="md">MD</button></div>""",
            """<div id="player" data-film="film-2"></div><div class="e-servers"><button class="btn-player" data-id="sw">SW</button></div>""",
        )
        val cacheHeaders = mutableListOf<String?>()
        var requestCount = 0
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                cacheHeaders += chain.request().header("Cache-Control")
                val page = pages[requestCount++]
                chain.request().response(200, page)
            }
            .build()
        val catalog = SextbCatalogClient(
            client = client,
            baseUrl = BASE_URL,
            headers = Headers.headersOf("User-Agent", "test"),
            fetchHosterResponse = { url, headers ->
                val request = Request.Builder()
                    .url(url)
                    .headers(headers)
                    .cacheControl(SEXTB_HOSTER_CACHE_CONTROL)
                    .build()
                client.newCall(request).execute()
            },
            parseDocument = { response ->
                Jsoup.parse(response.body.string(), response.request.url.toString())
            },
        )

        val firstHosters = catalog.fetchHosters("$BASE_URL/e/abc-123")
        val secondHosters = catalog.fetchHosters("$BASE_URL/e/abc-123")

        assertEquals(listOf("MixDrop"), firstHosters.map { it.hosterName })
        assertEquals(listOf("StreamWish"), secondHosters.map { it.hosterName })
        assertEquals(2, requestCount)
        assertTrue(cacheHeaders.all { it.orEmpty().contains("no-cache") })
        assertTrue(cacheHeaders.all { it.orEmpty().contains("no-store") })
    }

    @Test
    fun f4PlaybackResolvesEncryptedPlayerDataAndApiStream() = runBlocking {
        val playerHtml = """<iframe src="https://f4scdn.com/video"></iframe>"""
        var playerPostBody: FormBody? = null
        var playerPostHeaders: Headers? = null
        var embedRequestCount = 0
        val playerPostTokens = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when {
                    request.url.encodedPath == "/e/abc-123" -> {
                        embedRequestCount++
                        request.response(200, """<script>var pt = "token", pk = "secret";</script>""")
                    }

                    request.url.encodedPath == "/ajax/player" -> {
                        val formBody = request.body as FormBody
                        playerPostBody = formBody
                        playerPostHeaders = request.headers
                        val requestNumber = playerPostTokens.size
                        playerPostTokens += formBody.value("pt")
                        val key = if (requestNumber == 0) "secret" else "secret-2"
                        val encryptedPlayer = xorEncrypt(playerHtml, key)
                        val nextTokens = if (requestNumber == 0) ",\"next_pt\":\"token-2\",\"next_pk\":\"secret-2\"" else ""
                        request.response(200, """{"player_enc":"$encryptedPlayer"$nextTokens}""")
                    }

                    request.url.host == "f4scdn.com" && request.url.encodedPath == "/video" -> request.response(
                        200,
                        """<div data-api="/api/stream"></div>""",
                    )

                    request.url.encodedPath == "/api/stream" -> request.response(
                        200,
                        """{"src":"https://cdn.example/playlist.txt","type":"hls"}""",
                    )

                    else -> error("Unexpected request: ${request.url}")
                }
            }
            .build()
        val resolver = testResolver(client, Headers.headersOf("User-Agent", "test"))
        val hoster = Hoster(
            hosterUrl = "$BASE_URL/e/abc-123",
            hosterName = "F4",
            internalData = "film-1|episode-1",
        )

        val videos = resolver.fetch(hoster)
        val subsequentVideos = resolver.fetch(hoster)

        assertEquals(1, videos.size)
        assertEquals("https://cdn.example/playlist.txt", videos.single().videoUrl)
        assertTrue(videos.single().preferred)
        assertTrue(videos.single().initialized)
        assertEquals(1, subsequentVideos.size)
        val resolvedVideo = resolver.resolve(videos.single())
        assertEquals("https://cdn.example/playlist.txt", resolvedVideo?.videoUrl)
        assertEquals(true, resolvedVideo?.initialized)
        assertEquals(1, embedRequestCount)
        assertEquals(listOf("token", "token-2"), playerPostTokens)
        assertEquals(listOf("demuxer-lavf-format" to "hls"), resolvedVideo?.mpvArgs)
        val formBody = requireNotNull(playerPostBody)
        assertEquals("episode-1", formBody.value("episode"))
        assertEquals("film-1", formBody.value("filmId"))
        assertEquals("token-2", formBody.value("pt"))
        assertEquals(hoster.hosterUrl, playerPostHeaders?.get("Referer"))
        assertEquals("XMLHttpRequest", playerPostHeaders?.get("X-Requested-With"))
    }

    @Test
    fun slowF4ResolutionDoesNotBlockOtherHosters() = runBlocking {
        val f4PageStarted = CompletableDeferred<Unit>()
        val releaseF4Page = CompletableDeferred<Unit>()
        val f4PageRequestCount = AtomicInteger()
        val playerRequestCount = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when (request.url.encodedPath) {
                    "/e/abc-123" -> request.response(
                        200,
                        """<script>var pt = "token", pk = "secret";</script>""",
                    )

                    "/ajax/player" -> {
                        val body = request.body as FormBody
                        val isF4 = body.value("episode") == "episode-f4"
                        playerRequestCount.incrementAndGet()
                        val playerHtml = if (isF4) {
                            """<iframe src="https://f4scdn.com/video"></iframe>"""
                        } else {
                            """<video src="https://cdn.example/stream.m3u8"></video>"""
                        }
                        val key = if (isF4) "secret" else "secret-2"
                        val encryptedPlayer = xorEncrypt(playerHtml, key)
                        val nextTokens = if (isF4) {
                            ",\"next_pt\":\"token-2\",\"next_pk\":\"secret-2\""
                        } else {
                            ""
                        }
                        request.response(200, """{"player_enc":"$encryptedPlayer"$nextTokens}""")
                    }

                    "/video" -> request.response(200, """<div data-api="/api/stream"></div>""")
                    "/api/stream" -> request.response(
                        200,
                        """{"src":"https://cdn.example/f4-stream.m3u8"}""",
                    )

                    else -> error("Unexpected request: ${request.url}")
                }
            }
            .build()
        val resolver = SextbVideoResolver(
            client = client,
            baseUrl = BASE_URL,
            sourceHeaders = Headers.headersOf("User-Agent", "test"),
            json = Json { ignoreUnknownKeys = true },
            getResponse = { url, headers ->
                if (url.contains("f4scdn.com/video") && f4PageRequestCount.incrementAndGet() == 1) {
                    f4PageStarted.complete(Unit)
                    releaseF4Page.await()
                }
                client.newCall(Request.Builder().url(url).headers(headers).build()).execute()
            },
            postResponse = { url, headers, body ->
                client.newCall(Request.Builder().url(url).headers(headers).post(body).build()).execute()
            },
            parseDocument = { response -> Jsoup.parse(response.body.string(), response.request.url.toString()) },
        )
        val f4Hoster = Hoster(
            hosterUrl = "$BASE_URL/e/abc-123",
            hosterName = "F4",
            internalData = "film-1|episode-f4",
        )
        val directHoster = Hoster(
            hosterUrl = "$BASE_URL/e/abc-123",
            hosterName = "Other",
            internalData = "film-1|episode-direct",
        )

        val f4Result = async(Dispatchers.IO) { resolver.fetch(f4Hoster).single() }
        f4PageStarted.await()
        try {
            val directVideo = withTimeout(3_000) { resolver.fetch(directHoster).single() }
            assertEquals("https://cdn.example/stream.m3u8", directVideo.videoUrl)
            assertTrue(playerRequestCount.get() >= 2)
        } finally {
            releaseF4Page.complete(Unit)
        }

        assertEquals("https://cdn.example/f4-stream.m3u8", f4Result.await().videoUrl)
    }

    @Test
    fun providerDispatchRecognizesKnownAndDirectHosts() {
        assertEquals(SextbVideoProvider.F4, SextbVideoResolver.providerFor("F4", "f4scdn.com"))
        assertEquals(SextbVideoProvider.F4, SextbVideoResolver.providerFor("F4", "f4splay.com"))
        assertEquals(SextbVideoProvider.DOOD, SextbVideoResolver.providerFor("DoodStream", "dood.wf"))
        assertEquals(SextbVideoProvider.MIXDROP, SextbVideoResolver.providerFor("MixDrop", "mixdrop.co"))
        assertEquals(SextbVideoProvider.MIXDROP, SextbVideoResolver.providerFor("MD", "embed.example"))
        assertEquals(SextbVideoProvider.STREAMTAPE, SextbVideoResolver.providerFor("Server", "streamtape.com"))
        assertEquals(SextbVideoProvider.FILELIONS, SextbVideoResolver.providerFor("FileLions", "filelions.to"))
        assertEquals(SextbVideoProvider.FILELIONS, SextbVideoResolver.providerFor("FileLions", "ryderjet.com"))
        assertEquals(SextbVideoProvider.STREAMWISH, SextbVideoResolver.providerFor("StreamWish", "streamwish.to"))
        assertEquals(SextbVideoProvider.DIRECT, SextbVideoResolver.providerFor("Server", "video.example"))
        assertEquals(SextbVideoProvider.UNSUPPORTED, SextbVideoResolver.providerFor("Server", null))
    }

    @Test
    fun fileLionsVPageResolvesPackedHlsPlaylist() = runBlocking {
        val embedUrl = "https://ryderjet.com/v/file-id"
        val playlistUrl = "https://cdn.example/hls/master.m3u8?token=sample"
        val packedScript =
            """<script>eval(function(p,a,c,k,e,d){return p}('1="0";',62,2,'$playlistUrl|x'.split('|'),0,{}))</script>"""
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when {
                    request.url.host == "sextb.example" && request.url.encodedPath == "/e/abc-123" ->
                        request.response(200, """<script>var pt = "token", pk = "secret";</script>""")

                    request.url.encodedPath == "/ajax/player" -> {
                        val playerHtml = """<iframe src="$embedUrl"></iframe>"""
                        request.response(200, """{"player_enc":"${xorEncrypt(playerHtml, "secret")}"}""")
                    }

                    request.url.host == "ryderjet.com" && request.url.encodedPath == "/v/file-id" ->
                        request.response(200, packedScript)

                    else -> error("Unexpected request: ${request.url}")
                }
            }
            .build()
        val resolver = testResolver(client, Headers.headersOf("User-Agent", "test"))
        val hoster = Hoster(
            hosterUrl = "$BASE_URL/e/abc-123",
            hosterName = "FileLions",
            internalData = "film-1|episode-filelions",
        )

        val video = resolver.fetch(hoster).single()

        assertEquals(playlistUrl, video.videoUrl)
        assertEquals("FileLions", video.videoTitle)
        assertEquals("https://ryderjet.com/", video.headers?.get("Referer"))
        assertTrue(video.preferred)
        assertTrue(video.initialized)
    }

    @Test
    fun directMediaUrlsAreNotSentBackThroughProviderExtractors() = runBlocking {
        val mixDropUrl = "https://cdn.example/v2/video.mp4?token=redacted"
        val fileLionsUrl = "https://cdn.example/stream/video/index-f2-v1-a1.m3u8?token=redacted"
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when {
                    request.url.host == "sextb.example" && request.url.encodedPath == "/e/abc-123" ->
                        request.response(200, """<script>var pt = "token", pk = "secret";</script>""")

                    request.url.encodedPath == "/ajax/player" -> {
                        val body = request.body as FormBody
                        val mediaUrl = if (body.value("episode") == "episode-mixdrop") mixDropUrl else fileLionsUrl
                        val playerHtml = """<video><source src="$mediaUrl"></video>"""
                        request.response(200, """{"player_enc":"${xorEncrypt(playerHtml, "secret")}"}""")
                    }

                    else -> error("Unexpected request: ${request.url}")
                }
            }
            .build()
        val resolver = testResolver(client, Headers.headersOf("User-Agent", "test"))

        val mixDropVideo = resolver.fetch(
            Hoster(
                hosterUrl = "$BASE_URL/e/abc-123",
                hosterName = "MixDrop",
                internalData = "film-1|episode-mixdrop",
            ),
        ).single()
        val fileLionsVideo = resolver.fetch(
            Hoster(
                hosterUrl = "$BASE_URL/e/abc-123",
                hosterName = "FileLions",
                internalData = "film-1|episode-filelions",
            ),
        ).single()

        assertEquals(mixDropUrl, mixDropVideo.videoUrl)
        assertEquals(fileLionsUrl, fileLionsVideo.videoUrl)
        assertTrue(mixDropVideo.initialized)
        assertTrue(fileLionsVideo.initialized)
    }

    @Test
    fun mixDropAndStreamWishResolveDuringHosterLoad() = runBlocking {
        val streamWishRequests = mutableListOf<Pair<String, String>>()
        val mixDropScript =
            """<script>eval(function(p,a,c,k,e,d){return p}('1.2="3";',62,4,'|MDCore|v2|https://cdn.example/mixdrop.mp4'.split('|'),0,{}))</script>"""
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when {
                    request.url.host == "sextb.example" && request.url.encodedPath == "/e/abc-123" ->
                        request.response(200, """<script>var pt = "token", pk = "secret";</script>""")

                    request.url.encodedPath == "/ajax/player" -> {
                        val body = request.body as FormBody
                        val playerHtml = when (body.value("episode")) {
                            "episode-mixdrop" -> """<iframe src="https://mixdrop.to/e/mix-id"></iframe>"""
                            "episode-streamwish" -> """<iframe src="https://vibuxer.com/e/wish-id"></iframe>"""
                            else -> """<iframe src="https://filelions.to/e/lion-id"></iframe>"""
                        }
                        request.response(200, """{"player_enc":"${xorEncrypt(playerHtml, "secret")}"}""")
                    }

                    request.url.host == "mixdrop.to" && request.url.encodedPath == "/e/mix-id" ->
                        request.response(200, mixDropScript)

                    else -> error("Unexpected request: ${request.url}")
                }
            }
            .build()
        val resolver = testResolver(
            client,
            Headers.headersOf("User-Agent", "test"),
            extractStreamWishVideos = { url, title, headers ->
                streamWishRequests += url to title
                listOf("480p", "720p").map { quality ->
                    Video(
                        videoUrl = "https://cdn.example/${title.lowercase()}-$quality.m3u8",
                        videoTitle = "$title - $quality",
                        headers = headers,
                    )
                }
            },
        )
        val mixDropHoster = Hoster(
            hosterUrl = "$BASE_URL/e/abc-123",
            hosterName = "MixDrop",
            internalData = "film-1|episode-mixdrop",
        )
        val streamWishHoster = Hoster(
            hosterUrl = "$BASE_URL/e/abc-123",
            hosterName = "StreamWish",
            internalData = "film-1|episode-streamwish",
        )
        val mixDropVideo = resolver.fetch(mixDropHoster).single()
        val streamWishVideos = resolver.fetch(streamWishHoster)

        assertEquals("https://cdn.example/mixdrop.mp4", mixDropVideo.videoUrl)
        assertTrue(mixDropVideo.preferred)
        assertTrue(mixDropVideo.initialized)
        assertEquals(
            listOf(
                "https://cdn.example/streamwish-480p.m3u8",
                "https://cdn.example/streamwish-720p.m3u8",
            ),
            streamWishVideos.map { it.videoUrl },
        )
        assertEquals(listOf(true, false), streamWishVideos.map { it.preferred })
        assertTrue(streamWishVideos.all { it.initialized })
        assertEquals(listOf("https://vibuxer.com/e/wish-id" to "StreamWish"), streamWishRequests)
        assertEquals(null, streamWishVideos.first().headers?.get("Origin"))
        assertEquals("$BASE_URL/e/abc-123", streamWishVideos.first().headers?.get("Referer"))
    }

    @Test
    fun mixDropWurlPlayerFieldResolvesCurrentPackedStreamUrl() = runBlocking {
        val streamUrl = "//cdn.example/video.mp4?token=example"
        val packedPlayer =
            """<script>eval(function(p,a,c,k,e,d){return p}('1.2="3";',62,4,'|MDCore|wurl|$streamUrl'.split('|'),0,{}))</script>"""
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when {
                    request.url.host == "sextb.example" && request.url.encodedPath == "/e/abc-123" ->
                        request.response(200, """<script>var pt="token", pk="secret";</script>""")

                    request.url.host == "sextb.example" && request.url.encodedPath == "/ajax/player" -> {
                        val playerHtml = """<iframe src="https://mixdrop.to/e/mix-id"></iframe>"""
                        request.response(
                            200,
                            """{"player_enc":"${xorEncrypt(playerHtml, "secret")}"}""",
                        )
                    }

                    request.url.host == "mixdrop.to" && request.url.encodedPath == "/e/mix-id" ->
                        request.response(200, packedPlayer)

                    else -> error("Unexpected request: ${request.url}")
                }
            }
            .build()
        val resolver = testResolver(client, Headers.headersOf("User-Agent", "test"))
        val hoster = Hoster(
            hosterUrl = "$BASE_URL/e/abc-123",
            hosterName = "MixDrop",
            internalData = "film-1|episode-mixdrop",
        )

        val pendingVideo = resolver.fetch(hoster).single()
        val resolvedVideo = requireNotNull(resolver.resolve(pendingVideo))

        assertEquals("https:${streamUrl}", resolvedVideo.videoUrl)
        assertEquals("MixDrop", resolvedVideo.videoTitle)
        assertTrue(resolvedVideo.initialized)
        assertEquals("https://mixdrop.co/", resolvedVideo.headers?.get("Referer"))
    }

    @Test
    fun invalidPlayerTokensAndHumanVerificationAreReported() = runBlocking {
        val invalidTokenClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.request().response(200, "<html>missing player token</html>")
            }
            .build()
        val invalidTokenResolver = testResolver(invalidTokenClient, Headers.headersOf())
        val hoster = Hoster(
            hosterUrl = "$BASE_URL/e/a",
            hosterName = "F4",
            internalData = "film|episode",
        )

        val failure = runCatching { invalidTokenResolver.fetch(hoster) }.exceptionOrNull()
        assertTrue(failure is java.io.IOException)
        assertTrue(failure?.message.orEmpty().contains("player tokens"))

        val humanCheckClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().url.encodedPath == "/ajax/player") {
                    chain.request().response(200, """{"code":"E_HUMAN"}""")
                } else {
                    chain.request().response(200, """<script>var pt="p", pk="k";</script>""")
                }
            }
            .build()
        val humanCheckResolver = testResolver(humanCheckClient, Headers.headersOf())
        val humanFailure = runCatching { humanCheckResolver.fetch(hoster) }.exceptionOrNull()
        assertTrue(humanFailure is java.io.IOException)
        assertTrue(humanFailure?.message.orEmpty().contains("Turnstile"))

        val rateLimitClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().url.encodedPath == "/ajax/player") {
                    chain.request().response(200, """{"code":"E_RATE","error":"Too many requests"}""")
                } else {
                    chain.request().response(200, """<script>var pt="p", pk="k";</script>""")
                }
            }
            .build()
        val rateLimitResolver = testResolver(rateLimitClient, Headers.headersOf())
        val rateLimitFailure = runCatching { rateLimitResolver.fetch(hoster) }.exceptionOrNull()
        assertTrue(rateLimitFailure is java.io.IOException)
        assertTrue(rateLimitFailure?.message.orEmpty().contains("rate-limiting"))
    }

    private fun Request.response(
        code: Int,
        body: String,
        headers: Headers = Headers.headersOf("Content-Type", "text/html; charset=utf-8"),
    ): Response = Response.Builder()
        .request(this)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code == 429) "Too Many Requests" else "OK")
        .headers(headers)
        .body(body.toResponseBody("text/plain; charset=utf-8".toMediaType()))
        .build()

    private fun xorEncrypt(value: String, key: String): String {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        val encrypted = value.toByteArray(Charsets.UTF_8).mapIndexed { index, byte ->
            (byte.toInt() xor keyBytes[index % keyBytes.size].toInt()).toByte()
        }.toByteArray()
        return Base64.getEncoder().encodeToString(encrypted)
    }

    private fun FormBody.value(name: String): String {
        val index = (0 until size).first { encodedName(it) == name }
        return value(index)
    }

    private fun testResolver(
        client: OkHttpClient,
        headers: Headers,
        extractStreamWishVideos: (suspend (String, String, Headers) -> List<Video>)? = null,
    ) = SextbVideoResolver(
        client = client,
        baseUrl = BASE_URL,
        sourceHeaders = headers,
        json = Json { ignoreUnknownKeys = true },
        getResponse = { url, requestHeaders ->
            client.newCall(Request.Builder().url(url).headers(requestHeaders).build()).execute()
        },
        postResponse = { url, requestHeaders, body ->
            client.newCall(Request.Builder().url(url).headers(requestHeaders).post(body).build()).execute()
        },
        parseDocument = { response -> Jsoup.parse(response.body.string(), response.request.url.toString()) },
        extractStreamWishVideos = extractStreamWishVideos,
    )

    companion object {
        private const val BASE_URL = "https://sextb.example"
    }
}
