package com.sen0413.ultimatewidget.dap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DapManifestTest {
    @Test
    fun namesAreAsciiAndSafe() {
        assertEquals("Sebnem Ferah - Gulumse Cocuk", DapManifest.safeName("Şebnem Ferah - Gülümse Çocuk"))
        assertEquals("ACDC Back In Black", DapManifest.safeName("AC/DC: Back In Black?"))
        assertEquals("hidden", DapManifest.safeName("...hidden. "))
        assertEquals("", DapManifest.safeName("東京"))
        assertTrue(DapManifest.safeName("x".repeat(200)).length <= 80)
        assertFalse(DapManifest.safeName("a\\b/c:d*e").any { it in "\\/:*" })
    }

    @Test
    fun uniqueNamesIgnoreCase() {
        val taken = HashSet<String>()
        assertEquals("Song.mp3", DapManifest.uniqueName("Song", "id", taken, ".mp3"))
        assertEquals("song (2).mp3", DapManifest.uniqueName("song", "id", taken, ".mp3"))
        assertEquals("abc123.mp3", DapManifest.uniqueName("", "abc123", taken, ".mp3"))
    }

    @Test
    fun buildsTheManifestTheDeviceReads() {
        val text = DapManifest.build(
            listOf(
                DapManifest.Group(
                    "Road Trip", "Road\tTrip",
                    listOf(DapManifest.Item("dQw4w9WgXcQ", 4_123_456, "Demo - Blue Hours.mp3", "Demo\nBand", "Blue Hours", 215)),
                ),
                DapManifest.Group("Empty", "Empty", emptyList()),
            ),
        )
        assertEquals(
            "DAPSYNC\t1\nP\tRoad Trip\tRoad Trip\nT\tdQw4w9WgXcQ\t4123456\tDemo - Blue Hours.mp3\tDemo Band\tBlue Hours\t215\nP\tEmpty\tEmpty\n",
            text,
        )
    }
}
