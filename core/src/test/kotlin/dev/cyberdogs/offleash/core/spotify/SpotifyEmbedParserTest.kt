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
 *
 * The 0.10.1 full-contents fixtures were recorded live the same
 * day: `spotify_graphql_page_offset100.json` (offset 100 of the
 * same ~1,000-track playlist — tracks 101–200 against its
 * totalCount of 1000), `spotify_graphql_notfound.json`,
 * `spotify_graphql_token.json` (the anonymous token answer), and
 * `spotify_graphql_persisted_notfound.json` (the hash-rotation
 * refusal shape).
 */
class SpotifyEmbedParserTest {

    @Test
    fun publicPlaylistParsesNameAndTracks() {
        val result = SpotifyEmbedParser.parse(Fixtures.load("spotify_embed_playlist.html"))
        val found = result as SpotifyEmbedResult.Found
        assertEquals("Today’s Top Hits", found.listing.name)
        assertEquals(50, found.listing.tracks.size)
        // A sub-ceiling embed read is complete on its own; the
        // embed carries no total (0.10.1 listing model).
        assertTrue(found.listing.complete)
        assertEquals(null, found.listing.totalCount)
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
        // At the ceiling the embed listing alone is knowingly
        // partial — completing it is the reader's job (below).
        assertTrue(!found.listing.complete)
        assertEquals(null, found.listing.totalCount)
    }

    // ------------------------------------------------------------------
    // The full-contents channel (0.10.1): partner GraphQL pages
    // ------------------------------------------------------------------

    @Test
    fun contentsPageParsesTracksTotalAndOrder() {
        // A REAL page, recorded live 2026-11-15: offset 100 of
        // the same 1,000-track playlist the embed caps at 100.
        val result = SpotifyPlaylistContentsParser.parse(
            Fixtures.load("spotify_graphql_page_offset100.json"),
        )
        val page = (result as SpotifyPlaylistContentsParser.Result.Ok).page
        assertEquals(100, page.itemsRead)
        assertEquals(1000, page.totalCount)
        assertEquals(100, page.tracks.size)
        val first = page.tracks.first()
        assertEquals("Roof Garden", first.title)
        assertEquals(listOf("Al Jarreau"), first.artists)
        assertEquals(380, first.durationSeconds)
        assertEquals("Didn't Cha Know", page.tracks.last().title)
    }

    @Test
    fun contentsNotFoundPageReadsAsNotFound() {
        val result = SpotifyPlaylistContentsParser.parse(
            Fixtures.load("spotify_graphql_notfound.json"),
        )
        assertEquals(SpotifyPlaylistContentsParser.Result.NotFound, result)
    }

    @Test
    fun contentsPersistedQueryRefusalIsNamed() {
        // The shape Spotify answers when the pinned query hash
        // rotates (recorded live 2026-11-15 with an unregistered
        // hash): HTTP 200, an errors array, no data.
        val result = SpotifyPlaylistContentsParser.parse(
            Fixtures.load("spotify_graphql_persisted_notfound.json"),
        )
        val refused = result as SpotifyPlaylistContentsParser.Result.QueryRefused
        assertEquals("PersistedQueryNotFound", refused.detail)
    }

    @Test
    fun anonymousTokenParsesOutOfTheTokenAnswer() {
        // A REAL token-endpoint answer (the token is anonymous
        // and expired within the hour of its recording).
        val token = SpotifyPlaylistContentsParser.parseAccessToken(
            Fixtures.load("spotify_graphql_token.json"),
        )
        assertTrue(token != null && token.startsWith("BQ"))
        assertEquals(null, SpotifyPlaylistContentsParser.parseAccessToken("{}"))
        assertEquals(null, SpotifyPlaylistContentsParser.parseAccessToken("not json"))
    }

    /** A synthetic contents page of [count] tracks against a playlist of [total]. */
    private fun contentsPageJson(count: Int, total: Int, firstIndex: Int): String {
        val items = (0 until count).joinToString(",") { i ->
            """{"itemV2":{"data":{"__typename":"Track","name":"Song ${firstIndex + i}",""" +
                """"artists":{"items":[{"profile":{"name":"Artist ${firstIndex + i}"}}]},""" +
                """"trackDuration":{"totalMilliseconds":180000}}}}"""
        }
        return """{"data":{"playlistV2":{"__typename":"Playlist","content":""" +
            """{"items":[$items],"totalCount":$total}}}}"""
    }

