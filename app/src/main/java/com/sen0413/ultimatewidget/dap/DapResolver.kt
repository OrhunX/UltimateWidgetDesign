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
        /** "Title · Channel · m:ss" of the chosen video when known. */
        val label: String? = null,
        /** Matched across scripts (Japanese vs English title): worth a look before sending. */
        val review: Boolean = false,
        /** Needs no human check. */
        val sure: Boolean = false,
        /** Why it is not sure. */
        val doubt: String = "",
        /** Every result found while searching, so the pick list can open without searching again. */
        val alternatives: List<DapMatch.Candidate> = emptyList(),
    )

    fun labelOf(c: DapMatch.Candidate): String {
        val len = if (c.durationSec > 0) " · %d:%02d".format(c.durationSec / 60, c.durationSec % 60) else ""
        return when (DapSource.kindOf(c.videoId)) {
            DapSource.Kind.NICONICO -> "${c.title}$len · niconico"
            DapSource.Kind.SOUNDCLOUD -> "${c.title} · ${c.artist}$len · SoundCloud"
            else -> "${c.title} · ${c.artist}$len"
        }
    }

    /** Remembers how to show and open a chosen result. */
    fun remember(context: Context, c: DapMatch.Candidate) {
        DapPrefs.setLabel(context, c.videoId, labelOf(c))
        if (c.page != null) DapPrefs.setPage(context, c.videoId, c.page)
    }

    fun keyOf(entry: PlaylistEntry): String = TrackMatcher.key(entry.title, entry.artist)

    /** [fresh] searches again instead of reusing an earlier automatic match (hand-picked ones always stay). */
    suspend fun resolve(context: Context, entry: PlaylistEntry, fresh: Boolean = false): Resolution {
        val key = keyOf(entry)
        DapPrefs.override(context, key)?.let { return Resolution(it, "chosen by hand", manual = true, label = DapPrefs.label(context, it), sure = true) }
        if (!fresh) DapPrefs.resolved(context, key)?.let { return Resolution(it, "found earlier", label = DapPrefs.label(context, it), sure = DapPrefs.sure(context, key)) }
        // Songs imported from YouTube Music already know their video; the length is checked after the download.
        if (YouTubeLink.isVideoId(entry.mediaId)) return Resolution(entry.mediaId, "from the playlist", lengthUnchecked = true, sure = true)

        val wanted = DapMatch.Wanted(entry.title, entry.artist, DapMatch.toSeconds(entry.durationMs))
        val candidates = YtSearch.candidates(entry.title, entry.artist)
        val choice = if (candidates != null) DapMatch.choose(wanted, candidates) else null
        if (choice?.candidate == null) {
            // Optional second sources, only when YouTube has nothing safe. Never counted as sure.
            val extra = ExtraSearch.candidates(context, entry.title, entry.artist)
            val other = if (extra.isNotEmpty()) DapMatch.choose(wanted, extra) else null
            val found = other?.candidate
            if (found != null) {
                DapPrefs.setResolved(context, key, found.videoId)
                DapPrefs.setSure(context, key, false)
                remember(context, found)
                return Resolution(
                    found.videoId, "found on ${DapSource.kindOf(found.videoId)?.label}",
                    lengthUnchecked = other.verdict?.durationVerified != true, label = labelOf(found),
                    review = other.verdict?.review == true, sure = false,
                    doubt = listOf("found on ${DapSource.kindOf(found.videoId)?.label}", other.verdict?.doubt.orEmpty())
                        .filter { it.isNotBlank() }.joinToString(", "),
                    alternatives = candidates.orEmpty() + extra,
                )
            }
            if (candidates == null) return Resolution(null, "YouTube could not be reached")
        }
        val pick = choice!!.candidate ?: return Resolution(null, "no safe match: ${choice.reason}", alternatives = candidates.orEmpty())
        DapPrefs.setResolved(context, key, pick.videoId)
        val label = labelOf(pick)
        DapPrefs.setLabel(context, pick.videoId, label)
        val sure = choice.verdict?.sure == true
        DapPrefs.setSure(context, key, sure)
        return Resolution(pick.videoId, "matched \"${pick.title}\"", lengthUnchecked = choice.verdict?.durationVerified != true, label = label, review = choice.verdict?.review == true, sure = sure, doubt = choice.verdict?.doubt.orEmpty(), alternatives = candidates.orEmpty())
    }
}
