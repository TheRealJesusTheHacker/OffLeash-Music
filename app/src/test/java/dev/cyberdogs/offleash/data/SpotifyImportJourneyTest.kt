package dev.cyberdogs.offleash.data

import dev.cyberdogs.offleash.core.api.HttpResponse
import dev.cyberdogs.offleash.core.api.HttpTransport
import dev.cyberdogs.offleash.core.model.Track
import dev.cyberdogs.offleash.core.spotify.SpotifyPlaylistReader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The Spotify import journey, end to end at the data layer
 * (0.10.0): a public playlist's embed page is read, its songs are
 * matched through the (faked) YouTube Music search, and the
 * matches land in a local playlist — with the report counting
 * imported / already-had / unmatched exactly, a re-import adding
 * nothing twice, and a pre-existing playlists.json (an upgrading
 * user's real library) surviving untouched beside the import.
 *
 * The embed pages here are synthetic but byte-shaped like the
 * live ones the core parser fixtures pin; the search fake answers
 * from a fixed catalogue, so a "match" in this suite means the
 * matcher scored the catalogue's copy of the song over threshold.
 */
class SpotifyImportJourneyTest {

    private fun tempFile(name: String): File {
        val dir = Files.createTempDirectory("offleash-spotify-import-test").toFile()
        return File(dir, name)
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("timed out waiting for: $label")
            }
            Thread.sleep(10)
        }
    }

    /** A minimal live-shaped embed page carrying [tracks] (title, artists, durationMs). */
    private fun embedPage(name: String, tracks: List<Triple<String, String, Int>>): String {
        val trackJson = tracks.joinToString(",") { (title, artists, durationMs) ->
            """{"title":"$title","subtitle":"$artists","duration":$durationMs,"isPlayable":true}"""
        }
        return """<html><head></head><body><script id="__NEXT_DATA__" type="application/json">""" +
            """{"props":{"pageProps":{"state":{"data":{"entity":{"name":"$name","trackList":[$trackJson]}}}}}}""" +
            """</script></body></html>"""
    }

    private val notFoundPage =
        """<html><body><script id="__NEXT_DATA__" type="application/json">""" +
            """{"props":{"pageProps":{"status":404,"title":"Page not found"}}}""" +
            """</script></body></html>"""

    private fun transportServing(body: String): HttpTransport = object : HttpTransport {
        override fun post(url: String, headers: Map<String, String>, body: String): HttpResponse =
            HttpResponse(200, body)
        override fun get(url: String, headers: Map<String, String>): HttpResponse =
            HttpResponse(200, body)
    }

    private fun catalogueTrack(videoId: String, title: String, artist: String, seconds: Int) = Track(
        videoId = videoId,
        title = title,
        artists = listOf(artist),
        artistBrowseId = null,
        album = "Album",
        albumBrowseId = null,
        durationSeconds = seconds,
        thumbnailUrl = "https://img/$videoId.jpg",
        heroThumbnailUrl = "https://img/$videoId-hero.jpg",
    )

    /**
     * The catalogue the fake search answers from: the two real
     * songs, plus a live decoy for one of them. The third Spotify
     * entry exists in no catalogue and must come back unmatched.
     */
    private fun importer(store: LocalPlaylistStore, page: String): SpotifyImporter {
        val catalogue = listOf(
            catalogueTrack("wish1", "Wish You Were Here", "Pink Floyd", 334),
            catalogueTrack("wishL", "Wish You Were Here (Live)", "Pink Floyd", 400),
            catalogueTrack("hotel1", "Hotel California", "Eagles", 391),
        )
        return SpotifyImporter(
            reader = SpotifyPlaylistReader(transportServing(page)),
            searchSongs = { query ->
                catalogue.filter { track ->
                    query.split(" ").any { word ->
                        word.length > 3 && track.title.contains(word, ignoreCase = true)
                    }
                }
            },
            store = store,
        )
    }

    private val page = embedPage(
        "Road Trip",
        listOf(
            Triple("Wish You Were Here", "Pink Floyd", 334_000),
            Triple("Hotel California", "Eagles", 391_000),
            Triple("A Song That Does Not Exist", "Nobody Real", 123_000),
        ),
    )

    @Test
    fun importLandsMatchesAndReportsHonestly() = runBlocking {
        val store = LocalPlaylistStore(tempFile("playlists.json"))
        val outcome = importer(store, page).import("37i9dQZF1DXcBWIGoYBM5M")
        val done = outcome as SpotifyImporter.Outcome.Done
        assertEquals("Road Trip", done.report.playlistName)
        assertEquals(3, done.report.tracksRead)
        assertEquals(2, done.report.importedCount)
        assertEquals(0, done.report.alreadyHadCount)
        assertEquals(1, done.report.unmatched.size)
        assertEquals("A Song That Does Not Exist", done.report.unmatched[0].title)
        assertTrue(done.report.listingComplete)
        assertEquals(null, done.report.playlistTotal)

        await("imported playlist visible") { store.playlists.value.size == 1 }
        val playlist = store.playlists.value.single()
        assertEquals("Road Trip", playlist.name)
        // The official copies landed, in playlist order — not the live decoy.
        assertEquals(listOf("wish1", "hotel1"), playlist.tracks.map { it.videoId })
        // Imported tracks are ordinary tracks with real artwork refs.
        assertTrue(playlist.tracks.all { it.thumbnailUrl != null && it.heroThumbnailUrl != null })
    }

    @Test
    fun reimportDedupesByVideoId() = runBlocking {
        val store = LocalPlaylistStore(tempFile("playlists.json"))
        val importer = importer(store, page)
        importer.import("37i9dQZF1DXcBWIGoYBM5M")
        val second = importer.import("37i9dQZF1DXcBWIGoYBM5M") as SpotifyImporter.Outcome.Done
        assertEquals(0, second.report.importedCount)
        assertEquals(2, second.report.alreadyHadCount)
        await("still one playlist") { store.playlists.value.size == 1 }
        assertEquals(2, store.playlists.value.single().tracks.size)
    }

    @Test
    fun privatePlaylistFailsAsNotPublicAndLandsNothing() = runBlocking {
        val store = LocalPlaylistStore(tempFile("playlists.json"))
        val outcome = importer(store, notFoundPage).import("37i9dQZF1DXcBWIGoYBM5M")
        assertEquals(SpotifyImporter.Outcome.NotPublic, outcome)
        assertTrue(store.playlists.value.isEmpty())
    }

    @Test
    fun preexistingPlaylistsSurviveAnImportUntouched() = runBlocking {
        // An upgrading user's real file, in the shipped format:
        // one playlist of their own that the import must not touch.
        val file = tempFile("playlists.json")
        file.writeText(
            """{"playlists":[{"id":"mine-1","name":"My own mix","createdAtEpochMs":1000,""" +
                """"tracks":[{"videoId":"keep1","title":"Keep Me","artists":["Me"],""" +
                """"artistBrowseId":null,"album":null,"albumBrowseId":null,""" +
                """"durationSeconds":60,"thumbnailUrl":"https://img/keep1.jpg",""" +
                """"heroThumbnailUrl":null}]}]}""",
        )
        val store = LocalPlaylistStore(file)
        val outcome = importer(store, page).import("37i9dQZF1DXcBWIGoYBM5M")
        assertTrue(outcome is SpotifyImporter.Outcome.Done)
        await("both playlists present") { store.playlists.value.size == 2 }
        val mine = store.playlists.value.first { it.id == "mine-1" }
        assertEquals("My own mix", mine.name)
        assertEquals(listOf("keep1"), mine.tracks.map { it.videoId })
        // And the file on disk still decodes to both playlists.
        val reread = LocalPlaylistStore(file)
        await("reread sees both") { reread.playlists.value.size == 2 }
    }
}