    /**
     * A GET fake for the reader's three calls: the embed page,
     * the token endpoint, and contents pages keyed by the offset
     * in the (URL-encoded) variables.
     */
    private class ContentsTransport(
        private val tokenAnswer: HttpResponse,
        private val pageForOffset: (Int) -> HttpResponse,
    ) : HttpTransport {
        val contentsOffsets = mutableListOf<Int>()

        override fun post(url: String, headers: Map<String, String>, body: String): HttpResponse =
            HttpResponse(200, "")

        override fun get(url: String, headers: Map<String, String>): HttpResponse {
            return when {
                url.contains("/embed/api/token") -> tokenAnswer
                url.contains("api-partner.spotify.com") -> {
                    val decoded = java.net.URLDecoder.decode(url, "UTF-8")
                    val offset = Regex("\"offset\":(\\d+)").find(decoded)
                        ?.groupValues?.get(1)?.toInt() ?: -1
                    contentsOffsets += offset
                    pageForOffset(offset)
                }
                else -> HttpResponse(200, Fixtures.load("spotify_embed_ceiling.html"))
            }
        }
    }

    @Test
    fun readerCompletesACeilingPlaylistThroughTheContentsChannel() {
        val transport = ContentsTransport(
            tokenAnswer = HttpResponse(200, Fixtures.load("spotify_graphql_token.json")),
            pageForOffset = { offset ->
                when (offset) {
                    0 -> HttpResponse(200, contentsPageJson(100, 250, 0))
                    100 -> HttpResponse(200, contentsPageJson(100, 250, 100))
                    200 -> HttpResponse(200, contentsPageJson(50, 250, 200))
                    else -> HttpResponse(500, "")
                }
            },
        )
        val result = SpotifyPlaylistReader(transport).read("3B2KCg9LxdXJwylWdYco7p")
        val found = result as SpotifyEmbedResult.Found
        // The whole playlist: 250 tracks, total known, complete —
        // and the name still comes from the embed read.
        assertEquals("De Sublime Soul Top 1000", found.listing.name)
        assertEquals(250, found.listing.tracks.size)
        assertEquals(250, found.listing.totalCount)
        assertTrue(found.listing.complete)
        assertEquals("Song 0", found.listing.tracks.first().title)
        assertEquals("Song 249", found.listing.tracks.last().title)
        assertEquals(listOf(0, 100, 200), transport.contentsOffsets)
    }

    @Test
    fun readerDegradesToTheEmbedListingWhenTheTokenEndpointFails() {
        val transport = ContentsTransport(
            tokenAnswer = HttpResponse(500, ""),
            pageForOffset = { HttpResponse(500, "") },
        )
        val result = SpotifyPlaylistReader(transport).read("3B2KCg9LxdXJwylWdYco7p")
        val found = result as SpotifyEmbedResult.Found
        // The first 100 are real; the listing says it is partial.
        assertEquals(100, found.listing.tracks.size)
        assertTrue(!found.listing.complete)
        assertEquals(null, found.listing.totalCount)
        assertTrue(transport.contentsOffsets.isEmpty())
    }

    @Test
    fun readerKeepsWhatWasReadWhenTheChannelDiesMidPlaylist() {
        val transport = ContentsTransport(
            tokenAnswer = HttpResponse(200, Fixtures.load("spotify_graphql_token.json")),
            pageForOffset = { offset ->
                when (offset) {
                    0 -> HttpResponse(200, contentsPageJson(100, 250, 0))
                    else -> HttpResponse(500, "")
                }
            },
        )
        val result = SpotifyPlaylistReader(transport).read("3B2KCg9LxdXJwylWdYco7p")
        val found = result as SpotifyEmbedResult.Found
        // Honest partial: what was read, the known total, and
        // complete = false — never a silent truncation.
        assertEquals(100, found.listing.tracks.size)
        assertEquals(250, found.listing.totalCount)
        assertTrue(!found.listing.complete)
        assertEquals("Song 0", found.listing.tracks.first().title)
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
