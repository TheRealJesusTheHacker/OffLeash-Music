package dev.cyberdogs.offleash.core.spotify

import dev.cyberdogs.offleash.core.api.HttpTransport
import dev.cyberdogs.offleash.core.error.NetworkFailure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URLEncoder

/** One track as Spotify's public listing states it: title, artists, length. */
data class SpotifyTrackEntry(
    val title: String,
    val artists: List<String>,
    val durationSeconds: Int,
)

/**
 * A public playlist as read from Spotify's public listings.
 *
 * Two anonymous channels feed it (0.10.1; see
 * [SpotifyPlaylistReader]): the embed page, whose track list is
 * capped at exactly [SpotifyEmbedParser.EMBED_TRACK_CEILING]
 * entries no matter the playlist's real size, and — for
 * playlists at that ceiling — the partner GraphQL the embed
 * player itself pages through, which serves the full contents
 * 100 items at a time against a reported [totalCount].
 *
 * [complete] is the honest-limit flag: it is true only when the
 * listing provably covers the whole playlist (the embed carried
 * fewer than the ceiling, or the paged reads reached
 * [totalCount]). When the full-contents channel dies
 * mid-playlist, the listing carries what was read plus the known
 * total with complete = false, and the import report says both
 * numbers out loud — nothing is ever silently truncated and
 * presented as whole.
 *
 * [totalCount] counts ALL of the playlist's items (tracks and
 * any non-track items) as Spotify reports them; it is null when
 * only the embed page answered (the embed carries no total).
 * Completeness counts raw items read against that total: a
 * playlist holding podcast episodes or local files reads those
 * items too — they count toward the total but never become
 * [tracks] entries (only real tracks import).
 */
