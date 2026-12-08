package com.sen0413.ultimatewidget.dap

/**
 * The agreement between this app and the DAP music player (an ESP32 device): Bluetooth LE
 * service, JSON messages, and the ports the phone serves music on. Pure Kotlin, unit-tested.
 */
object DapProtocol {
    /** Whole percent for "done of total"; 0 when the total is unknown. */
    fun percent(done: Int, total: Int): Int =
        if (total <= 0) 0 else (done.coerceIn(0, total) * 100L / total).toInt()

    /** [rangeStart] result for a range that starts beyond the end of the file. */
    const val RANGE_UNSATISFIABLE = -1L

    /**
     * Where a download continues: 0 for a whole file (no or unusable Range header), N for "bytes=N-" (or "N-M"),
     * [RANGE_UNSATISFIABLE] when N is at or past the end. Only the start matters, the rest of the file is sent.
     */
    fun rangeStart(header: String?, total: Long): Long {
        val text = header?.trim()?.lowercase() ?: return 0
        if (!text.startsWith("bytes=")) return 0
        val first = text.removePrefix("bytes=").substringBefore(',').trim()
        val start = first.substringBefore('-').trim().toLongOrNull() ?: return 0
        if (start < 0) return 0
        if (start == 0L) return 0
        return if (start >= total) RANGE_UNSATISFIABLE else start
    }

    const val SERVICE = "d4a50000-6d61-4c9a-8e1f-0a1b2c3d4e5f"
    /** write: {"token":"<32 hex>"} */
    const val PAIR = "d4a50001-6d61-4c9a-8e1f-0a1b2c3d4e5f"
    /** write: {"ssid":"..","pass":".."} */
    const val WIFI = "d4a50002-6d61-4c9a-8e1f-0a1b2c3d4e5f"
    /** write: {"cmd":"sync","server":"ip:port"}, {"cmd":"forget_wifi"}, {"cmd":"unpair"} */
    const val CMD = "d4a50003-6d61-4c9a-8e1f-0a1b2c3d4e5f"
    /** read + notify: the device's state as JSON. */
    const val STATUS = "d4a50004-6d61-4c9a-8e1f-0a1b2c3d4e5f"
    /** Standard "client characteristic configuration" descriptor (turns notifications on). */
    const val CCCD = "00002902-0000-1000-8000-00805f9b34fb"

    const val HTTP_PORT = 8765
    const val DISCOVERY_PORT = 47800
    const val MTU = 185
    const val DEVICE_PREFIX = "DAP-"

    fun pairJson(token: String) = """{"token":${MiniJson.quote(token)}}"""

    fun wifiJson(ssid: String, pass: String) = """{"ssid":${MiniJson.quote(ssid)},"pass":${MiniJson.quote(pass)}}"""

    fun syncJson(server: String) = """{"cmd":"sync","server":${MiniJson.quote(server)}}"""

    const val FORGET_WIFI_JSON = """{"cmd":"forget_wifi"}"""
    const val UNPAIR_JSON = """{"cmd":"unpair"}"""

    /** A random 16-byte token as 32 hex characters. */
    fun newToken(random: java.security.SecureRandom = java.security.SecureRandom()): String {
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * The phone's address as the device should reach it: the local IPv4 address that shares the
     * device's /24 network (works for a phone hotspot and for a shared router), else the first
     * private address. Null when there is no usable address.
     */
    fun pickLocalIp(deviceIp: String?, candidates: List<String>): String? {
        val usable = candidates.filter { Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(it) && !it.startsWith("127.") }
        val prefix = deviceIp?.substringBeforeLast('.', "")?.takeIf { it.isNotEmpty() }
        if (prefix != null) usable.firstOrNull { it.startsWith("$prefix.") }?.let { return it }
        return usable.firstOrNull(::isPrivate)
    }

    private fun isPrivate(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168)
    }
}

/** What the device reports in its STATUS characteristic. */
data class DapStatus(
    val paired: Boolean = false,
    /** True when this connection has proved it knows the pairing token. */
    val auth: Boolean = false,
    val firmware: String = "",
    /** idle, connecting, connected or failed. */
    val wifi: String = "idle",
    val ip: String = "",
    /** idle, running, done or error. */
    val sync: String = "idle",
    val done: Int = 0,
    val total: Int = 0,
    val freeMb: Long = 0,
    val tracks: Int = 0,
) {
    companion object {
        fun parse(text: String): DapStatus? {
            val m = MiniJson.parseFlat(text) ?: return null
            fun str(k: String, d: String = "") = (m[k] as? String) ?: d
            fun num(k: String) = (m[k] as? Double)?.toLong() ?: 0L
            fun flag(k: String) = (m[k] as? Boolean) ?: false
            return DapStatus(
                paired = flag("paired"), auth = flag("auth"), firmware = str("fw"),
                wifi = str("wifi", "idle"), ip = str("ip"), sync = str("sync", "idle"),
                done = num("done").toInt(), total = num("total").toInt(),
                freeMb = num("free_mb"), tracks = num("tracks").toInt(),
            )
        }
    }
}

/** Just enough JSON for the device messages: flat objects of strings, numbers and booleans. */
object MiniJson {
    fun quote(text: String): String {
        val sb = StringBuilder("\"")
        for (ch in text) {
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch < ' ' -> sb.append("\\u%04x".format(ch.code))
                else -> sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }

    /** Values are String, Double or Boolean (null for JSON null); null when [text] is not a flat object. */
    fun parseFlat(text: String): Map<String, Any?>? {
        var i = 0
        fun ws() { while (i < text.length && text[i].isWhitespace()) i++ }
        fun string(): String? {
            if (i >= text.length || text[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < text.length) {
                val c = text[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= text.length) return null
                        when (val e = text[i++]) {
                            'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > text.length) return null
                                sb.append(text.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: return null)
                                i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return null
        }
        ws()
        if (i >= text.length || text[i] != '{') return null
        i++
        val out = LinkedHashMap<String, Any?>()
        ws()
        if (i < text.length && text[i] == '}') return out
        while (true) {
            ws()
            val key = string() ?: return null
            ws()
            if (i >= text.length || text[i] != ':') return null
            i++
            ws()
            if (i >= text.length) return null
            val value: Any? = when {
                text[i] == '"' -> string() ?: return null
                text.startsWith("true", i) -> { i += 4; true }
                text.startsWith("false", i) -> { i += 5; false }
                text.startsWith("null", i) -> { i += 4; null }
                else -> {
                    val start = i
                    while (i < text.length && (text[i].isDigit() || text[i] in "+-.eE")) i++
                    text.substring(start, i).toDoubleOrNull() ?: return null
                }
            }
            out[key] = value
            ws()
            if (i >= text.length) return null
            when (text[i++]) {
                ',' -> continue
                '}' -> return out
                else -> return null
            }
        }
    }
}
