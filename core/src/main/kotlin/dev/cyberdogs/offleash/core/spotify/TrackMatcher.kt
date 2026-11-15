package dev.cyberdogs.offleash.core.spotify

import dev.cyberdogs.offleash.core.model.Track
import kotlin.math.abs

/**
 * Scores a YouTube Music search candidate against the Spotify
 * track it might be (0.10.0 import matching).
 *
 * The score is a weighted sum in [0, 1]:
 *  - title similarity (0.45) — normalized token similarity, with
 *    the noise both catalogs decorate titles with stripped first
 *    ("(Remastered 2011)", "[Official Audio]", "feat. …" tails);
 *  - artist match (0.30) — the strongest signal after the title:
 *    full when a Spotify artist appears in the candidate's artist
 *    list (or its title, where topic uploads carry it), scaled by
 *    how many of the Spotify artists are found;
 *  - duration (0.25) — full inside a tight ±2s window, fading to
 *    zero at ±15s; a candidate with no stated duration earns half
 *    the duration weight rather than being punished for a gap in
 *    the source data.
 *
 * When two candidates land within [TIE_WINDOW] of each other, the
 * one that looks like the official audio wins the tie: a title
 * carrying a live / cover / karaoke / video marker the Spotify
 * title doesn't carry is demoted, and a candidate whose album is
 * named (topic uploads carry the album; video rips usually don't)
 * is preferred. Below [MATCH_THRESHOLD] there is no match — the
 * import reports the song as unmatched instead of guessing,
 * because a wrong song in a playlist is worse than an honest gap.
 */
object TrackMatcher {

    /** Minimum score for a candidate to count as the same song. */
    const val MATCH_THRESHOLD: Double = 0.62

    /** Scores closer than this are decided by the official-audio tie-breaks. */
    const val TIE_WINDOW: Double = 0.05

    private const val TITLE_WEIGHT = 0.45
    private const val ARTIST_WEIGHT = 0.30
    private const val DURATION_WEIGHT = 0.25

    /** Words that mark a non-official version when the source title lacks them. */
    private val VERSION_MARKERS = listOf(
        "live", "cover", "karaoke", "tribute", "instrumental",
        "sped up", "slowed", "nightcore", "8d audio", "reverb",
        "music video", "official video", "lyric video", "visualizer",
    )

    private val NOISE_BRACKETS = Regex(
        "\\((?:remaster(?:ed)?[^)]*|official[^)]*|feat\\.[^)]*|ft\\.[^)]*|" +
            "with [^)]*|from [^)]*|mono|stereo|single version|radio edit|" +
            "\\d{4} remaster[^)]*)\\)",
        RegexOption.IGNORE_CASE,
    )
    private val NOISE_SQUARE = Regex(
        "\\[(?:official[^]]*|audio|video|lyric[^]]*|hd|4k)\\]",
        RegexOption.IGNORE_CASE,
    )
    private val FEAT_TAIL = Regex(
        "\\s+(?:-|–|—)?\\s*(?:feat\\.|ft\\.)\\s+.*$",
        RegexOption.IGNORE_CASE,
    )
    private val NON_WORD = Regex("[^a-z0-9 ]+")

    /** The best candidate for [source] in [candidates], or null when none is confident. */
    fun bestMatch(source: SpotifyTrackEntry, candidates: List<Track>): Track? {
        val scored = candidates
            .map { candidate -> candidate to score(source, candidate) }
            .filter { (_, value) -> value >= MATCH_THRESHOLD }
            .sortedWith { a, b ->
                val delta = b.second - a.second
                when {
                    abs(delta) > TIE_WINDOW -> if (delta > 0) 1 else -1
                    else -> tieBreak(source, a.first, b.first)
                }
            }
        return scored.firstOrNull()?.first
    }

