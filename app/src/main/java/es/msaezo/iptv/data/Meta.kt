package es.msaezo.iptv.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import java.util.concurrent.Executors
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class TmdbItem(
    val id: Int,
    val type: String, // "movie" | "tv"
    val title: String,
    val originalTitle: String,
    val year: Int?,
    val overview: String,
    val poster: String?,
    val backdrop: String?,
    val vote: Double,
    val voteCount: Int,
) {
    val posterUrl get() = poster?.let { "https://image.tmdb.org/t/p/w342$it" }
    val backdropUrl get() = backdrop?.let { "https://image.tmdb.org/t/p/w780$it" }
    val backdropLargeUrl get() = backdrop?.let { "https://image.tmdb.org/t/p/w1280$it" }
}

/**
 * The properly written title from TMDB for a catalogue entry with merge key [key], when it is
 * clearly the same title (only spelling, capitals or accents differ). Null otherwise.
 */
fun TmdbItem.titleFor(key: String): String? = when {
    title.isNotBlank() && Tags.mergeKey(title) == key -> title
    originalTitle.isNotBlank() && Tags.mergeKey(originalTitle) == key -> originalTitle
    else -> null
}

data class Ratings(val imdb: String?, val rottenTomatoes: String?, val metacritic: String?)

data class MetaDetails(
    val item: TmdbItem,
    val runtime: Int?,
    val genres: List<String>,
    val imdbId: String?,
    val seasons: Int?,
    val ratings: Ratings?,
    /** YouTube id of a trailer, if TMDB lists one. */
    val trailer: String? = null,
    val directors: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
)

data class CollectionDef(
    val key: String,
    val title: String,
    val type: String, // "movie" | "tv"
    val path: String = "",
    val params: Map<String, String> = emptyMap(),
    val pages: Int = 5,
    val titles: List<Pair<String, Int>> = emptyList(),
)

data class ResolvedCollection(
    val def: CollectionDef,
    val movies: List<Movie>,
    val shows: List<Show>,
    val backdrop: String?,
) {
    val size get() = movies.size + shows.size
}

/**
 * Talks to TMDB (collections, posters, synopsis, scores) and OMDb (IMDb, Rotten Tomatoes,
 * Metacritic). Responses are cached on disk.
 */
