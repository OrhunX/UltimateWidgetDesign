package com.sen0413.ultimatewidget.dap

import com.sen0413.ultimatewidget.dap.DapMatch.Candidate
import com.sen0413.ultimatewidget.dap.DapMatch.Kind
import com.sen0413.ultimatewidget.dap.DapMatch.Wanted
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DapMatchTest {
    private fun song(id: String, title: String, artist: String, sec: Int) = Candidate(id, title, artist, sec, Kind.SONG)
    private fun video(id: String, title: String, channel: String, sec: Int) = Candidate(id, title, channel, sec, Kind.VIDEO)

    private val studio = Wanted("Blue Hours", "Demo Band", 215)

    @Test
    fun exactSongIsAccepted() {
        val v = DapMatch.evaluate(studio, song("a", "Blue Hours", "Demo Band", 215))
        assertTrue(v.reason, v.accepted)
        assertTrue(v.durationVerified)
    }

    @Test
    fun remasterAndFeatSuffixesDoNotMatter() {
        val wanted = Wanted("Blue Hours - Remastered 2011", "Demo Band", 215)
        assertTrue(DapMatch.evaluate(wanted, song("a", "Blue Hours (feat. Someone)", "Demo Band", 216)).accepted)
    }

    @Test
    fun sameTitleByAnotherArtistIsRejected() {
        val v = DapMatch.evaluate(studio, song("a", "Blue Hours", "Other Group", 215))
        assertFalse(v.accepted)
        assertTrue(v.reason, v.reason.startsWith("artist"))
    }

    @Test
    fun liveVersionOfStudioSongIsRejected() {
        val v = DapMatch.evaluate(studio, video("a", "Demo Band - Blue Hours (Live at Wembley)", "Demo Band", 215))
        assertFalse(v.reason, v.accepted)
        assertTrue(v.reason, v.reason.startsWith("version"))
    }

    @Test
    fun studioVersionOfLiveSongIsRejected() {
        val wanted = Wanted("Blue Hours - Live", "Demo Band", 300)
        assertFalse(DapMatch.evaluate(wanted, song("a", "Blue Hours", "Demo Band", 300)).accepted)
        assertTrue(DapMatch.evaluate(wanted, video("b", "Demo Band - Blue Hours (Live)", "Demo Band", 300)).accepted)
    }

    @Test
    fun spedUpSlowedNightcoreAndCoversAreRejected() {
        for (bad in listOf(
            "Blue Hours (Sped Up)", "Blue Hours (slowed + reverb)", "Blue Hours Nightcore",
            "Blue Hours (Kasane Teto cover)", "Blue Hours 8D Audio", "Blue Hours (Karaoke Version)",
            "Blue Hours (Instrumental)", "Blue Hours (Acoustic)", "Blue Hours (Remix)",
        )) {
            val v = DapMatch.evaluate(studio, video("x", bad, "Demo Band", 215))
            assertFalse("$bad should be rejected", v.accepted)
        }
    }

    @Test
    fun tagInsideTheSongsOwnNameIsNotAVersion() {
        val wanted = Wanted("Live Forever", "Demo Band", 200)
        assertTrue(DapMatch.evaluate(wanted, song("a", "Live Forever", "Demo Band", 200)).accepted)
    }

    @Test
    fun videosMayRunLongerThanTheSongButNotMuchShorter() {
        // Intros, outros and end cards make uploads longer than the studio track.
        assertTrue(DapMatch.evaluate(studio, song("a", "Blue Hours", "Demo Band", 215 + 45)).accepted)
        assertFalse(DapMatch.evaluate(studio, song("a", "Blue Hours", "Demo Band", 215 + 46)).accepted)
        assertTrue(DapMatch.evaluate(studio, song("a", "Blue Hours", "Demo Band", 215 - 10)).accepted)
        assertFalse(DapMatch.evaluate(studio, song("a", "Blue Hours", "Demo Band", 215 - 11)).accepted)
        assertTrue(DapMatch.evaluate(studio, video("a", "Blue Hours", "Demo Band", 215 + 60)).accepted)
        assertFalse(DapMatch.evaluate(studio, video("a", "Blue Hours", "Demo Band", 215 + 61)).accepted)
        assertTrue(DapMatch.evaluate(studio, video("a", "Blue Hours", "Demo Band", 215 - 6)).accepted)
        assertFalse(DapMatch.evaluate(studio, video("a", "Blue Hours", "Demo Band", 215 - 7)).accepted)
        val far = DapMatch.evaluate(studio, song("a", "Blue Hours", "Demo Band", 215 + 120))
        assertFalse(far.accepted)
        assertTrue(far.reason, far.reason.startsWith("length differs by +120"))
    }

    @Test
    fun theClosestLengthWinsAmongAcceptableResults() {
        val pick = DapMatch.choose(
            studio,
            listOf(song("long", "Blue Hours", "Demo Band", 215 + 30), song("exact", "Blue Hours", "Demo Band", 216)),
        )
        assertEquals("exact", pick.candidate?.videoId)
    }

    @Test
    fun officialChannelBeatsAnUnknownUploader() {
        val pick = DapMatch.choose(
            studio,
            listOf(
                video("random", "Demo Band - Blue Hours", "Random Uploader", 215),
                video("topic", "Demo Band - Blue Hours", "Demo Band - Topic", 215),
            ),
        )
        assertEquals("topic", pick.candidate?.videoId)
    }

    @Test
    fun japaneseTitleMatchesTheOfficialEnglishReleaseAndBeatsAFanUpload() {
        val wanted = Wanted("ブレインロット", "Tokyo Manaka", 180)
        val pick = DapMatch.choose(
            wanted,
            listOf(
                video("fan", "(fan) 東京真中 - ブレインロット", "Random Fan", 180),
                song("official", "Brainrot", "Tokyo Manaka", 181),
            ),
        )
        assertEquals("official", pick.candidate?.videoId)
        assertTrue(pick.verdict!!.review)
    }

    @Test
    fun crossScriptNeedsCloseLengthAndTheRightArtist() {
        val wanted = Wanted("ブレインロット", "Tokyo Manaka", 180)
        assertFalse(DapMatch.evaluate(wanted, song("a", "Brainrot", "Tokyo Manaka", 190)).accepted)
        assertFalse(DapMatch.evaluate(wanted, song("b", "Brainrot", "Someone Else", 180)).accepted)
        assertFalse(DapMatch.evaluate(wanted, song("c", "Brainrot (Sped Up)", "Tokyo Manaka", 180)).accepted)
        assertEquals("cjk", DapMatch.scriptOf("ブレインロット"))
        assertEquals("latin", DapMatch.scriptOf("Brainrot"))
    }

    @Test
    fun rhythmGamePlaysAndCoversAreNotTheSong() {
        for (bad in listOf(
            "Demo Band - Blue Hours [Insane] osu!", "Blue Hours | Gameplay", "Demo Band - Blue Hours [Extra] 7.2★",
            "Blue Hours (piano)", "Blue Hours AMV", "Blue Hours - Beat Saber",
        )) {
            assertFalse("$bad should be rejected", DapMatch.evaluate(studio, video("x", bad, "Some Player", 215)).accepted)
        }
        // A song whose own name has such a word is still fine.
        assertTrue(DapMatch.evaluate(Wanted("Piano Man", "Demo Band", 200), song("a", "Piano Man", "Demo Band", 200)).accepted)
    }

    @Test
    fun theArtistsOwnChannelBeatsAnUploadThatOnlyNamesThem() {
        val pick = DapMatch.choose(
            studio,
            listOf(video("other", "Demo Band - Blue Hours", "Random Uploader", 215), video("own", "Blue Hours", "Demo Band", 215)),
        )
        assertEquals("own", pick.candidate?.videoId)
    }

    @Test
    fun onlyClearMatchesAreSure() {
        assertTrue(DapMatch.evaluate(studio, song("a", "Blue Hours", "Demo Band", 216)).sure)
        assertTrue(DapMatch.evaluate(studio, video("b", "Blue Hours", "Demo Band - Topic", 215)).sure)
        // Accepted, but worth a look: longer upload, someone else's channel, different script.
        assertFalse(DapMatch.evaluate(studio, song("c", "Blue Hours", "Demo Band", 215 + 20)).sure)
        assertFalse(DapMatch.evaluate(studio, video("d", "Demo Band - Blue Hours", "Random Uploader", 215)).sure)
        assertFalse(DapMatch.evaluate(Wanted("ブレインロット", "Tokyo Manaka", 180), song("e", "Brainrot", "Tokyo Manaka", 180)).sure)
    }

    @Test
    fun musicVideoOnTheArtistsChannelWithAnIntroIsSure() {
        assertTrue(DapMatch.evaluate(studio, video("mv", "Demo Band - Blue Hours (Official Video)", "Demo Band", 215 + 12)).sure)
        val long = DapMatch.evaluate(studio, video("mv2", "Blue Hours", "Demo Band", 215 + 30))
        assertTrue(long.accepted)
        assertFalse(long.sure)
        assertEquals("+30 s longer", long.doubt)
        assertEquals("not an official upload", DapMatch.evaluate(studio, video("x", "Demo Band - Blue Hours", "Random Uploader", 215)).doubt)
    }

    @Test
    fun unknownWantedLengthIsAcceptedButNotVerified() {
        val v = DapMatch.evaluate(Wanted("Blue Hours", "Demo Band", 0), song("a", "Blue Hours", "Demo Band", 215))
        assertTrue(v.accepted)
        assertFalse(v.durationVerified)
    }

    @Test
    fun unknownCandidateLengthIsRejectedWhenWeKnowOurs() {
        assertFalse(DapMatch.evaluate(studio, video("a", "Blue Hours", "Demo Band", 0)).accepted)
    }

    @Test
    fun turkishCharactersAndTopicChannels() {
        val wanted = Wanted("Gülümse Çocuk", "Şebnem Ferah", 240)
        assertTrue(DapMatch.evaluate(wanted, song("a", "Gulumse Cocuk", "Sebnem Ferah", 241)).accepted)
        assertTrue(DapMatch.evaluate(wanted, video("b", "Gülümse Çocuk", "Şebnem Ferah - Topic", 240)).accepted)
        assertEquals("sarki", DapMatch.fold("Şarkı!"))
        assertEquals("ilk", DapMatch.fold("ILK"))
    }

    @Test
    fun artistInTheVideoTitleCounts() {
        val v = DapMatch.evaluate(studio, video("a", "Demo Band - Blue Hours (Official Audio)", "Some Label", 215))
        assertTrue(v.reason, v.accepted)
    }

    @Test
    fun oneOfSeveralArtistsIsEnough() {
        val wanted = Wanted("Blue Hours", "Demo Band, Guest Singer", 215)
        assertTrue(DapMatch.evaluate(wanted, song("a", "Blue Hours", "Guest Singer", 215)).accepted)
    }

    @Test
    fun songResultsBeatBetterScoringVideos() {
        val choice = DapMatch.choose(
            studio,
            listOf(
                video("vid", "Demo Band - Blue Hours", "Demo Band", 215),
                song("sng", "Blue Hours", "Demo Band", 219),
            ),
        )
        assertEquals("sng", choice.candidate?.videoId)
    }

    @Test
    fun noAcceptableCandidateExplainsWhy() {
        val choice = DapMatch.choose(
            studio,
            listOf(song("a", "Blue Hours", "Other Group", 215), video("b", "Blue Hours (Live)", "Demo Band", 300)),
        )
        assertNull(choice.candidate)
        assertNotNull(choice.verdict)
        assertTrue(choice.reason.isNotBlank())
        assertEquals("no search results", DapMatch.choose(studio, emptyList()).reason)
    }

    @Test
    fun parsesDurations() {
        assertEquals(225, DapMatch.parseDuration("Demo Band • Album • 3:45"))
        assertEquals(3723, DapMatch.parseDuration("Channel • 1.2M views • 1:02:03"))
        assertEquals(0, DapMatch.parseDuration("Demo Band • 12M views"))
        assertEquals(215, DapMatch.toSeconds(214_600))
    }

    @Test
    fun ratioBasics() {
        assertEquals(1.0, DapMatch.ratio("abc", "abc"), 0.0)
        assertEquals(0.0, DapMatch.ratio("abc", "xyz"), 0.0)
        assertTrue(DapMatch.ratio("blue hours", "blue hour") > 0.85)
    }
    @Test
    fun featuredGuestsAreNotPartOfTheTitle() {
        val wanted = Wanted("Blue Hours (CD Extend)", "Demo Band", 215)
        val v = DapMatch.evaluate(wanted, song("a", "Blue Hours (CD Extend) (feat. Guest)", "Demo Band", 215))
        assertTrue(v.reason, v.accepted)
        assertEquals("blue hours", DapMatch.coreTitle("Blue Hours (feat. Someone)"))
        assertEquals("blue hours", DapMatch.coreTitle("Blue Hours ft. Someone Else"))
    }
}

class DapVideoIdTest {
    @Test
    fun findsTheIdInPastedLinks() {
        assertEquals("dQw4w9WgXcQ", DapMatch.videoIdFrom("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=10s"))
        assertEquals("dQw4w9WgXcQ", DapMatch.videoIdFrom("https://music.youtube.com/watch?list=x&v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", DapMatch.videoIdFrom("https://youtu.be/dQw4w9WgXcQ?si=abc"))
        assertEquals("dQw4w9WgXcQ", DapMatch.videoIdFrom("https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", DapMatch.videoIdFrom("  dQw4w9WgXcQ "))
        assertNull(DapMatch.videoIdFrom("https://example.com/video"))
        assertNull(DapMatch.videoIdFrom(""))
    }
}
