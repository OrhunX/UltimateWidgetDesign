package com.sen0413.ultimatewidget.dap

import android.content.Context
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Optional second sources for songs YouTube does not have in a safe form:
 * niconico (original Vocaloid/UTAU uploads) and SoundCloud (independent artists, remixes).
 * Both are off unless turned on in the DAP screen. Their matches are never "sure".
 */
object ExtraSearch {
    private const val TAG = "ExtraSearch"

    suspend fun candidates(context: Context, title: String, artist: String): List<DapMatch.Candidate> = withContext(Dispatchers.IO) {
        val clean = DapMatch.stripFeaturing(title)
        val lead = artist.split(",").firstOrNull()?.trim().orEmpty()
        val out = ArrayList<DapMatch.Candidate>()
        if (DapPrefs.niconico(context)) {
            out += niconico(listOf(clean, lead).filter { it.isNotBlank() }.joinToString(" "))
            if (out.isEmpty()) out += niconico(clean)
        }
        if (DapPrefs.soundcloud(context)) {
            out += soundcloud(context, listOf(clean, lead).filter { it.isNotBlank() }.joinToString(" "))
        }
        out.distinctBy { it.videoId }
    }

    /** niconico's public snapshot search; the tags carry the producer and singer names. */
    private fun niconico(query: String): List<DapMatch.Candidate> = runCatching {
        if (query.isBlank()) return emptyList()
        val q = URLEncoder.encode(query, "UTF-8")
        val url = URL(
            "https://snapshot.search.nicovideo.jp/api/v2/snapshot/video/contents/search" +
                "?q=$q&targets=title,tags&fields=contentId,title,lengthSeconds,tags,thumbnailUrl" +
                "&_sort=-viewCounter&_limit=10&_context=dapsync",
        )
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        conn.setRequestProperty("User-Agent", "dapsync/1.0")
        try {
            if (conn.responseCode != 200) return emptyList()
            val data = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONArray("data") ?: return emptyList()
            (0 until data.length()).mapNotNull { i ->
                val o = data.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("contentId").takeIf { DapSource.kindOf(it) == DapSource.Kind.NICONICO } ?: return@mapNotNull null
                DapMatch.Candidate(
                    videoId = id,
                    title = o.optString("title"),
                    artist = o.optString("tags"),
                    durationSec = o.optInt("lengthSeconds"),
                    kind = DapMatch.Kind.VIDEO,
                    thumb = o.optString("thumbnailUrl").ifBlank { null },
                    page = "https://www.nicovideo.jp/watch/$id",
                )
            }
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.w(TAG, "niconico search failed", it) }.getOrDefault(emptyList())

    /** SoundCloud through yt-dlp's own search (no account needed). Go+ tracks only give 30 s and fail the length check. */
    private fun soundcloud(context: Context, query: String): List<DapMatch.Candidate> = runCatching {
        if (query.isBlank() || Mp3Fetcher.ensureReady(context) != null) return emptyList()
        val request = YoutubeDLRequest("scsearch8:$query")
        request.addOption("--flat-playlist")
        request.addOption("-J")
        val json = JSONObject(YoutubeDL.getInstance().execute(request).out)
        val entries = json.optJSONArray("entries") ?: return emptyList()
        (0 until entries.length()).mapNotNull { i ->
            val e = entries.optJSONObject(i) ?: return@mapNotNull null
            val num = e.optString("id").takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return@mapNotNull null
            val page = e.optString("webpage_url").ifBlank { e.optString("url") }.ifBlank { null }
            val thumb = e.optString("thumbnail").ifBlank {
                e.optJSONArray("thumbnails")?.let { t -> if (t.length() > 0) t.optJSONObject(t.length() - 1)?.optString("url") else null }.orEmpty()
            }.ifBlank { null }
            DapMatch.Candidate(
                videoId = "sc_$num",
                title = e.optString("title"),
                artist = e.optString("uploader"),
                durationSec = e.optDouble("duration", 0.0).toInt(),
                kind = DapMatch.Kind.VIDEO,
                thumb = thumb,
                page = page,
            )
        }
    }.onFailure { Log.w(TAG, "SoundCloud search failed", it) }.getOrDefault(emptyList())
}