    /** The 0..1 confidence that [candidate] is the same recording as [source]. */
    fun score(source: SpotifyTrackEntry, candidate: Track): Double {
        val titleScore = tokenSimilarity(
            normalizeTitle(source.title),
            normalizeTitle(candidate.title),
        )
        val artistScore = artistScore(source, candidate)
        val durationScore = durationScore(source.durationSeconds, candidate.durationSeconds)
        return TITLE_WEIGHT * titleScore + ARTIST_WEIGHT * artistScore + DURATION_WEIGHT * durationScore
    }

    /**
     * Orders two near-tied candidates: fewer version markers the
     * source doesn't carry first, then the one carrying an album
     * name (the topic-upload shape), then the higher raw score is
     * kept by the caller's stable sort.
     */
    private fun tieBreak(source: SpotifyTrackEntry, a: Track, b: Track): Int {
        val markerDelta = versionMarkerPenalty(source, a) - versionMarkerPenalty(source, b)
        if (markerDelta != 0) return markerDelta
        val aAlbum = if (a.album.isNullOrBlank()) 0 else 1
        val bAlbum = if (b.album.isNullOrBlank()) 0 else 1
        return bAlbum - aAlbum
    }

    private fun versionMarkerPenalty(source: SpotifyTrackEntry, candidate: Track): Int {
        val sourceTitle = source.title.lowercase()
        val candidateTitle = candidate.title.lowercase()
        return VERSION_MARKERS.count { marker ->
            marker in candidateTitle && marker !in sourceTitle
        }
    }

    private fun artistScore(source: SpotifyTrackEntry, candidate: Track): Double {
        if (source.artists.isEmpty()) return 0.0
        val candidateArtists = candidate.artists.map { normalize(it) }
        val candidateTitle = normalize(candidate.title)
        var found = 0.0
        for (artist in source.artists) {
            val wanted = normalize(artist)
            if (wanted.isEmpty()) continue
            val hit = candidateArtists.any { it == wanted || it.contains(wanted) || wanted.contains(it) } ||
                candidateTitle.contains(wanted)
            if (hit) found += 1.0
        }
        return found / source.artists.size
    }

    private fun durationScore(sourceSeconds: Int, candidateSeconds: Int?): Double {
        if (candidateSeconds == null) return 0.5
        if (sourceSeconds <= 0) return 0.5
        return when (val delta = abs(sourceSeconds - candidateSeconds)) {
            in 0..2 -> 1.0
            in 3..5 -> 0.8
            in 6..10 -> 0.5
            in 11..15 -> 0.25
            else -> 0.0
        }
    }

    /** Dice coefficient over the word sets of two normalized titles. */
    private fun tokenSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val aTokens = a.split(' ').filter { it.isNotEmpty() }.toSet()
        val bTokens = b.split(' ').filter { it.isNotEmpty() }.toSet()
        if (aTokens.isEmpty() || bTokens.isEmpty()) return 0.0
        val shared = aTokens.intersect(bTokens).size
        return 2.0 * shared / (aTokens.size + bTokens.size)
    }

    /**
     * The comparable form of a title: decorations both catalogs
     * add ("(Remastered)", "[Official Audio]", "feat." tails,
     * " - Single" suffixes) removed, punctuation folded away.
     */
    fun normalizeTitle(title: String): String {
        var out = title
            .replace(NOISE_BRACKETS, " ")
            .replace(NOISE_SQUARE, " ")
            .replace(FEAT_TAIL, " ")
        // A trailing " - <something>" segment is usually a version
        // tag (" - Radio Edit", " - Live"); keep the head only when
        // the tail carries a version marker, so genuine two-part
        // titles survive untouched.
        val dash = out.indexOf(" - ")
        if (dash > 0) {
            val tail = out.substring(dash + 3).lowercase()
            if (VERSION_MARKERS.any { it in tail } || "remaster" in tail || "edit" in tail) {
                out = out.substring(0, dash)
            }
        }
        return normalize(out)
    }

    /** Lowercase, punctuation-free, single-spaced form used for comparisons. */
    fun normalize(text: String): String =
        text.lowercase()
            .replace(NON_WORD, " ")
            .split(' ')
            .filter { it.isNotEmpty() }
            .joinToString(" ")
}
