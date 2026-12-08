package com.sen0413.ultimatewidget.dap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DapProtocolTest {
    @Test
    fun jsonMessagesAreEscaped() {
        assertEquals("""{"ssid":"My \"Net\"","pass":"a\\b"}""", DapProtocol.wifiJson("My \"Net\"", "a\\b"))
        assertEquals("""{"cmd":"sync","server":"192.168.43.1:8765"}""", DapProtocol.syncJson("192.168.43.1:8765"))
        assertEquals("""{"token":"abc"}""", DapProtocol.pairJson("abc"))
        assertTrue(DapProtocol.wifiJson("ağ", "şifre").toByteArray().size < 160)
    }

    @Test
    fun wifiMessageRoundTrips() {
        val parsed = MiniJson.parseFlat(DapProtocol.wifiJson("Café \"5G\"", "pa\\ss\nword"))!!
        assertEquals("Café \"5G\"", parsed["ssid"])
        assertEquals("pa\\ss\nword", parsed["pass"])
    }

    @Test
    fun parsesStatus() {
        val s = DapStatus.parse(
            """{"paired":true,"auth":true,"fw":"1","wifi":"connected","ip":"192.168.43.77","sync":"running","done":3,"total":42,"free_mb":28000,"tracks":120}""",
        )!!
        assertTrue(s.paired && s.auth)
        assertEquals("connected", s.wifi)
        assertEquals("192.168.43.77", s.ip)
        assertEquals(3, s.done)
        assertEquals(42, s.total)
        assertEquals(28000L, s.freeMb)
        assertEquals(120, s.tracks)
    }

    @Test
    fun unauthenticatedStatusIsMinimal() {
        val s = DapStatus.parse("""{"paired":false}""")!!
        assertFalse(s.paired)
        assertFalse(s.auth)
        assertEquals("idle", s.wifi)
    }

    @Test
    fun garbageIsNotAStatus() {
        assertNull(DapStatus.parse(""))
        assertNull(DapStatus.parse("hello"))
        assertNull(DapStatus.parse("""{"paired":tru"""))
        assertNotNull(DapStatus.parse("{}"))
    }

    @Test
    fun tokensAreRandomHex() {
        val a = DapProtocol.newToken()
        assertEquals(32, a.length)
        assertTrue(a.all { it in "0123456789abcdef" })
        assertFalse(a == DapProtocol.newToken())
    }

    @Test
    fun picksTheAddressOnTheDevicesNetwork() {
        val mobile = listOf("10.45.2.9", "192.168.43.1")
        assertEquals("192.168.43.1", DapProtocol.pickLocalIp("192.168.43.77", mobile))
        assertEquals("10.45.2.9", DapProtocol.pickLocalIp("10.45.2.40", mobile))
        assertEquals("10.45.2.9", DapProtocol.pickLocalIp("172.20.1.5", mobile))
        assertEquals("192.168.1.20", DapProtocol.pickLocalIp(null, listOf("100.64.0.3", "192.168.1.20")))
        assertNull(DapProtocol.pickLocalIp("192.168.1.5", listOf("127.0.0.1", "fe80::1")))
    }

    @Test
    fun rangeStartContinuesWhereThePlayerStopped() {
        assertEquals(0L, DapProtocol.rangeStart(null, 1000))
        assertEquals(0L, DapProtocol.rangeStart("garbage", 1000))
        assertEquals(0L, DapProtocol.rangeStart("bytes=0-", 1000))
        assertEquals(400L, DapProtocol.rangeStart("bytes=400-", 1000))
        assertEquals(400L, DapProtocol.rangeStart("Bytes=400-899", 1000))
        assertEquals(DapProtocol.RANGE_UNSATISFIABLE, DapProtocol.rangeStart("bytes=1000-", 1000))
        assertEquals(0L, DapProtocol.rangeStart("bytes=-500", 1000))
    }

    @Test
    fun percentIsClampedAndSafe() {
        assertEquals(0, DapProtocol.percent(0, 0))
        assertEquals(50, DapProtocol.percent(260, 520))
        assertEquals(100, DapProtocol.percent(600, 520))
        assertEquals(0, DapProtocol.percent(-3, 520))
    }
}
