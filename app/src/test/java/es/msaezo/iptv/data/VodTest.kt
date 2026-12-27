package es.msaezo.iptv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class VodTest {
    private fun film(id: Int, name: String, group: String = "ES | CINE", rating: Double? = null, added: Long = 0) =
        Classifier.movie(name, "http://h/movie/u/p/$id.mkv", "http://i/$id.jpg", group, null)
            .copy(rating = rating, added = added)

    private fun channel(id: Int, name: String) =
        Entry(title = name, rawName = name, url = "http://h/live/u/p/$id.ts", logo = null,
            group = "ES | GENERALISTAS", tvgId = null, type = ContentType.LIVE)

    private val films = listOf(
        film(1, "Dune (1984)", added = 10, rating = 6.0),
        film(2, "Dune (2021)", added = 30, rating = 8.0),
        film(3, "EN - Dune (2021) 4K", "EN | MOVIES", added = 20),
        film(4, "Las dunas del desierto (2001)", added = 40, rating = 7.5),
        film(5, "Amélie (2001)", rating = 8.0),
        film(6, "Spider-Man (2002)", rating = 9.9),
    )
    private val series = listOf(SeriesSource("1", "ES - Dark", "Dark", "ES | SERIES", null, 8.9, "es", 2017))
    private val lib = Library(films + channel(100, "La 1"), null, series)
    private val view = lib.view(LibraryFilter())

    @Test fun findsByIdKeyAndAddress() {
        for (m in view.movies) {
            assertSame(m, view.movieById(m.id))
            for (v in m.versions) assertSame(m, view.movieFor(v.url))
        }
        assertEquals(listOf(1984, 2021), view.vod.moviesByKey("dune").map { it.year })
        assertEquals(2, view.vod.moviesByKey("dune").last().versions.size)
        assertNull(view.movieById("dune|1999"))
        assertNull(view.movieFor("http://h/movie/u/p/999.mkv"))
        assertEquals("Dark", view.vod.showByKey("dark")?.name)
        assertSame(view.shows.single(), view.showById("x:dark"))
    }

    @Test fun searchPutsTitlesThatStartWithItFirst() {
        fun titles(q: String) = view.search(q).movies.map { it.title }
        assertEquals(listOf("Dune", "Dune"), titles("dune"))
        assertEquals(listOf("Dune", "Dune", "Las dunas del desierto"), titles("DUN"))
        assertEquals(listOf("Amélie"), titles("amelie"))
        assertEquals(listOf("Spider-Man"), titles("spider-man"))
        assertEquals(listOf("Dune", "Dune"), titles("dune 4k"))
        assertEquals("Dark", view.search("dark").shows.single().name)
        assertEquals("La 1", view.search("la 1").live.single().title)
        assertEquals(true, view.search("d").isEmpty)
    }

    @Test fun rowsAreOrdered() {
        assertEquals(listOf("Las dunas del desierto", "Dune", "Dune"), view.vod.recentMovies.map { it.title })
        // Best first, equal ones in catalogue order, absurd ratings left out.
        assertEquals(listOf("Dune", "Amélie", "Las dunas del desierto"), view.vod.topRatedMovies.map { it.title })
    }

    @Test fun newChannelsKeepFilmsAndSeries() {
        val fresh = lib.withLive(listOf(channel(100, "La 1"), channel(101, "La 2")))
        val next = fresh.view(LibraryFilter(), view)
        assertSame(view.vod, next.vod)
        assertEquals(2, next.live.size)
        assertNotSame(view.vod, fresh.view(LibraryFilter(languages = setOf("en")), view).vod)
    }

    @Test fun favouritesByChannelOrOldAddress() {
        val guide = LiveGuide(listOf(channel(1, "La 1 HD"), channel(2, "La 1 FHD"), channel(3, "La 2"), channel(4, "Antena 3")))
        val la2 = guide.channelOf("http://h/live/u/p/3.ts")!!
        val favs = guide.favourites(setOf("l:${la2.id}", "l:http://h/live/u/p/2.ts", "m:dune|2021", "l:gone"))
        assertEquals(listOf("La 1", "La 2"), favs.map { it.name })
    }
}
