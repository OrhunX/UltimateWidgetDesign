package com.sen0413.ultimatewidget.dap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DapExportTest {
    @Test
    fun quotesSpecialCharacters() {
        assertEquals("\"a\\\"b\\\\c\\n\"", DapExport.quote("a\"b\\c\n"))
        assertEquals("\"\\u0001\"", DapExport.quote("\u0001"))
        assertEquals("\"\u30c6\u30c8\"", DapExport.quote("\u30c6\u30c8"))
    }

    @Test
    fun buildsOnePlaylist() {
        val text = DapExport.build(
            listOf(
                DapExport.Group(
                    "Liked Songs", "Liked Songs",
                    listOf(DapExport.Song("abcdefghijk", "https://www.youtube.com/watch?v=abcdefghijk", "A - B.mp3", "A", "B \"x\"", 200)),
                    listOf("C - D"),
                ),
            ),
        )
        assertTrue(text.contains("\"format\": \"dapexport\""))
        assertTrue(text.contains("\"id\": \"abcdefghijk\""))
        assertTrue(text.contains("\"title\": \"B \\\"x\\\"\""))
        assertTrue(text.contains("\"missing\": [\"C - D\"]"))
    }

    @Test
    fun emptyListIsStillJson() {
        val text = DapExport.build(emptyList())
        assertTrue(text.contains("\"playlists\": []"))
    }
}
