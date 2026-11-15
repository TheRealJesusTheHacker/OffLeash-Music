package dev.cyberdogs.offleash.data

import dev.cyberdogs.offleash.core.model.Track
import dev.cyberdogs.offleash.core.spotify.SpotifyEmbedResult
import dev.cyberdogs.offleash.core.spotify.SpotifyPlaylistReader
import dev.cyberdogs.offleash.core.spotify.SpotifyTrackEntry
import dev.cyberdogs.offleash.core.spotify.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * The Spotify playlist import engine (0.10.0).
 *
 * Reads a public playlist's embed listing (anonymous — no
 * account, no sign-in, no token anywhere in this feature), finds
 * each song on YouTube Music through the app's existing search,
 * keeps only confident matches ([TrackMatcher]), and lands them
 * in a local playlist named after the Spotify one. Playback is
 * then OffLeash's ordinary YouTube Music playback — full songs,
 * ad-free — because the imported tracks are ordinary [Track]s.
 *
 * Honesty rules, matching the rest of the app:
 *  - a song with no confident match is reported by name in
 *    [Report.unmatched], never silently replaced by a guess;
 *  - a listing that hit Spotify's public ceiling says so
 *    ([Report.hitEmbedCeiling]) instead of presenting the first
 *    100 songs as the whole playlist;
 *  - re-importing lands through [LocalPlaylistStore.importTracks],
 *    so "already had N" is the store's own count.
 *
 * Cancellation is cooperative: cancelling the calling coroutine
 * stops the matching loop between songs, and nothing is landed —
 * a stopped import leaves no half-filled playlist behind.
 */
class SpotifyImporter(
    private val reader: SpotifyPlaylistReader,
    private val searchSongs: (String) -> List<Track>,
    private val store: LocalPlaylistStore,
) {

    /** The import's own end states; failures are values, not exceptions. */
    sealed interface Outcome {
        data class Done(val report: Report) : Outcome

        /** The playlist is private, deleted, or the id names nothing. */
        data object NotPublic : Outcome

        /** Spotify's page arrived in a shape this build doesn't understand. */
        data class Unreadable(val detail: String) : Outcome
    }

    data class Report(
        val playlistId: String,
        val playlistName: String,
        /** Songs the public listing carried. */
        val tracksRead: Int,
        /** True when the listing stopped at Spotify's public ceiling. */
        val hitEmbedCeiling: Boolean,
        /** Songs newly added to the local playlist. */
        val importedCount: Int,
        /** Matched songs the local playlist already contained. */
        val alreadyHadCount: Int,
        /** Songs with no confident YouTube Music match, in playlist order. */
        val unmatched: List<SpotifyTrackEntry>,
    )

    /**
     * Import the playlist [playlistId]. [onProgress] is called on
     * the matching loop with (songs checked, songs listed) so the
     * screen can show "n of m"; it runs on the IO dispatcher.
     *
     * Throws only the app's named network failure (from the
     * reader) and [kotlinx.coroutines.CancellationException].
     */
    suspend fun import(
        playlistId: String,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Outcome = withContext(Dispatchers.IO) {
        val listing = when (val result = reader.read(playlistId)) {
            is SpotifyEmbedResult.Found -> result.listing
            SpotifyEmbedResult.NotPublic -> return@withContext Outcome.NotPublic
            is SpotifyEmbedResult.Unreadable -> return@withContext Outcome.Unreadable(result.detail)
        }
        val matched = ArrayList<Track>(listing.tracks.size)
        val unmatched = ArrayList<SpotifyTrackEntry>()
        listing.tracks.forEachIndexed { index, entry ->
            currentCoroutineContext().ensureActive()
            val best = TrackMatcher.bestMatch(entry, searchSongs(searchQuery(entry)))
            if (best != null) {
                matched += best
            } else {
                unmatched += entry
            }
            onProgress(index + 1, listing.tracks.size)
        }
        val landing = store.importTracks(listing.name, matched)
        Outcome.Done(
            Report(
                playlistId = landing.playlist.id,
                playlistName = listing.name,
                tracksRead = listing.tracks.size,
                hitEmbedCeiling = listing.hitEmbedCeiling,
                importedCount = landing.addedCount,
                alreadyHadCount = landing.alreadyHadCount,
                unmatched = unmatched,
            ),
        )
    }

    private companion object {
        /**
         * The search the matcher scores: the song's title plus its
         * first artist — the shape YouTube Music's own search
         * answers best for a known song.
         */
        fun searchQuery(entry: SpotifyTrackEntry): String =
            listOf(entry.title, entry.artists.firstOrNull())
                .filterNot { it.isNullOrBlank() }
                .joinToString(" ")
    }
}
