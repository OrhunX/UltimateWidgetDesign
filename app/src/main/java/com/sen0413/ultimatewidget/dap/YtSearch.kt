package com.sen0413.ultimatewidget.dap

import android.util.Log
import com.sen0413.ultimatewidget.hub.YouTubeLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * YouTube Music search results with the facts the matcher needs (artist or channel, length,
 * song or video). Uses the same unofficial InnerTube search as [YouTubeLink].
 */
object YtSearch {
    private const val TAG = "DapSearch"
    private val TYPE_LABELS = setOf("song", "video", "single", "ep", "album")

    /** Songs first, then videos; null when YouTube could not be reached at all. */
    suspend fun candidates(title: String, artist: String): List<DapMatch.Candidate>? = withContext(Dispatchers.IO) {
        val first = artist.split(",").firstOrNull()?.trim().orEmpty()
        // The title exactly as the playlist has it (feat. included), with all artists, then the lead artist, then alone.
        val queries = listOf(listOf(title, artist), listOf(title, first), listOf(title))
            .map { parts -> parts.filter { it.isNotBlank() }.joinToString(" ") }
            .filter { it.isNotBlank() }
            .distinct()
        if (queries.isEmpty()) return@withContext emptyList()
        var reached = false
        val all = ArrayList<DapMatch.Candidate>()
        // A Japanese or Korean title: also ask in that language, so YouTube shows the original titles.
        val local = when (DapMatch.scriptOf(title)) {
            "cjk" -> "ja"
            "hangul" -> "ko"
            else -> null
        }
        val plan = queries.map { it to "en" } + (if (local != null) listOf(queries.last() to local, queries.first() to local) else emptyList())
        for ((q, hl) in plan.distinct()) {
            val songs = search(q, YouTubeLink.SONGS_FILTER, DapMatch.Kind.SONG, hl)
            val videos = search(q, YouTubeLink.VIDEOS_FILTER, DapMatch.Kind.VIDEO, hl)
            if (songs != null || videos != null) reached = true
            all += songs.orEmpty() + videos.orEmpty()
        }
        // Plain YouTube search, the same results as typing it into YouTube: YouTube Music can miss uploads.
        for (q in queries.take(2)) {
            val plain = searchYoutube(q)
            if (plain != null) reached = true
            all += plain.orEmpty()
        }
        if (!reached) return@withContext null
        all.distinctBy { it.videoId + it.kind }
    }

