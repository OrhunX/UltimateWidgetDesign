package com.sen0413.ultimatewidget.dap

import com.sen0413.ultimatewidget.data.TrackMatcher
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/**
 * Decides whether a YouTube search result is exactly the song a playlist asks for.
 *
 * Downloading a wrong version (a live take, a cover, a sped-up edit) is worse than downloading
 * nothing, so a candidate is accepted only when the title, the artist, the version and the
 * length all agree. Everything here is pure Kotlin and unit-tested.
 */
object DapMatch {
    enum class Kind { SONG, VIDEO }

    data class Candidate(
        val videoId: String,
        val title: String,
        /** Artist(s) for a song result, the channel for a video result. */
        val artist: String,
        val durationSec: Int,
        val kind: Kind,
        /** Picture to show in the result list, when the source gives one. */
        val thumb: String? = null,
        /** The page of this result, for sources whose id alone is not enough to open it. */
        val page: String? = null,
    )

    /** What the playlist asks for; [durationSec] is 0 when the platform did not tell us. */
    data class Wanted(val title: String, val artist: String, val durationSec: Int)

    data class Verdict(
        val accepted: Boolean,
        val score: Double,
        val reason: String,
        val durationVerified: Boolean,
        /** Accepted although the titles are written in different scripts (e.g. Japanese vs English). */
        val review: Boolean = false,
        /** So clearly right that nobody needs to look at it (official release, same title, same length). */
        val sure: Boolean = false,
        /** Why an accepted match is not sure, in a few words ("not an official upload, +25 s"). */
        val doubt: String = "",
    )

    data class Choice(val candidate: Candidate?, val verdict: Verdict?, val reason: String)

    /** A video may be longer than the song (intro, outro, end card) but rarely shorter. */
    const val SONG_LONGER_SEC = 45
    const val SONG_SHORTER_SEC = 10
    const val VIDEO_LONGER_SEC = 60
    const val VIDEO_SHORTER_SEC = 6
    const val SONG_DURATION_TOLERANCE_SEC = SONG_SHORTER_SEC
    const val ARTIST_MIN = 0.75
    const val SONG_TITLE_MIN = 0.7
    const val VIDEO_TITLE_MIN = 0.8

    // ------------------------------------------------------------------ text helpers

