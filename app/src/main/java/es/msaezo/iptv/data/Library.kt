package es.msaezo.iptv.data

import java.text.Normalizer

/** What the user wants to see. */
data class LibraryFilter(
    /** Languages shown for movies & series (codes from [Tags.languageLabels]). */
    val languages: Set<String> = DEFAULT_LANGUAGES,
    /** Live TV regions listed first, in this order. */
    val liveRegionOrder: List<String> = listOf("ES", "UK", "US"),
) {
    companion object {
        val DEFAULT_LANGUAGES = setOf("es", "en", "multi", "vose", Tags.UNKNOWN)
    }
}

/**
 * The whole playlist, parsed and merged:
 * - live channels as they come,
 * - movie versions merged into [Movie] titles,
 * - episodes merged into [Show]s with [Episode]s holding every version.
 */
class Library private constructor(
    val live: List<Entry>,
    val movies: List<Movie>,
    val shows: List<Show>,
    /** How many movie/series streams exist per language (for the Settings checklist). */
    val languageCounts: Map<String, Int>,
    val totalCount: Int,
    val epgUrl: String?,
) {
    /**
     * The same catalogue with a new channel list. Films and series are shared, not rebuilt,
     * so the hourly channel refresh does not need memory for a second copy of everything.
     */
    fun withLive(newLive: List<Entry>): Library =
        Library(newLive, movies, shows, languageCounts, totalCount - live.size + newLive.size, epgUrl)

    /**
     * What to show with [filter]. When only the channels changed since [previous], its films and
     * series (and everything worked out from them) are kept as they are.
     */
    fun view(filter: LibraryFilter, previous: LibraryView? = null): LibraryView {
        val same = previous?.vod?.takeIf {
            it.languages == filter.languages && previous.library.movies === movies && previous.library.shows === shows
        }
        return LibraryView(this, filter, same ?: Vod(movies, shows, filter.languages))
    }

    companion object {
        operator fun invoke(
            entries: List<Entry>,
            epgUrl: String? = null,
            seriesSources: List<SeriesSource> = emptyList(),
        ): Library {
            val movieEntries = entries.filter { it.type == ContentType.MOVIE }
            val episodeEntries = entries.filter { it.type == ContentType.SERIES }
            val languageCounts = ((movieEntries + episodeEntries).map { it.language } + seriesSources.map { it.language })
                .groupingBy { it }.eachCount()
                .entries.sortedByDescending { it.value }.associate { it.key to it.value }
            return Library(
                entries.filter { it.type == ContentType.LIVE },
                mergeMovies(movieEntries),
                mergeShows(episodeEntries) + mergeSeriesSources(seriesSources),
                languageCounts, entries.size + seriesSources.size, epgUrl,
            )
        }
        private val marks = Regex("\\p{Mn}+")
        fun normalize(s: String): String {
            for (c in s) if (c.code >= 128) {
                return Normalizer.normalize(s, Normalizer.Form.NFD).replace(marks, "").lowercase()
            }
            return s.lowercase()
        }

        fun <T> groupInOrder(items: List<T>, key: (T) -> String): List<Category<T>> {
            val map = LinkedHashMap<String, MutableList<T>>()
            for (i in items) map.getOrPut(key(i)) { ArrayList() }.add(i)
            return map.map { Category(it.key, it.value) }
        }

        fun mergeMovies(entries: List<Entry>): List<Movie> {
            val byTitle = LinkedHashMap<String, MutableList<Entry>>()
            for (e in entries) byTitle.getOrPut(e.key.ifEmpty { Tags.mergeKey(e.title) }) { ArrayList() }.add(e)

            val out = ArrayList<Movie>(byTitle.size)
            for ((key, versions) in byTitle) {
                // Same title but different years = different films (remakes).
                val years = versions.mapNotNull { it.year }.distinct()
                val clusters: Map<Int?, List<Entry>> = if (years.size <= 1) {
                    mapOf(years.firstOrNull() to versions)
                } else {
                    val withYear = versions.filter { it.year != null }.groupBy { it.year }
                    val biggest = withYear.maxByOrNull { it.value.size }!!.key
                    val noYear = versions.filter { it.year == null }
                    withYear.mapValues { (y, list) -> if (y == biggest) list + noYear else list }
                }
                for ((year, list) in clusters) {
                    val sorted = sortVersions(list)
                    out += Movie(
                        id = "$key|${year ?: ""}",
                        title = list.first().title,
                        year = year,
                        poster = list.firstNotNullOfOrNull { it.logo },
                        versions = sorted,
                    )
                }
            }
            return out
        }

        fun mergeShows(entries: List<Entry>): List<Show> {
            val byShow = LinkedHashMap<String, MutableList<IndexedValue<Entry>>>()
            entries.forEachIndexed { i, e ->
                val key = e.key.ifEmpty { Tags.mergeKey(e.showName ?: e.title) }
                byShow.getOrPut(key) { ArrayList() }.add(IndexedValue(i, e))
            }
            return byShow.map { (key, list) ->
                val episodes = LinkedHashMap<String, MutableList<IndexedValue<Entry>>>()
                for (iv in list) {
                    val e = iv.value
                    val epKey = if (e.episode != null) "${e.season ?: 1}x${e.episode}" else "u:${e.url}"
                    episodes.getOrPut(epKey) { ArrayList() }.add(iv)
                }
                val eps = episodes.values.map { vs ->
                    val first = vs.first().value
                    vs.first().index to Episode(
                        season = first.season ?: 1,
                        number = first.episode,
                        title = vs.map { it.value.title }.firstOrNull { !it.startsWith("Episode ") }
                            ?: first.title,
                        versions = sortVersions(vs.map { it.value }),
                    )
                }.sortedWith(
                    compareBy({ it.second.season }, { it.second.number ?: Int.MAX_VALUE }, { it.first })
                ).map { it.second }
                Show(
                    id = key,
                    name = list.first().value.showName ?: list.first().value.title,
                    poster = list.firstNotNullOfOrNull { it.value.logo },
                    episodes = eps,
                )
            }
        }

        /** Xtream series: one lazy [Show] per title, merging language versions. */
        fun mergeSeriesSources(sources: List<SeriesSource>): List<Show> {
            val byKey = LinkedHashMap<String, MutableList<SeriesSource>>()
            for (s in sources) byKey.getOrPut(Tags.mergeKey(s.title)) { ArrayList() }.add(s)
            return byKey.map { (key, list) ->
                val sorted = list.sortedBy { langRank(it.language) }
                Show(
                    id = "x:$key",
                    name = sorted.first().title,
                    poster = sorted.firstNotNullOfOrNull { it.cover },
                    episodes = emptyList(),
                    sources = sorted,
                )
            }
        }

        /** Preferred order for picking a version: language preference, then quality. */
        val languagePreference = listOf("es", "multi", "en", "vose", "lat")

        fun langRank(lang: String): Int =
            languagePreference.indexOf(lang).let { if (it < 0) languagePreference.size else it }

        fun sortVersions(list: List<Entry>): List<Entry> =
            list.sortedWith(compareBy({ langRank(it.language) }, { -Tags.qualityRank(it.quality) }))

        /** Best version, optionally constrained to a language. */
        fun bestVersion(versions: List<Entry>, preferredLanguage: String? = null): Entry? {
            if (preferredLanguage != null) {
                versions.firstOrNull { it.language == preferredLanguage }?.let { return it }
            }
            return versions.firstOrNull()
        }
    }
}

