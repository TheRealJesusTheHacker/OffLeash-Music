# OffLeash Music

**Music with the leash off.** A Cyberdogs YouTube Music client for Android — our own clean implementation, built in the open. In short: YouTube but ad free and able to play in the background.

OffLeash Music is a *client*. It hosts no music, stores no music on any server, and sells nothing. It plays from YouTube Music's own servers through YouTube's unofficial internal API — the same surface the music.youtube.com web app uses. That API is not a public contract: Google can change it at any time, and when that happens this app will break in the open, say so plainly, and get fixed in the open.

If you love the music, subscribe to YouTube Premium — that is how the artists get paid. This app exists because the pack builds its own tools.

**Breed don't fall.**

---

A Cyberdogs project — the unofficial side of Sentinel Safeguard. Inspirations, credited honestly: the category of open YouTube Music clients (SimpMusic, InnerTune and friends) proved the shape of the thing. OffLeash is an independent implementation; no code from those projects lives here.

**Phase 1 (built):** anonymous browse (home / charts / moods & genres) / search with type filters, album & artist & playlist pages, background playback (Media3) with a real play queue (shuffle, repeat), and a replay cache for recently played streams. **Phase 2 (built):** everything else is OffLeash's own — playlists you create in the app (stored on this device, with the songs' real artwork), liked songs, downloads for offline listening, listening history, and a sleep timer. YouTube Music is the music source; the library, the playlists, and the experience are ours. See `docs/SPEC.md` and `docs/ROADMAP.md`.

**New in 0.10.0 — Import from Spotify:** paste or share a public Spotify playlist link and OffLeash reads the playlist's public page (no Spotify account, no sign-in), finds each song on YouTube Music, and saves the matches as one of your local playlists — whole songs, ad-free, played by OffLeash like everything else. Songs it can't match confidently are named in the import report, never guessed; Spotify's public page only lists the first 100 songs of a playlist, and the report says so when that limit is hit.

**Playback truth (proven, not assumed):** anonymous playback works through the **iOS 20.10.4** client context (`com.google.ios.youtube/20.10.4`), which answers player requests with direct, unciphered audio URLs that stream (HTTP 206, real bytes). WEB_REMIX / WEB contexts answer UNPLAYABLE anonymously and are not on the playback path. Proven end-to-end twice: from the sandbox (browse → search → player → ranged stream GET, all green) and again from GitHub CI runners via the `live-smoke` job. If YouTube changes or retires that context, the app names the failure in plain language (`YouTube refused the app's request`) instead of spinning forever — a refused context is a named error, demonstrated by a unit test.

**Build state:** CI runs the full gate on every push to `main` — the `:core` JVM suite (380 tests, pinned to recorded youtubei fixtures) plus the `:app` unit tests (642, run for both flavours), then assembles the debug APK. Downloads are via GitHub Releases — see [Downloads](#downloads) below.

## Downloads

Get OffLeash from [GitHub Releases](https://github.com/TheRealJesusTheHacker/OffLeash-Music/releases) — that page is the download channel. The current release is **v0.10.0** (prerelease, published 2026-11-15), shipping `OffLeash-Hunt-0.10.0-window-hunt1.apk` together with `SHA256SUMS.txt` — verify the APK against the checksums before installing. New in 0.10.0: Import from Spotify (above). The 0.9.0 account-free shape stands — your playlists are built in OffLeash and live on your device, every song shows its real artwork (full-resolution on the player), and the player takes its glow from the cover art. See `docs/AUDITS.md`.

## License

OffLeash Music is free software under the **GNU General Public License v3.0** — the full text is in `LICENSE`. The source is this repo; if you fork it, remix it, or ship it, your version stays open under the same terms. That's the deal: the pack shares its work, and the work stays shared. **Breed don't fall.**
