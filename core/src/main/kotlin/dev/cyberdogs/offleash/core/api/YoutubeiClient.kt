package dev.cyberdogs.offleash.core.api

import dev.cyberdogs.offleash.core.auth.AuthSession
import dev.cyberdogs.offleash.core.auth.GoogleOAuth
import dev.cyberdogs.offleash.core.auth.IdentityLookup
import dev.cyberdogs.offleash.core.auth.SessionValidation
import dev.cyberdogs.offleash.core.error.ContextRejected
import dev.cyberdogs.offleash.core.error.NetworkFailure
import dev.cyberdogs.offleash.core.error.OffleashException
import dev.cyberdogs.offleash.core.error.ParseFailure
import dev.cyberdogs.offleash.core.error.PlayerRefused
import dev.cyberdogs.offleash.core.error.isAuthRefusal
import dev.cyberdogs.offleash.core.model.AccountIdentity
import dev.cyberdogs.offleash.core.model.AlbumPage
import dev.cyberdogs.offleash.core.model.ArtistPage
import dev.cyberdogs.offleash.core.model.FeedItem
import dev.cyberdogs.offleash.core.model.HomeChip
import dev.cyberdogs.offleash.core.model.HomeFeed
import dev.cyberdogs.offleash.core.model.LyricsLine
import dev.cyberdogs.offleash.core.model.LyricsResult
import dev.cyberdogs.offleash.core.model.MoodCategory
import dev.cyberdogs.offleash.core.model.PlaylistPage
import dev.cyberdogs.offleash.core.model.PlaylistSummary
import dev.cyberdogs.offleash.core.model.SearchFilter
import dev.cyberdogs.offleash.core.model.SearchResults
import dev.cyberdogs.offleash.core.model.Section
import dev.cyberdogs.offleash.core.model.StreamInfo
import dev.cyberdogs.offleash.core.model.Track
import dev.cyberdogs.offleash.core.model.TrackContinuation
import dev.cyberdogs.offleash.core.parse.YoutubeiParsers
import dev.cyberdogs.offleash.core.parse.asArr
import dev.cyberdogs.offleash.core.parse.asObj
import dev.cyberdogs.offleash.core.parse.arr
import dev.cyberdogs.offleash.core.parse.findAll
import dev.cyberdogs.offleash.core.parse.findFirst
import dev.cyberdogs.offleash.core.parse.int
import dev.cyberdogs.offleash.core.parse.largestThumbnailUrl
import dev.cyberdogs.offleash.core.parse.obj
import dev.cyberdogs.offleash.core.parse.str
import dev.cyberdogs.offleash.core.parse.textOf
import dev.cyberdogs.offleash.core.playback.QualityPreference
import dev.cyberdogs.offleash.core.playback.StreamResolver
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Synchronous youtubei client (SPEC §3). Blocking by design — callers in
 * the app run it on an IO dispatcher; tests drive it with a fixture
 * transport. Browse/search/next run on the WEB_REMIX context; the player
 * runs on the iOS context (SPEC §1).
 *
 * Phase 2 adds the account road: calls that take an optional
 * [AuthSession] send its Cookie/Authorization headers and visitor data
 * when one is given, and behave exactly as Phase 1 when it is null.
 *
 * Every failure surfaces as a named [OffleashException] (SPEC §6):
 * transport exceptions and HTTP 5xx as [NetworkFailure], HTTP 4xx with
 * the server's own message as [ContextRejected], and bodies that aren't
 * recognizable JSON as [ParseFailure]. The account-identity calls are
 * the exception: they report outcomes as [IdentityLookup] /
 * [SessionValidation] values instead of throwing, because "signed out"
 * and "offline" are states the app must tell apart, not errors.
 */
