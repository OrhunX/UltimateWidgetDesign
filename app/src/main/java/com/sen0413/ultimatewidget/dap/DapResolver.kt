package com.sen0413.ultimatewidget.dap

import android.content.Context
import com.sen0413.ultimatewidget.data.PlaylistEntry
import com.sen0413.ultimatewidget.data.TrackMatcher
import com.sen0413.ultimatewidget.hub.YouTubeLink

/** Turns a playlist song into the one YouTube video that is exactly that song, or says why not. */
object DapResolver {
    data class Resolution(
        val videoId: String?,
        val reason: String,
        /** The length of the video could not be compared with the song's length before downloading. */
        val lengthUnchecked: Boolean = false,
        /** The user picked this video by hand; the length check after downloading is skipped. */
        val manual: Boolean = false,
    )

    fun keyOf(entry: PlaylistEntry): String = TrackMatcher.key(entry.title, entry.artist)

    suspend fun resolve(context: Context, entry: PlaylistEntry): Resolution {
        val key = keyOf(entry)
        DapPrefs.override(context, key)?.let { return Resolution(it, "chosen by hand", manual = true) }
        DapPrefs.resolved(context, key)?.let { return Resolution(it, "found earlier") }
        // Songs imported from YouTube Music already know their video; the length is checked after the download.
        if (YouTubeLink.isVideoId(entry.mediaId)) return Resolution(entry.mediaId, "from the playlist", lengthUnchecked = true)

        val wanted = DapMatch.Wanted(entry.title, entry.artist, DapMatch.toSeconds(entry.durationMs))
        val candidates = YtSearch.candidates(entry.title, entry.artist)
            ?: return Resolution(null, "YouTube could not be reached")
        val choice = DapMatch.choose(wanted, candidates)
        val pick = choice.candidate ?: return Resolution(null, "no safe match: ${choice.reason}")
        DapPrefs.setResolved(context, key, pick.videoId)
        return Resolution(pick.videoId, "matched \"${pick.title}\"", lengthUnchecked = choice.verdict?.durationVerified != true)
    }
}