class MetaRepository(
    context: Context,
    private val store: UserStore,
    private val repo: PlaylistRepository,
    scope: CoroutineScope,
) {
    private val cacheDir = File(context.cacheDir, "meta").apply { mkdirs() }

    private val _collections = MutableStateFlow<List<ResolvedCollection>>(emptyList())
    val collections: StateFlow<List<ResolvedCollection>> = _collections.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    /** TMDB info known for playlist titles (key = Movie.id / Show.id), for scores on cards. */
    private val _known = MutableStateFlow<Map<String, TmdbItem>>(emptyMap())
    val known: StateFlow<Map<String, TmdbItem>> = _known.asStateFlow()

    /** One low-priority thread: hundreds of saved answers are read here just as the home screen opens. */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "collections").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }
    }.asCoroutineDispatcher()

    private val detailsCache = ConcurrentHashMap<String, MetaDetails>()

    init {
        scope.launch(Dispatchers.IO) {
            val old = System.currentTimeMillis() - 45 * 24 * 3_600_000L
            runCatching { cacheDir.listFiles()?.forEach { if (it.lastModified() < old) it.delete() } }
        }
        scope.launch {
            // Only when the films and series change: new channels don't affect the collections.
            combine(repo.view.map { it?.vod }.distinctUntilChanged(), store.tmdbKey) { v, k -> v to k }.collectLatest { (vod, key) ->
                if (vod == null || key.isBlank()) {
                    _collections.value = emptyList()
                } else {
                    resolveAll(vod, key)
                }
            }
        }
    }

    // --- collections --------------------------------------------------------------------

    private suspend fun resolveAll(vod: Vod, key: String) = withContext(worker) {
        _loading.value = true
        _lastError.value = null
        val matcher = Matcher(vod)
        // The first time rows appear as they are ready, a few at a time (each change redraws the
        // screen). Afterwards the old ones stay until the new ones are complete.
        val showPartial = _collections.value.isEmpty()
        var shownAt = System.currentTimeMillis()
        var failures = 0
        val out = ArrayList<ResolvedCollection>()
        val known = HashMap<String, TmdbItem>()
        for (def in Collections.all) {
            ensureActive()
            try {
                val items = fetchCollection(def, key)
                failures = 0
                val movies = LinkedHashMap<String, Movie>()
                val shows = LinkedHashMap<String, Show>()
                var backdrop: String? = null
                for (it in items) {
                    if (def.type == "movie") {
                        val m = matcher.movie(it) ?: continue
                        if (movies.putIfAbsent(m.id, m) == null) known[m.id] = it
                    } else {
                        val s = matcher.show(it) ?: continue
                        if (shows.putIfAbsent(s.id, s) == null) known[s.id] = it
                    }
                    if (backdrop == null) backdrop = it.backdropUrl
                }
                if (movies.size + shows.size >= 3) {
                    out += ResolvedCollection(def, movies.values.toList(), shows.values.toList(), backdrop)
                    if (showPartial && System.currentTimeMillis() - shownAt > 1500) {
                        shownAt = System.currentTimeMillis()
                        _known.update { it + known }
                        _collections.value = out.toList()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _lastError.value = e.message
                if (e is AuthException || ++failures >= 3) break // wrong key, or no connection
            }
        }
        _known.update { it + known }
        if (out.isNotEmpty() || showPartial) _collections.value = out.toList()
        _loading.value = false
    }

    private fun fetchCollection(def: CollectionDef, key: String): List<TmdbItem> {
        if (def.titles.isNotEmpty()) {
            return def.titles.mapNotNull { (title, year) -> searchTmdb(def.type, title, year, key) }
        }
        val out = ArrayList<TmdbItem>()
        for (page in 1..def.pages) {
            val params = def.params + mapOf("page" to page.toString(), "language" to LANG)
            val json = tmdb(def.path, params, key, ttlHours = 12) ?: break
            val results = json.optJSONArray("results") ?: break
            for (i in 0 until results.length()) parseItem(results.getJSONObject(i), def.type)?.let(out::add)
            if (page >= json.optInt("total_pages", 1)) break
        }
        return out
    }

    // --- details ------------------------------------------------------------------------

    suspend fun movieDetails(movie: Movie): MetaDetails? = details(movie.id, "movie", movie.title, movie.year)
    suspend fun showDetails(show: Show): MetaDetails? = details(show.id, "tv", show.name, show.year)

    private suspend fun details(id: String, type: String, title: String, year: Int?): MetaDetails? =
        withContext(Dispatchers.IO) {
            detailsCache[id]?.let { return@withContext it }
            val key = store.tmdbKey.value
            if (key.isBlank()) return@withContext null
            try {
                val item = _known.value[id] ?: searchTmdb(type, title, year, key) ?: return@withContext null
                val d = tmdb("/$type/${item.id}", mapOf(
                    "language" to LANG, "append_to_response" to "external_ids,videos,credits",
                    "include_video_language" to "es,en,null",
                ), key, ttlHours = 24 * 7)
                var overview = d?.optString("overview").orEmpty()
                if (overview.isBlank()) {
                    overview = tmdb("/$type/${item.id}", mapOf("language" to "en-US"), key, 24 * 7)
                        ?.optString("overview").orEmpty()
                }
                val genres = d?.optJSONArray("genres")?.let { a ->
                    List(a.length()) { a.getJSONObject(it).optString("name") }
                } ?: emptyList()
                val runtime = if (type == "movie") d?.optInt("runtime")?.takeIf { it > 0 }
                else d?.optJSONArray("episode_run_time")?.optInt(0)?.takeIf { it > 0 }
                val imdbId = (d?.optString("imdb_id")?.takeIf { it.startsWith("tt") })
                    ?: d?.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.startsWith("tt") }
                val ratings = imdbId?.let { omdb(it) }
                val credits = d?.optJSONObject("credits")
                val cast = credits?.optJSONArray("cast")?.let { a ->
                    (0 until minOf(a.length(), 5)).mapNotNull { a.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
                }.orEmpty()
                val directors = if (type == "movie") {
                    credits?.optJSONArray("crew")?.let { a ->
                        (0 until a.length()).mapNotNull { a.optJSONObject(it) }
                            .filter { it.optString("job") == "Director" }.map { it.optString("name") }
                    }.orEmpty()
                } else {
                    d?.optJSONArray("created_by")?.let { a ->
                        (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name") }
                    }.orEmpty()
                }.filter { it.isNotBlank() }.take(2)
                val videos = d?.optJSONObject("videos")?.optJSONArray("results")?.let { a ->
                    (0 until a.length()).mapNotNull { a.optJSONObject(it) }
                }.orEmpty().filter { it.optString("site") == "YouTube" && it.optString("key").isNotBlank() }
                val trailer = videos.filter { it.optString("type") == "Trailer" }
                    .sortedWith(compareBy({ if (it.optString("iso_639_1") == "es") 0 else 1 }, { if (it.optBoolean("official")) 0 else 1 }))
                    .firstOrNull()?.optString("key")
                val result = MetaDetails(
                    trailer = trailer, directors = directors, cast = cast,
                    item = item.copy(overview = overview.ifBlank { item.overview }),
                    runtime = runtime,
                    genres = genres,
                    imdbId = imdbId,
                    seasons = d?.optInt("number_of_seasons")?.takeIf { it > 0 },
                    ratings = ratings,
                )
                detailsCache[id] = result
                _known.update { it + (id to item) }
                result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _lastError.value = e.message
                null
            }
        }

    // --- recommendations ----------------------------------------------------------------

    /** Titles from the catalogue that TMDB recommends after [movie]; same-pack titles as a fallback. */
    suspend fun similarMovies(movie: Movie): List<Movie> = withContext(Dispatchers.IO) {
        val view = repo.view.value ?: return@withContext emptyList()
        val matcher = Matcher(view.vod)
        val out = LinkedHashMap<String, Movie>()
        recommended("movie", movie.id, movie.title, movie.year) { item ->
            matcher.movie(item)?.takeIf { it.id != movie.id }?.let { m ->
                if (out.putIfAbsent(m.id, m) == null) m.id else null
            }
        }
        if (out.size < 6) {
            val group = movie.versions.first().group
            view.movies.asSequence()
                .filter { m -> m.id != movie.id && m.poster != null && m.versions.any { it.group == group } }.take(18)
                .forEach { out.putIfAbsent(it.id, it) }
        }
        out.values.take(24)
    }

    suspend fun similarShows(show: Show): List<Show> = withContext(Dispatchers.IO) {
        val view = repo.view.value ?: return@withContext emptyList()
        val matcher = Matcher(view.vod)
        val out = LinkedHashMap<String, Show>()
        recommended("tv", show.id, show.name, show.year) { item ->
            matcher.show(item)?.takeIf { it.id != show.id }?.let { s ->
                if (out.putIfAbsent(s.id, s) == null) s.id else null
            }
        }
        if (out.size < 6) {
            val group = show.groups.firstOrNull()
            view.shows.asSequence()
                .filter { it.id != show.id && it.poster != null && group in it.groups }.take(18)
                .forEach { out.putIfAbsent(it.id, it) }
        }
        out.values.take(24)
    }

    /** Walks TMDB's recommendations for a title; [accept] returns the catalogue id it matched, if any. */
    private fun recommended(type: String, id: String, title: String, year: Int?, accept: (TmdbItem) -> String?) {
        val key = store.tmdbKey.value
        if (key.isBlank()) return
        try {
            val item = _known.value[id] ?: searchTmdb(type, title, year, key) ?: return
            val found = HashMap<String, TmdbItem>()
            for (path in listOf("recommendations", "similar")) {
                for (page in 1..2) {
                    val json = tmdb("/$type/${item.id}/$path", mapOf("language" to LANG, "page" to "$page"), key, 24 * 7)
                        ?: break
                    val results = json.optJSONArray("results") ?: break
                    for (i in 0 until results.length()) {
                        val rec = parseItem(results.getJSONObject(i), type) ?: continue
                        accept(rec)?.let { found[it] = rec }
                    }
                    if (page >= json.optInt("total_pages", 1)) break
                }
                if (found.size >= 14) break
            }
            if (found.isNotEmpty()) _known.update { it + found }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _lastError.value = e.message
        }
    }

    private fun omdb(imdbId: String): Ratings? {
        val key = store.omdbKey.value
        if (key.isBlank()) return null
        val url = "https://www.omdbapi.com/?i=$imdbId&apikey=${enc(key)}"
        val json = getJson(url, cacheKey = "omdb:$imdbId", ttlHours = 24 * 7) ?: return null
        if (json.optString("Response") == "False") return null
        var rt: String? = null
        json.optJSONArray("Ratings")?.let { a ->
            for (i in 0 until a.length()) {
                val r = a.getJSONObject(i)
                if (r.optString("Source") == "Rotten Tomatoes") rt = r.optString("Value")
            }
        }
        fun clean(s: String?) = s?.takeIf { it.isNotBlank() && it != "N/A" }
        return Ratings(clean(json.optString("imdbRating")), clean(rt), clean(json.optString("Metascore")))
    }

    // --- TMDB plumbing ------------------------------------------------------------------

    private fun searchTmdb(type: String, title: String, year: Int?, key: String): TmdbItem? {
        fun search(withYear: Boolean): List<TmdbItem> {
            val params = HashMap<String, String>()
            params["query"] = title
            params["language"] = LANG
            if (withYear && year != null) {
                params[if (type == "movie") "primary_release_year" else "first_air_date_year"] = year.toString()
            }
            val json = tmdb("/search/$type", params, key, ttlHours = 24 * 30) ?: return emptyList()
            val a = json.optJSONArray("results") ?: return emptyList()
            return (0 until a.length()).mapNotNull { parseItem(a.getJSONObject(it), type) }
        }
        var results = search(withYear = true)
        if (results.isEmpty() && year != null) results = search(withYear = false)
        if (results.isEmpty()) return null
        val wanted = Tags.mergeKey(title)
        return results.firstOrNull {
            (Tags.mergeKey(it.title) == wanted || Tags.mergeKey(it.originalTitle) == wanted) &&
                (year == null || it.year == null || kotlin.math.abs(it.year - year) <= 1)
        } ?: results.first()
    }

    private fun parseItem(o: JSONObject, type: String): TmdbItem? {
        val id = o.optInt("id", -1).takeIf { it > 0 } ?: return null
        val title = o.optString(if (type == "movie") "title" else "name")
        val original = o.optString(if (type == "movie") "original_title" else "original_name")
        val date = o.optString(if (type == "movie") "release_date" else "first_air_date")
        return TmdbItem(
            id = id, type = type, title = title, originalTitle = original,
            year = date.take(4).toIntOrNull(),
            overview = o.optString("overview"),
            poster = o.optString("poster_path").takeIf { it.startsWith("/") },
            backdrop = o.optString("backdrop_path").takeIf { it.startsWith("/") },
            vote = o.optDouble("vote_average", 0.0),
            voteCount = o.optInt("vote_count", 0),
        )
    }

    class AuthException(msg: String) : Exception(msg)

    private fun tmdb(path: String, params: Map<String, String>, key: String, ttlHours: Int): JSONObject? {
        val bearer = key.startsWith("eyJ")
        val query = params.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${enc(it.value)}" }
        val base = "https://api.themoviedb.org/3$path?$query"
        val url = if (bearer) base else "$base&api_key=${enc(key)}"
        return getJson(url, cacheKey = "tmdb:$base", ttlHours = ttlHours,
            headers = if (bearer) mapOf("Authorization" to "Bearer $key") else emptyMap())
    }

    private fun getJson(
        url: String,
        cacheKey: String,
        ttlHours: Int,
        headers: Map<String, String> = emptyMap(),
    ): JSONObject? {
        val file = File(cacheDir, sha1(cacheKey))
        if (file.exists() && System.currentTimeMillis() - file.lastModified() < ttlHours * 3_600_000L) {
            try {
                return JSONObject(file.readText())
            } catch (_: Exception) {
            }
        }
        return try {
            download(url, file, headers)
        } catch (e: java.io.IOException) {
            // No connection right now: an old answer is better than none.
            if (!file.exists()) throw e
            try { JSONObject(file.readText()) } catch (_: org.json.JSONException) { throw e }
        }
    }

    private fun download(url: String, file: File, headers: Map<String, String>): JSONObject? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        val code = conn.responseCode
        if (code != 200) {
            conn.disconnect()
            if (code == 401) throw AuthException("TMDB/OMDb key rejected (HTTP 401)")
            if (code == 404) return null
            throw java.io.IOException("HTTP $code")
        }
        // Read to the end without disconnecting, so the next request reuses the connection.
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        file.writeText(text)
        return JSONObject(text)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        const val LANG = "es-ES"
    }
}

/** Matches TMDB results to titles present in the (filtered) playlist. */
class Matcher(private val vod: Vod) {
    // The same title comes back in many collections; working out its key is the slow part.
    private val movies = HashMap<Int, Movie?>()
    private val shows = HashMap<Int, Show?>()

    fun movie(item: TmdbItem): Movie? {
        if (item.id in movies) return movies[item.id]
        return findMovie(item).also { movies[item.id] = it }
    }

    fun show(item: TmdbItem): Show? {
        if (item.id in shows) return shows[item.id]
        return keysOf(item).firstNotNullOfOrNull { vod.showByKey(it) }.also { shows[item.id] = it }
    }

    private fun keysOf(item: TmdbItem) =
        listOf(item.title, item.originalTitle).filter { it.isNotBlank() }.distinct().map { Tags.mergeKey(it) }.distinct()

    private fun findMovie(item: TmdbItem): Movie? {
        val candidates = keysOf(item).flatMap { vod.moviesByKey(it) }
        if (candidates.isEmpty()) return null
        val y = item.year ?: return candidates.first()
        return candidates.firstOrNull { it.year == y }
            ?: candidates.firstOrNull { it.year != null && kotlin.math.abs(it.year - y) <= 1 }
            ?: candidates.firstOrNull { it.year == null }
    }
}

object Collections {
    private const val DISCOVER_MOVIE = "/discover/movie"
    private const val DISCOVER_TV = "/discover/tv"
    private val popular = mapOf("sort_by" to "popularity.desc", "vote_count.gte" to "150")

    private fun movieGenre(key: String, title: String, genres: String) =
        CollectionDef(key, title, "movie", DISCOVER_MOVIE, popular + ("with_genres" to genres), pages = 8)

    private fun tvGenre(key: String, title: String, genres: String) =
        CollectionDef(key, title, "tv", DISCOVER_TV, popular + ("with_genres" to genres), pages = 6)

    private fun movieProvider(key: String, title: String, id: Int) = CollectionDef(
        key, title, "movie", DISCOVER_MOVIE,
        mapOf("with_watch_providers" to "$id", "watch_region" to "ES", "sort_by" to "popularity.desc"), pages = 5,
    )

    private fun tvProvider(key: String, title: String, id: Int) = CollectionDef(
        key, title, "tv", DISCOVER_TV,
        mapOf("with_watch_providers" to "$id", "watch_region" to "ES", "sort_by" to "popularity.desc"), pages = 5,
    )

    /** Best Picture winners (film release year). */
    private val bestPicture = listOf(
        "Anora" to 2024, "Oppenheimer" to 2023, "Everything Everywhere All at Once" to 2022,
        "CODA" to 2021, "Nomadland" to 2020, "Parasite" to 2019, "Green Book" to 2018,
        "The Shape of Water" to 2017, "Moonlight" to 2016, "Spotlight" to 2015, "Birdman" to 2014,
        "12 Years a Slave" to 2013, "Argo" to 2012, "The Artist" to 2011, "The King's Speech" to 2010,
        "The Hurt Locker" to 2008, "Slumdog Millionaire" to 2008, "No Country for Old Men" to 2007,
        "The Departed" to 2006, "Crash" to 2005, "Million Dollar Baby" to 2004,
        "The Lord of the Rings: The Return of the King" to 2003, "Chicago" to 2002,
        "A Beautiful Mind" to 2001, "Gladiator" to 2000, "American Beauty" to 1999,
        "Shakespeare in Love" to 1998, "Titanic" to 1997, "The English Patient" to 1996,
        "Braveheart" to 1995, "Forrest Gump" to 1994, "Schindler's List" to 1993,
        "Unforgiven" to 1992, "The Silence of the Lambs" to 1991, "Dances with Wolves" to 1990,
        "Rain Man" to 1988, "Platoon" to 1986, "Amadeus" to 1984, "Rocky" to 1976,
        "One Flew Over the Cuckoo's Nest" to 1975, "The Godfather Part II" to 1974,
        "The Godfather" to 1972, "Casablanca" to 1942,
    )

    private val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)

    /** Genre rows (named as in [Tags.genreOrder]) → the TMDB collections that feed them. */
    val genreKeys: Map<String, List<String>> = mapOf(
        "Action & Adventure" to listOf("m_action", "t_action"),
        "Comedy" to listOf("m_comedy", "t_comedy"),
        "Drama" to listOf("m_drama", "t_drama"),
        "Thriller & Crime" to listOf("m_thriller", "m_crime", "m_mystery", "t_crime", "t_mystery"),
        "Horror" to listOf("m_horror"),
        "Sci-Fi & Fantasy" to listOf("m_scifi", "m_fantasy", "t_scifi"),
        "Romance" to listOf("m_romance"),
        "Family & Animation" to listOf("m_family", "m_animation", "t_animation"),
        "Documentaries" to listOf("m_docs", "t_docs"),
        "War & Western" to listOf("m_war"),
    )

    val movies: List<CollectionDef> = listOf(
        CollectionDef("m_trending", "Trending this week", "movie", "/trending/movie/week", pages = 5),
        CollectionDef(
            "m_year", "Most watched of $year", "movie", DISCOVER_MOVIE,
            mapOf("primary_release_year" to "$year", "sort_by" to "popularity.desc"), pages = 6,
        ),
        CollectionDef("m_cinema", "In cinemas now", "movie", "/movie/now_playing", mapOf("region" to "ES"), pages = 5),
        CollectionDef("m_popular", "Popular right now", "movie", "/movie/popular", pages = 5),
        CollectionDef("m_top", "All-time classics", "movie", "/movie/top_rated", pages = 10),
        CollectionDef("m_oscars", "Best Picture winners", "movie", titles = bestPicture),
        movieProvider("m_netflix", "On Netflix", 8),
        movieProvider("m_prime", "On Prime Video", 119),
        movieProvider("m_disney", "On Disney+", 337),
        movieProvider("m_max", "On Max", 1899),
        movieProvider("m_movistar", "On Movistar Plus+", 149),
        movieProvider("m_apple", "On Apple TV+", 350),
        movieGenre("m_action", "Action & Adventure", "28|12"),
        movieGenre("m_comedy", "Comedy", "35"),
        movieGenre("m_drama", "Drama", "18"),
        movieGenre("m_scifi", "Science Fiction", "878"),
        movieGenre("m_fantasy", "Epic Fantasy", "14"),
        movieGenre("m_thriller", "Thrillers", "53"),
        movieGenre("m_crime", "Crime", "80"),
        movieGenre("m_horror", "Horror Night", "27"),
        movieGenre("m_romance", "Romance", "10749"),
        movieGenre("m_animation", "Animation", "16"),
        movieGenre("m_family", "Family", "10751"),
        movieGenre("m_mystery", "Mind Twists & Mystery", "9648"),
        movieGenre("m_war", "War & History", "10752|36"),
        movieGenre("m_docs", "Documentaries", "99"),
    )

    val shows: List<CollectionDef> = listOf(
        CollectionDef("t_trending", "Trending series", "tv", "/trending/tv/week", pages = 5),
        CollectionDef(
            "t_year", "Most watched series of $year", "tv", DISCOVER_TV,
            mapOf("first_air_date_year" to "$year", "sort_by" to "popularity.desc"), pages = 6,
        ),
        CollectionDef("t_popular", "Popular series", "tv", "/tv/popular", pages = 5),
        CollectionDef("t_top", "Acclaimed series", "tv", "/tv/top_rated", pages = 8),
        tvProvider("t_netflix", "Netflix series", 8),
        tvProvider("t_prime", "Prime Video series", 119),
        tvProvider("t_disney", "Disney+ series", 337),
        tvProvider("t_max", "HBO / Max series", 1899),
        tvProvider("t_movistar", "Movistar Plus+ series", 149),
        tvProvider("t_apple", "Apple TV+ series", 350),
        tvGenre("t_drama", "Drama series", "18"),
        tvGenre("t_comedy", "Comedy series", "35"),
        tvGenre("t_crime", "Crime series", "80"),
        tvGenre("t_scifi", "Sci-Fi & Fantasy series", "10765"),
        tvGenre("t_action", "Action & Adventure series", "10759"),
        tvGenre("t_mystery", "Mystery series", "9648"),
        tvGenre("t_animation", "Animated series", "16"),
        tvGenre("t_docs", "Docuseries", "99"),
    )

    val all: List<CollectionDef> = movies + shows
}