class YoutubeiClient(
    private val transport: HttpTransport,
    /**
     * Optional sink for signed-in browse attempt outcomes (0.8.2):
     * one line per cascade attempt — surface, client config, and the
     * outcome class (ok / refused with HTTP status + Google's status
     * and reason / failed with the failure class). Lines carry no
     * tokens, no URLs, and no server message text — statuses and
     * class names only — so the app can route them straight into its
     * owner-visible diagnostics trail. Never throws into the client:
     * hook failures are swallowed at the call site.
     */
    private val browseAttemptLog: ((String) -> Unit)? = null,
    /**
     * Supplies the session visitor data for the OAuth road (0.8.4
     * browse hunt). Visitor data is anonymous material — the same
     * value [fetchVisitorData] reads from the `visitor_id`
     * endpoint with no auth
     * — but real signed-in clients bind it into every authenticated
     * request (`context.visitorData` + the `X-Goog-Visitor-Id`
     * header), and the OAuth road shipped without it: the cookie
     * road injected the session's visitor data into every body,
     * the token road never carried any. The owner's 0.8.3 device
     * run refused EVERY signed-in browse with HTTP 400
     * INVALID_ARGUMENT / badRequest under both client contexts
     * while the identical envelope answered 200 anonymously and
     * 401 with a garbage Bearer — a post-auth request-shape
     * verdict, not an auth verdict. The provider is supplied (and
     * cached) by the app layer; null means visitor legs are
     * skipped and the cascade is exactly the 0.8.2 one. A throwing
     * provider reads as absent: diagnostics' passenger rules apply
     * to it too.
     */
    private val visitorDataProvider: (() -> String?)? = null,
) {

    fun home(auth: AuthSession? = null): List<Section> =
        browseSections("FEmusic_home", auth = auth)

    /**
     * The home feed with its header chips (Lane H): one browse of
     * `FEmusic_home` parsed for both the titled sections and the
     * `chipCloudRenderer` chips the sections-only parse drops.
     * With no [chip] this is the plain home browse; with one, it is
     * the chip's own re-browse (its browseId + params, the exact
     * request the response's chip endpoint describes).
     */
    fun homeFeed(auth: AuthSession? = null, chip: HomeChip? = null): HomeFeed {
        val root = postJson(
            "browse", YoutubeiContexts.WEB_REMIX,
            browseBody(chip?.browseId ?: "FEmusic_home", chip?.params, auth), auth,
        )
        return YoutubeiParsers.parseHome(root)
    }

    fun charts(): List<Section> = browseSections("FEmusic_charts")

    fun moods(): List<MoodCategory> {
        val root = postJson("browse", YoutubeiContexts.WEB_REMIX, browseBody("FEmusic_moods_and_genres"))
        return YoutubeiParsers.parseMoods(root)
    }

    fun moodPlaylists(category: MoodCategory): List<Section> =
        browseSections(category.browseId, category.params)

    fun search(query: String, filter: SearchFilter = SearchFilters.ALL): SearchResults {
        val body = buildJsonObject {
            put("context", YoutubeiContexts.WEB_REMIX.toJson())
            put("query", query)
            filter.params?.let { put("params", it) }
        }
        val root = postJson("search", YoutubeiContexts.WEB_REMIX, body)
        val parsed = YoutubeiParsers.parseSearch(root)
        // The response publishes its own chips; when it doesn't, fall back
        // to the pinned set so the UI always has the filters.
        val filters = if (parsed.filters.isEmpty()) {
            SearchFilters.ALL_FILTERS
        } else {
            listOf(SearchFilters.ALL) + parsed.filters.filter { it.label != SearchFilters.ALL.label }
        }
        return SearchResults(
            sections = parsed.sections,
            filters = filters,
            continuation = parsed.continuation,
        )
    }

    /**
     * The next page of a playlist (or of Liked Songs, whose pages are
     * playlist pages): a browse POST carrying only the continuation
     * token the previous page offered. The response's own offered
     * token comes back on the result; callers terminate via
     * [dev.cyberdogs.offleash.core.model.ContinuationTracker], which
     * also ends paging when a misbehaving server repeats a token.
     */
    fun playlistContinuation(
        continuation: String,
        auth: AuthSession? = null,
    ): TrackContinuation {
        val body = buildJsonObject {
            put("context", contextJsonWithVisitor(YoutubeiContexts.WEB_REMIX.toJson(), auth))
            put("continuation", continuation)
        }
        val root = postJson("browse", YoutubeiContexts.WEB_REMIX, body, auth)
        return YoutubeiParsers.parsePlaylistContinuation(root)
    }

    /** The next page of search results for [continuation]. */
    fun searchContinuation(continuation: String): SearchResults {
        val body = buildJsonObject {
            put("context", YoutubeiContexts.WEB_REMIX.toJson())
            put("continuation", continuation)
        }
        val root = postJson("search", YoutubeiContexts.WEB_REMIX, body)
        val parsed = YoutubeiParsers.parseSearch(root)
        val filters = if (parsed.filters.isEmpty()) {
            SearchFilters.ALL_FILTERS
        } else {
            listOf(SearchFilters.ALL) + parsed.filters.filter { it.label != SearchFilters.ALL.label }
        }
        return SearchResults(
            sections = parsed.sections,
            filters = filters,
            continuation = parsed.continuation,
        )
    }

    fun album(browseId: String): AlbumPage {
        val root = postJson("browse", YoutubeiContexts.WEB_REMIX, browseBody(browseId))
        return YoutubeiParsers.parseAlbum(root, browseId)
    }

    fun artist(browseId: String): ArtistPage {
        val root = postJson("browse", YoutubeiContexts.WEB_REMIX, browseBody(browseId))
        return YoutubeiParsers.parseArtist(root)
    }

    fun playlist(browseId: String, params: String? = null, auth: AuthSession? = null): PlaylistPage {
        val root = postJson(
            "browse", YoutubeiContexts.WEB_REMIX, browseBody(browseId, params, auth), auth,
        )
        return YoutubeiParsers.parsePlaylist(root, browseId)
    }

    /** The signed-in Liked Songs playlist (browse id `VLLM`, the "LM" list). */
    fun likedSongs(auth: AuthSession): PlaylistPage = playlist("VLLM", auth = auth)

    /** The signed-in library's playlists, in shelf order. */
    fun libraryPlaylists(auth: AuthSession): List<PlaylistSummary> =
        browseSections("FEmusic_liked_playlists", auth = auth)
            .flatMap { it.items }
            .filterIsInstance<FeedItem.OfPlaylist>()
            .map { it.playlist }

    /** Radio mix for a track: `next` on `RDAMVM<videoId>`, seed excluded. */
    fun related(videoId: String): List<Track> {
        val body = buildJsonObject {
            put("context", YoutubeiContexts.WEB_REMIX.toJson())
            put("videoId", videoId)
            put("playlistId", "RDAMVM$videoId")
            put("isAudioOnly", true)
        }
        val root = postJson("next", YoutubeiContexts.WEB_REMIX, body)
        return YoutubeiParsers.parseNextTracks(root).filter { it.videoId != videoId }
    }

    fun streamInfo(
        videoId: String,
        context: YoutubeiContext = YoutubeiContexts.IOS,
        quality: QualityPreference = QualityPreference.HIGH,
    ): StreamInfo {
        val body = buildJsonObject {
            put("context", context.toJson())
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        if (!context.needsVisitorId) {
            val raw = postRaw("player", context, body)
            return StreamResolver.resolve(raw, quality)
        }
        // Visitor-gated contexts (VISIONOS, 0.10.1): the player
        // request must carry an anonymous visitor id as the
        // X-Goog-Visitor-Id header or the context refuses
        // LOGIN_REQUIRED. The id is anonymous material from
        // [fetchVisitorData] (or the app-supplied provider),
        // cached on this client. A login refusal with a cached
        // id earns exactly one refresh + retry — a stale id must
        // not silently demote every track to the fallback
        // contexts — and a second refusal propagates as the
        // refusal it is, so the resolver's cascade moves on.
        var visitorData = anonymousVisitorData()
        var refreshed = false
        while (true) {
            val headers = if (visitorData != null) {
                mapOf("X-Goog-Visitor-Id" to visitorData)
            } else {
                emptyMap()
            }
            try {
                val raw = postRaw("player", context, body, null, headers)
                return StreamResolver.resolve(raw, quality)
            } catch (e: PlayerRefused) {
                if (!refreshed && e.isAuthRefusal()) {
                    refreshed = true
                    visitorData = refreshAnonymousVisitorData()
                    continue
                }
                throw e
            }
        }
    }

    /** Lock for [cachedAnonymousVisitorData]; fetches are idempotent, this only avoids duplicate work. */
    private val visitorCacheLock = Any()

    /** The cached anonymous visitor id for visitor-gated contexts; null until first fetched. */
    @Volatile
    private var cachedAnonymousVisitorData: String? = null

    /**
     * The anonymous visitor id for a visitor-gated player
     * request: the app-supplied [visitorDataProvider] first (it
     * owns its own caching), then this client's cache, then a
     * fresh [fetchVisitorData]. Null when no source can produce
     * one — the request then goes out without the header and
     * the context's refusal drives the cascade, honestly.
     */
    private fun anonymousVisitorData(): String? {
        visitorDataProvider?.let { provider ->
            val supplied = try {
                provider()
            } catch (t: Throwable) {
                null
            }
            if (!supplied.isNullOrBlank()) return supplied
        }
        cachedAnonymousVisitorData?.let { return it }
        return refreshAnonymousVisitorData()
    }

    /** Fetch a fresh anonymous visitor id and cache it (a failed fetch caches nothing). */
    private fun refreshAnonymousVisitorData(): String? {
        val fresh = try {
            fetchVisitorData()
        } catch (t: Throwable) {
            null
        }
        if (!fresh.isNullOrBlank()) {
            synchronized(visitorCacheLock) { cachedAnonymousVisitorData = fresh }
            return fresh
        }
        return null
    }

    /**
     * The account road for playback: a player POST on the WEB_REMIX
     * context carrying the session (same body flags as the iOS call).
     * This is the road that can serve Premium-only formats.
     */
    fun streamInfoAuthed(
        videoId: String,
        auth: AuthSession,
        quality: QualityPreference = QualityPreference.HIGH,
    ): StreamInfo {
        val body = buildJsonObject {
            put("context", YoutubeiContexts.WEB_REMIX.toJson())
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        val raw = postRaw("player", YoutubeiContexts.WEB_REMIX, body, auth)
        return StreamResolver.resolve(raw, quality)
    }

    // ------------------------------------------------------------------
    // Account like (Wave 2)
    // ------------------------------------------------------------------

    /**
     * Likes ([liked] = true) or un-likes a track on the account, via
     * `like/like` / `like/removelike` on WEB_REMIX with the session.
     * Success is simply the call returning: HTTP failures map through
     * [postJson] to the named errors, as everywhere else in this client.
     */
    fun setLike(videoId: String, auth: AuthSession, liked: Boolean): Unit {
        val body = buildJsonObject {
            put("context", contextJsonWithVisitor(YoutubeiContexts.WEB_REMIX.toJson(), auth))
            putJsonObject("target") {
                put("videoId", videoId)
            }
        }
        postJson(
            if (liked) "like/like" else "like/removelike",
            YoutubeiContexts.WEB_REMIX,
            body,
            auth,
        )
    }

    /**
     * The session's current like state for a track, read from the
     * WEB_REMIX player response's `likeStatus` field (top level, or
     * under `videoDetails` when the response nests it there). An absent
     * or unrecognized value reads as null — unknown is an honest state,
     * and the UI shows neutral for it rather than guessing.
     */
    fun likeStatus(videoId: String, auth: AuthSession): LikeStatus? {
        val body = buildJsonObject {
            put("context", YoutubeiContexts.WEB_REMIX.toJson())
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        val root = postJson("player", YoutubeiContexts.WEB_REMIX, body, auth)
        val raw = root.str("likeStatus") ?: root.obj("videoDetails").str("likeStatus")
        return when (raw) {
            "LIKE" -> LikeStatus.LIKED
            "DISLIKE" -> LikeStatus.DISLIKED
            "INDIFFERENT" -> LikeStatus.INDIFFERENT
            else -> null
        }
    }

    // ------------------------------------------------------------------
    // Lyrics (Wave 2)
    // ------------------------------------------------------------------

    /**
     * YouTube's own lyrics for a track: a `next` call (WEB_REMIX, with
     * the session when one is given) carries a "Lyrics" tab whose browse
     * endpoint leads to the lyrics page, whose description shelf holds
     * the text. Every failure — no tab, an empty page, any named error
     * on the way — is [LyricsResult.Unavailable], never an exception:
     * lyrics failure must never break playback.
     */
    fun lyrics(videoId: String, auth: AuthSession? = null): LyricsResult {
        return try {
            val body = buildJsonObject {
                put("context", contextJsonWithVisitor(YoutubeiContexts.WEB_REMIX.toJson(), auth))
                put("videoId", videoId)
            }
            val nextRoot = postJson("next", YoutubeiContexts.WEB_REMIX, body, auth)
            val browseId = lyricsBrowseId(nextRoot)
                ?: return LyricsResult.Unavailable(NO_LYRICS_REASON)
            val browseRoot = postJson(
                "browse", YoutubeiContexts.WEB_REMIX, browseBody(browseId, null, auth), auth,
            )
            val shelf = findFirst(browseRoot, "musicDescriptionShelfRenderer").asObj()
            val text = shelf?.let { textOf(it.obj("description")) }
                ?.takeIf { it.isNotBlank() }
                ?: return LyricsResult.Unavailable(NO_LYRICS_REASON)
            val lines = text.lines()
                .map { it.trimEnd('\r') }
                .dropWhile { it.isBlank() }
                .dropLastWhile { it.isBlank() }
                .map { LyricsLine(it) }
            if (lines.isEmpty()) {
                LyricsResult.Unavailable(NO_LYRICS_REASON)
            } else {
                LyricsResult.Found(lines, source = "YouTube Music")
            }
        } catch (e: OffleashException) {
            // The plain fixed reason, NOT e.message (bug sweep
            // round 6): an OffleashException's message embeds the
            // server's own words (ContextRejected carries the raw
            // server message) or the transport's detail
            // (NetworkFailure carries the failing call's message,
            // which names hosts/addresses) — and this reason is
            // USER COPY, rendered verbatim by the player's lyrics
            // panel and then cached for the process. Raw server or
            // transport text never reaches a message the user reads
            // (the ErrorMessages rule); the generic catch below has
            // always used the fixed string, and this catch now
            // matches it.
            LyricsResult.Unavailable("Lyrics are unavailable for this track.")
        } catch (e: Exception) {
            // The documented contract is "never an exception": any
            // other failure on the way (a drifted shape the parsers
            // didn't model, a transport quirk) is Unavailable too.
            LyricsResult.Unavailable("Lyrics are unavailable for this track.")
        }
    }

    /**
     * Synced (timed) lyrics from LRCLIB, a public lyrics database. This
     * is NOT a YouTube call: it is made with no headers at all — no
     * session material ever leaves for a third party. Any failure
     * (transport, status, malformed body, no synced lyrics on file)
     * reads as null; this function never throws.
     */
    fun syncedLyrics(
        title: String,
        artist: String,
        durationSeconds: Int?,
    ): List<LyricsLine>? {
        val query = buildString {
            append("track_name=").append(urlEncode(title))
            append("&artist_name=").append(urlEncode(artist))
            durationSeconds?.let { append("&duration=").append(it) }
        }
        val response = try {
            transport.get("$LRCLIB_GET_URL?$query", emptyMap())
        } catch (e: Exception) {
            return null
        }
        if (response.status != 200) return null
        val root = try {
            Json.parseToJsonElement(response.body).asObj()
        } catch (e: Exception) {
            return null
        } catch (t: Throwable) {
            return null
        } ?: return null
        val synced = root.str("syncedLyrics")?.takeIf { it.isNotBlank() } ?: return null
        return parseLrc(synced).takeIf { it.isNotEmpty() }
    }

    /**
     * The browse id of the `next` response's "Lyrics" tab, walking
     * every `tabRenderer` in the tree (in the recorded response they
     * live under the watch-next tabbed renderer). A response without
     * the tab — or with a tab carrying no browse endpoint — yields
     * null, never a crash.
     */
    private fun lyricsBrowseId(nextRoot: JsonObject): String? {
        for (tabElement in findAll(nextRoot, "tabRenderer")) {
            val tab = tabElement.asObj() ?: continue
            if (tab.str("title")?.trim() != "Lyrics") continue
            return tab.obj("endpoint").obj("browseEndpoint").str("browseId")
                ?: tab.obj("navigationEndpoint").obj("browseEndpoint").str("browseId")
        }
        return null
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())

    /**
     * Parses LRC text (`[mm:ss.xx]line` per line; the fraction may be
     * centiseconds or milliseconds — it is read as a decimal fraction
     * of a second either way) into timed lines. Lines without a
     * timestamp (metadata tags, blanks) are skipped; a line carrying
     * several timestamps yields one entry per timestamp.
     *
     * An `[offset:±ms]` metadata tag shifts EVERY line by that many
     * milliseconds (the mainstream LRC convention: the tag's value is
     * added to each timestamp, so a positive offset makes the lines
     * land later). Until the bug sweep the tag was dropped like any
     * other metadata line, so an offset-carrying track's synced
     * lyrics drifted by exactly the tag value from start to finish.
     * A shifted start never goes below zero.
     */
    private fun parseLrc(syncedLyrics: String): List<LyricsLine> {
        val offsetMs = LRC_OFFSET_REGEX.find(syncedLyrics)
            ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val lines = mutableListOf<LyricsLine>()
        for (rawLine in syncedLyrics.lines()) {
            val stamps = LRC_TIMESTAMP_REGEX.findAll(rawLine).toList()
            if (stamps.isEmpty()) continue
            val text = LRC_TIMESTAMP_REGEX.replace(rawLine, "").trim()
            for (stamp in stamps) {
                val minutes = stamp.groupValues[1].toLongOrNull() ?: continue
                val seconds = stamp.groupValues[2].toLongOrNull() ?: continue
                val fraction = stamp.groupValues[3]
                val fractionMs = if (fraction.isEmpty()) {
                    0L
                } else {
                    fraction.take(3).padEnd(3, '0').toLong()
                }
                // Checked arithmetic (round 2): the minute field is
                // unbounded digits, and the plain Long math wrapped
                // silently for absurd stamps — the coerceAtLeast
                // then pinned the line at 0, claiming it current
                // from the track's first moment. An overflowing
                // stamp is junk and is skipped, like a missing one.
                val startMs = try {
                    Math.addExact(
                        Math.addExact(
                            Math.multiplyExact(
                                Math.addExact(Math.multiplyExact(minutes, 60L), seconds),
                                1000L,
                            ),
                            fractionMs,
                        ),
                        offsetMs,
                    )
                } catch (e: ArithmeticException) {
                    continue
                }
                lines.add(
                    LyricsLine(
                        text = text,
                        startMs = startMs.coerceAtLeast(0L),
                    )
                )
            }
        }
        return lines
    }

    // ------------------------------------------------------------------
    // Account identity & session health (Phase 2)
    // ------------------------------------------------------------------

    /**
     * Asks the account switcher who [auth] belongs to. Never throws:
     * 401/403 → [IdentityLookup.Rejected]; transport failure, an
     * unexpected status, or an unparseable body → [IdentityLookup.Failed];
     * a 200 answer → [IdentityLookup.Found], with an empty list when the
     * response lists no identity (a signed-out session).
     *
     * The request is built exactly the way the endpoint's own web
     * surface builds it: a GET on `www.youtube.com` with the session
     * cookies and a SAPISIDHASH minted for the `www.youtube.com`
     * origin (see [AuthSession.authorizationHeader]). Until the
     * 2026-10-27 sign-in hunt this call went to the music host with
     * a music-origin hash, and — the actual defect — its answer was
     * parsed as a flat `{"accounts": [...]}` list, a shape this
     * endpoint has never returned. The real answer is the account
     * menu structure parsed by [parseSwitcherIdentities]; the flat
     * shape existed only in a hand-derived test fixture, so the
     * suite certified a response that never occurs while the real
     * one parsed to zero identities on every attempt.
     */
    fun accountIdentities(auth: AuthSession): IdentityLookup {
        // The switcher endpoint is a YouTube web-app XHR: it is built
        // to be called by the page, with the page's presentation. Send
        // the WEB_REMIX user agent and a JSON Accept alongside the
        // session headers — the bare OkHttp default UA is not how this
        // endpoint is ever legitimately consumed, and Google's
        // session checks treat unknown presentations inconsistently
        // (2026-10-24 sign-in hunt).
        val switcherHeaders = auth.headers(nowEpochSeconds(), ACCOUNT_SWITCHER_ORIGIN) + mapOf(
            "User-Agent" to YoutubeiContexts.WEB_REMIX.userAgent,
            "Accept" to "application/json",
        )
        val response = try {
            transport.get(ACCOUNT_SWITCHER_URL, switcherHeaders)
        } catch (e: Exception) {
            // Class name only (round 2 scrub): this detail is written
            // to the sign-in diagnostics, and a transport exception's
            // message can embed the host/address it failed to reach.
            // GoogleAuth's "transport: <class>" is the house shape.
            return IdentityLookup.Failed("transport: ${e.javaClass.simpleName}")
        }
        if (response.status == 401 || response.status == 403) {
            return IdentityLookup.Rejected(response.status)
        }
        if (response.status != 200) {
            return IdentityLookup.Failed("HTTP ${response.status}")
        }
        val root = try {
            Json.parseToJsonElement(stripXssiPrefix(response.body))
        } catch (e: Exception) {
            // Class name only: decoding errors echo the body, and
            // this string lands on the diagnostics card.
            return IdentityLookup.Failed(
                "account response was not valid JSON (${e.javaClass.simpleName})"
            )
        } catch (t: Throwable) {
            // Same never-throws contract as the parse below: a deeply
            // nested body overflows the parser's own stack (an Error).
            return IdentityLookup.Failed(
                "account response was not valid JSON (${t.javaClass.simpleName})"
            )
        }
        // The parse walk is total by construction — every helper is
        // nullable-safe, and the 2026-10-27 crash hunt proved it
        // against 23 structural variants (no/several selected, many
        // sections, missing optional fields, alien renderer kinds,
        // deep and wide trees) without one escape. This boundary is
        // still wrapped, Throwable and not just Exception: the input
        // is a network response nobody modeled exhaustively, and a
        // pathological tree failing with an Error (a recursive walk
        // running out of stack) must degrade to the diagnostics card
        // naming the stage, never to a dead process. The lookup's
        // "never throws" contract is the load-bearing one.
        val identities = try {
            parseSwitcherIdentities(root)
        } catch (t: Throwable) {
            return IdentityLookup.Failed(
                "account response couldn't be read (${t.javaClass.simpleName})" +
                    " — shape: ${switcherShapeSummary(root)}"
            )
        }
        return IdentityLookup.Found(identities, switcherShapeSummary(root))
    }

    /**
     * What the switcher answer looked like, for the diagnostics
     * panel: the top-level keys and how many account sections and
     * identity items the menu carried. Names and counts only — no
     * value from the response is ever included. Defensive by
     * contract: a summary that itself fails reads "unavailable"
     * rather than becoming the failure it was describing.
     */
    private fun switcherShapeSummary(root: JsonElement): String = try {
        val topKeys = root.asObj()?.keys?.joinToString(", ") ?: "not an object"
        val sections = findAll(root, "accountSectionListRenderer").size
        val items = findAll(root, "accountItem").size
        "top-level keys [$topKeys], $sections account section(s), $items identity item(s)"
    } catch (t: Throwable) {
        "unavailable (${t.javaClass.simpleName})"
    }

    /**
     * Parses the switcher's real response shape: the account menu.
     *
     * The body nests, under
     * `data.actions[].getMultiPageMenuAction.menu.multiPageMenuRenderer`,
     * one `accountSectionListRenderer` section per signed-in Google
     * account. A section's `googleAccountHeaderRenderer` header
     * carries that account's name and email; every `accountItem`
     * inside it is one selectable YouTube identity of the account —
     * the personal identity and any brand channels. Per identity:
     *
     * - name / avatar: `accountName` and `accountPhoto.thumbnails`;
     * - selected: the BOOLEAN `isSelected` (not a string);
     * - pageId: the `pageIdToken` among the item's
     *   `serviceEndpoint.selectActiveIdentityEndpoint.supportedTokens`
     *   — present for brand identities, absent for the personal one;
     * - authUser: the `authuser=` parameter of the item's
     *   `accountSigninToken` sign-in URL — the Google account's index
     *   in the session, SHARED by all its identities (the pageId is
     *   what distinguishes them, never the index). Items whose token
     *   carries no readable index fall back to their section's
     *   position, which enumerates the same accounts in the same
     *   order;
     * - email: the section header's — brand identities have no
     *   email of their own.
     *
     * The shape follows, field for field, the paths two independent
     * production parsers of this endpoint read (Rehike's
     * `Switcher::parseResponse` and `SignInV2\Parser\SwitcherParser`);
     * the test fixture derived from them is the regression pin. The
     * walk is by key search rather than by the full literal path, so
     * menu sections the app doesn't model can't break it.
     */
    private fun parseSwitcherIdentities(root: JsonElement): List<AccountIdentity> {
        val identities = mutableListOf<AccountIdentity>()
        val sections = findAll(root, "accountSectionListRenderer")
        for ((sectionIndex, sectionElement) in sections.withIndex()) {
            val section = sectionElement.asObj() ?: continue
            val header = section.obj("header").obj("googleAccountHeaderRenderer")
            val email = textOf(header?.get("email"))
                ?: textOf(
                    findFirst(section, "accountItemSectionHeaderRenderer")
                        .asObj()?.get("title")
                )
            for (itemElement in findAll(section, "accountItem")) {
                val item = itemElement.asObj() ?: continue
                val name = textOf(item["accountName"]) ?: continue
                val avatar = largestThumbnailUrl(item.obj("accountPhoto").arr("thumbnails"))
                val selected = (item["isSelected"] as? JsonPrimitive)?.booleanOrNull == true
                var pageId: String? = null
                var authUser: Int? = null
                val tokens = item.obj("serviceEndpoint")
                    .obj("selectActiveIdentityEndpoint")
                    .arr("supportedTokens")
                if (tokens != null) {
                    for (tokenElement in tokens) {
                        val token = tokenElement.asObj() ?: continue
                        token.obj("pageIdToken").str("pageId")?.let { pageId = it }
                        token.obj("accountSigninToken").str("signinUrl")?.let { url ->
                            AUTHUSER_PARAM_REGEX.find(url)
                                ?.groupValues?.get(1)?.toIntOrNull()
                                ?.let { authUser = it }
                        }
                    }
                }
                identities.add(
                    AccountIdentity(
                        name = name,
                        email = email,
                        avatarUrl = avatar,
                        authUser = authUser ?: sectionIndex,
                        pageId = pageId,
                        isSelected = selected,
                    )
                )
            }
        }
        // The endpoint flags the active identity; when it flags none,
        // the first identity is the session's default.
        if (identities.isNotEmpty() && identities.none { it.isSelected }) {
            identities[0] = identities[0].copy(isSelected = true)
        }
        return identities
    }

    /**
     * Fetches the anonymous visitor data from the youtubei
     * `visitor_id` endpoint. Visitor data is not account data: this
     * call is deliberately made with no auth headers. The answer
     * is structured JSON — `responseContext.visitorData` — read
     * from the ANDROID_MUSIC presentation first (its answer is the
     * long-form value, the same species a signed-in web session
     * carries), then WEB_REMIX. Any failure yields null — it
     * never throws.
     *
     * History (0.8.5 hunt): this used to GET `sw.js_data` and
     * regex a `"visitorData":"…"` key out of it. The endpoint's
     * live answer is a positional WIZ array with no such key —
     * the value rides inside it as a URL-encoded token — so the
     * regex matched nothing on any network and this returned null
     * deterministically, everywhere. On the owner's phone that
     * single dead read silently starved the whole 0.8.4 fix: no
     * visitor legs were ever built, and the account menu ran
     * without the binding too. The old test passed because its
     * fixture body was hand-shaped with the key the endpoint
     * never serves; the replacement tests pin THIS endpoint's
     * real answer shape, captured live.
     */
    fun fetchVisitorData(): String? {
        for (context in listOf(YoutubeiContexts.ANDROID_MUSIC, YoutubeiContexts.WEB_REMIX)) {
            val root = try {
                postJson(
                    "visitor_id", context,
                    buildJsonObject { put("context", context.toJson()) },
                )
            } catch (t: Throwable) {
                null
            } ?: continue
            root.obj("responseContext").str("visitorData")
                ?.let { if (it.isNotBlank()) return it }
        }
        return null
    }

    /**
     * Classifies a stored session's health via the account switcher.
     * A network failure is [SessionValidation.Unreachable], never
     * [SessionValidation.NeedsSignIn].
     */
    fun validateSession(auth: AuthSession): SessionValidation =
        when (val lookup = accountIdentities(auth)) {
            is IdentityLookup.Found ->
                if (lookup.identities.isEmpty()) {
                    SessionValidation.NeedsSignIn
                } else {
                    SessionValidation.Healthy(lookup.identities)
                }
            is IdentityLookup.Rejected -> SessionValidation.NeedsSignIn
            is IdentityLookup.Failed -> SessionValidation.Unreachable(lookup.detail)
        }

    // ------------------------------------------------------------------
    // Google OAuth session (0.7.0): the token road
    //
    // Every call in this section authenticates with an
    // `Authorization: Bearer <token>` header. No cookies, no
    // SAPISIDHASH, no visitor data — the token IS the session.
    // Failures map onto the same error taxonomy as the cookie road
    // (4xx → ContextRejected with the server's message, 5xx and
    // transport trouble → NetworkFailure), so callers handle both
    // roads identically.
    //
    // 0.8.2 browse hunt: the token is minted by the TV-client device
    // flow, and the owner's device proved the naive pairing (that
    // token presented as ANDROID_MUSIC) refused on every signed-in
    // browse surface while identity worked. Signed-in BROWSE calls
    // therefore run a cascade of presentations — ANDROID_MUSIC, then
    // WEB_REMIX (ytmusicapi's proven Bearer road), each with the
    // account's brand delegation when one is known, then without —
    // and remember the winner. Player and like calls keep the single
    // ANDROID_MUSIC presentation: playback already falls back to the
    // anonymous road per track, and likes were not part of the
    // refusal.
    // ------------------------------------------------------------------

    /**
     * Who a Google OAuth Bearer token belongs to, through the
     * OpenID Connect userinfo endpoint — the token road's answer to
     * [accountIdentities], with the same never-throws
     * [IdentityLookup] contract: 401/403 → Rejected (the token is
     * dead or revoked), transport/other failures → Failed, a 200
     * with no name and no email → Found with an empty list.
     */
    fun oauthIdentity(bearerToken: String): IdentityLookup {
        val response = try {
            transport.get(
                GoogleOAuth.USERINFO_URL,
                mapOf(
                    "Authorization" to "Bearer $bearerToken",
                    "Accept" to "application/json",
                ),
            )
        } catch (e: Exception) {
            return IdentityLookup.Failed("transport: ${e.javaClass.simpleName}")
        }
        if (response.status == 401 || response.status == 403) {
            return IdentityLookup.Rejected(response.status)
        }
        if (response.status != 200) {
            return IdentityLookup.Failed("HTTP ${response.status}")
        }
        val root = try {
            Json.parseToJsonElement(stripXssiPrefix(response.body)).asObj()
        } catch (e: Exception) {
            return IdentityLookup.Failed(
                "userinfo response was not valid JSON (${e.javaClass.simpleName})"
            )
        } catch (t: Throwable) {
            return IdentityLookup.Failed(
                "userinfo response was not valid JSON (${t.javaClass.simpleName})"
            )
        } ?: return IdentityLookup.Failed("userinfo response was not a JSON object")
        val name = root.str("name")
        val email = root.str("email")
        if (name.isNullOrBlank() && email.isNullOrBlank()) {
            return IdentityLookup.Found(emptyList(), userinfoShapeSummary(root))
        }
        return IdentityLookup.Found(
            listOf(
                AccountIdentity(
                    name = name ?: "",
                    email = email,
                    avatarUrl = root.str("picture"),
                    authUser = 0,
                    pageId = null,
                    isSelected = true,
                )
            ),
            userinfoShapeSummary(root),
        )
    }

    /** Key names only — a userinfo value never enters diagnostics. */
    private fun userinfoShapeSummary(root: JsonObject): String =
        "userinfo keys [${root.keys.joinToString(", ")}]"

    /**
     * The token road's account identity LIST — the brand-aware twin
     * of [accountIdentities] (0.8.2). Userinfo (above) only ever
     * names the bare Google identity; the account's brand channels —
     * where the owner's playlists actually live — appear only in the
     * account menu. This POSTs `account/account_menu` on WEB_REMIX
     * with the Bearer token (the presentation ytmusicapi proves for
     * Bearer account calls) and parses the response with the same
     * switcher parser as the cookie road, so each identity carries
     * its pageId + authUser for [BrowseDelegation].
     *
     * Same never-throws [IdentityLookup] contract as the other
     * identity calls: a refusal is a state (Rejected on 401/403,
     * Failed otherwise), never an exception — adoption treats brand
     * capture as best-effort enrichment, not a sign-in gate.
     */
    fun accountIdentitiesOAuth(bearerToken: String): IdentityLookup {
        // The visitor binding rides here too (0.8.4): the account
        // menu is an authenticated youtubei call of exactly the
        // class the 0.8.3 device run refused, and brand capture is
        // the load it carries.
        val visitorData = currentVisitorData()
        val body = buildJsonObject {
            val base = YoutubeiContexts.WEB_REMIX.toJson()
            put(
                "context",
                if (visitorData != null && !base.containsKey("visitorData")) {
                    JsonObject(base + ("visitorData" to JsonPrimitive(visitorData)))
                } else {
                    base
                },
            )
        }
        // The attempt is logged with its outcome (0.8.5): until
        // now this call failed in total silence — adoption folded
        // every non-Found result into "no brand context", so the
        // refusal that starved brand capture (the same HTTP 400
        // class as browse) never reached any diagnostics. The log
        // line carries the surface, the config, and the outcome
        // class — statuses and counts only, never a value.
        val menuConfig = BrowseConfig(YoutubeiContexts.WEB_REMIX, null)
        val root = try {
            postJsonOAuth(
                "account/account_menu", YoutubeiContexts.WEB_REMIX, body, bearerToken,
                visitorData = visitorData,
            )
        } catch (e: ContextRejected) {
            logBrowseAttempt(
                "account_menu", menuConfig,
                "refused http=${e.httpStatus ?: "?"} " +
                    "status=${e.serverStatus ?: "?"} reason=${e.serverReason ?: "?"}",
            )
            val status = e.httpStatus ?: -1
            return if (status == 401 || status == 403) {
                IdentityLookup.Rejected(status)
            } else {
                IdentityLookup.Failed("account menu refused (HTTP $status)")
            }
        } catch (e: NetworkFailure) {
            logBrowseAttempt(
                "account_menu", menuConfig,
                "failed ${e.javaClass.simpleName}",
            )
            return IdentityLookup.Failed("account menu unreachable")
        } catch (e: OffleashException) {
            logBrowseAttempt(
                "account_menu", menuConfig,
                "failed ${e.javaClass.simpleName}",
            )
            return IdentityLookup.Failed(
                "account menu failed (${e.javaClass.simpleName})"
            )
        }
        val lookup = try {
            IdentityLookup.Found(parseSwitcherIdentities(root), switcherShapeSummary(root))
        } catch (t: Throwable) {
            logBrowseAttempt(
                "account_menu", menuConfig,
                "failed ${t.javaClass.simpleName}",
            )
            return IdentityLookup.Failed(
                "account menu unreadable (${t.javaClass.simpleName})"
            )
        }
        val identities = (lookup as IdentityLookup.Found).identities
        logBrowseAttempt(
            "account_menu", menuConfig,
            "ok identities=${identities.size} " +
                "brand=${if (identities.any { it.pageId != null }) "yes" else "no"}",
        )
        return lookup
    }

    /** The personalized home feed under the token session. */
    fun homeFeedOAuth(
        bearerToken: String,
        chip: HomeChip? = null,
        delegation: BrowseDelegation? = null,
    ): HomeFeed {
        val browseId = chip?.browseId ?: "FEmusic_home"
        val root = browseOAuth(browseId, bearerToken, delegation) { config, visitorData ->
            postJsonOAuth(
                "browse", config.context,
                browseBodyFor(config, browseId, chip?.params, visitorData),
                bearerToken, config.delegation,
                shapeVisitorData(config, visitorData),
                config.shape == AuthShape.VISITOR_API,
            )
        }
        return YoutubeiParsers.parseHome(root)
    }

    /** The token session's library playlists, in shelf order. */
    fun libraryPlaylistsOAuth(
        bearerToken: String,
        delegation: BrowseDelegation? = null,
    ): List<PlaylistSummary> =
        browseSectionsOAuth("FEmusic_liked_playlists", bearerToken, delegation = delegation)
            .flatMap { it.items }
            .filterIsInstance<FeedItem.OfPlaylist>()
            .map { it.playlist }

    /** The token session's Liked Songs (browse id `VLLM`, the "LM" list). */
    fun likedSongsOAuth(
        bearerToken: String,
        delegation: BrowseDelegation? = null,
    ): PlaylistPage =
        playlistOAuth(bearerToken, "VLLM", delegation = delegation)

    /** The next page of a playlist under the token session. */
    fun playlistContinuationOAuth(
        bearerToken: String,
        continuation: String,
        delegation: BrowseDelegation? = null,
    ): TrackContinuation {
        val root = browseOAuth("continuation", bearerToken, delegation) { config, visitorData ->
            val body = buildJsonObject {
                put("context", contextWithVisitor(config, visitorData))
                put("continuation", continuation)
            }
            postJsonOAuth(
                "browse", config.context, body, bearerToken, config.delegation,
                shapeVisitorData(config, visitorData),
                config.shape == AuthShape.VISITOR_API,
            )
        }
        return YoutubeiParsers.parsePlaylistContinuation(root)
    }

    /** One playlist page under the token session. */
    fun playlistOAuth(
        bearerToken: String,
        browseId: String,
        params: String? = null,
        delegation: BrowseDelegation? = null,
    ): PlaylistPage {
        val root = browseOAuth(browseId, bearerToken, delegation) { config, visitorData ->
            postJsonOAuth(
                "browse", config.context,
                browseBodyFor(config, browseId, params, visitorData),
                bearerToken, config.delegation,
                shapeVisitorData(config, visitorData),
                config.shape == AuthShape.VISITOR_API,
            )
        }
        return YoutubeiParsers.parsePlaylist(root, browseId)
    }

    /**
     * Playback resolution under the token session: a player POST on
     * ANDROID_MUSIC carrying the Bearer token. Structural probe
     * (2026-10-27): the surface enforces OAuth Bearer — a bad token
     * is refused 401 with Google's standard OAuth error — so this is
     * the music app's own playback road, not a hoped-for one. Where
     * it refuses a given track, [dev.cyberdogs.offleash.core.playback.PlaybackResolver]
     * falls back to the proven anonymous road for the stream; the
     * token still provides identity and library.
     */
    fun streamInfoOAuth(
        videoId: String,
        bearerToken: String,
        quality: QualityPreference = QualityPreference.HIGH,
    ): StreamInfo {
        val body = buildJsonObject {
            put("context", YoutubeiContexts.ANDROID_MUSIC.toJson())
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        val raw = postRawOAuth("player", YoutubeiContexts.ANDROID_MUSIC, body, bearerToken)
        return StreamResolver.resolve(raw, quality)
    }

    /** Likes or un-likes a track on the account, under the token session. */
    fun setLikeOAuth(videoId: String, bearerToken: String, liked: Boolean) {
        val body = buildJsonObject {
            put("context", YoutubeiContexts.ANDROID_MUSIC.toJson())
            putJsonObject("target") {
                put("videoId", videoId)
            }
        }
        postJsonOAuth(
            if (liked) "like/like" else "like/removelike",
            YoutubeiContexts.ANDROID_MUSIC,
            body,
            bearerToken,
        )
    }

    /**
     * The token session's like state for a track, from the
     * ANDROID_MUSIC player response's `likeStatus` — the same field
     * the cookie road reads. Absent/unrecognized reads as null.
     */
    fun likeStatusOAuth(videoId: String, bearerToken: String): LikeStatus? {
        val body = buildJsonObject {
            put("context", YoutubeiContexts.ANDROID_MUSIC.toJson())
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        val root = postJsonOAuth("player", YoutubeiContexts.ANDROID_MUSIC, body, bearerToken)
        val raw = root.str("likeStatus") ?: root.obj("videoDetails").str("likeStatus")
        return when (raw) {
            "LIKE" -> LikeStatus.LIKED
            "DISLIKE" -> LikeStatus.DISLIKED
            "INDIFFERENT" -> LikeStatus.INDIFFERENT
            else -> null
        }
    }

    private fun browseSectionsOAuth(
        browseId: String,
        bearerToken: String,
        params: String? = null,
        delegation: BrowseDelegation? = null,
    ): List<Section> {
        val root = browseOAuth(browseId, bearerToken, delegation) { config, visitorData ->
            postJsonOAuth(
                "browse", config.context,
                browseBodyFor(config, browseId, params, visitorData),
                bearerToken, config.delegation,
                shapeVisitorData(config, visitorData),
                config.shape == AuthShape.VISITOR_API,
            )
        }
        return YoutubeiParsers.parseSections(root)
    }

    // ------------------------------------------------------------------
    // The signed-in browse cascade (0.8.2; shapes added 0.8.4)
    //
    // One presentation = one (context, delegation, shape) triple.
    // The order is the hunts' ranked hypotheses: 0.8.2 led with the
    // shipped pairing plus the brand delegation, then the same
    // client without delegation, then WEB_REMIX with and without.
    // The 0.8.3 device run refused every one of those with the same
    // 400 INVALID_ARGUMENT, so 0.8.4 leads with the shape those
    // legs lacked — the visitor-data binding real signed-in
    // clients carry — and keeps the 0.8.2 legs behind as the
    // control group. The first presentation the server ACCEPTS is
    // remembered and tried first next time; if it later refuses,
    // the cascade re-probes the rest and re-caches. When every
    // presentation fails, the caller sees the FIRST refusal if any
    // attempt was refused (a refusal is information; a transport
    // failure is weather), else the first failure.
    // ------------------------------------------------------------------

    /**
     * The authenticated-shape dimension of one cascade leg (0.8.4):
     * what the request carries BEYOND context + Bearer + delegation.
     * [PLAIN] is the 0.8.2 shape — nothing more. [VISITOR] binds
     * the session visitor data (`context.visitorData` in the body,
     * `X-Goog-Visitor-Id` as a header) the way real signed-in
     * clients present it. [VISITOR_API] adds the API-format
     * headers (`X-Goog-Api-Format-Version` + the
     * `X-YouTube-Client-Name`/`-Version` pair) that Google API
     * clients present alongside an OAuth token.
     */
    private enum class AuthShape {
        PLAIN,
        VISITOR,
        VISITOR_API,
    }

    /** One cascade presentation: a context, a delegation, a shape. */
    private data class BrowseConfig(
        val context: YoutubeiContext,
        val delegation: BrowseDelegation?,
        val shape: AuthShape = AuthShape.PLAIN,
    ) {
        /** Log-safe label: client name plus the markers. */
        val label: String
            get() = context.clientName +
                (if (delegation?.pageId != null) "+brand" else "") +
                when (shape) {
                    AuthShape.PLAIN -> ""
                    AuthShape.VISITOR -> "+vd"
                    AuthShape.VISITOR_API -> "+vd+api"
                }
    }

    private val browseWinnerLock = Any()

    @Volatile
    private var browseWinner: BrowseConfig? = null

    /**
     * The cascade's ranked presentations (0.8.4; decoupled 0.8.5).
     * The visitor legs lead: the 0.8.3 device run convicted BOTH
     * plain contexts (HTTP 400 INVALID_ARGUMENT on every surface)
     * while the same envelopes answer anonymously, and the one
     * authenticated-shape element every real Bearer client carries
     * and this road never did is the visitor-data binding — WEB
     * REMIX first within each shape (its Bearer pairing is the one
     * with a public existence proof for library surfaces), then
     * ANDROID_MUSIC. The 0.8.2 legs follow in their original order
     * as the control group: if they ever start answering, the
     * winner cache crowns them and the hunt's earlier theory was
     * the right one after all. Visitor legs exist only when a
     * provider yielded data for this run — a "vd" leg without the
     * data would be a plain leg wearing a false label, and the
     * diagnostics stay honest.
     *
     * 0.8.5 decoupling: the SHAPE legs are built for the
     * undelegated presentation too, not only for the delegated
     * one. In 0.8.4 a captured delegation meant only delegated
     * shape legs ran — the shape theory and the identity theory
     * were chained, so a delegation the server disliked could
     * veto the shape fix (and on the owner's phone the chain
     * broke earlier still: the visitor provider itself was
     * starved, so no shape leg of either kind was ever built).
     * Delegation is an identity refinement applied to a leg when
     * it exists; it is not a prerequisite for request shape.
     * Order: delegated shapes, undelegated shapes, plain legs.
     */
    private fun orderedBrowseConfigs(
        delegation: BrowseDelegation?,
        visitorData: String?,
    ): List<BrowseConfig> {
        val canonical = buildList {
            if (visitorData != null) {
                add(BrowseConfig(YoutubeiContexts.WEB_REMIX, delegation, AuthShape.VISITOR))
                add(BrowseConfig(YoutubeiContexts.ANDROID_MUSIC, delegation, AuthShape.VISITOR))
                add(BrowseConfig(YoutubeiContexts.WEB_REMIX, delegation, AuthShape.VISITOR_API))
                add(BrowseConfig(YoutubeiContexts.ANDROID_MUSIC, delegation, AuthShape.VISITOR_API))
                if (delegation != null) {
                    add(BrowseConfig(YoutubeiContexts.WEB_REMIX, null, AuthShape.VISITOR))
                    add(BrowseConfig(YoutubeiContexts.ANDROID_MUSIC, null, AuthShape.VISITOR))
                    add(BrowseConfig(YoutubeiContexts.WEB_REMIX, null, AuthShape.VISITOR_API))
                    add(BrowseConfig(YoutubeiContexts.ANDROID_MUSIC, null, AuthShape.VISITOR_API))
                }
            }
            add(BrowseConfig(YoutubeiContexts.ANDROID_MUSIC, delegation))
            add(BrowseConfig(YoutubeiContexts.ANDROID_MUSIC, null))
            add(BrowseConfig(YoutubeiContexts.WEB_REMIX, delegation))
            add(BrowseConfig(YoutubeiContexts.WEB_REMIX, null))
        }.distinct()
        val winner = browseWinner ?: return canonical
        if (winner !in canonical) return canonical
        return listOf(winner) + (canonical - winner)
    }

    /** The provider's current visitor data; any failure reads absent. */
    private fun currentVisitorData(): String? {
        val provider = visitorDataProvider ?: return null
        return try {
            provider()
        } catch (t: Throwable) {
            null
        }
    }

    /** [visitorData] when [config]'s shape binds it, else null. */
    private fun shapeVisitorData(config: BrowseConfig, visitorData: String?): String? =
        if (config.shape == AuthShape.PLAIN) null else visitorData

    /** [config]'s context JSON, with the visitor binding applied. */
    private fun contextWithVisitor(config: BrowseConfig, visitorData: String?): JsonObject {
        val base = config.context.toJson(config.delegation)
        val bound = shapeVisitorData(config, visitorData) ?: return base
        if (base.containsKey("visitorData")) return base
        return JsonObject(base + ("visitorData" to JsonPrimitive(bound)))
    }

    /**
     * Runs [call] across the browse cascade for [surface] (a browse
     * id — an identifier, never user data) until one presentation is
     * accepted, logging every attempt through [browseAttemptLog].
     */
    private fun browseOAuth(
        surface: String,
        bearerToken: String,
        delegation: BrowseDelegation?,
        call: (BrowseConfig, String?) -> JsonObject,
    ): JsonObject {
        val visitorData = currentVisitorData()
        // The cascade's state, on the record before any attempt
        // (0.8.5): the 0.8.4 device run's diagnostics showed two
        // plain legs and nothing else, and whether the delegation
        // and the visitor binding had been present had to be
        // INFERRED from the leg count. This line states both, so
        // the next screenshot reads at a glance.
        logBrowseState(surface, delegation, visitorData)
        var firstRejection: ContextRejected? = null
        var firstFailure: OffleashException? = null
        for (config in orderedBrowseConfigs(delegation, visitorData)) {
            try {
                val root = call(config, visitorData)
                synchronized(browseWinnerLock) { browseWinner = config }
                logBrowseAttempt(surface, config, "ok")
                return root
            } catch (e: ContextRejected) {
                logBrowseAttempt(
                    surface, config,
                    "refused http=${e.httpStatus ?: "?"} " +
                        "status=${e.serverStatus ?: "?"} reason=${e.serverReason ?: "?"}",
                )
                if (firstRejection == null) firstRejection = e
                if (firstFailure == null) firstFailure = e
            } catch (e: OffleashException) {
                logBrowseAttempt(
                    surface, config, "failed ${e.javaClass.simpleName}",
                )
                if (firstFailure == null) firstFailure = e
            }
        }
        throw firstRejection ?: firstFailure
            ?: ParseFailure("browse cascade for '$surface' made no attempt")
    }

    /** Diagnostics hook dispatch — a broken hook never breaks a load. */
    private fun logBrowseAttempt(surface: String, config: BrowseConfig, outcome: String) {
        val hook = browseAttemptLog ?: return
        try {
            hook("surface=$surface config=${config.label} outcome=$outcome")
        } catch (t: Throwable) {
            // Deliberately swallowed: diagnostics are a passenger.
        }
    }

    /**
     * The cascade state line (0.8.5): whether this run carries a
     * brand delegation and whether the visitor provider yielded
     * data — presence only, never a value. Same dispatch and the
     * same passenger rules as [logBrowseAttempt].
     */
    private fun logBrowseState(
        surface: String,
        delegation: BrowseDelegation?,
        visitorData: String?,
    ) {
        val hook = browseAttemptLog ?: return
        try {
            hook(
                "surface=$surface state delegation=${if (delegation != null) "yes" else "no"} " +
                    "visitor=${if (visitorData != null) "yes" else "no"}"
            )
        } catch (t: Throwable) {
            // Deliberately swallowed: diagnostics are a passenger.
        }
    }

    /**
     * A browse body for one cascade [config]: its context JSON
     * (delegation applied), the visitor binding when the config's
     * shape carries it, the browse id, and any params.
     */
    private fun browseBodyFor(
        config: BrowseConfig,
        browseId: String,
        params: String?,
        visitorData: String?,
    ): JsonObject = buildJsonObject {
        put("context", contextWithVisitor(config, visitorData))
        put("browseId", browseId)
        params?.let { put("params", it) }
    }

    private fun postJsonOAuth(
        path: String,
        context: YoutubeiContext,
        body: JsonObject,
        bearerToken: String,
        delegation: BrowseDelegation? = null,
        visitorData: String? = null,
        apiFormatHeaders: Boolean = false,
    ): JsonObject {
        val raw = postRawOAuth(
            path, context, body, bearerToken, delegation, visitorData, apiFormatHeaders,
        )
        return parseJsonObject(raw, path)
    }

    /**
     * Parses a 200 response body into its root object, with the two
     * honesty rules the raw parse alone misses (bug sweep round 1):
     *
     * - A body carrying a top-level `error` object is an ERROR even
     *   when the HTTP status is 200 — youtubei serves that shape,
     *   and parsing it as content produced a fake-empty feed ("no
     *   results") for what was really a refusal. It maps to
     *   [ContextRejected] with the server's own message, exactly like
     *   the same body on a 4xx.
     * - The parse boundary catches Throwable, not just Exception:
     *   the JSON parser itself recurses, and a deeply nested hostile
     *   body (a captive portal's junk, a drifted tree) overflows its
     *   stack — an Error that must degrade to the named
     *   [ParseFailure], never crash the caller. The detail names the
     *   failure class only; body content never enters a message.
     */
    private fun parseJsonObject(raw: String, path: String): JsonObject {
        val root = try {
            Json.parseToJsonElement(raw).asObj()
        } catch (e: Exception) {
            // The failure class only — NEVER the exception's message:
            // kotlinx decoding errors echo the raw body back inside
            // their message ("JSON input: …"), and a response body
            // can carry signed URLs or token material that must
            // never reach diagnostics (bug sweep round 1, found by
            // the armor tests after their first green run).
            throw ParseFailure(
                "response for '$path' was not valid JSON (${e.javaClass.simpleName})"
            )
        } catch (t: Throwable) {
            throw ParseFailure(
                "response for '$path' could not be read (${t.javaClass.simpleName})"
            )
        } ?: throw ParseFailure("response for '$path' was not a JSON object")
        root.obj("error")?.let { error ->
            throw ContextRejected(
                error.str("message") ?: "unknown server error",
                serverStatus = error.str("status"),
                serverReason = firstErrorReason(error),
            )
        }
        return root
    }

    /**
     * [postRaw]'s twin for the token road: identical failure mapping,
     * but the headers are the context's own plus the Bearer token.
     * With a [delegation], the identity headers ride along
     * (`X-Goog-AuthUser`, plus `X-Goog-PageId` when a brand page id
     * is known) — the headers YouTube's own clients send to act as
     * a chosen identity (0.8.2). With a [visitorData], its header
     * twin `X-Goog-Visitor-Id` rides (the body carries the value
     * itself, in the context), and [apiFormatHeaders] adds the
     * Google API presentation headers (0.8.4).
     */
    private fun postRawOAuth(
        path: String,
        context: YoutubeiContext,
        body: JsonObject,
        bearerToken: String,
        delegation: BrowseDelegation? = null,
        visitorData: String? = null,
        apiFormatHeaders: Boolean = false,
    ): String {
        var headers = context.headers() + ("Authorization" to "Bearer $bearerToken")
        if (delegation != null) {
            headers = headers + ("X-Goog-AuthUser" to delegation.authUser.toString())
            val pageId = delegation.pageId
            if (pageId != null) {
                headers = headers + ("X-Goog-PageId" to pageId)
            }
        }
        if (visitorData != null) {
            headers = headers + ("X-Goog-Visitor-Id" to visitorData)
        }
        if (apiFormatHeaders) {
            headers = headers +
                ("X-Goog-Api-Format-Version" to "1") +
                ("X-YouTube-Client-Name" to context.clientName) +
                ("X-YouTube-Client-Version" to context.clientVersion)
        }
        val response = try {
            transport.post(context.endpointUrl(path), headers, body.toString())
        } catch (e: OffleashException) {
            throw e
        } catch (e: Exception) {
            throw NetworkFailure(e.javaClass.simpleName)
        }
        if (response.status != 200) {
            val serverError = parseServerError(response.body)
            val serverMessage = serverError.message ?: "HTTP ${response.status}"
            if (response.status == 429) {
                // Rate limiting is transient: the request was
                // well-formed and the refusal lifts on its own, so
                // it takes the transient road, not the 4xx shape
                // refusal below (0.8.7 sweep 1).
                throw NetworkFailure(serverMessage)
            }
            if (response.status in 400..499) {
                throw ContextRejected(
                    serverMessage, response.status,
                    serverError.status, serverError.reason,
                )
            }
            throw NetworkFailure(serverMessage)
        }
        return response.body
    }

    // ------------------------------------------------------------------

    private fun browseSections(
        browseId: String,
        params: String? = null,
        auth: AuthSession? = null,
    ): List<Section> {
        val root = postJson(
            "browse", YoutubeiContexts.WEB_REMIX, browseBody(browseId, params, auth), auth,
        )
        return YoutubeiParsers.parseSections(root)
    }

    private fun browseBody(
        browseId: String,
        params: String? = null,
        auth: AuthSession? = null,
    ): JsonObject = buildJsonObject {
        put("context", contextJsonWithVisitor(YoutubeiContexts.WEB_REMIX.toJson(), auth))
        put("browseId", browseId)
        params?.let { put("params", it) }
    }

    private fun postJson(
        path: String,
        context: YoutubeiContext,
        body: JsonObject,
        auth: AuthSession? = null,
    ): JsonObject {
        val raw = postRaw(path, context, body, auth)
        return parseJsonObject(raw, path)
    }

    private fun postRaw(
        path: String,
        context: YoutubeiContext,
        body: JsonObject,
        auth: AuthSession? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String {
        val baseHeaders = if (auth == null) {
            context.headers()
        } else {
            // Auth headers merge OVER the context headers.
            context.headers() + auth.headers(nowEpochSeconds())
        }
        // Extra headers (the visitor id a visitor-gated context's
        // player request carries, 0.10.1) merge over both.
        val headers = if (extraHeaders.isEmpty()) baseHeaders else baseHeaders + extraHeaders
        val effectiveBody = bodyWithVisitorData(body, auth)
        val response = try {
            transport.post(context.endpointUrl(path), headers, effectiveBody.toString())
        } catch (e: OffleashException) {
            throw e
        } catch (e: Exception) {
            throw NetworkFailure(e.javaClass.simpleName)
        }
        if (response.status != 200) {
            val serverError = parseServerError(response.body)
            val serverMessage = serverError.message ?: "HTTP ${response.status}"
            if (response.status == 429) {
                // Rate limiting is transient: the request was
                // well-formed and the refusal lifts on its own, so
                // it takes the transient road, not the 4xx shape
                // refusal below (0.8.7 sweep 1).
                throw NetworkFailure(serverMessage)
            }
            if (response.status in 400..499) {
                throw ContextRejected(
                    serverMessage, response.status,
                    serverError.status, serverError.reason,
                )
            }
            throw NetworkFailure(serverMessage)
        }
        return response.body
    }

    /**
     * [body] with the session's visitor data injected into its `context`
     * object as `visitorData` (the context JsonObject is rebuilt with
     * the extra key). Bodies without a session visitor pass through
     * unchanged, so anonymous requests stay byte-identical to Phase 1.
     */
    private fun bodyWithVisitorData(body: JsonObject, auth: AuthSession?): JsonObject {
        if (auth?.visitorData == null) return body
        val context = body["context"].asObj() ?: return body
        if (context.containsKey("visitorData")) return body
        val newContext = JsonObject(context + ("visitorData" to JsonPrimitive(auth.visitorData)))
        return JsonObject(body + ("context" to newContext))
    }

    /** A context JsonObject carrying the session's visitor data, if any. */
    private fun contextJsonWithVisitor(context: JsonObject, auth: AuthSession?): JsonObject {
        val visitorData = auth?.visitorData ?: return context
        if (context.containsKey("visitorData")) return context
        return JsonObject(context + ("visitorData" to JsonPrimitive(visitorData)))
    }

    /** Drops a leading `)]}'` XSSI prefix line, when one is present. */
    private fun stripXssiPrefix(body: String): String {
        val trimmed = body.trimStart()
        if (!trimmed.startsWith(")]}'")) return body
        val newline = trimmed.indexOf('\n')
        return if (newline >= 0) trimmed.substring(newline + 1) else trimmed.substring(4)
    }

    private fun nowEpochSeconds(): Long = System.currentTimeMillis() / 1000

    /** The `error.message` of a youtubei error body, when it has one. */
    private fun extractErrorMessage(body: String): String? = try {
        Json.parseToJsonElement(body).asObj().obj("error").str("message")
    } catch (e: Exception) {
        null
    } catch (t: Throwable) {
        // A deeply nested error body can overflow the parser's own
        // stack; the caller still owes the named HTTP failure, not
        // an escaping Error (round 2).
        null
    }

    /** Google's structured error fields, as parsed from a refusal body. */
    private data class ServerError(
        val message: String?,
        val status: String?,
        val reason: String?,
    )

    /**
     * Parses a youtubei error body into its structured fields
     * (0.8.2): `error.message`, `error.status` (UNAUTHENTICATED,
     * PERMISSION_DENIED, FAILED_PRECONDITION, …) and
     * `error.errors[0].reason` (authError, failedPrecondition, …).
     * Total like [extractErrorMessage]: any junk body yields all-null
     * fields, never a throw. Only enum-shaped server values are read;
     * the message is the server's own refusal text, used exactly as
     * [extractErrorMessage]'s result always was.
     */
    private fun parseServerError(body: String): ServerError = try {
        val error = Json.parseToJsonElement(body).asObj().obj("error")
        ServerError(
            message = error.str("message"),
            status = error.str("status"),
            reason = firstErrorReason(error),
        )
    } catch (e: Exception) {
        ServerError(null, null, null)
    } catch (t: Throwable) {
        ServerError(null, null, null)
    }

    /** The first entry's `reason` in an error object's `errors` list. */
    private fun firstErrorReason(error: JsonObject?): String? {
        val errors = error.arr("errors") ?: return null
        if (errors.isEmpty()) return null
        return errors[0].asObj().str("reason")
    }

    private companion object {
        const val ACCOUNT_SWITCHER_URL =
            "https://www.youtube.com/getAccountSwitcherEndpoint"
        const val ACCOUNT_SWITCHER_ORIGIN = "https://www.youtube.com"
        val AUTHUSER_PARAM_REGEX = Regex("""[?&]authuser=(\d+)""")
        const val LRCLIB_GET_URL = "https://lrclib.net/api/get"
        const val NO_LYRICS_REASON = "YouTube offers no lyrics for this track"
        val LRC_TIMESTAMP_REGEX = Regex("""\[(\d+):(\d{2})(?:\.(\d+))?\]""")
        val LRC_OFFSET_REGEX = Regex("""\[offset:\s*([+-]?\d+)\s*\]""")
    }
}

/**
 * A session's like state for one track, as the player response's
 * `likeStatus` field reports it (Wave 2). Absence of the field is not
 * a fourth state — [YoutubeiClient.likeStatus] returns null for it.
 */
enum class LikeStatus {
    LIKED,
    DISLIKED,
    INDIFFERENT,
}
