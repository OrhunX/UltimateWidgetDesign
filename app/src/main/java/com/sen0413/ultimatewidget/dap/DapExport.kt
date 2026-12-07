package com.sen0413.ultimatewidget.dap

/**
 * The songs the user has chosen, written as a small JSON file the desktop tool reads: for every playlist
 * the folder name, and for every song the video that was confirmed on the phone, so the desktop never
 * has to search again. Pure Kotlin, unit-tested.
 */
object DapExport {
    data class Song(
        val id: String,
        val url: String,
        val file: String,
        val artist: String,
        val title: String,
        val seconds: Int,
    )

    data class Group(val dir: String, val name: String, val songs: List<Song>, val missing: List<String>)

    fun quote(text: String): String {
        val sb = StringBuilder("\"")
        for (ch in text) {
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch.code < 0x20 -> sb.append(String.format("\\u%04x", ch.code))
                else -> sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }

    fun build(groups: List<Group>): String {
        val sb = StringBuilder("{\n  \"format\": \"dapexport\",\n  \"version\": 1,\n  \"playlists\": [")
        groups.forEachIndexed { gi, g ->
            sb.append(if (gi == 0) "\n" else ",\n")
            sb.append("    {\"name\": ").append(quote(g.name)).append(", \"dir\": ").append(quote(g.dir))
            sb.append(",\n     \"songs\": [")
            g.songs.forEachIndexed { si, s ->
                sb.append(if (si == 0) "\n" else ",\n")
                sb.append("       {\"id\": ").append(quote(s.id)).append(", \"url\": ").append(quote(s.url))
                    .append(", \"file\": ").append(quote(s.file)).append(", \"artist\": ").append(quote(s.artist))
                    .append(", \"title\": ").append(quote(s.title)).append(", \"seconds\": ").append(s.seconds).append('}')
            }
            sb.append(if (g.songs.isEmpty()) "]" else "\n     ]")
            sb.append(",\n     \"missing\": [")
            sb.append(g.missing.joinToString(", ") { quote(it) })
            sb.append("]}")
        }
        sb.append(if (groups.isEmpty()) "]\n}\n" else "\n  ]\n}\n")
        return sb.toString()
    }
}
