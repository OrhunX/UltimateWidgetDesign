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
}
