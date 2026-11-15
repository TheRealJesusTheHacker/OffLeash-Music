package dev.cyberdogs.offleash.core.spotify

/**
 * Finding the playlist id inside whatever the listener pastes or
 * shares (0.10.0, "Import from Spotify").
 *
 * Accepted shapes, all carrying Spotify's 22-character base62 id:
 *  - `https://open.spotify.com/playlist/<id>` — with or without
 *    query parameters (`?si=…`, `?utm_source=…`), a locale segment
 *    (`/intl-en/playlist/…`), the legacy `/user/<name>/playlist/…`
 *    path, or the `/embed/playlist/…` form;
 *  - `spotify:playlist:<id>`;
 *  - either of the above embedded in surrounding share text (the
 *    Spotify app's share sheet sends the bare link; other apps wrap
 *    it in words, so the search runs over the whole text, not just
 *    a trimmed whole-string match).
 *
 * Nothing else is accepted: an album/track/artist link, a
 * truncated id, or random text yields null and the import screen
 * says so in plain language. This is parsing only — no network, no
 * account, no token is involved anywhere in this feature.
 */
object SpotifyLink {

    private val LINK_PATTERN = Regex(
        "(?:open\\.spotify\\.com/(?:embed/|intl-[a-z]{2}(?:-[a-z]{2})?/|user/[^/\\s]+/)?playlist/|spotify:playlist:)([A-Za-z0-9]{22})(?![A-Za-z0-9])",
    )

    /** The playlist id inside [text], or null when there isn't one. */
    fun extractPlaylistId(text: String): String? =
        LINK_PATTERN.find(text)?.groupValues?.get(1)

    /** True when [text] carries an importable playlist link. */
    fun containsPlaylistLink(text: String): Boolean = extractPlaylistId(text) != null

    /** The public embed URL the reader fetches for [playlistId]. */
    fun embedUrl(playlistId: String): String =
        "https://open.spotify.com/embed/playlist/$playlistId"
}
