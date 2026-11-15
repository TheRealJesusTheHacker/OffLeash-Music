package dev.cyberdogs.offleash.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Spotify import contract (0.10.0), pinned in the census
 * style of the account-free contract:
 *
 *  - ABSENCE: this feature is link-based and account-free by the
 *    owner's order. No Spotify login surface, no OAuth/PKCE
 *    machinery, no client id, no token storage may exist in the
 *    import feature's own files — and the manifest may not grow
 *    an auth redirect route for it. (The dormant `:core` auth
 *    engine from the pre-0.9.0 era is out of scope here exactly
 *    as the account-free contract scopes it: unreachable and
 *    unreferenced by this feature.)
 *  - PRESENCE: the three entry points and the honest-report
 *    copy the feature promises are wired, not decorative — the
 *    Library card, the share target, and the report's ceiling
 *    and unmatched lines all exist in the shipped sources.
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
            "accesstoken",
            "refreshtoken",
            "bearer",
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
    fun theFeatureReadsOnlyThePublicEmbed() {
        val link = read("core/src/main/kotlin/dev/cyberdogs/offleash/core/spotify/SpotifyLink.kt")
        assertTrue(link.contains("open.spotify.com/embed/playlist/"))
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
    fun versionIs0100() {
        val gradle = read("app/build.gradle.kts")
        assertTrue(gradle.contains("versionCode = 27"))
        assertTrue(gradle.contains("versionName = \"0.10.0\""))
    }
}
