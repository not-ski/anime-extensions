package eu.kanade.tachiyomi.animeextension.en.sextb

import android.util.Log
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

internal fun createGenreFilters(genres: List<SextbGenre>): List<GenreFilter> = genres
    .groupBy { genre ->
        genre.name.firstOrNull()
            ?.uppercaseChar()
            ?.takeIf { it.isLetter() }
            ?: '#'
    }
    .toSortedMap()
    .map { (letter, letterGenres) ->
        GenreFilter(letter, letterGenres.sortedBy { it.name.lowercase() })
    }

internal class GenreOption(
    name: String,
    val value: String,
) : AnimeFilter.TriState(name)

internal class GenreFilter(
    letter: Char,
    genres: List<SextbGenre>,
) : AnimeFilter.Group<GenreOption>(
    letter.toString(),
    genres.map { GenreOption(it.name, it.value) },
) {
    fun selectedGenres(): List<String> = state
        .filter { it.state == AnimeFilter.TriState.STATE_INCLUDE }
        .map { it.value }
}

internal class GenresFilter(filters: List<GenreFilter>) : AnimeFilter.Group<AnimeFilter<out Any>>("Genres", filters) {
    fun selectedGenres(): List<String> = state
        .asSequence()
        .filterIsInstance<GenreFilter>()
        .flatMap { it.selectedGenres().asSequence() }
        .distinct()
        .toList()
}

internal class ActressFilter : AnimeFilter.Text("Actress")

internal class ContentTypeFilter :
    AnimeFilter.Select<String>(
        "Content Type",
        arrayOf("Censored", "Uncensored", "N/A"),
    ) {
    init {
        state = 2
    }

    fun selectedCategory(): SextbCatalogCategory? = when (state) {
        0 -> SextbCatalogCategory.CENSORED
        1 -> SextbCatalogCategory.UNCENSORED
        else -> null
    }
}

@Source
abstract class Sextb : AniSource() {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient() = rateLimit(1, 2.seconds) {
        it.host == baseUrl.toHttpUrl().host &&
            (
                it.encodedPath.startsWith("/search/") ||
                    it.encodedPath.startsWith("/genre/") ||
                    it.encodedPath.startsWith("/actress/") ||
                    (
                        (
                            it.encodedPath.startsWith("/jav-censored") ||
                                it.encodedPath.startsWith("/jav-uncensored")
                            ) &&
                            it.queryParameter("genre")?.let { genre -> genre != "all" } == true
                        )
                )
    }

    override fun headersBuilder() = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    private val preferences by getPreferencesLazy()
    private val catalog by lazy { SextbCatalogClient(client, baseUrl, headers) }
    private val videoResolver by lazy { SextbVideoResolver(client, baseUrl, headers) }
    private val streamWishStream = StreamWishStreamInterceptor()
    override val streamInterceptors: List<StreamInterceptor> = listOf(streamWishStream)

    @Volatile
    private var cachedGenres = emptyList<SextbGenre>()