/**
 * The films and series shown with a set of languages, and everything worked out from them.
 * Kept apart from the channels so that the hourly channel refresh doesn't redo any of it.
 */
class Vod(allMovies: List<Movie>, allShows: List<Show>, val languages: Set<String>) {

    val movies: List<Movie> = allMovies.mapNotNull { m ->
        val vs = m.versions.filter { it.language in languages }
        when {
            vs.isEmpty() -> null
            vs.size == m.versions.size -> m
            else -> m.copy(versions = vs, poster = m.poster ?: vs.firstNotNullOfOrNull { it.logo })
        }
    }

    val shows: List<Show> = allShows.mapNotNull { s ->
        if (s.sources.isNotEmpty()) {
            val src = s.sources.filter { it.language in languages }
            return@mapNotNull when {
                src.isEmpty() -> null
                src.size == s.sources.size -> s
                else -> s.copy(sources = src, poster = src.firstNotNullOfOrNull { it.cover } ?: s.poster)
            }
        }
        val eps = s.episodes.mapNotNull { ep ->
            val vs = ep.versions.filter { it.language in languages }
            when {
                vs.isEmpty() -> null
                vs.size == ep.versions.size -> ep
                else -> ep.copy(versions = vs)
            }
        }
        if (eps.isEmpty()) null else if (eps.size == s.episodes.size &&
            eps.zip(s.episodes).all { it.first === it.second }) s else s.copy(episodes = eps)
    }

