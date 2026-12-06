package com.sen0413.ultimatewidget.dap

/**
 * Where a song file comes from. Ids are file-name safe and tell the source apart:
 *  - YouTube: the 11-character video id
 *  - niconico: "sm12345678" (also nm…/so…)
 *  - SoundCloud: "sc_" + numeric track id
 */
object DapSource {
    enum class Kind(val label: String) { YOUTUBE("YouTube"), NICONICO("niconico"), SOUNDCLOUD("SoundCloud") }

    private val YOUTUBE_ID = Regex("[A-Za-z0-9_-]{11}")
    private val NICO_ID = Regex("(?:sm|nm|so)\\d{1,12}")
    private val SC_ID = Regex("sc_\\d{1,20}")

    fun kindOf(id: String): Kind? = when {
        NICO_ID.matches(id) -> Kind.NICONICO
        SC_ID.matches(id) -> Kind.SOUNDCLOUD
        YOUTUBE_ID.matches(id) -> Kind.YOUTUBE
        else -> null
    }

    fun isValid(id: String?): Boolean = id != null && kindOf(id) != null

    /** What the downloader opens when no better page link is known. */
    fun downloadUrl(id: String): String = when (kindOf(id)) {
        Kind.NICONICO -> "https://www.nicovideo.jp/watch/$id"
        Kind.SOUNDCLOUD -> "https://api.soundcloud.com/tracks/${id.removePrefix("sc_")}"
        else -> "https://www.youtube.com/watch?v=$id"
    }

    /** A short link to show and open. */
    fun pageUrl(id: String): String = when (kindOf(id)) {
        Kind.NICONICO -> "https://nico.ms/$id"
        Kind.SOUNDCLOUD -> downloadUrl(id)
        else -> "https://youtu.be/$id"
    }

    fun thumbnail(id: String): String? = when (kindOf(id)) {
        Kind.YOUTUBE -> "https://i.ytimg.com/vi/$id/mqdefault.jpg"
        Kind.NICONICO -> "https://nicovideo.cdn.nimg.jp/thumbnails/${id.drop(2)}/${id.drop(2)}"
        else -> null
    }

    fun nicoIdFrom(text: String): String? {
        val t = text.trim()
        if (NICO_ID.matches(t)) return t
        return Regex("(?:nicovideo\\.jp/watch/|nico\\.ms/)((?:sm|nm|so)\\d{1,12})").find(t)?.groupValues?.get(1)
    }
}