    private val genreRefreshInProgress = AtomicBoolean(false)
    private val genreRefreshScope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() +
            CoroutineExceptionHandler { _, error ->
                Log.e("SEXTB", "Failed to refresh genre filters", error)
            },
    )

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page == 1) refreshGenres()
        val listingUrl = SextbCatalog.listingUrl(baseUrl, page, "viewed-month")
        return catalog.fetchListing(listingUrl).toAnimesPage()
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page == 1) refreshGenres()
        val listingUrl = SextbCatalog.latestUrl(baseUrl, page)
        return catalog.fetchListing(listingUrl).toAnimesPage()
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = query.toHttpUrlOrNull()
        if (url != null && url.host == baseUrl.toHttpUrl().host) {
            val slug = url.pathSegments.firstOrNull()
                ?: throw Exception("Unsupported url")
            val anime = fetchAnimeDetails(SAnime.create().apply { this.url = "/$slug" })
                .apply { initialized = true }
            return AnimesPage(listOf(anime), false)
        }

        val selectedGenres = filters.firstInstanceOrNull<GenresFilter>()?.selectedGenres().orEmpty()
        val selectedCategory = filters.firstInstanceOrNull<ContentTypeFilter>()?.selectedCategory()
        val selectedActress = filters.firstInstanceOrNull<ActressFilter>()
            ?.state
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val selectedSort = filters.firstInstanceOrNull<SortFilter>()?.selectedValue() ?: "release"

        val searchUrl = SextbCatalog.searchUrl(
            baseUrl = baseUrl,
            page = page,
            query = query,
            selectedGenres = selectedGenres,
            actress = selectedActress,
            category = selectedCategory,
            sort = selectedSort,
        ) ?: return AnimesPage(emptyList(), false)

        return catalog.fetchListing(searchUrl, retry429 = true).toAnimesPage()
    }

    override fun getFilterList(): AnimeFilterList {
        if (cachedGenres.isEmpty()) cachedGenres = loadCachedGenres()
        refreshGenres(force = true)

        return AnimeFilterList(
            AnimeFilter.Header("Filters are ignored for free-text searches; clear the query to apply them."),
            ContentTypeFilter(),
            SortFilter(),
            ActressFilter(),
            GenresFilter(createGenreFilters(cachedGenres)),
        )
    }

    private fun refreshGenres(force: Boolean = false) {
        if (cachedGenres.isEmpty()) cachedGenres = loadCachedGenres()
        if (!force && cachedGenres.isNotEmpty()) return
        if (!genreRefreshInProgress.compareAndSet(false, true)) return

        genreRefreshScope.launch {
            try {
                val genres = catalog.fetchGenres()
                check(genres.isNotEmpty()) { "No genres found on the genres page" }
                preferences.edit()
                    .putString(PREF_GENRES, genres.joinToString("\n") { "${it.value}\t${it.name}" })
                    .apply()
                cachedGenres = genres
            } finally {
                genreRefreshInProgress.set(false)
            }
        }
    }

    private fun loadCachedGenres(): List<SextbGenre> = preferences.getString(PREF_GENRES, null)
        ?.lineSequence()
        ?.mapNotNull { entry ->
            val separator = entry.indexOf('\t')
            if (separator <= 0 || separator == entry.lastIndex) return@mapNotNull null
            SextbGenre(
                name = entry.substring(separator + 1),
                value = entry.substring(0, separator),
            )
        }
        ?.distinctBy { it.value }
        ?.toList()
        .orEmpty()

    private fun SextbListing.toAnimesPage() = AnimesPage(
        animes = animes.map { entry ->
            SAnime.create().apply {
                setUrlWithoutDomain(entry.url)
                title = entry.title
                thumbnail_url = entry.thumbnailUrl
            }
        },
        hasNextPage = hasNextPage,
    )

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) fetchAnimeDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodeList(anime) else episodes,
    )

    private suspend fun fetchAnimeDetails(anime: SAnime): SAnime {
        val url = baseUrl + anime.url
        val document = client.get(url).use { it.asJsoup() }
        val details = SextbCatalog.parseAnimeDetails(document)

        return anime.apply {
            initialized = true
            title = details.title
            thumbnail_url = details.thumbnailUrl
            description = details.formattedDescription()
            genre = details.genre
            author = details.studio
            artist = details.actresses
            status = SAnime.COMPLETED
        }
    }

    private suspend fun fetchEpisodeList(anime: SAnime): List<SEpisode> {
        val document = client.get(baseUrl + anime.url).use { it.asJsoup() }

        val episode = SEpisode.create().apply {
            setUrlWithoutDomain(anime.url)
            name = SextbCatalog.episodeName(document, anime.title)
            episode_number = 1F
        }
        return listOf(episode)
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val embedUrl = "$baseUrl/e${episode.url}"
        return catalog.fetchHosters(embedUrl)
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = try {
        val videos = videoResolver.fetch(hoster)
        if (hoster.hosterName == "StreamWish" || hoster.hosterName == "FileLions") {
            videos.map(streamWishStream::prepare)
        } else {
            videos
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        if (hoster.hosterName == "StreamWish") Log.e("SEXTB", "StreamWish hoster failed to load", error)
        throw error
    }

    override suspend fun fetchResolvedVideo(video: Video): Video? = videoResolver.resolve(video)

    internal class SortFilter :
        AnimeFilter.Select<String>(
            "Sort",
            arrayOf(
                "Last Updated",
                "New Release",
                "Today",
                "This Week",
                "This Month",
                "Most Viewed",
                "Most Liked",
                "Most Favorite",
            ),
        ) {
        fun selectedValue(): String = when (state) {
            0 -> "desc"
            1 -> "release"
            2 -> "viewed-day"
            3 -> "viewed-week"
            4 -> "viewed-month"
            5 -> "viewed"
            6 -> "liked"
            7 -> "favorite"
            else -> "desc"
        }
    }

    companion object {
        private const val PREF_GENRES = "sextb_genres"
    }
}
