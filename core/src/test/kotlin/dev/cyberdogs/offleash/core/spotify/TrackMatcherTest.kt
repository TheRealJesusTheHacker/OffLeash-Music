package dev.cyberdogs.offleash.core.spotify

import dev.cyberdogs.offleash.core.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The import matcher (0.10.0): the same song under both catalogs'
 * decorations must match, a different version of it must not win
 * over the official audio, and a song that isn't there must come
 * back unmatched — never guessed.
 */
class TrackMatcherTest {

    private fun spotify(title: String, artists: List<String>, seconds: Int) =
        SpotifyTrackEntry(title = title, artists = artists, durationSeconds = seconds)

    private fun candidate(
        videoId: String,
        title: String,
        artists: List<String>,
        seconds: Int?,
        album: String? = "Some Album",
    ) = Track(
        videoId = videoId,
        title = title,
        artists = artists,
        artistBrowseId = null,
        album = album,
        albumBrowseId = null,
        durationSeconds = seconds,
        thumbnailUrl = "https://img/$videoId.jpg",
    )

    @Test
    fun exactSongMatches() {
        val source = spotify("Wish You Were Here", listOf("Pink Floyd"), 334)
        val hit = candidate("pf1", "Wish You Were Here", listOf("Pink Floyd"), 334)
        assertEquals(hit, TrackMatcher.bestMatch(source, listOf(hit)))
    }

    @Test
    fun remasterDecorationDoesNotBlockAMatch() {
        val source = spotify("Wish You Were Here", listOf("Pink Floyd"), 334)
        val hit = candidate(
            "pf2", "Wish You Were Here (Remastered 2011)", listOf("Pink Floyd"), 335,
        )
        assertEquals(hit, TrackMatcher.bestMatch(source, listOf(hit)))
    }

    @Test
    fun featuredArtistTailDoesNotBlockAMatch() {
        val source = spotify("Some Song", listOf("Main Artist", "Guest"), 200)
        val hit = candidate("sa1", "Some Song (feat. Guest)", listOf("Main Artist"), 201)
        assertEquals(hit, TrackMatcher.bestMatch(source, listOf(hit)))
    }

    @Test
    fun officialAudioWinsOverLiveVersionOnATie() {
        val source = spotify("Hotel California", listOf("Eagles"), 391)
        val live = candidate(
            "live1", "Hotel California (Live)", listOf("Eagles"), 392, album = null,
        )
        val official = candidate(
            "off1", "Hotel California", listOf("Eagles"), 391, album = "Hotel California",
        )
        assertEquals(official, TrackMatcher.bestMatch(source, listOf(live, official)))
        assertEquals(official, TrackMatcher.bestMatch(source, listOf(official, live)))
    }

    @Test
    fun coverVersionDoesNotBeatTheOriginal() {
        val source = spotify("Hallelujah", listOf("Jeff Buckley"), 353)
        val cover = candidate(
            "cov1", "Hallelujah (Cover)", listOf("Some Choir"), 350, album = null,
        )
        val original = candidate("org1", "Hallelujah", listOf("Jeff Buckley"), 354)
        assertEquals(original, TrackMatcher.bestMatch(source, listOf(cover, original)))
    }

    @Test
    fun liveSourceStillMatchesTheLiveRecording() {
        // When the Spotify title itself says Live, the live
        // recording is the right match — the marker penalty only
        // applies to markers the source doesn't carry.
        val source = spotify("Song (Live)", listOf("The Band"), 300)
        val live = candidate("lv1", "Song (Live)", listOf("The Band"), 301)
        assertEquals(live, TrackMatcher.bestMatch(source, listOf(live)))
    }

    @Test
    fun unrelatedSongIsUnmatched() {
        val source = spotify("Bohemian Rhapsody", listOf("Queen"), 354)
        val other = candidate("x1", "Dancing Queen", listOf("ABBA"), 231)
        assertNull(TrackMatcher.bestMatch(source, listOf(other)))
    }

    @Test
    fun sameTitleWrongArtistAndWrongLengthIsUnmatched() {
        val source = spotify("Home", listOf("Edward Sharpe & The Magnetic Zeros"), 307)
        val wrong = candidate("x2", "Home", listOf("Phillip Phillips"), 200)
        assertNull(TrackMatcher.bestMatch(source, listOf(wrong)))
    }

    @Test
    fun emptyCandidateListIsUnmatched() {
        val source = spotify("Anything", listOf("Anyone"), 100)
        assertNull(TrackMatcher.bestMatch(source, emptyList()))
    }

    @Test
    fun candidateWithoutDurationCanStillMatchOnTitleAndArtist() {
        val source = spotify("Imagine", listOf("John Lennon"), 183)
        val hit = candidate("im1", "Imagine", listOf("John Lennon"), null)
        assertTrue(TrackMatcher.score(source, hit) >= TrackMatcher.MATCH_THRESHOLD)
        assertEquals(hit, TrackMatcher.bestMatch(source, listOf(hit)))
    }

    @Test
    fun normalizeStripsDecorations() {
        assertEquals("wish you were here", TrackMatcher.normalizeTitle("Wish You Were Here (Remastered)"))
        assertEquals("song name", TrackMatcher.normalizeTitle("Song Name [Official Audio]"))
        assertEquals("song name", TrackMatcher.normalizeTitle("Song Name - Radio Edit"))
    }
}
