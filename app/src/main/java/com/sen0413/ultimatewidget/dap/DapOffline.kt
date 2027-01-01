package com.sen0413.ultimatewidget.dap

import android.content.Context
import android.net.Uri
import com.sen0413.ultimatewidget.data.LocalTrack
import com.sen0413.ultimatewidget.data.Playlist
import com.sen0413.ultimatewidget.data.TrackMatcher
import com.sen0413.ultimatewidget.hub.YouTubeLink
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Offline mode of the DAP look: only the songs already downloaded for the player (the MP3s the
 * phone sent to it, kept in [Mp3Fetcher.libraryDir]) are listed and played, by our own player,
 * with no internet. Also keeps the rhythm game's song maps (the sound features of a song,
 * worked out once by the page) next to them.
 */
object DapOffline {
    class Song(val videoId: String, val track: LocalTrack)
    class OfflineList(val name: String, val songs: List<Song>, val source: Playlist)

    private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,40}")
    private fun validId(id: String) = SAFE_ID.matches(id) && DapSource.isValid(id)
    private val lengths = ConcurrentHashMap<String, Long>()

    /** The video chosen for a playlist row, the same way a send picks it. */
    fun videoFor(context: Context, title: String, artist: String, mediaId: String?): String? {
        val key = TrackMatcher.key(title, artist)
        return DapPrefs.override(context, key)
            ?: DapPrefs.resolved(context, key)
            ?: mediaId?.takeIf(YouTubeLink::isVideoId)
    }

    /** The playlists, each keeping only the songs whose MP3 is on this phone. Empty lists are left out. */
    fun lists(context: Context, playlists: List<Playlist>): List<OfflineList> =
        playlists.mapNotNull { pl ->
            val seen = HashSet<String>()
            val songs = pl.entries.mapNotNull { e ->
                val id = videoFor(context, e.title, e.artist, e.mediaId) ?: return@mapNotNull null
                val file = file(context, id) ?: return@mapNotNull null
                if (!seen.add(id)) return@mapNotNull null
                val length = if (e.durationMs > 0) e.durationMs else lengths.getOrPut(id) { Mp3Fetcher.durationSec(file) * 1000L }
                Song(id, LocalTrack("dap:$id", e.title, e.artist, length, Uri.fromFile(file).toString()))
            }
            if (songs.isEmpty()) null else OfflineList(pl.name, songs, pl)
        }

    /** Every offline song once, in the order first met. */
    fun library(lists: List<OfflineList>): List<Song> {
        val seen = HashSet<String>()
        return lists.flatMap { it.songs }.filter { seen.add(it.videoId) }
    }

    /** The downloaded MP3 of [videoId], or null when it is not on the phone. */
    fun file(context: Context, videoId: String): File? {
        if (!validId(videoId)) return null
        val f = Mp3Fetcher.fileFor(context, videoId)
        return if (f.isFile && f.length() >= 10_000) f else null
    }

    private fun mapFile(context: Context, videoId: String): File? =
        if (validId(videoId)) File(File(context.filesDir, "dapmaps").also { it.mkdirs() }, "$videoId.json") else null

    /** The song map the page saved earlier, or "" when there is none. */
    fun loadMap(context: Context, videoId: String): String =
        runCatching { mapFile(context, videoId)?.takeIf { it.isFile }?.readText() }.getOrNull().orEmpty()

    fun saveMap(context: Context, videoId: String, data: String) {
        if (data.length > 2_000_000) return
        runCatching {
            val f = mapFile(context, videoId) ?: return
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(data)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }
}
