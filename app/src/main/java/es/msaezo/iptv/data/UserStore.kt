package es.msaezo.iptv.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class Progress(val position: Long, val duration: Long, val updatedAt: Long) {
    val fraction: Float get() = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val finished: Boolean get() = duration > 0 && position >= duration * 0.92
    val inProgress: Boolean get() = position > 30_000 && !finished
}

/** Settings and personal data (favorites, watch progress), persisted in SharedPreferences. */
class UserStore(context: Context) {

    private val prefs = context.getSharedPreferences("iptv", Context.MODE_PRIVATE)

    /**
     * Everything is one settings file, rewritten whole on every change, and it can hold thousands
     * of positions. All writing happens on this one thread, in order: the usual apply() makes
     * Android hold up the screen on leaving the player until the file is on disk.
     */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "settings").apply { isDaemon = true }
    }

    private fun android.content.SharedPreferences.Editor.save() = writer.execute { commit() }

    /** Saves a big value: [json] is only built on the writer thread. */
    private fun saveJson(key: String, json: () -> String) =
        writer.execute { prefs.edit().putString(key, json()).commit() }

    private val _playlistUrl = MutableStateFlow(prefs.getString("playlistUrl", "") ?: "")
    val playlistUrl: StateFlow<String> = _playlistUrl.asStateFlow()

    private val _languages = MutableStateFlow(
        prefs.getStringSet("languages", null)?.toSet() ?: LibraryFilter.DEFAULT_LANGUAGES
    )
    val languages: StateFlow<Set<String>> = _languages.asStateFlow()

    private val _tmdbKey = MutableStateFlow(prefs.getString("tmdbKey", "") ?: "")
    val tmdbKey: StateFlow<String> = _tmdbKey.asStateFlow()

    private val _omdbKey = MutableStateFlow(prefs.getString("omdbKey", "") ?: "")
    val omdbKey: StateFlow<String> = _omdbKey.asStateFlow()

    private val _userAgent = MutableStateFlow(prefs.getString("userAgent", DEFAULT_UA) ?: DEFAULT_UA)
    val userAgent: StateFlow<String> = _userAgent.asStateFlow()

    private val _preview = MutableStateFlow(prefs.getBoolean("preview", true))
    /** Play a short muted preview on a title's page. */
    val preview: StateFlow<Boolean> = _preview.asStateFlow()

    fun setPreview(on: Boolean) {
        _preview.value = on; prefs.edit().putBoolean("preview", on).save()
    }

    private val _audioOffset = MutableStateFlow(prefs.getInt("audioOffsetMs", 0))
    /** Lip-sync correction in ms: positive = sound later, negative = sound earlier. */
    val audioOffset: StateFlow<Int> = _audioOffset.asStateFlow()

    fun setAudioOffset(ms: Int) {
        val v = ms.coerceIn(-AUDIO_OFFSET_MAX, AUDIO_OFFSET_MAX)
        _audioOffset.value = v; prefs.edit().putInt("audioOffsetMs", v).save()
    }

    // --- live buffer, subtitles, followed teams, intro marks, app language ---------------

    private val _liveBuffer = MutableStateFlow(prefs.getInt("liveBufferSec", 0))
    /** Seconds of live TV to load before starting (0 = start as fast as possible). */
    val liveBuffer: StateFlow<Int> = _liveBuffer.asStateFlow()
    fun setLiveBuffer(sec: Int) {
        _liveBuffer.value = sec; prefs.edit().putInt("liveBufferSec", sec).save()
    }

    private val _vodBuffer = MutableStateFlow(prefs.getInt("vodBufferSec", 0))
    /** Seconds of a film or episode to load ahead while it plays (0 = the player's standard 50 s). */
    val vodBuffer: StateFlow<Int> = _vodBuffer.asStateFlow()
    fun setVodBuffer(sec: Int) {
        _vodBuffer.value = sec; prefs.edit().putInt("vodBufferSec", sec).save()
    }

    data class SubtitleStyle(
        val serif: Boolean = true,
        /** Percent of the standard size. */
        val size: Int = 100,
        /** 0 = no plate, 1 = soft grey, 2 = dark. */
        val background: Int = 1,
        /** Distance from the bottom edge, in percent of the screen height. */
        val position: Int = 7,
    )

    private val _subtitles = MutableStateFlow(
        SubtitleStyle(
            serif = prefs.getBoolean("subSerif", true),
            size = prefs.getInt("subSize", 100),
            background = prefs.getInt("subBg", 1),
            position = prefs.getInt("subPos", 7),
        )
    )
    val subtitles: StateFlow<SubtitleStyle> = _subtitles.asStateFlow()
    fun setSubtitles(style: SubtitleStyle) {
        val v = style.copy(
            size = style.size.coerceIn(60, 180),
            background = style.background.coerceIn(0, 2),
            position = style.position.coerceIn(2, 40),
        )
        _subtitles.value = v
        prefs.edit().putBoolean("subSerif", v.serif).putInt("subSize", v.size)
            .putInt("subBg", v.background).putInt("subPos", v.position).save()
    }

    private val _follow = MutableStateFlow(loadList("follow").ifEmpty { if (prefs.contains("follow")) emptyList() else DEFAULT_FOLLOW })
    /** Teams and players to look out for in live TV. */
    val follow: StateFlow<List<String>> = _follow.asStateFlow()
    fun setFollow(list: List<String>) {
        val v = list.map { it.trim() }.filter { it.length >= 3 }.distinctBy { it.lowercase() }
        _follow.value = v
        prefs.edit().putString("follow", JSONArray(v).toString()).save()
    }

    private val _channelLists = MutableStateFlow(loadChannelLists())
    /** The user's own channel lists: name → channel ids, in the order they were created. */
    val channelLists: StateFlow<Map<String, Set<String>>> = _channelLists.asStateFlow()

    /** Adds the channel to [list] or takes it out; a list left empty disappears. Returns true if it is now in. */
    fun toggleInList(list: String, channelId: String): Boolean {
        val m = LinkedHashMap(_channelLists.value)
        val set = m[list].orEmpty().toMutableSet()
        val added = set.add(channelId)
        if (!added) set.remove(channelId)
        if (set.isEmpty()) m.remove(list) else m[list] = set
        _channelLists.value = m
        val json = JSONObject()
        for ((k, v) in m) json.put(k, JSONArray(v.toList()))
        prefs.edit().putString("channelLists", json.toString()).save()
        return added
    }

    private fun loadChannelLists(): Map<String, Set<String>> = try {
        val o = JSONObject(prefs.getString("channelLists", "{}") ?: "{}")
        val m = LinkedHashMap<String, Set<String>>()
        for (k in o.keys()) {
            val a = o.getJSONArray(k)
            m[k] = (0 until a.length()).map { a.getString(it) }.toSet()
        }
        m
    } catch (e: Exception) {
        emptyMap()
    }

    private val introMarks = HashMap(loadMap("introMarks"))
    /** Where a season's intro starts and ends, in ms, as taught by the user. */
    fun introMark(key: String): Pair<Long, Long>? = introMarks[key]?.let { v ->
        val a = v.substringBefore('|').toLongOrNull()
        val b = v.substringAfter('|').toLongOrNull()
        if (a != null && b != null) a to b else null
    }
    fun setIntroMark(key: String, start: Long, end: Long) {
        introMarks[key] = "$start|$end"
        prefs.edit().putString("introMarks", JSONObject(introMarks as Map<*, *>).toString()).save()
    }

    private val _language = MutableStateFlow(
        prefs.getString("appLanguage", null) ?: if (java.util.Locale.getDefault().language == "es") "es" else "en"
    )
    /** "en" or "es". */
    val language: StateFlow<String> = _language.asStateFlow()
    fun setLanguage(lang: String) {
        _language.value = lang; prefs.edit().putString("appLanguage", lang).save()
    }

    // --- moving everything to another device ----------------------------------------------

    /** All settings and personal data as one JSON document. */
    fun export(): String {
        persistProgress()
        writer.submit(Runnable {}).get() // anything still being saved goes in too
        val s = JSONObject(); val i = JSONObject(); val b = JSONObject(); val l = JSONObject(); val ss = JSONObject()
        for ((k, v) in prefs.all) when (v) {
            is String -> s.put(k, v)
            is Int -> i.put(k, v)
            is Boolean -> b.put(k, v)
            is Long -> l.put(k, v)
            is Set<*> -> ss.put(k, JSONArray(v.toList()))
        }
        return JSONObject().put("tutv", 1).put("s", s).put("i", i).put("b", b).put("l", l).put("ss", ss).toString()
    }

    /** Replaces everything on this device with an [export] from another one. The app must restart afterwards. */
    fun import(json: String) {
        val o = JSONObject(json)
        if (o.optInt("tutv") != 1) throw IllegalArgumentException("Not a TUTV settings file")
        writer.submit(Runnable {}).get()
        val e = prefs.edit().clear()
        o.optJSONObject("s")?.let { m -> for (k in m.keys()) e.putString(k, m.getString(k)) }
        o.optJSONObject("i")?.let { m -> for (k in m.keys()) e.putInt(k, m.getInt(k)) }
        o.optJSONObject("b")?.let { m -> for (k in m.keys()) e.putBoolean(k, m.getBoolean(k)) }
        o.optJSONObject("l")?.let { m -> for (k in m.keys()) e.putLong(k, m.getLong(k)) }
        o.optJSONObject("ss")?.let { m ->
            for (k in m.keys()) {
                val a = m.getJSONArray(k)
                e.putStringSet(k, (0 until a.length()).map { a.getString(it) }.toSet())
            }
        }
        e.commit()
    }

    private val trackPrefs = HashMap(loadMap("trackPrefs"))

    /** Audio and subtitle language last chosen for a series (or for films): "audio|subtitle". */
    fun trackPref(key: String): String? = trackPrefs[key]

    fun setTrackPref(key: String, value: String) {
        if (trackPrefs[key] == value) return
        trackPrefs[key] = value
        prefs.edit().putString("trackPrefs", JSONObject(trackPrefs as Map<*, *>).toString()).save()
    }

    private val _favorites = MutableStateFlow(prefs.getStringSet("favorites", emptySet())!!.toSet())
    val favorites: StateFlow<Set<String>> = _favorites.asStateFlow()

    private val _progress = MutableStateFlow(loadProgress())
    val progress: StateFlow<Map<String, Progress>> = _progress.asStateFlow()

    private val _recentLive = MutableStateFlow(loadList("recentLive"))
    val recentLive: StateFlow<List<String>> = _recentLive.asStateFlow()

    private val _episodeShow = MutableStateFlow(loadMap("episodeShow"))
    /** Episode URL → show id, so "Continue watching" can find lazily-loaded series. */
    val episodeShow: StateFlow<Map<String, String>> = _episodeShow.asStateFlow()

    fun rememberEpisodes(showId: String, urls: List<String>) {
        val m = LinkedHashMap(_episodeShow.value)
        for (u in urls) { m.remove(u); m[u] = showId }
        while (m.size > 4000) m.remove(m.keys.first())
        _episodeShow.value = m
        saveJson("episodeShow") { JSONObject(m as Map<*, *>).toString() }
    }

    private val _showLanguage = MutableStateFlow(loadMap("showLanguage"))
    val showLanguage: StateFlow<Map<String, String>> = _showLanguage.asStateFlow()

    fun setPlaylistUrl(url: String) {
        _playlistUrl.value = url.trim()
        prefs.edit().putString("playlistUrl", url.trim()).save()
    }

    fun setLanguages(langs: Set<String>) {
        _languages.value = langs
        prefs.edit().putStringSet("languages", langs).save()
    }

    fun setTmdbKey(k: String) {
        _tmdbKey.value = k.trim(); prefs.edit().putString("tmdbKey", k.trim()).save()
    }

    fun setOmdbKey(k: String) {
        _omdbKey.value = k.trim(); prefs.edit().putString("omdbKey", k.trim()).save()
    }

    fun setUserAgent(ua: String) {
        val v = ua.trim().ifEmpty { DEFAULT_UA }
        _userAgent.value = v; prefs.edit().putString("userAgent", v).save()
    }

    // --- favorites: "m:<movieId>", "s:<showId>", "l:<url>" -------------------------------

    fun isFavorite(key: String) = key in _favorites.value

    fun toggleFavorite(key: String) {
        val s = _favorites.value.toMutableSet()
        if (!s.remove(key)) s.add(key)
        _favorites.value = s
        prefs.edit().putStringSet("favorites", s).save()
    }

    // --- progress -----------------------------------------------------------------------

    private var progressSavedAt = 0L

    /** [toDisk] false = while playing: noted at once, but written to storage every half minute. */
    fun saveProgress(url: String, position: Long, duration: Long, toDisk: Boolean = true) {
        if (duration <= 0) return
        val m = _progress.value.toMutableMap()
        m[url] = Progress(position, duration, System.currentTimeMillis())
        // keep the map bounded
        if (m.size > 2000) {
            m.entries.sortedBy { it.value.updatedAt }.take(m.size - 2000).map { it.key }.forEach { m.remove(it) }
        }
        _progress.value = m
        if (toDisk || System.currentTimeMillis() - progressSavedAt > 30_000) persistProgress()
    }

    private fun persistProgress() {
        progressSavedAt = System.currentTimeMillis()
        val m = _progress.value
        saveJson("progress") {
            val json = JSONObject()
            for ((k, p) in m) json.put(k, JSONArray().put(p.position).put(p.duration).put(p.updatedAt))
            json.toString()
        }
    }

    /**
     * Forgets how far these streams were watched, which takes the title out of Continue watching.
     * The position goes back to 0 rather than the entry disappearing, so other devices learn it too.
     */
    fun clearProgress(urls: Collection<String>) {
        val m = _progress.value.toMutableMap()
        val now = System.currentTimeMillis()
        for (u in urls) m[u]?.let { m[u] = Progress(0, it.duration, now) }
        saveAll(m)
    }

    /** Takes in positions from another device; for each stream the newest one wins. */
    fun mergeProgress(remote: Map<String, Progress>, shows: Map<String, String>) {
        val m = _progress.value.toMutableMap()
        var changed = false
        for ((u, p) in remote) {
            val mine = m[u]
            if (mine == null || p.updatedAt > mine.updatedAt) { m[u] = p; changed = true }
        }
        if (changed) saveAll(m)
        val missing = shows.filterKeys { it !in _episodeShow.value }
        if (missing.isNotEmpty()) {
            val e = LinkedHashMap(_episodeShow.value); e.putAll(missing)
            while (e.size > 4000) e.remove(e.keys.first())
            _episodeShow.value = e
            saveJson("episodeShow") { JSONObject(e as Map<*, *>).toString() }
        }
    }

    private fun saveAll(m: Map<String, Progress>) {
        _progress.value = m
        persistProgress()
    }

    private val _syncToken = MutableStateFlow(prefs.getString("syncToken", "") ?: "")
    /** The user's own GitHub token (gist permission) for keeping progress in step; empty = off. */
    val syncToken: StateFlow<String> = _syncToken.asStateFlow()
    fun setSyncToken(t: String) {
        if (t.trim() != _syncToken.value) setSyncGistId("")
        _syncToken.value = t.trim(); prefs.edit().putString("syncToken", t.trim()).save()
    }
    private val _syncGistId = MutableStateFlow(prefs.getString("syncGistId", "") ?: "")
    val syncGistId: StateFlow<String> = _syncGistId.asStateFlow()
    fun setSyncGistId(id: String) {
        _syncGistId.value = id; prefs.edit().putString("syncGistId", id).save()
    }

    private val _watchLater = MutableStateFlow(loadList("watchLater"))
    /** Titles set aside to watch later, newest first: "m:<movieId>" or "s:<showId>". */
    val watchLater: StateFlow<List<String>> = _watchLater.asStateFlow()

    fun toggleWatchLater(key: String) {
        val l = _watchLater.value
        val v = if (key in l) l - key else listOf(key) + l
        _watchLater.value = v
        prefs.edit().putString("watchLater", JSONArray(v).toString()).save()
    }

    fun clearHistory() {
        // Positions to 0 rather than gone, so the other devices are cleared at the next sync too.
        val now = System.currentTimeMillis()
        saveAll(_progress.value.mapValues { (_, p) -> Progress(0, p.duration, now) })
        _recentLive.value = emptyList()
        prefs.edit().remove("recentLive").save()
    }

    private fun loadProgress(): Map<String, Progress> {
        val raw = prefs.getString("progress", null) ?: return emptyMap()
        return try {
            val o = JSONObject(raw)
            buildMap {
                for (k in o.keys()) {
                    val a = o.getJSONArray(k)
                    put(k, Progress(a.getLong(0), a.getLong(1), a.getLong(2)))
                }
            }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    // --- recents / per-show language ----------------------------------------------------

    fun addRecentLive(url: String) {
        val l = (listOf(url) + _recentLive.value.filter { it != url }).take(30)
        _recentLive.value = l
        prefs.edit().putString("recentLive", JSONArray(l).toString()).save()
    }

    fun setShowLanguage(showId: String, lang: String) {
        val m = _showLanguage.value + (showId to lang)
        _showLanguage.value = m
        prefs.edit().putString("showLanguage", JSONObject(m as Map<*, *>).toString()).save()
    }

    private fun loadList(key: String): List<String> = try {
        val a = JSONArray(prefs.getString(key, "[]"))
        List(a.length()) { a.getString(it) }
    } catch (e: Exception) {
        emptyList()
    }

    private fun loadMap(key: String): Map<String, String> = try {
        val o = JSONObject(prefs.getString(key, "{}") ?: "{}")
        buildMap { for (k in o.keys()) put(k, o.getString(k)) }
    } catch (e: Exception) {
        emptyMap()
    }

    companion object {
        /** Lip-sync errors beyond half a second are a broken file, not a delay to tune. */
        const val AUDIO_OFFSET_MAX = 500
        const val AUDIO_OFFSET_STEP = 25
        val DEFAULT_FOLLOW = listOf("Real Madrid", "Barcelona", "Alcaraz", "Jódar", "España")
        const val DEFAULT_UA = "VLC/3.0.20 LibVLC/3.0.20"
    }
}
