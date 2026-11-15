package dev.cyberdogs.offleash.core.api

import dev.cyberdogs.offleash.core.model.SearchFilter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * A youtubei client context: the (clientName, clientVersion, userAgent,
 * apiKey, host) record a request is made as. Contexts are configuration,
 * not code paths — when Google retires a client version, the fix is a
 * data update here (SPEC §1).
 *
 * The contexts below are anonymous and public (they ship in every page
 * load of music.youtube.com / the official apps). Account sessions
 * (Phase 2) ride on top of WEB_REMIX via auth headers; no credential
 * material lives in a context record.
 */
data class YoutubeiContext(
    val clientName: String,
    val clientVersion: String,
    val apiKey: String,
    val host: String,
    val userAgent: String,
    val deviceMake: String? = null,
    val deviceModel: String? = null,
    val osName: String? = null,
    val osVersion: String? = null,
    val androidSdkVersion: Int? = null,
    /**
     * This context's player requests are refused LOGIN_REQUIRED
     * unless they carry an anonymous visitor id (the
     * `X-Goog-Visitor-Id` header). The client supplies one from
     * its visitor-data source when this is set (0.10.1).
     */
    val needsVisitorId: Boolean = false,
    /**
     * The stream URLs this context serves are classic googlevideo
     * URLs: they answer plain GETs (200, full body) and open-ended
     * ranges (206 to EOF), so the app's bounded-window fetch
     * shaping must NOT be applied to them (0.10.1 — see the
     * VISIONOS context doc for the measured evidence).
     */
    val classicStreamUrls: Boolean = false,
) {
    /** The `context` object embedded in every youtubei request body. */
    /**
     * The request `context` object. With a [delegation] carrying a
     * brand page id, the `user` object gains `onBehalfOfUser` — the
     * youtubei field that runs the request AS that brand identity
     * (0.8.2 browse hunt: the owner's playlists live on his brand
     * channel, not the bare Google identity). A null delegation (or
     * one without a page id) produces exactly the Phase 1 shape.
     */
    fun toJson(delegation: BrowseDelegation? = null): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", clientName)
            put("clientVersion", clientVersion)
            put("hl", "en")
            put("gl", "US")
            put("userAgent", userAgent)
            deviceMake?.let { put("deviceMake", it) }
            deviceModel?.let { put("deviceModel", it) }
            osName?.let { put("osName", it) }
            osVersion?.let { put("osVersion", it) }
            androidSdkVersion?.let { put("androidSdkVersion", it) }
        }
        putJsonObject("user") {
            put("lockedSafetyMode", false)
            val pageId = delegation?.pageId
            if (pageId != null) put("onBehalfOfUser", pageId)
        }
    }

    fun endpointUrl(path: String): String =
        "https://$host/youtubei/v1/$path?key=$apiKey&prettyPrint=false"

    fun headers(): Map<String, String> = mapOf(
        "User-Agent" to userAgent,
        "Content-Type" to "application/json",
        "Accept" to "application/json",
    )
}

/**
 * Brand-channel delegation for a signed-in browse (0.8.2): a Google
 * account can carry several youtubei identities (the bare Google
 * identity plus one per brand channel). [authUser] is the identity's
 * index, sent as the `X-Goog-AuthUser` header; [pageId] is the brand
 * identity's page id, sent as the `X-Goog-PageId` header and as
 * `context.user.onBehalfOfUser`. The owner's playlists live on his
 * brand channel, so a browse without delegation can be refused (or
 * answered for the wrong identity) even with a valid Bearer token.
 * Captured from the account-menu identity list at sign-in adoption.
 */
data class BrowseDelegation(
    val authUser: Int,
    val pageId: String?,
)

object YoutubeiContexts {

    /**
     * The YouTube Music web client. Used for browse, search and next.
     * Proven live 2026-10-23 against every Phase 1 browse surface.
     */
    val WEB_REMIX = YoutubeiContext(
        clientName = "WEB_REMIX",
        clientVersion = "1.20241127.01.00",
        apiKey = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30",
        host = "music.youtube.com",
        userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
    )