    /** Lowercase, accents and punctuation removed, single spaces ("Şarkı!" becomes "sarki"). */
    fun fold(text: String): String {
        val decomposed = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        val out = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            when {
                Character.getType(ch) == Character.NON_SPACING_MARK.toInt() -> Unit
                ch == '\u0131' -> out.append('i') // dotless i
                ch == '\u00DF' -> out.append("ss")
                ch == '\u00F8' -> out.append('o')
                ch == '\u0111' -> out.append('d')
                ch == '\u0142' -> out.append('l')
                Character.isLetterOrDigit(ch) -> out.append(ch)
                else -> out.append(' ')
            }
        }
        return out.toString().trim().replace(Regex("\\s+"), " ")
    }

    private val NOISE_WORDS = setOf("topic", "official", "vevo", "channel")
    private val ARTIST_SPLIT = Regex("\\s*(,|&|;|/|\\bx\\b|\\bfeat\\.?|\\bft\\.?|\\bve\\b|\\band\\b)\\s*", RegexOption.IGNORE_CASE)
    private val TRAILING_NOISE = Regex(
        "\\b(official (music )?(video|audio|lyric video)|lyric video|lyrics|audio|hd|hq|4k|video oficial|resmi klip)$",
    )

    private fun stripNoise(folded: String): String =
        folded.split(' ').filter { it.isNotEmpty() && it !in NOISE_WORDS }.joinToString(" ")

    /** The credited artists, folded, one per entry. */
    fun artists(text: String): List<String> =
        text.split(ARTIST_SPLIT).map { stripNoise(fold(it)) }.filter { it.isNotEmpty() }

    /** The title without decorations, extra credits and a leading "Artist - ". */
    fun coreTitle(title: String, artist: String = ""): String {
        var t = fold(TrackMatcher.normalize(stripFeaturing(title).replace(JP_BRACKETS, " ")))
        for (a in artists(artist)) {
            if (t.startsWith("$a ")) t = t.removePrefix("$a ").trim()
        }
        var previous: String
        do {
            previous = t
            t = t.replace(TRAILING_NOISE, "").trim()
        } while (t != previous)
        return t
    }

    private val JP_BRACKETS = Regex("[【「『〔［][^】」』〕］]*[】」』〕］]")
    private val OFFICIAL_CHANNEL = Regex("\\b(topic|vevo|official)\\b")
    private val FEAT_BRACKETED = Regex("""\s*[(\[]\s*(?:feat|ft|featuring)\b\.?[^)\]]*[)\]]""", RegexOption.IGNORE_CASE)
    private val FEAT_TAIL = Regex("""\s+(?:feat|ft|featuring)\b\.?\s.*$""", RegexOption.IGNORE_CASE)

    /** "Song (feat. X)" and "Song feat. X" are the same song: guests are not part of the title. */
    fun stripFeaturing(title: String): String =
        title.replace(FEAT_BRACKETED, "").replace(FEAT_TAIL, "").trim().ifEmpty { title }

    /** 1.0 for identical text, 0.0 for nothing in common (edit distance relative to length). */
    fun ratio(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(current[j - 1] + 1, previous[j] + 1, previous[j - 1] + cost)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return 1.0 - previous[b.length].toDouble() / max(a.length, b.length)
    }

    private fun titleSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val sameWords = a.split(' ').sorted() == b.split(' ').sorted()
        return if (sameWords) 1.0 else ratio(a, b)
    }

    private fun containsWords(haystack: String, needle: String): Boolean =
        needle.isNotEmpty() && " $haystack ".contains(" $needle ")

    private fun artistSimilarity(wanted: List<String>, candidate: Candidate): Double {
        if (wanted.isEmpty()) return 1.0
        val parts = artists(candidate.artist)
        val whole = stripNoise(fold(candidate.artist))
        val titleText = fold(candidate.title)
        var best = 0.0
        for (w in wanted) {
            if (containsWords(whole, w)) best = 1.0
            // Named only in the title of someone else's upload: fine, but the artist's own channel ranks higher.
            else if (containsWords(titleText, w)) best = max(best, 0.85)
            for (p in parts) best = max(best, ratio(w, p))
        }
        return best
    }

    // ------------------------------------------------------------------ versions

    private val TAGS: List<Pair<String, Regex>> = listOf(
        "live" to Regex("\\b(live|concert|canli)\\b"),
        "remix" to Regex("\\b(remix|remixed|remixes|rmx)\\b"),
        "acoustic" to Regex("\\b(acoustic|akustik)\\b"),
        "sped up" to Regex("\\b(sped up|speed up|speedup)\\b"),
        "slowed" to Regex("\\bslowed\\b"),
        "nightcore" to Regex("\\bnightcore\\b"),
        "8d" to Regex("\\b8d\\b"),
        "demo" to Regex("\\bdemo\\b"),
        "instrumental" to Regex("\\binstrumental\\b"),
        "karaoke" to Regex("\\bkaraoke\\b"),
        "cover" to Regex("\\bcover\\b"),
        "reverb" to Regex("\\breverb\\b"),
        "mashup" to Regex("\\bmash ?up\\b"),
        // Not the song at all: rhythm-game plays, game footage, fan edits and instrument covers.
        "game" to Regex("\\b(osu|gameplay|beatmap|mania|taiko|ctb|fc|pp|hddt|hdhr|dthd|project ?diva|beat ?saber|sdvx|project ?sekai|arcaea|phigros|minecraft|roblox|fortnite|geometry dash)\\b|★"),
        "edit" to Regex("\\b(amv|mmd|edit|tiktok|reaction|tutorial|music box|8 ?bit|piano|guitar|drum|bass|violin|ukulele|lofi|lo-fi)\\b|歌ってみた|弾いてみた|演奏してみた|踊ってみた"),
    )

    /**
     * Version words such as "live", "remix", "sped up" found in [text]. Words that belong to an
     * artist's name ("Demo Band") are not version markers, so [ignoring] artists are cut out first.
     */
    fun versionTags(text: String, ignoring: List<String> = emptyList()): Set<String> {
        var folded = " " + fold(text) + " "
        for (name in ignoring) folded = folded.replace(" $name ", " ")
        return TAGS.filter { it.second.containsMatchIn(folded) }.map { it.first }.toSet()
    }

    // ------------------------------------------------------------------ duration

    /** "3:45" is 225, "1:02:03" is 3723; 0 when [text] holds no time. */
    fun parseDuration(text: String): Int {
        val m = Regex("(?:(\\d+):)?(\\d{1,2}):(\\d{2})(?!\\d)").findAll(text).lastOrNull() ?: return 0
        val h = m.groupValues[1].ifEmpty { "0" }.toInt()
        return h * 3600 + m.groupValues[2].toInt() * 60 + m.groupValues[3].toInt()
    }

    fun toSeconds(ms: Long): Int = ((ms + 500) / 1000).toInt()

    /** The 11-character video id in a pasted YouTube link (or a bare id); null when there is none. */
    fun videoIdFrom(text: String): String? {
        val t = text.trim()
        DapSource.nicoIdFrom(t)?.let { return it }
        if (Regex("[A-Za-z0-9_-]{11}").matches(t)) return t
        return Regex("(?:[?&]v=|youtu\\.be/|/shorts/|/embed/|/live/)([A-Za-z0-9_-]{11})").find(t)?.groupValues?.get(1)
    }

    // ------------------------------------------------------------------ scripts

    /** The main writing system of [text]: "latin", "cjk", "hangul", "cyrillic"…; null when it has no letters. */
    fun scriptOf(text: String): String? {
        val counts = HashMap<String, Int>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (!Character.isLetter(cp)) continue
            val s = when (val us = Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> "cjk"
                else -> us.name.lowercase(Locale.ROOT)
            }
            counts[s] = (counts[s] ?: 0) + 1
        }
        return counts.maxByOrNull { it.value }?.key
    }

    /** Both have letters and they are written in different systems. */
    fun differentScripts(a: String, b: String): Boolean {
        val sa = scriptOf(a) ?: return false
        val sb = scriptOf(b) ?: return false
        return sa != sb
    }

    /** With titles that cannot be compared, the length has to agree this closely. */
    const val CROSS_SCRIPT_SEC = 4
    /** "Sure" matches: the length agrees within this many seconds. */
    const val SURE_SEC = 3
    const val SURE_SONG_SEC = 5
    const val SURE_VIDEO_LONGER_SEC = 15
    const val SURE_TITLE = 0.9
    const val CROSS_SCRIPT_BOTH_SEC = 2

    // ------------------------------------------------------------------ the decision

    fun evaluate(wanted: Wanted, c: Candidate): Verdict {
        val wantedArtists = artists(wanted.artist)
        val titleSim = titleSimilarity(coreTitle(wanted.title, wanted.artist), coreTitle(c.title, wanted.artist))
        val artistSim = artistSimilarity(wantedArtists, c)

        // A tag that the song's own name contains ("Live Forever") is not a version marker.
        val own = versionTags(coreTitle(wanted.title, wanted.artist), wantedArtists)
        val wantedTags = versionTags(wanted.title, wantedArtists) - own
        val candidateText = if (c.kind == Kind.VIDEO) c.title + " " + c.artist else c.title
        val candidateTags = versionTags(candidateText, wantedArtists) - own

        val longerMax = if (c.kind == Kind.SONG) SONG_LONGER_SEC else VIDEO_LONGER_SEC
        val shorterMax = if (c.kind == Kind.SONG) SONG_SHORTER_SEC else VIDEO_SHORTER_SEC
        val knownLength = wanted.durationSec > 0
        val signed = if (knownLength && c.durationSec > 0) c.durationSec - wanted.durationSec else 0
        val diff = if (knownLength && c.durationSec > 0) abs(signed) else -1
        val limit = if (signed >= 0) longerMax else shorterMax
        val closeness = when {
            diff >= 0 -> (1.0 - diff.toDouble() / (limit + 1)).coerceIn(0.0, 1.0)
            else -> 0.5
        }
        // Auto-generated "Topic" channels, VEVO and official channels carry the real release.
        val officialChannel = c.kind == Kind.VIDEO && OFFICIAL_CHANNEL.containsMatchIn(c.artist.lowercase())
        val score = titleSim * 0.5 + artistSim * 0.3 + closeness * 0.2 +
            (if (c.kind == Kind.SONG) 0.05 else 0.0) + (if (officialChannel) 0.08 else 0.0)

        val titleMin = if (c.kind == Kind.SONG) SONG_TITLE_MIN else VIDEO_TITLE_MIN
        fun reject(reason: String) = Verdict(false, score, reason, diff >= 0)

        // A Japanese title on Spotify and an English one on YouTube cannot be compared letter by letter.
        // Then the release itself has to vouch for it: an official song/channel (or the artist's own)
        // with the same version and almost exactly the same length. It is flagged for a look.
        if (titleSim < titleMin && differentScripts(wanted.title, c.title)) {
            val trusted = c.kind == Kind.SONG || officialChannel || artistSim >= ARTIST_MIN
            val artistsOtherScript = artistSim < ARTIST_MIN && differentScripts(wanted.artist, c.artist + " " + c.title)
            val maxDiff = if (artistSim >= ARTIST_MIN) CROSS_SCRIPT_SEC else CROSS_SCRIPT_BOTH_SEC
            val ok = trusted &&
                (artistSim >= ARTIST_MIN || (artistsOtherScript && (c.kind == Kind.SONG || officialChannel))) &&
                candidateTags == wantedTags && diff in 0..maxDiff
            if (ok) {
                val crossScore = 0.85 * 0.5 + max(artistSim, 0.8) * 0.3 + closeness * 0.2 +
                    (if (c.kind == Kind.SONG) 0.05 else 0.0) + (if (officialChannel) 0.08 else 0.0)
                return Verdict(true, crossScore, "ok", true, review = true, doubt = "title in another language")
            }
        }

        return when {
            titleSim < titleMin -> reject("title differs: \"${c.title}\"")
            artistSim < ARTIST_MIN -> reject("artist differs: \"${c.artist}\"")
            wantedTags != candidateTags -> {
                val extra = (wantedTags - candidateTags) + (candidateTags - wantedTags)
                reject("version differs (${extra.joinToString(", ")}): \"${c.title}\"")
            }
            knownLength && c.durationSec <= 0 -> reject("length unknown: \"${c.title}\"")
            diff > limit -> reject("length differs by ${if (signed >= 0) "+" else "-"}$diff s: \"${c.title}\"")
            else -> {
                // Sure: an official song result with the same title and length, or the artist's own /
                // Topic / VEVO channel where a music video may add a short intro or outro.
                val ownChannel = c.kind == Kind.VIDEO && (officialChannel || artistSim >= 1.0)
                val lengthOk = when {
                    diff < 0 -> false
                    c.kind == Kind.SONG -> diff <= SURE_SONG_SEC
                    else -> signed in -SURE_SEC..SURE_VIDEO_LONGER_SEC
                }
                val sourceOk = (c.kind == Kind.SONG && artistSim >= ARTIST_MIN) || ownChannel
                val titleOk = titleSim >= SURE_TITLE
                val sure = sourceOk && titleOk && lengthOk
                val doubt = if (sure) "" else buildList {
                    if (!sourceOk) add("not an official upload")
                    if (!titleOk) add("title slightly different")
                    if (diff < 0) add("length unknown")
                    else if (!lengthOk) add(if (signed >= 0) "+$diff s longer" else "$diff s shorter")
                }.joinToString(", ")
                Verdict(true, score, "ok", diff >= 0, sure = sure, doubt = doubt)
            }
        }
    }

    /**
     * The best acceptable candidate; song results beat video results. When nothing is acceptable
     * the reason names the closest result, so the failure list can say why.
     */
    fun choose(wanted: Wanted, candidates: List<Candidate>): Choice {
        val evaluated = candidates.map { it to evaluate(wanted, it) }
        val ok = evaluated.filter { it.second.accepted }
        val songs = ok.filter { it.first.kind == Kind.SONG }
        val pick = (if (songs.isNotEmpty()) songs else ok).maxByOrNull { it.second.score }
        if (pick != null) return Choice(pick.first, pick.second, "ok")
        val nearest = evaluated.maxByOrNull { it.second.score }
        return Choice(null, nearest?.second, nearest?.second?.reason ?: "no search results")
    }
}
