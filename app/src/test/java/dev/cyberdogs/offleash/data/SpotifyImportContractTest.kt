package dev.cyberdogs.offleash.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Spotify import contract (0.10.0; amended 0.10.1), pinned in
 * the census style of the account-free contract:
 *
 *  - ABSENCE: this feature is link-based and account-free by the
 *    owner's order. No Spotify login surface, no OAuth/PKCE
 *    machinery, no client id, no refresh token, and no token
 *    STORAGE may exist in the import feature's own files — and
 *    the manifest may not grow an auth redirect route for it.
 *    (The dormant `:core` auth engine from the pre-0.9.0 era is
 *    out of scope here exactly as the account-free contract
 *    scopes it: unreachable and unreferenced by this feature.)
 *  - THE 0.10.1 AMENDMENT, stated plainly: whole-playlist import
 *    (the owner's order) reads past the embed page's 100-song
 *    cap through the same anonymous partner channel the embed
 *    player itself uses, and that channel requires the embed
 *    runtime's ANONYMOUS access token. That token is not a user
 *    credential: it names no user, is minted by Spotify for
 *    embed visitors, expires within the hour, is fetched per
 *    import, and is never stored. The 0.10.0 blanket ban on the
 *    words for it is therefore replaced by scoped pins: the
 *    token's ONLY source is the embed token endpoint, the login
 *    machinery stays banned absolutely, and no storage shape
 *    may appear in the reader.
 *  - PRESENCE: the three entry points and the honest-report
 *    copy the feature promises are wired, not decorative — the
 *    Library card, the share target, and the report's partial-
 *    read and unmatched lines all exist in the shipped sources.
 */
class SpotifyImportContractTest {

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        while (true) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile ?: error("repo root not found")
        }
    }

    private fun read(path: String): String = File(repoRoot(), path).readText()

    private val featureFiles = listOf(
        "core/src/main/kotlin/dev/cyberdogs/offleash/core/spotify/SpotifyLink.kt",
        "core/src/main/kotlin/dev/cyberdogs/offleash/core/spotify/SpotifyEmbed.kt",
        "core/src/main/kotlin/dev/cyberdogs/offleash/core/spotify/TrackMatcher.kt",
        "app/src/main/java/dev/cyberdogs/offleash/data/SpotifyImport.kt",
        "app/src/main/java/dev/cyberdogs/offleash/ui/library/SpotifyImportScreen.kt",
    )

    @Test
    fun noLoginOAuthOrTokenMachineryInTheFeature() {
        val banned = listOf(
            "accounts.spotify.com",
            "oauth",
            "pkce",
            "client_id",
            "clientid",
            "refreshtoken",
        )
        for (path in featureFiles) {
            val text = read(path).lowercase()
            for (term in banned) {
                assertFalse("$path must not contain '$term'", text.contains(term))
            }
        }
        val manifest = read("app/src/main/AndroidManifest.xml")
        assertFalse(manifest.contains("spotify"))
    }

    @Test
    fun theOnlyTokenIsTheEmbedsAnonymousOneAndItIsNeverStored() {
        val reader = read("core/src/main/kotlin/dev/cyberdogs/offleash/core/spotify/SpotifyEmbed.kt")
        // Its one source: the embed runtime's anonymous-token endpoint.
        assertTrue(reader.contains("open.spotify.com/embed/api/token"))
        // No storage shape may appear in the reader: the token
        // lives in a local val for one import and nowhere else.
        for (shape in listOf("SharedPreferences", "putString", "java.io.File", "writeText")) {
            assertFalse("the reader must not store the token ($shape)", reader.contains(shape))
        }
        // The authenticated Web API host stays banned in the
        // whole feature (the partner host is a different string
        // and a different, anonymous channel).
        for (path in featureFiles) {
            assertFalse(
                "$path must not touch the authenticated Web API",
                read(path).contains("api.spotify.com"),
            )
        }
    }

    @Test
    fun theFeatureReadsThePublicEmbedAndItsOwnAnonymousChannel() {
        val link = read("core/src/main/kotlin/dev/cyberdogs/offleash/core/spotify/SpotifyLink.kt")
        assertTrue(link.contains("open.spotify.com/embed/playlist/"))
        val reader = read("core/src/main/kotlin/dev/cyberdogs/offleash/core/spotify/SpotifyEmbed.kt")
        assertTrue(reader.contains("api-partner.spotify.com"))
        val engine = read("app/src/main/java/dev/cyberdogs/offleash/data/SpotifyImport.kt")
        assertFalse(engine.contains("api.spotify.com"))
    }

    @Test
    fun entryPointsAreWired() {
        val library = read("app/src/main/java/dev/cyberdogs/offleash/ui/library/LibraryScreen.kt")
        assertTrue(library.contains("Import from Spotify"))
        assertTrue(library.contains("onImportClick"))
        val manifest = read("app/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("android.intent.action.SEND"))
        assertTrue(manifest.contains("text/plain"))
        val root = read("app/src/main/java/dev/cyberdogs/offleash/ui/OffleashRoot.kt")
        assertTrue(root.contains("spotifyImport"))
        assertTrue(root.contains("SpotifyImportScreen"))
        val activity = read("app/src/main/java/dev/cyberdogs/offleash/MainActivity.kt")
        assertTrue(activity.contains("pendingSpotifyShare"))
    }

    @Test
    fun honestReportCopyShips() {
        val screen = read(
            "app/src/main/java/dev/cyberdogs/offleash/ui/library/SpotifyImportScreen.kt",
        )
        // The not-public explanation, in the owner's prescribed shape.
        assertTrue(screen.contains("That playlist isn't public"))
        assertTrue(screen.contains("turn on Public"))
        // The ceiling is stated, not hidden.
        assertTrue(screen.contains("first 100"))
        // Unmatched songs are listed, not dropped.
        assertTrue(screen.contains("Couldn't find these on YouTube Music"))
        // Liked Songs guidance.
        assertTrue(screen.contains("For your Liked Songs"))
        // No account framing anywhere on the screen.
        assertFalse(screen.contains("Sign in"))
        assertFalse(screen.contains("log in", ignoreCase = true))
    }

    @Test
    fun versionIs0101() {
        val gradle = read("app/build.gradle.kts")
        assertTrue(gradle.contains("versionCode = 28"))
        assertTrue(gradle.contains("versionName = \"0.10.1\""))
    }
}
