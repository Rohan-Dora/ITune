package com.darkxvenom.itune.backend.queue

import com.darkxvenom.itune.backend.MusicTrack
import kotlin.random.Random

/** Where a candidate came from; [weight] is how much that origin is trusted. */
enum class QueueSource(val weight: Double) {
    CURRENT_RADIO(1.0),
    TASTE_RADIO(0.8),
    TAIL_RADIO(0.65),
    LIKED(0.6),
    ARTIST(0.55),
}

data class QueueCandidate(
    val track: MusicTrack,
    val source: QueueSource,
    /** 0 for the source's first result, close to 1 for its last. */
    val rank: Double,
)

data class TasteProfile(
    /** Lower-case primary artist → 0..1 */
    val artistAffinity: Map<String, Double> = emptyMap(),
    val likedIds: Set<String> = emptySet(),
    val playCounts: Map<String, Int> = emptyMap(),
    val lastPlayedMs: Map<String, Long> = emptyMap(),
    val songSkips: Map<String, Int> = emptyMap(),
    val artistSkips: Map<String, Int> = emptyMap(),
)

/** Pure scoring and ordering for the Smart Queue (no Android or network code). */
object SmartQueueRanker {
    private const val HOUR_MS = 3_600_000L
    private const val ARTIST_SPACING = 3
    private const val MAX_PER_ARTIST = 3

    fun primaryArtist(artists: String): String =
        artists.split(",", "&", " x ", " feat. ", " ft. ").firstOrNull()?.trim()?.lowercase().orEmpty()

    private val bracketed = Regex("[(\\[{].*?[)\\]}]")
    private val noise = Regex("\\b(official|video|audio|lyrics?|lyrical|full song|hd|4k)\\b")
    private val suffix = Regex("\\s[-|–—]\\s.*$|\\|.*$")
    private val nonWord = Regex("[^\\p{L}\\p{M}\\p{N}]+")

    /** Collapses re-uploads, lyric videos and remasters of one song onto one key. */
    fun songKey(track: MusicTrack): String {
        val lower = track.title.lowercase()
        val cleaned = lower.replace(bracketed, " ").replace(suffix, " ").replace(noise, " ")
            .replace(nonWord, "")
        return cleaned.ifEmpty { lower.replace(nonWord, "").ifEmpty { track.id } }
    }

    private class Scored(
        val track: MusicTrack,
        val key: String,
        val artist: String,
        val familiar: Boolean,
        val score: Double,
    )

    fun rank(
        candidates: List<QueueCandidate>,
        profile: TasteProfile,
        queued: List<MusicTrack>,
        size: Int,
        nowMs: Long,
        random: Random = Random.Default,
    ): List<MusicTrack> {
        val queuedIds = queued.mapTo(HashSet()) { it.id }
        val queuedKeys = queued.mapTo(HashSet()) { songKey(it) }

        val pool = candidates
            .filter { it.track.id !in queuedIds && it.track.id.isNotBlank() }
            // Skip jingles and hour-long jukebox uploads.
            .filter { it.track.durationSec == 0L || it.track.durationSec in 45L..720L }
            .groupBy { songKey(it.track) }
            .filterKeys { it !in queuedKeys }
            .mapNotNull { (key, group) ->
                val best = group.maxBy { it.source.weight * (1.0 - 0.5 * it.rank) }
                val track = best.track
                val age = profile.lastPlayedMs[track.id]?.let { nowMs - it }
                if (age != null && age < 6 * HOUR_MS) return@mapNotNull null
                if ((profile.songSkips[track.id] ?: 0) >= 2) return@mapNotNull null

                val artist = primaryArtist(track.artists)
                val liked = track.id in profile.likedIds
                var score = best.source.weight * (1.0 - 0.5 * best.rank)
                score += 0.25 * (group.map { it.source }.distinct().size - 1)
                score += 0.7 * (profile.artistAffinity[artist] ?: 0.0)
                if (liked) score += 0.25
                if (age != null && age < 72 * HOUR_MS) score -= 0.45
                score -= 0.8 * (profile.songSkips[track.id] ?: 0)
                score -= (0.2 * (profile.artistSkips[artist] ?: 0)).coerceAtMost(0.8)
                score += random.nextDouble() * 0.3
                Scored(track, key, artist, liked || (profile.playCounts[track.id] ?: 0) >= 3, score)
            }
            .sortedByDescending { it.score }
            .toMutableList()

        val picked = ArrayList<Scored>(size)
        val recentArtists = ArrayDeque(queued.takeLast(ARTIST_SPACING).map { primaryArtist(it.artists) })
        val perArtist = HashMap<String, Int>()
        var familiarCount = 0
        val familiarLimit = (size + 2) / 3

        while (picked.size < size && pool.isNotEmpty()) {
            fun spaced(s: Scored) = s.artist !in recentArtists
            fun underCap(s: Scored) = (perArtist[s.artist] ?: 0) < MAX_PER_ARTIST
            fun mixOk(s: Scored) = !s.familiar || familiarCount < familiarLimit

            // Every 4th slot brings back a favourite; the rest lean towards discovery.
            val favouriteSlot = picked.size % 4 == 3 && familiarCount < familiarLimit
            val next = (if (favouriteSlot) pool.firstOrNull { it.familiar && spaced(it) && underCap(it) } else null)
                ?: pool.firstOrNull { spaced(it) && underCap(it) && mixOk(it) }
                ?: pool.firstOrNull { spaced(it) && underCap(it) }
                // Never run dry: an "infinite" queue beats perfect variety.
                ?: pool.first()

            pool.remove(next)
            picked.add(next)
            if (next.familiar) familiarCount++
            perArtist[next.artist] = (perArtist[next.artist] ?: 0) + 1
            recentArtists.addLast(next.artist)
            while (recentArtists.size > ARTIST_SPACING) recentArtists.removeFirst()
        }
        return picked.map { it.track }
    }
}
