package dev.cyberdogs.offleash.ui.library

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.cyberdogs.offleash.AppContainer
import dev.cyberdogs.offleash.core.error.NetworkFailure
import dev.cyberdogs.offleash.core.spotify.SpotifyLink
import dev.cyberdogs.offleash.data.SpotifyImporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Import from Spotify (0.10.0): paste or share a public playlist
 * link, and its songs are found on YouTube Music and saved as a
 * local playlist — full songs, ad-free, played by OffLeash like
 * everything else here. No Spotify account, no sign-in: the
 * import reads the playlist's public page.
 *
 * The screen is a small state machine — entry, reading/matching
 * with progress and a working Cancel, and a report that names
 * exactly what landed, what was already there, and what couldn't
 * be matched (listed by name, never silently dropped).
 */
private sealed interface ImportUiState {
    data object Entry : ImportUiState
    data class Working(val done: Int, val total: Int) : ImportUiState
    data class Done(val report: SpotifyImporter.Report) : ImportUiState
    data class Failed(val message: String) : ImportUiState
}

@Composable
fun SpotifyImportScreen(
    container: AppContainer,
    initialLink: String = "",
    onOpenPlaylist: (String) -> Unit = {},
    onDone: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var link by remember { mutableStateOf(initialLink) }
    var linkError by remember { mutableStateOf<String?>(null) }
    var state by remember { mutableStateOf<ImportUiState>(ImportUiState.Entry) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun startImport() {
        val playlistId = SpotifyLink.extractPlaylistId(link)
        if (playlistId == null) {
            linkError = "That doesn't look like a Spotify playlist link. " +
                "In Spotify, open the playlist, tap Share, then Copy link, and paste it here."
            return
        }
        linkError = null
        state = ImportUiState.Working(done = 0, total = 0)
        job = scope.launch {
            try {
                when (val outcome = container.spotifyImporter.import(playlistId) { done, total ->
                    state = ImportUiState.Working(done = done, total = total)
                }) {
                    is SpotifyImporter.Outcome.Done -> state = ImportUiState.Done(outcome.report)
                    SpotifyImporter.Outcome.NotPublic -> state = ImportUiState.Failed(
                        "That playlist isn't public — in Spotify, open the playlist, " +
                            "tap …, and turn on Public, then try again.",
                    )
                    is SpotifyImporter.Outcome.Unreadable -> state = ImportUiState.Failed(
                        "Spotify's page came back in a shape OffLeash doesn't understand " +
                            "yet, so nothing was imported. Trying again later is safe.",
                    )
                }
            } catch (e: CancellationException) {
                state = ImportUiState.Entry
            } catch (e: NetworkFailure) {
                state = ImportUiState.Failed(
                    "Couldn't reach Spotify — check your connection and try again.",
                )
            } catch (e: Exception) {
                state = ImportUiState.Failed(
                    "Something went wrong while importing, so nothing was saved. " +
                        "Trying again is safe.",
                )
            }
        }
    }

    when (val current = state) {
        ImportUiState.Entry -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
            ) {
                Text(
                    text = "Import from Spotify",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Paste a Spotify playlist link and OffLeash will find " +
                        "its songs on YouTube Music and save them here as one of " +
                        "your playlists — the whole songs, ad-free. No Spotify " +
                        "account or sign-in is needed; the playlist just has to " +
                        "be public.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(16.dp))
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it; linkError = null },
                    label = { Text("Spotify playlist link") },
                    placeholder = { Text("https://open.spotify.com/playlist/…") },
                    isError = linkError != null,
                    supportingText = linkError?.let { message -> { Text(message) } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { startImport() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { startImport() },
                    enabled = link.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Import playlist") }
                Spacer(Modifier.height(24.dp))
                Text(
                    text = "For your Liked Songs: in Spotify, select all of them, " +
                        "add them to a new playlist, make it Public, then import " +
                        "its link here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Playlists of any size import whole — OffLeash reads " +
                        "every song Spotify lists publicly, not just the first page.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        is ImportUiState.Working -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(48.dp))
                CircularProgressIndicator(Modifier.size(40.dp))
                Spacer(Modifier.height(16.dp))
                Text(
                    text = if (current.total > 0) {
                        "Finding your songs… ${current.done} of ${current.total}"
                    } else {
                        "Reading the playlist…"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Each song is matched on YouTube Music before it's saved.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(24.dp))
                OutlinedButton(onClick = { job?.cancel() }) { Text("Cancel import") }
            }
        }

        is ImportUiState.Done -> {
            val report = current.report
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
            ) {
                item {
                    Text(
                        text = report.playlistName,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Imported ${report.importedCount} new songs.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (report.alreadyHadCount > 0) {
                        Text(
                            text = "Already had ${report.alreadyHadCount} of them.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!report.listingComplete) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = if (report.playlistTotal != null) {
                                "Spotify lists ${report.playlistTotal} songs in " +
                                    "this playlist, but only ${report.tracksRead} " +
                                    "could be read this time — the rest weren't " +
                                    "imported. Trying again usually gets them."
                            } else {
                                "Spotify's public page only shows the first 100 " +
                                    "songs of a playlist, and the full list " +
                                    "couldn't be loaded this time — this import " +
                                    "covers the first 100."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Row {
                        Button(onClick = { onOpenPlaylist(report.playlistId) }) {
                            Text("Open playlist")
                        }
                        Spacer(Modifier.width(12.dp))
                        OutlinedButton(onClick = onDone) { Text("Back to Library") }
                    }
                }
                if (report.unmatched.isNotEmpty()) {
                    item {
                        Spacer(Modifier.height(24.dp))
                        Text(
                            text = "Couldn't find these on YouTube Music:",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "They weren't added. You can look for them " +
                                "yourself from the Search tab.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    items(report.unmatched) { entry ->
                        Column(Modifier.padding(vertical = 4.dp)) {
                            Text(
                                text = entry.title,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = entry.artists.joinToString(", "),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }

        is ImportUiState.Failed -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
            ) {
                Text(
                    text = "Import didn't finish",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = current.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(16.dp))
                Button(onClick = { state = ImportUiState.Entry }) { Text("Try again") }
            }
        }
    }
}
