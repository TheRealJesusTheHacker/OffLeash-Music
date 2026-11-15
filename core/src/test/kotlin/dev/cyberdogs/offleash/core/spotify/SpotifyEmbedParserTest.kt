package dev.cyberdogs.offleash.core.spotify

import dev.cyberdogs.offleash.core.Fixtures
import dev.cyberdogs.offleash.core.api.HttpResponse
import dev.cyberdogs.offleash.core.api.HttpTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The embed reader, pinned against pages recorded from the live
 * service on 2026-11-15 (0.10.0):
 *
 *  - `spotify_embed_playlist.html` — "Today's Top Hits", a
 *    50-track public playlist: the full listing comes back, so a
 *    sub-ceiling read is a complete read;
 *  - `spotify_embed_ceiling.html` — "De Sublime Soul Top 1000", a
 *    ~1,000-track public playlist: exactly
 *    [SpotifyEmbedParser.EMBED_TRACK_CEILING] tracks come back.
 *    This fixture IS the ceiling proof — if Spotify raises or
 *    lowers the public listing cap, this test says so by name;
 *  - `spotify_embed_not_found.html` — a nonexistent id: the page
 *    carries `status: 404` and no playlist state, the same shape a
 *    private playlist answers with, and it must read as
 *    [SpotifyEmbedResult.NotPublic], never as an empty playlist.
 */
class SpotifyEmbedParserTest {

    @Test
    fun publicPlaylistParsesNameAndTracks() {
        val result = SpotifyEmbedParser.parse(Fixtures.load("spotify_embed_playlist.html"))
        val found = result as SpotifyEmbedResult.Found
        assertEquals("Today’s Top Hits", found.listing.name)
        assertEquals(50, found.listing.tracks.size)
        assertTrue(!found.listing.hitEmbedCeiling)
        val first = found.listing.tracks.first()
        assertEquals("BbY WOW", first.title)
        assertEquals(listOf("KAROL G", "Judeline", "rusowsky"), first.artists)
        assertEquals(226, first.durationSeconds)
    }

    @Test
    fun everyParsedTrackCarriesTitleArtistsAndDuration() {
        val result = SpotifyEmbedParser.parse(Fixtures.load("spotify_embed_playlist.html"))
        val found = result as SpotifyEmbedResult.Found
        for (track in found.listing.tracks) {
            assertTrue(track.title.isNotBlank())
            assertTrue(track.artists.isNotEmpty())
            assertTrue(track.durationSeconds > 0)
        }
    }

    @Test
    fun embedCeilingIsExactlyOneHundred() {
        val result = SpotifyEmbedParser.parse(Fixtures.load("spotify_embed_ceiling.html"))
        val found = result as SpotifyEmbedResult.Found
        assertEquals("De Sublime Soul Top 1000", found.listing.name)
        assertEquals(SpotifyEmbedParser.EMBED_TRACK_CEILING, found.listing.tracks.size)
        assertEquals(100, found.listing.tracks.size)
        assertTrue(found.listing.hitEmbedCeiling)
    }

    @Test
    fun notFoundPageReadsAsNotPublic() {
        val result = SpotifyEmbedParser.parse(Fixtures.load("spotify_embed_not_found.html"))
        assertEquals(SpotifyEmbedResult.NotPublic, result)
    }

    @Test
    fun pageWithoutEmbeddedDataIsUnreadableNotEmpty() {
        val result = SpotifyEmbedParser.parse("<html><body>hello</body></html>")
        assertTrue(result is SpotifyEmbedResult.Unreadable)
    }

    @Test
    fun readerFetchesTheEmbedUrlAndParses() {
        val transport = object : HttpTransport {
            var requestedUrl: String? = null
            override fun post(url: String, headers: Map<String, String>, body: String): HttpResponse =
                HttpResponse(200, "")
            override fun get(url: String, headers: Map<String, String>): HttpResponse {
                requestedUrl = url
                return HttpResponse(200, Fixtures.load("spotify_embed_playlist.html"))
            }
        }
        val reader = SpotifyPlaylistReader(transport)
        val result = reader.read("37i9dQZF1DXcBWIGoYBM5M")
        assertEquals(
            "https://open.spotify.com/embed/playlist/37i9dQZF1DXcBWIGoYBM5M",
            transport.requestedUrl,
        )
        assertTrue(result is SpotifyEmbedResult.Found)
    }

    @Test
    fun readerMapsHttp404ToNotPublic() {
        val transport = object : HttpTransport {
            override fun post(url: String, headers: Map<String, String>, body: String): HttpResponse =
                HttpResponse(404, "")
            override fun get(url: String, headers: Map<String, String>): HttpResponse =
                HttpResponse(404, "")
        }
        val result = SpotifyPlaylistReader(transport).read("37i9dQZF1DXcBWIGoYBM5M")
        assertEquals(SpotifyEmbedResult.NotPublic, result)
    }
}
