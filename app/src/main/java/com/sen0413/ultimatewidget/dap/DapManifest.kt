package com.sen0413.ultimatewidget.dap

import java.text.Normalizer

/**
 * The list of songs the phone offers to the DAP, in the tab-separated format the player reads:
 *
 *     DAPSYNC<TAB>1
 *     P<TAB><dir><TAB><playlist name>
 *     T<TAB><videoId><TAB><size><TAB><file name><TAB><artist><TAB><title><TAB><seconds>
 *
 * Folder and file names are plain ASCII and safe on a FAT SD card; the real names travel in the
 * artist / title / playlist-name fields. Pure Kotlin, unit-tested.
 */
object DapManifest {
    data class Item(
        val videoId: String,
        val sizeBytes: Long,
        val filename: String,
        val artist: String,
        val title: String,
        val durationSec: Int,
    )

    data class Group(val dir: String, val name: String, val items: List<Item>)

    private const val MAX_NAME = 80
    private val FORBIDDEN = Regex("""[\\/:*?"<>|\u0000-\u001F]""")

    /** A tab-free single line. */
    fun field(text: String): String = text.replace(Regex("[\t\r\n]+"), " ").trim()

    /** ASCII letters and digits with a few harmless symbols; "" when nothing usable is left. */
    fun safeName(text: String): String {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        val sb = StringBuilder()
        for (ch in decomposed) {
            when {
                Character.getType(ch) == Character.NON_SPACING_MARK.toInt() -> Unit
                ch == '\u0131' -> sb.append('i')
                ch == '\u0130' -> sb.append('I')
                ch == '\u00DF' -> sb.append("ss")
                ch == '\u00F8' -> sb.append('o')
                ch == '\u00D8' -> sb.append('O')
                ch == '\u0111' -> sb.append('d')
                ch == '\u0142' -> sb.append('l')
                ch.code in 0x20..0x7E -> sb.append(ch)
                else -> Unit
            }
        }
        var s = FORBIDDEN.replace(sb.toString(), "").replace(Regex("\\s+"), " ")
        s = s.trim().trimStart('.').trimEnd('.', ' ')
        if (s.length > MAX_NAME) s = s.take(MAX_NAME).trimEnd('.', ' ')
        return s
    }

    /** [base] (or [fallback] when it is empty) made unique among [taken], case-insensitively. */
    fun uniqueName(base: String, fallback: String, taken: MutableSet<String>, extension: String = ""): String {
        val root = base.ifEmpty { fallback }
        var candidate = root + extension
        var n = 2
        while (!taken.add(candidate.lowercase())) {
            val suffix = " ($n)"
            candidate = root.take(MAX_NAME - suffix.length).trimEnd('.', ' ') + suffix + extension
            n++
        }
        return candidate
    }

    fun build(groups: List<Group>): String {
        val sb = StringBuilder("DAPSYNC\t1\n")
        for (g in groups) {
            sb.append("P\t").append(g.dir).append('\t').append(field(g.name)).append('\n')
            for (t in g.items) {
                sb.append("T\t").append(t.videoId).append('\t').append(t.sizeBytes).append('\t')
                    .append(t.filename).append('\t').append(field(t.artist)).append('\t')
                    .append(field(t.title)).append('\t').append(t.durationSec).append('\n')
            }
        }
        return sb.toString()
    }
}
