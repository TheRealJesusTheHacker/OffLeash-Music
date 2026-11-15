package dev.cyberdogs.offleash.core.spotify

import dev.cyberdogs.offleash.core.api.HttpTransport
import dev.cyberdogs.offleash.core.error.NetworkFailure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One track as Spotify's public listing states it: title, artists, length. */
data class SpotifyTrackEntry(
    val title: String,
    val artists: List<String>,
    val durationSeconds: Int,
)

/**
 * A public playlist as read from its embed listing.
 *
 * [hitEmbedCeiling] is the honest-limit flag: Spotify's public
 * embed serves at most [SpotifyEmbedParser.EMBED_TRACK_CEILING]
 * tracks of a playlist (proven against live playlists of ~200 and
 * ~1,000 tracks on 2026-11-15 — both returned exactly 100). The
 * embed carries no total-count field, so a listing that returns
 * the ceiling number is reported as "the first 100 — the playlist
 * may hold more that Spotify doesn't show publicly", never as a
 * complete read with a made-up total.
 */
data class SpotifyPlaylistListing(
    val name: String,
    val tracks: List<SpotifyTrackEntry>,
    val hitEmbedCeiling: Boolean,
)

/** The three honest outcomes of reading a playlist's public listing. */
sealed interface SpotifyEmbedResult {
    data class Found(val listing: SpotifyPlaylistListing) : SpotifyEmbedResult

    /** The playlist is private, deleted, or the id names nothing. */
    data object NotPublic : SpotifyEmbedResult

    /** The page arrived but in a shape this build doesn't understand. */
    data class Unreadable(val detail: String) : SpotifyEmbedResult
}

/**
 * Parses the server-rendered embed page of a public playlist
 * (`https://open.spotify.com/embed/playlist/<id>`). The page embeds
 * its data as a `__NEXT_DATA__` JSON script: `props.pageProps.state
 * .data.entity` carries the playlist `name` and a `trackList` whose
 * entries carry `title`, a comma-separated `subtitle` of artists,
 * and `duration` in milliseconds. A private or nonexistent playlist
 * answers the same URL with a page whose pageProps carry
 * `status: 404` and no `state` at all — that shape, and only that
 * shape, maps to [SpotifyEmbedResult.NotPublic].
 */
object SpotifyEmbedParser {

    /**
     * The most tracks Spotify's public embed will list for one
     * playlist. Proven live 2026-11-15: playlists of ~200 and
     * ~1,000 tracks both returned exactly 100 entries, while a
     * 50-track playlist returned all 50.
     */
    const val EMBED_TRACK_CEILING: Int = 100

    private val json = Json { ignoreUnknownKeys = true }

    private val NEXT_DATA_PATTERN = Regex(
        "<script id=\"__NEXT_DATA__\" type=\"application/json\">(.*?)</script>",
        RegexOption.DOT_MATCHES_ALL,
    )

    fun parse(html: String): SpotifyEmbedResult {
        val match = NEXT_DATA_PATTERN.find(html)
            ?: return SpotifyEmbedResult.Unreadable("no embedded playlist data in the page")
        val root = try {
            json.parseToJsonElement(match.groupValues[1]).jsonObject
        } catch (e: Exception) {
            return SpotifyEmbedResult.Unreadable("embedded playlist data did not parse")
        }
        val pageProps = (root["props"] as? JsonObject)?.get("pageProps") as? JsonObject
            ?: return SpotifyEmbedResult.Unreadable("page carried no page properties")
        // The not-public shape: a status and no state. Checked
        // before anything else so a private playlist can never be
        // misread as an empty or broken one.
        val state = pageProps["state"] as? JsonObject
        if (state == null) {
            val status = pageProps["status"]?.jsonPrimitive?.intOrNull
            return if (status == 404) {
                SpotifyEmbedResult.NotPublic
            } else {
                SpotifyEmbedResult.Unreadable("page carried no playlist state")
            }
        }
        val entity = ((state["data"] as? JsonObject)?.get("entity")) as? JsonObject
            ?: return SpotifyEmbedResult.Unreadable("page carried no playlist entity")
        val name = entity["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return SpotifyEmbedResult.Unreadable("playlist carried no name")
        val trackList = entity["trackList"] as? JsonArray
            ?: return SpotifyEmbedResult.Unreadable("playlist carried no track list")
        val tracks = trackList.mapNotNull { element -> parseTrack(element as? JsonObject) }
        return SpotifyEmbedResult.Found(
            SpotifyPlaylistListing(
                name = name,
                tracks = tracks,
                hitEmbedCeiling = tracks.size >= EMBED_TRACK_CEILING,
            ),
        )
    }

    private fun parseTrack(obj: JsonObject?): SpotifyTrackEntry? {
        if (obj == null) return null
        val title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return null
        // Artists arrive as one subtitle string, comma-separated
        // with non-breaking spaces after the commas; both are
        // normalized away so the matcher compares clean names.
        val artists = obj["subtitle"]?.jsonPrimitive?.contentOrNull
            ?.replace('\u00A0', ' ')
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        val durationMs = obj["duration"]?.jsonPrimitive?.intOrNull ?: 0
        return SpotifyTrackEntry(
            title = title,
            artists = artists,
            durationSeconds = (durationMs + 500) / 1000,
        )
    }
}

/**
 * Reads one public playlist through its embed listing, over the
 * app's plain HTTP transport — an anonymous GET of a public page.
 * No account, sign-in, or credential of any kind exists anywhere
 * in this feature (the absence pins in the test suite hold that
 * line).
 *
 * Transport failures throw [NetworkFailure], the app's named
 * network failure, so the import screen reports a connection
 * problem as one. HTTP 404 maps to [SpotifyEmbedResult.NotPublic];
 * any other non-200 is [SpotifyEmbedResult.Unreadable].
 */
class SpotifyPlaylistReader(private val transport: HttpTransport) {

    fun read(playlistId: String): SpotifyEmbedResult {
        val response = try {
            transport.get(
                SpotifyLink.embedUrl(playlistId),
                mapOf("User-Agent" to EMBED_USER_AGENT),
            )
        } catch (e: Exception) {
            throw NetworkFailure(e.message)
        }
        return when {
            response.status == 404 -> SpotifyEmbedResult.NotPublic
            response.status != 200 ->
                SpotifyEmbedResult.Unreadable("Spotify answered HTTP ${response.status}")
            else -> SpotifyEmbedParser.parse(response.body)
        }
    }

    private companion object {
        /** The embed page serves its data to ordinary mobile browsers; the app asks as one. */
        const val EMBED_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
    }
}
