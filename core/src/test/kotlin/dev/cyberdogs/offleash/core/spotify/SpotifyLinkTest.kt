package dev.cyberdogs.offleash.core.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Link parsing for the Spotify import (0.10.0): every shape a
 * listener can paste or share must yield the playlist id, and
 * everything else must yield nothing — an album link or a
 * truncated id starting an import would be a wrong import.
 */
class SpotifyLinkTest {

    private val id = "37i9dQZF1DXcBWIGoYBM5M"

    @Test
    fun plainPlaylistUrl() {
        assertEquals(id, SpotifyLink.extractPlaylistId("https://open.spotify.com/playlist/$id"))
    }

    @Test
    fun playlistUrlWithQueryParams() {
        assertEquals(
            id,
            SpotifyLink.extractPlaylistId("https://open.spotify.com/playlist/$id?si=abc123&utm_source=copy-link"),
        )
    }

    @Test
    fun playlistUrlWithLocaleSegment() {
        assertEquals(id, SpotifyLink.extractPlaylistId("https://open.spotify.com/intl-en/playlist/$id"))
    }

    @Test
    fun legacyUserPlaylistUrl() {
        assertEquals(
            id,
            SpotifyLink.extractPlaylistId("https://open.spotify.com/user/someone/playlist/$id"),
        )
    }

    @Test
    fun embedUrl() {
        assertEquals(
            id,
            SpotifyLink.extractPlaylistId("https://open.spotify.com/embed/playlist/$id?utm_source=generator"),
        )
    }

    @Test
    fun spotifyUri() {
        assertEquals(id, SpotifyLink.extractPlaylistId("spotify:playlist:$id"))
    }

    @Test
    fun linkInsideShareText() {
        assertEquals(
            id,
            SpotifyLink.extractPlaylistId("Check out my playlist: https://open.spotify.com/playlist/$id?si=x 🎵"),
        )
    }

    @Test
    fun surroundingWhitespaceAndNewlines() {
        assertEquals(id, SpotifyLink.extractPlaylistId("  \n https://open.spotify.com/playlist/$id \n"))
    }

    @Test
    fun albumLinkIsNotAPlaylist() {
        assertNull(SpotifyLink.extractPlaylistId("https://open.spotify.com/album/$id"))
    }

    @Test
    fun trackLinkIsNotAPlaylist() {
        assertNull(SpotifyLink.extractPlaylistId("https://open.spotify.com/track/$id"))
    }

    @Test
    fun truncatedIdIsRejected() {
        assertNull(SpotifyLink.extractPlaylistId("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5"))
    }

    @Test
    fun overlongIdIsRejected() {
        assertNull(SpotifyLink.extractPlaylistId("https://open.spotify.com/playlist/${id}X"))
    }

    @Test
    fun randomTextIsRejected() {
        assertNull(SpotifyLink.extractPlaylistId("my favourite playlist ever"))
        assertNull(SpotifyLink.extractPlaylistId(""))
    }

    @Test
    fun embedUrlRoundTrips() {
        assertEquals(
            "https://open.spotify.com/embed/playlist/$id",
            SpotifyLink.embedUrl(id),
        )
        assertEquals(id, SpotifyLink.extractPlaylistId(SpotifyLink.embedUrl(id)))
    }
}
