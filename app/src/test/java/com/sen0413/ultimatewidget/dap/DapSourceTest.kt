package com.sen0413.ultimatewidget.dap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DapSourceTest {
    @Test
    fun idsTellTheSourceApart() {
        assertEquals(DapSource.Kind.YOUTUBE, DapSource.kindOf("dQw4w9WgXcQ"))
        assertEquals(DapSource.Kind.NICONICO, DapSource.kindOf("sm9"))
        assertEquals(DapSource.Kind.NICONICO, DapSource.kindOf("sm45123456"))
        assertEquals(DapSource.Kind.SOUNDCLOUD, DapSource.kindOf("sc_123456789"))
        assertFalse(DapSource.isValid("../etc"))
        assertFalse(DapSource.isValid("sc_abc"))
    }

    @Test
    fun linksAreBuiltPerSource() {
        assertEquals("https://www.nicovideo.jp/watch/sm9", DapSource.downloadUrl("sm9"))
        assertEquals("https://api.soundcloud.com/tracks/42", DapSource.downloadUrl("sc_42"))
        assertEquals("https://youtu.be/dQw4w9WgXcQ", DapSource.pageUrl("dQw4w9WgXcQ"))
        assertNull(DapSource.thumbnail("sc_42"))
    }

    @Test
    fun pastedNiconicoLinksAreUnderstood() {
        assertEquals("sm45123456", DapMatch.videoIdFrom("https://www.nicovideo.jp/watch/sm45123456?ref=x"))
        assertEquals("sm9", DapMatch.videoIdFrom("https://nico.ms/sm9"))
        assertEquals("dQw4w9WgXcQ", DapMatch.videoIdFrom("https://youtu.be/dQw4w9WgXcQ"))
    }

    @Test
    fun niconicoStyleTitlesAndCoversAreHandled() {
        val wanted = DapMatch.Wanted("Blue Hours", "Demo P", 200)
        val original = DapMatch.Candidate("sm1", "【初音ミク】Blue Hours【オリジナル】", "VOCALOID 初音ミク Demo P", 201, DapMatch.Kind.VIDEO)
        assertTrue(DapMatch.evaluate(wanted, original).reason, DapMatch.evaluate(wanted, original).accepted)
        val cover = DapMatch.Candidate("sm2", "【歌ってみた】Blue Hours", "歌ってみた Demo P", 201, DapMatch.Kind.VIDEO)
        assertFalse(DapMatch.evaluate(wanted, cover).accepted)
    }
}