    /**
     * The iOS client. Used for player requests only: it is the context
     * that answers anonymously with direct (unciphered) stream URLs.
     * Version 20.10.4 proven live 2026-10-23 (playability OK, 27 direct
     * formats); the older 19.29.1 is refused with HTTP 400
     * "Precondition check failed." — keep this version fresh.
     */
    val IOS = YoutubeiContext(
        clientName = "IOS",
        clientVersion = "20.10.4",
        apiKey = "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc",
        host = "www.youtube.com",
        userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_1 like Mac OS X)",
        deviceMake = "Apple",
        deviceModel = "iPhone16,2",
        osName = "iPhone",
        osVersion = "18.3.1.22D72",
    )

    /**
     * The Android client, the anonymous road's second context. Proven
     * live 2026-10-23 from the sandbox on a track the owner's phone saw
     * the iOS stream gate refuse (itag 251 served, bounded fetch 206):
     * some refusals are network-identity-specific, so the anonymous
     * road cascades across contexts before giving up.
     */
    val ANDROID = YoutubeiContext(
        clientName = "ANDROID",
        clientVersion = "20.31.34",
        apiKey = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
        host = "www.youtube.com",
        userAgent = "com.google.android.youtube/20.31.34 (Linux; U; Android 14; en_US)",
        osName = "Android",
        osVersion = "14",
        androidSdkVersion = 34,
    )

    /**
     * The official YouTube Music Android app's context. This is the
     * context the OAuth Bearer session rides (0.7.0 Google sign-in):
     * Google's own music app authenticates its youtubei calls exactly
     * this way — this context plus an `Authorization: Bearer` header.
     * It shares the ANDROID client's API key (the key belongs to the
     * youtubei surface, not to one client name). Proven live
     * 2026-10-27 from the sandbox: `FEmusic_home` answered 200 with
     * this context, and a deliberately bad Bearer was refused 401 —
     * the surface enforces OAuth Bearer as its auth mechanism.
     *
     * 0.8.2 (2026-10-30): version moved 5.26.1 → 8.10.52. Probes that
     * day showed all three versions (5.26.1 / 7.29.0 / 8.10.52)
     * behaving identically on the music browse surfaces, so currency
     * is NOT what refused the owner's signed-in browse — the bump is
     * hygiene, and the real work is the signed-in browse cascade +
     * brand delegation in [YoutubeiClient].
     */
    val ANDROID_MUSIC = YoutubeiContext(
        clientName = "ANDROID_MUSIC",
        clientVersion = "8.10.52",
        apiKey = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
        host = "music.youtube.com",
        userAgent = "com.google.android.apps.youtube.music/8.10.52 (Linux; U; Android 14; en_US)",
        osName = "Android",
        osVersion = "14",
        androidSdkVersion = 34,
    )

    /**
     * The visionOS client (the Apple Vision Pro's YouTube app).
     * First on the anonymous road since 0.10.1, on measured
     * evidence (live probes, 2026-11-15):
     *
     *  - With an anonymous visitor id on the player request
     *    ([needsVisitorId]) it answers playability OK with direct
     *    stream URLs; without one it refuses LOGIN_REQUIRED
     *    ("Sign in to confirm you're not a bot"). The visitor id
     *    the existing `visitor_id` endpoint serves satisfies the
     *    gate — no cookies, no account.
     *  - Its stream URLs are CLASSIC googlevideo URLs
     *    ([classicStreamUrls]): a plain GET returns 200 with the
     *    full body, open-ended ranges return 206 to EOF, and
     *    bounded windows serve at any offset. Full-track
     *    downloads through this context's URLs completed
     *    byte-exact across a 12-track battery.
     *  - The iOS and Android contexts' URLs no longer behave
     *    that way in current YouTube: their GVS URLs are
     *    PO-token-gated (the ecosystem's policy tables list the
     *    iOS client's GVS PO token as REQUIRED), and without a
     *    token the server refuses unbounded fetches (403) and
     *    serves only bounded windows up to roughly the first
     *    megabyte before refusing the rest — the server half of
     *    the 0.10.0 device defect ("songs stop at ~32 seconds":
     *    the app half was the player believing the first shaped
     *    window was the whole stream). Those contexts stay on
     *    the road as fallbacks — a track visionOS refuses can
     *    still be served by them, degraded exactly as 0.10.0
     *    behaved everywhere.
     *
     * Client shape mirrors the public visionOS client record
     * (version 1.02, RealityDevice17,1); it rides the iOS
     * family's API key, the pairing the ecosystem's clients use.
     * "Made for kids" videos are not served by this client —
     * the cascade covers those via the fallbacks.
     */
    val VISIONOS = YoutubeiContext(
        clientName = "VISIONOS",
        clientVersion = "1.02",
        apiKey = "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc",
        host = "www.youtube.com",
        userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) " +
            "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        deviceMake = "Apple",
        deviceModel = "RealityDevice17,1",
        osName = "visionOS",
        osVersion = "26.5.23O471",
        needsVisitorId = true,
        classicStreamUrls = true,
    )

    /**
     * The anonymous playback road, in order: contexts are tried one by
     * one at resolution level and the first that serves wins.
     */
    val ANONYMOUS_ROAD: List<YoutubeiContext> = listOf(VISIONOS, IOS, ANDROID)
}

/**
 * The pinned search filters. The params strings are the ones the API
 * itself publishes in the search response's filter chips; Songs, Videos,
 * Albums and Artists are fixture-verified against the recorded search
 * response (captured 2026-10-23).
 */
object SearchFilters {
    val ALL = SearchFilter("All", null)
    val SONGS = SearchFilter("Songs", "EgWKAQIIAWoSEAQQAxAJEAUQChAQEBUQDhAR")
    val VIDEOS = SearchFilter("Videos", "EgWKAQIQAWoSEAQQAxAJEAUQChAQEBUQDhAR")
    val ALBUMS = SearchFilter("Albums", "EgWKAQIYAWoSEAQQAxAJEAUQChAQEBUQDhAR")
    val ARTISTS = SearchFilter("Artists", "EgWKAQIgAWoSEAQQAxAJEAUQChAQEBUQDhAR")

    // Pinned from API convention, fixture-unverified: the recorded search
    // fixture's chip row has no "Playlists" chip (it carries "Community
    // playlists" and "Featured playlists" instead, with different params).
    val PLAYLISTS = SearchFilter("Playlists", "EgWKAQIoAWoSEAQQAxAJEAUQChAQEBUQDhAR")

    val ALL_FILTERS: List<SearchFilter> = listOf(ALL, SONGS, VIDEOS, ALBUMS, ARTISTS, PLAYLISTS)
}