    val movieCategories: List<Category<Movie>> by lazy { categoriesOf(movies) { it.versions.map { v -> v.group } } }
    val showCategories: List<Category<Show>> by lazy {
        categoriesOf(shows) { s -> s.episodes.flatMap { ep -> ep.versions.map { it.group } } + s.sources.map { it.group } }
    }

    // --- smart rows (worked out the first time a screen asks for them, off the UI thread) --

    val movieGenres: List<Category<Movie>> by lazy {
        byGenre(movies) { m -> m.versions.map { it.group } }
    }
    val showGenres: List<Category<Show>> by lazy {
        byGenre(shows) { s -> s.sources.map { it.group } + s.episodes.flatMap { ep -> ep.versions.map { it.group } } }
    }
    val recentMovies: List<Movie> by lazy { top(movies, 60) { m -> m.added.takeIf { it > 0 }?.toDouble() } }
    val recentShows: List<Show> by lazy { top(shows, 60) { s -> s.added.takeIf { it > 0 }?.toDouble() } }
    val thisYear: Int = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
    val newMovies: List<Movie> by lazy { top(movies, 60) { m -> if (m.year == thisYear) m.rating ?: 0.0 else null } }
    val topRatedMovies: List<Movie> by lazy {
        top(movies, 60) { m -> m.rating?.takeIf { it in 7.0..9.4 && m.poster != null } }
    }
    val topRatedShows: List<Show> by lazy {
        top(shows, 60) { s -> s.rating?.takeIf { it in 7.0..9.4 && s.poster != null } }
    }

    /** The [n] items with the highest [score] (null = leave out), without sorting the whole list. */
    private fun <T> top(items: List<T>, n: Int, score: (T) -> Double?): List<T> {
        class Hit(val item: T, val score: Double, val index: Int)
        val worstFirst = Comparator<Hit> { a, b ->
            val c = a.score.compareTo(b.score)
            if (c != 0) c else b.index.compareTo(a.index)
        }
        val heap = java.util.PriorityQueue(n + 1, worstFirst)
        for (i in items.indices) {
            val s = score(items[i]) ?: continue
            if (heap.size == n && s <= heap.peek()!!.score) continue
            heap.add(Hit(items[i], s, i))
            if (heap.size > n) heap.poll()
        }
        return heap.sortedWith(worstFirst.reversed()).map { it.item }
    }

    private fun <T> byGenre(items: List<T>, groups: (T) -> List<String>): List<Category<T>> {
        val map = HashMap<String, MutableList<T>>()
        for (item in items) {
            var last: String? = null
            for (g in groups(item)) {
                val genre = Tags.genreOfGroup(g) ?: continue
                if (genre == last) continue
                val list = map.getOrPut(genre) { ArrayList() }
                if (list.lastOrNull() !== item) list.add(item)
                last = genre
            }
        }
        return Tags.genreOrder.mapNotNull { g -> map[g]?.let { Category<T>(g, it) } }
    }

    // --- lookups ------------------------------------------------------------------------

    private val movieIds by lazy { HashIndex(movies, movies.size, { m, k -> m.id == k }) { m, add -> add(m.id) } }
    private val showIds by lazy { HashIndex(shows, shows.size, { s, k -> s.id == k }) { s, add -> add(s.id) } }
    private val movieKeys by lazy {
        HashIndex(movies, movies.size, { m, k -> keyLength(m) == k.length && m.id.startsWith(k) }) { m, add ->
            add(m.id.substring(0, keyLength(m)))
        }
    }
    private val showKeys by lazy {
        HashIndex(shows, shows.size, { s, k -> s.id.removePrefix("x:") == k }) { s, add -> add(s.id.removePrefix("x:")) }
    }
    private val movieUrls by lazy {
        HashIndex(movies, movies.sumOf { it.versions.size }, { m, k -> m.versions.any { it.url == k } }) { m, add ->
            for (v in m.versions) add(v.url)
        }
    }
    private val showUrls by lazy {
        HashIndex(shows, shows.sumOf { s -> s.episodes.sumOf { it.versions.size } },
            { s, k -> s.episodes.any { ep -> ep.versions.any { it.url == k } } }) { s, add ->
            for (ep in s.episodes) for (v in ep.versions) add(v.url)
        }
    }

    /** A movie's id is "key|year": where the key ends. */
    private fun keyLength(m: Movie): Int = m.id.lastIndexOf('|').let { if (it < 0) m.id.length else it }

    /** Builds the lookups the home screen needs at once, so the first frame doesn't wait for them. */
    fun warm() {
        movieIds; showIds; movieUrls; showUrls
    }