data class SpotifyPlaylistListing(
    val name: String,
    val tracks: List<SpotifyTrackEntry>,
    val totalCount: Int?,
    val complete: Boolean,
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
 *
 * The listing this parser produces is the EMBED listing: complete
 * when it carries fewer than [EMBED_TRACK_CEILING] tracks (the
 * page embeds everything a small playlist has), knowingly partial
 * at the ceiling — [SpotifyPlaylistReader] completes it.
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
                totalCount = null,
                complete = tracks.size < EMBED_TRACK_CEILING,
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
 * Parses one `fetchPlaylistContents` page from Spotify's partner
 * GraphQL (`api-partner.spotify.com/pathfinder/v1/query`). Pure
 * and total, mirroring [SpotifyEmbedParser].
 *
 * The page's items are `content.items[]`; each wraps its payload
 * at `itemV2.data`, whose `__typename` discriminates: only
 * `"Track"` items become entries. `content.totalCount` is the
 * playlist's full item count — the pagination driver.
 */
object SpotifyPlaylistContentsParser {

    /** One parsed page: raw items read, the playlist total, the track entries. */
    data class Page(
        val itemsRead: Int,
        val totalCount: Int?,
        val tracks: List<SpotifyTrackEntry>,
    )

    sealed interface Result {
        data class Ok(val page: Page) : Result

        /** The playlist id names nothing (GraphQL `NotFound` type). */
        data object NotFound : Result

        /** The query itself was refused — e.g. a rotated persisted-query hash. */
        data class QueryRefused(val detail: String) : Result

        /** The response arrived in a shape this build doesn't understand. */
        data class Unreadable(val detail: String) : Result
    }

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(body: String): Result {
        val root = try {
            json.parseToJsonElement(body).jsonObject
        } catch (t: Throwable) {
            return Result.Unreadable("GraphQL page did not parse: ${t.message}")
        }
        // GraphQL refusals arrive as HTTP 200 with an errors array
        // and no data — PersistedQueryNotFound when Spotify
        // redeploys and the pinned query hash rotates. Named, so
        // the reader degrades honestly instead of misreading it.
        val errors = root["errors"] as? JsonArray
        if (errors != null && errors.isNotEmpty()) {
            val message = (errors.firstOrNull() as? JsonObject)
                ?.get("message")?.jsonPrimitive?.contentOrNull ?: "unknown GraphQL error"
            return Result.QueryRefused(message)
        }
        val playlist = (root["data"] as? JsonObject)?.get("playlistV2") as? JsonObject
            ?: return Result.Unreadable("GraphQL page carried no playlistV2")
        if (playlist["__typename"]?.jsonPrimitive?.contentOrNull == "NotFound") {
            return Result.NotFound
        }
        val content = playlist["content"] as? JsonObject
            ?: return Result.Unreadable("GraphQL playlist carried no content")
        val items = content["items"] as? JsonArray
            ?: return Result.Unreadable("GraphQL content carried no items")
        val totalCount = content["totalCount"]?.jsonPrimitive?.intOrNull
        val tracks = items.mapNotNull { element -> parseContentTrack(element) }
        return Result.Ok(Page(itemsRead = items.size, totalCount = totalCount, tracks = tracks))
    }

    private fun parseContentTrack(element: JsonElement): SpotifyTrackEntry? {
        val data = ((element as? JsonObject)?.get("itemV2") as? JsonObject)
            ?.get("data") as? JsonObject ?: return null
        if (data["__typename"]?.jsonPrimitive?.contentOrNull != "Track") return null
        val title = data["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return null
        val artistItems = (data["artists"] as? JsonObject)?.get("items") as? JsonArray
        val artists = artistItems?.mapNotNull { item ->
            ((item as? JsonObject)?.get("profile") as? JsonObject)
                ?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        } ?: emptyList()
        val durationMs = (data["trackDuration"] as? JsonObject)
            ?.get("totalMilliseconds")?.jsonPrimitive?.longOrNull
        return SpotifyTrackEntry(
            title = title,
            artists = artists,
            durationSeconds = (((durationMs ?: 0L) + 500) / 1000).toInt(),
        )
    }

    /** The anonymous access token out of the embed token endpoint's answer. */
    fun parseAccessToken(body: String): String? {
        val root = try {
            json.parseToJsonElement(body).jsonObject
        } catch (t: Throwable) {
            return null
        }
        return root["accessToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }
}

/**
 * Reads one public playlist through its public listings, over the
 * app's plain HTTP transport. No account or sign-in exists
 * anywhere in this feature (the absence pins in the test suite
 * hold that line); the only token involved is the embed runtime's
 * own ANONYMOUS access token — it names no user, is fetched per
 * import from Spotify's embed token endpoint, and is never
 * stored.
 *
 * The embed read runs first: it supplies the name, detects
 * private/deleted playlists, and completes small playlists on its
 * own. A listing that stops at the embed ceiling is completed
 * through the partner GraphQL the embed player itself pages
 * through (`fetchPlaylistContents`, offset/limit, total-count
 * driven — proven live 2026-11-15 against a 1,000-track
 * playlist: totalCount 1000, ten full pages, offset 1000 returns
 * none). Any failure of that channel returns the embed listing
 * as-is — partial and flagged incomplete — never an error the
 * embed read didn't already earn.
 *
 * Transport failures on the embed read throw [NetworkFailure],
 * the app's named network failure, so the import screen reports
 * a connection problem as one. HTTP 404 maps to
 * [SpotifyEmbedResult.NotPublic]; any other non-200 is
 * [SpotifyEmbedResult.Unreadable].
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
        val embedResult = when {
            response.status == 404 -> SpotifyEmbedResult.NotPublic
            response.status != 200 ->
                SpotifyEmbedResult.Unreadable("Spotify answered HTTP ${response.status}")
            else -> SpotifyEmbedParser.parse(response.body)
        }
        if (embedResult !is SpotifyEmbedResult.Found) return embedResult
        val listing = embedResult.listing
        if (listing.tracks.size < SpotifyEmbedParser.EMBED_TRACK_CEILING) return embedResult
        // At the ceiling the embed listing is knowingly partial:
        // complete it through the full-contents channel. Failure
        // degrades to the embed listing (flagged incomplete),
        // never to an error — the first 100 are real either way.
        val completed = completeViaContentsChannel(playlistId, listing) ?: return embedResult
        return SpotifyEmbedResult.Found(completed)
    }

    /**
     * Page the playlist's full contents through the partner
     * GraphQL. Returns the completed (or honestly partial)
     * listing, or null when the channel produced nothing usable
     * and the caller should keep the embed listing.
     *
     * Loop contract: pages of [CONTENTS_PAGE_SIZE] starting at
     * offset 0; stop when the raw items read reach the reported
     * total, when a page comes back empty or short, or when a
     * page fails. A failure AFTER at least one good page keeps
     * what was read (complete = false, total attached); a
     * failure before any page returns null.
     */
    private fun completeViaContentsChannel(
        playlistId: String,
        embedListing: SpotifyPlaylistListing,
    ): SpotifyPlaylistListing? {
        val token = fetchAnonymousToken(playlistId) ?: return null
        val tracks = mutableListOf<SpotifyTrackEntry>()
        var itemsRead = 0
        var totalCount: Int? = null
        var offset = 0
        while (true) {
            val page = fetchContentsPage(playlistId, token, offset) ?: break
            if (page.itemsRead == 0) break
            tracks += page.tracks
            itemsRead += page.itemsRead
            if (page.totalCount != null) totalCount = page.totalCount
            val total = totalCount
            if (total != null && itemsRead >= total) break
            if (page.itemsRead < CONTENTS_PAGE_SIZE) break
            offset += page.itemsRead
        }
        if (itemsRead == 0) return null
        val total = totalCount
        return SpotifyPlaylistListing(
            name = embedListing.name,
            tracks = tracks,
            totalCount = total,
            complete = total != null && itemsRead >= total,
        )
    }

    /**
     * One contents page, or null on ANY failure (transport,
     * status, refusal, shape): the caller's degradation contract
     * treats every channel failure the same — keep what's read.
     * (A NotFound here contradicts the embed read that just
     * succeeded; a QueryRefused means the pinned hash rotated;
     * both degrade identically.)
     */
    private fun fetchContentsPage(
        playlistId: String,
        token: String,
        offset: Int,
    ): SpotifyPlaylistContentsParser.Page? {
        val variables = "{\"uri\":\"spotify:playlist:$playlistId\"," +
            "\"offset\":$offset,\"limit\":$CONTENTS_PAGE_SIZE}"
        val extensions = "{\"persistedQuery\":{\"version\":1," +
            "\"sha256Hash\":\"$CONTENTS_QUERY_HASH\"}}"
        val url = "https://api-partner.spotify.com/pathfinder/v1/query" +
            "?operationName=fetchPlaylistContents" +
            "&variables=" + URLEncoder.encode(variables, "UTF-8") +
            "&extensions=" + URLEncoder.encode(extensions, "UTF-8")
        val response = try {
            transport.get(
                url,
                mapOf(
                    "Authorization" to "Bearer $token",
                    "User-Agent" to EMBED_USER_AGENT,
                    "Accept" to "application/json",
                    "Referer" to "https://open.spotify.com/",
                    "Origin" to "https://open.spotify.com",
                ),
            )
        } catch (t: Throwable) {
            return null
        }
        if (response.status != 200) return null
        return when (val result = SpotifyPlaylistContentsParser.parse(response.body)) {
            is SpotifyPlaylistContentsParser.Result.Ok -> result.page
            else -> null
        }
    }

    /**
     * The embed runtime's anonymous access token (names no user,
     * expires within the hour, fetched per import, never
     * stored), or null when the endpoint doesn't answer one.
     */
    private fun fetchAnonymousToken(playlistId: String): String? {
        val response = try {
            transport.get(
                TOKEN_URL,
                mapOf(
                    "User-Agent" to EMBED_USER_AGENT,
                    "Referer" to SpotifyLink.embedUrl(playlistId),
                ),
            )
        } catch (t: Throwable) {
            return null
        }
        if (response.status != 200) return null
        return SpotifyPlaylistContentsParser.parseAccessToken(response.body)
    }

    companion object {
        /** The embed page serves its data to ordinary mobile browsers; the app asks as one. */
        const val EMBED_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"

        /** The embed runtime's anonymous-token endpoint. */
        const val TOKEN_URL: String = "https://open.spotify.com/embed/api/token"

        /** Page size for the contents channel — the server's own cap per page (measured live). */
        const val CONTENTS_PAGE_SIZE: Int = 100

        /**
         * Persisted-query hash for `fetchPlaylistContents`, read
         * out of Spotify's own web-player bundle on 2026-11-15
         * (the same operation name and hash serve the web
         * player's playlist view). Spotify rotates it when they
         * redeploy their player; on rotation the channel answers
         * PersistedQueryNotFound and the reader degrades to the
         * embed listing, flagged incomplete — the hash is a cache
         * key for a public query, not a credential.
         */
        const val CONTENTS_QUERY_HASH: String =
            "21ea11a6ac75a5f3e01fd365d29c18e0a4a8b7dc09f89bbb5d73910190c6acaf"
    }
}