    /** "Title · Channel" of a video, from YouTube's public oEmbed endpoint; null when it cannot be read. */
    suspend fun titleOf(videoId: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val url = URL("https://www.youtube.com/oembed?format=json&url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D$videoId")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 6_000
            conn.readTimeout = 6_000
            try {
                if (conn.responseCode != 200) return@runCatching null
                val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val title = o.optString("title").ifBlank { return@runCatching null }
                val author = o.optString("author_name")
                if (author.isBlank()) title else "$title · $author"
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun search(query: String, filter: String, kind: DapMatch.Kind, hl: String = "en"): List<DapMatch.Candidate>? {
        val body = JSONObject()
            .put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject().put("clientName", "WEB_REMIX").put("clientVersion", YouTubeLink.CLIENT_VERSION).put("hl", hl),
                ),
            )
            .put("query", query)
            .put("params", filter)
        val conn = URL(YouTubeLink.SEARCH_URL).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Origin", "https://music.youtube.com")
            conn.setRequestProperty("Referer", "https://music.youtube.com/")
            conn.setRequestProperty("User-Agent", YouTubeLink.USER_AGENT)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode != 200) return null
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            ArrayList<DapMatch.Candidate>().also { collect(json, kind, it) }
        } catch (t: Throwable) {
            Log.i(TAG, "search failed: ${t.javaClass.simpleName}")
            null
        } finally {
            conn.disconnect()
        }
    }

    /** youtube.com search (videos only); null when it could not be reached. */
    private fun searchYoutube(query: String): List<DapMatch.Candidate>? {
        val body = JSONObject()
            .put("context", JSONObject().put("client", JSONObject().put("clientName", "WEB").put("clientVersion", WEB_VERSION).put("hl", "en")))
            .put("query", query)
            .put("params", "EgIQAQ==")
        val conn = URL("https://www.youtube.com/youtubei/v1/search?prettyPrint=false").openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Origin", "https://www.youtube.com")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode != 200) return null
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val out = ArrayList<DapMatch.Candidate>()
            collectVideos(json, out)
            out.take(12)
        } catch (t: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private const val WEB_VERSION = "2.20241126.01.00"

    private fun collectVideos(node: Any?, out: MutableList<DapMatch.Candidate>) {
        when (node) {
            is JSONObject -> {
                val v = node.optJSONObject("videoRenderer")
                if (v != null) {
                    val id = v.optString("videoId").takeIf(YouTubeLink::isVideoId)
                    val title = runsText(v.optJSONObject("title")?.optJSONArray("runs"))
                    val channel = runsText(v.optJSONObject("ownerText")?.optJSONArray("runs"))
                    val len = DapMatch.parseDuration(v.optJSONObject("lengthText")?.optString("simpleText").orEmpty())
                    if (id != null && title.isNotBlank()) out += DapMatch.Candidate(id, title, channel, len, DapMatch.Kind.VIDEO)
                    return
                }
                val keys = node.keys()
                while (keys.hasNext()) collectVideos(node.opt(keys.next()), out)
            }
            is JSONArray -> for (i in 0 until node.length()) collectVideos(node.opt(i), out)
        }
    }

    private fun runsText(runs: JSONArray?): String {
        if (runs == null) return ""
        return (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
    }

    private fun collect(node: Any?, kind: DapMatch.Kind, out: MutableList<DapMatch.Candidate>) {
        when (node) {
            is JSONObject -> {
                val row = node.optJSONObject("musicResponsiveListItemRenderer")
                if (row != null) {
                    parseRow(row, kind)?.let { out += it }
                    return
                }
                val keys = node.keys()
                while (keys.hasNext()) collect(node.opt(keys.next()), kind, out)
            }
            is JSONArray -> for (i in 0 until node.length()) collect(node.opt(i), kind, out)
        }
    }

    private fun parseRow(row: JSONObject, kind: DapMatch.Kind): DapMatch.Candidate? {
        val id = row.optJSONObject("playlistItemData")?.optString("videoId")?.takeIf(YouTubeLink::isVideoId)
            ?: findVideoId(row) ?: return null
        val cols = row.optJSONArray("flexColumns")
        fun col(i: Int): String = runsText(
            cols?.optJSONObject(i)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                ?.optJSONObject("text")?.optJSONArray("runs"),
        )
        val title = col(0)
        if (title.isBlank()) return null
        val details = (1 until (cols?.length() ?: 1)).joinToString(" • ") { col(it) }
        val parts = details.split("•").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (parts.isNotEmpty() && parts[0].lowercase() in TYPE_LABELS) parts.removeAt(0)
        val artist = parts.firstOrNull().orEmpty()
        var seconds = DapMatch.parseDuration(details)
        if (seconds == 0) {
            val fixed = row.optJSONArray("fixedColumns")?.optJSONObject(0)
                ?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")?.optJSONObject("text")
            seconds = DapMatch.parseDuration(runsText(fixed?.optJSONArray("runs")).ifEmpty { fixed?.optString("simpleText").orEmpty() })
        }
        return DapMatch.Candidate(id, title, artist, seconds, kind)
    }

    private fun findVideoId(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("watchEndpoint")?.optString("videoId")?.takeIf(YouTubeLink::isVideoId)?.let { return it }
                val keys = node.keys()
                while (keys.hasNext()) findVideoId(node.opt(keys.next()))?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) findVideoId(node.opt(i))?.let { return it }
        }
        return null
    }
}