    fun movieFor(url: String): Movie? = movieUrls.first(url)
    fun showFor(url: String): Show? = showUrls.first(url)
    fun movieById(id: String): Movie? = movieIds.first(id)
    fun showById(id: String): Show? = showIds.first(id)
    /** Films whose merge key (see [Tags.mergeKey]) is [key]: usually one, more for remakes. */
    fun moviesByKey(key: String): List<Movie> = movieKeys.all(key)
    fun showByKey(key: String): Show? = showKeys.first(key)

    private fun <T> categoriesOf(items: List<T>, groups: (T) -> List<String>): List<Category<T>> {
        val map = LinkedHashMap<String, MutableList<T>>()
        for (item in items) {
            for (g in groups(item).distinct()) map.getOrPut(g) { ArrayList() }.add(item)
        }
        val cats = map.map { Category<T>(it.key, it.value) }
        return if (cats.size > 1) listOf(Category(LibraryView.ALL, items)) + cats else cats
    }

    // --- search -------------------------------------------------------------------------

    fun searchMovies(terms: List<String>, limit: Int): List<Movie> = find(movies, terms, limit) { it.id }
    fun searchShows(terms: List<String>, limit: Int): List<Show> = find(shows, terms, limit) { it.id.removePrefix("x:") }

    /**
     * Ids already hold the title in lower case without accents, so nothing extra is kept in
     * memory. Titles that start with the search come first, then those with a word that does.
     */
    private fun <T> find(items: List<T>, terms: List<String>, limit: Int, key: (T) -> String): List<T> {
        val phrase = terms.joinToString(" ")
        val word = " $phrase"
        val starts = ArrayList<T>(); val words = ArrayList<T>(); val rest = ArrayList<T>()
        for (item in items) {
            val k = key(item)
            if (!terms.all { k.contains(it) }) continue
            val bucket = if (k.startsWith(phrase)) starts else if (k.contains(word)) words else rest
            if (bucket.size < limit) bucket += item
            if (starts.size >= limit) break
        }
        return (starts + words + rest).take(limit)
    }
}

/** A filtered, sorted view of a [Library] ready for the UI. */
class LibraryView(
    val library: Library,
    val filter: LibraryFilter,
    val vod: Vod = Vod(library.movies, library.shows, filter.languages),
) {

    val liveCategories: List<Category<Entry>> = run {
        val cats = Library.groupInOrder(library.live) { it.group }
        val order = filter.liveRegionOrder
        cats.withIndex().sortedWith(compareBy({
            val r = Tags.regionOfLiveGroup(it.value.name)
            val idx = if (r == null) -1 else order.indexOf(r)
            if (idx < 0) order.size else idx
        }, { it.index })).map { it.value }
    }

    /** Live channels in display order (used for zapping). */
    val live: List<Entry> = liveCategories.flatMap { it.items }

    val movies: List<Movie> get() = vod.movies
    val shows: List<Show> get() = vod.shows

    /** Live TV by sport / country / events, built the first time Live TV is opened. */
    val liveGuide: LiveGuide by lazy { LiveGuide(library.live) }

    fun movieFor(url: String): Movie? = vod.movieFor(url)
    fun showFor(url: String): Show? = vod.showFor(url)
    fun movieById(id: String): Movie? = vod.movieById(id)
    fun showById(id: String): Show? = vod.showById(id)

    val isEmpty: Boolean get() = live.isEmpty() && movies.isEmpty() && shows.isEmpty()

    // --- search -----------------------------------------------------------------------

    private val liveKeys by lazy { live.map { Library.normalize(it.title) } }

    data class SearchResults(val live: List<Entry>, val movies: List<Movie>, val shows: List<Show>) {
        val isEmpty get() = live.isEmpty() && movies.isEmpty() && shows.isEmpty()
    }

    fun search(query: String, limit: Int = 60): SearchResults {
        val q = Library.normalize(query).trim()
        if (q.length < 2) return SearchResults(emptyList(), emptyList(), emptyList())
        val words = q.split(' ').filter { it.isNotBlank() }
        val channels = ArrayList<Entry>()
        for (i in live.indices) {
            if (words.all { liveKeys[i].contains(it) }) {
                channels += live[i]
                if (channels.size >= limit) break
            }
        }
        val terms = Tags.searchTerms(query).ifEmpty { words }
        return SearchResults(channels, vod.searchMovies(terms, limit), vod.searchShows(terms, limit))
    }

    companion object {
        const val ALL = "All"
    }
}
