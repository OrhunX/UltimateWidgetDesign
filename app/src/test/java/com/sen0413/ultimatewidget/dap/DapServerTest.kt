package com.sen0413.ultimatewidget.dap

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.net.Socket
import java.util.Collections

class DapServerTest {
    /** The player sometimes drops a connection in the middle of a download; that must never kill the app. */
    @Test
    fun aClientThatHangsUpMidTransferDoesNotCrashAThread() {
        val file = File.createTempFile("dap", ".mp3").apply { writeBytes(ByteArray(40 * 1024 * 1024)); deleteOnExit() }
        val id = "abcdefghijk"
        val server = DapServer(object : DapServer.Provider {
            override fun manifest(): String? = null
            override fun file(videoId: String): File? = file
            override fun statusLine(): String = "test"
        })
        val uncaught = Collections.synchronizedList(ArrayList<Throwable>())
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            check(server.start())
            repeat(3) {
                Socket("127.0.0.1", server.port).use { s ->
                    s.setSoLinger(true, 0) // closing sends a reset, like the ESP32 giving up
                    s.getOutputStream().write("GET /track/$id.mp3 HTTP/1.0\r\n\r\n".toByteArray())
                    s.getOutputStream().flush()
                    s.getInputStream().read(ByteArray(4096))
                }
            }
            Thread.sleep(1500)
        } finally {
            server.stop()
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        assertEquals("uncaught: $uncaught", 0, uncaught.size)
    }

    @Test
    fun continuesADownloadFromTheRequestedByte() {
        val bytes = ByteArray(5000) { (it % 251).toByte() }
        val file = File.createTempFile("dap", ".mp3").apply { writeBytes(bytes); deleteOnExit() }
        val server = DapServer(object : DapServer.Provider {
            override fun manifest(): String? = null
            override fun file(videoId: String): File? = file
            override fun statusLine(): String = "test"
        })
        try {
            check(server.start())
            fun fetch(range: String?): Pair<String, ByteArray> {
                Socket("127.0.0.1", server.port).use { s ->
                    val extra = if (range == null) "" else "Range: $range\r\n"
                    s.getOutputStream().write("GET /track/abcdefghijk.mp3 HTTP/1.0\r\n$extra\r\n".toByteArray())
                    s.getOutputStream().flush()
                    val all = s.getInputStream().readBytes()
                    val split = String(all, Charsets.ISO_8859_1).indexOf("\r\n\r\n")
                    return String(all, 0, split, Charsets.ISO_8859_1) to all.copyOfRange(split + 4, all.size)
                }
            }
            val whole = fetch(null)
            assertEquals(true, whole.first.startsWith("HTTP/1.1 200"))
            assertEquals(5000, whole.second.size)

            val rest = fetch("bytes=1200-")
            assertEquals(true, rest.first.startsWith("HTTP/1.1 206"))
            assertEquals(true, rest.first.contains("Content-Range: bytes 1200-4999/5000"))
            assertEquals(true, rest.first.contains("Content-Length: 3800"))
            assertEquals(bytes.copyOfRange(1200, 5000).toList(), rest.second.toList())

            val past = fetch("bytes=5000-")
            assertEquals(true, past.first.startsWith("HTTP/1.1 416"))
        } finally {
            server.stop()
        }
    }
}
