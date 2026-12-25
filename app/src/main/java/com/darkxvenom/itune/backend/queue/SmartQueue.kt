package com.darkxvenom.itune.backend.queue

import android.content.Context
import android.content.SharedPreferences
import com.darkxvenom.itune.backend.MusicBackend
import com.darkxvenom.itune.backend.MusicCacheManager
import com.darkxvenom.itune.backend.MusicTrack
import com.darkxvenom.itune.data.library.LibraryStore
import com.darkxvenom.itune.data.library.ListeningProfileStore
import com.darkxvenom.itune.data.library.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.random.Random

/**
 * Builds the endless queue from several signals at once: the radio of what is playing, radios seeded
 * from liked and most-played songs, favourite artists and liked songs, minus what the user skips.
 */
object SmartQueue {
    private const val PREFS = "itune_smart_queue"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SONG_SKIPS = "song_skips"
    private const val KEY_ARTIST_SKIPS = "artist_skips"
    private const val MAX_SKIP_ENTRIES = 300
    private const val BATCH_SIZE = 15
    private const val SOURCE_TIMEOUT_MS = 12_000L
    private val youtubeId = Regex("[A-Za-z0-9_-]{11}")

    private var prefs: SharedPreferences? = null

    fun ensureInit(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }
    }

    var isEnabled: Boolean
        get() = prefs?.getBoolean(KEY_ENABLED, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_ENABLED, value)?.apply()
        }

    /** Learns from how far a song got before the user moved on. */
    fun onTrackLeft(track: MusicTrack, positionMs: Long, durationMs: Long) {
        if (durationMs <= 0L || positionMs < 1_500L) return
        if (SettingsStore.isPauseListeningHistory()) return
        val heard = positionMs.toDouble() / durationMs
        val delta = when {
            heard < 0.3 -> 1
            heard > 0.8 -> -1
            else -> return
        }
        bump(KEY_SONG_SKIPS, track.id, delta)
        bump(KEY_ARTIST_SKIPS, SmartQueueRanker.primaryArtist(track.artists), delta)
    }

    private fun readCounts(key: String): Map<String, Int> = runCatching {
        val json = JSONObject(prefs?.getString(key, null) ?: "{}")
        json.keys().asSequence().associateWith { json.optInt(it) }
    }.getOrDefault(emptyMap())

    private fun bump(key: String, entry: String, delta: Int) {
        if (entry.isBlank()) return
        val counts = LinkedHashMap(readCounts(key))
        val value = ((counts.remove(entry) ?: 0) + delta).coerceAtMost(5)
        if (value > 0) counts[entry] = value
        while (counts.size > MAX_SKIP_ENTRIES) counts.remove(counts.keys.first())
        prefs?.edit()?.putString(key, JSONObject(counts as Map<*, *>).toString())?.apply()
    }

    suspend fun nextBatch(context: Context, seed: MusicTrack, queued: List<MusicTrack>): List<MusicTrack> =
        withContext(Dispatchers.IO) {
            ensureInit(context)
            LibraryStore.ensureInit(context)
            ListeningProfileStore.ensureInit(context)

            val liked = LibraryStore.likedSongs.value.map { it.toMusicTrack() }
            val topSongs = ListeningProfileStore.topSongs(60)
            val topArtists = ListeningProfileStore.topArtists(30)
            val profile = buildProfile(liked, topSongs, topArtists)
            val offline = SettingsStore.state.value.offlineMode

            val candidates = if (offline) {
                offlineCandidates(liked)
            } else {
                onlineCandidates(seed, queued, liked, topSongs, topArtists)
            }
            val now = System.currentTimeMillis()
            val batch = SmartQueueRanker.rank(candidates, profile, queued, BATCH_SIZE, now)
            batch.ifEmpty {
                // Everything was heard recently: allow repeats of older songs rather than stopping.
                SmartQueueRanker.rank(candidates, profile.copy(lastPlayedMs = emptyMap()), queued.takeLast(20), BATCH_SIZE, now)
            }
        }

    private fun buildProfile(
        liked: List<MusicTrack>,
        topSongs: List<ListeningProfileStore.SongStat>,
        topArtists: List<ListeningProfileStore.ArtistStat>,
    ): TasteProfile {
        val affinity = HashMap<String, Double>()
        val maxPlayScore = topArtists.maxOfOrNull { it.score }?.takeIf { it > 0 } ?: 1.0
        topArtists.forEach { affinity[it.key] = 0.6 * (it.score / maxPlayScore) }
        val likedByArtist = liked.groupingBy { SmartQueueRanker.primaryArtist(it.artists) }.eachCount()
        val maxLiked = likedByArtist.values.maxOrNull() ?: 1
        likedByArtist.forEach { (artist, count) ->
            if (artist.isNotBlank()) affinity[artist] = (affinity[artist] ?: 0.0) + 0.4 * count / maxLiked
        }
        return TasteProfile(
            artistAffinity = affinity,
            likedIds = liked.mapTo(HashSet()) { it.id },
            playCounts = topSongs.associate { it.id to it.plays },
            lastPlayedMs = topSongs.associate { it.id to it.lastPlayedMs },
            songSkips = readCounts(KEY_SONG_SKIPS),
            artistSkips = readCounts(KEY_ARTIST_SKIPS),
        )
    }

    private fun offlineCandidates(liked: List<MusicTrack>): List<QueueCandidate> {
        val likedIds = liked.mapTo(HashSet()) { it.id }
        return MusicCacheManager.cachedTracks.toList().shuffled().map {
            val source = if (it.id in likedIds) QueueSource.LIKED else QueueSource.ARTIST
            QueueCandidate(it.toMusicTrack(), source, Random.nextDouble())
        }
    }

    private suspend fun onlineCandidates(
        seed: MusicTrack,
        queued: List<MusicTrack>,
        liked: List<MusicTrack>,
        topSongs: List<ListeningProfileStore.SongStat>,
        topArtists: List<ListeningProfileStore.ArtistStat>,
    ): List<QueueCandidate> = coroutineScope {
        fun radio(videoId: String, source: QueueSource) = async {
            fetch(source) { MusicBackend.fetchRadioQueue(videoId) }
        }

        val jobs = mutableListOf(
            async {
                fetch(QueueSource.CURRENT_RADIO) {
                    // Local, SMB and custom-source songs have no YouTube id: find a matching one first.
                    val id = seed.id.takeIf { youtubeId.matches(it) }
                        ?: MusicBackend.searchMusic("${seed.title} ${seed.artists}").firstOrNull()?.id
                    if (id == null) emptyList() else MusicBackend.fetchRadioQueue(id)
                }
            },
        )
        queued.lastOrNull { it.id != seed.id && youtubeId.matches(it.id) }
            ?.let { jobs.add(radio(it.id, QueueSource.TAIL_RADIO)) }

        // Two different taste seeds each time keeps the queue from circling the same songs.
        (liked.map { it.id }.shuffled().take(8) + topSongs.take(12).map { it.id })
            .distinct()
            .filter { it != seed.id && youtubeId.matches(it) }
            .shuffled()
            .take(2)
            .forEach { jobs.add(radio(it, QueueSource.TASTE_RADIO)) }

        topArtists.take(6).randomOrNull()?.let { artist ->
            jobs.add(async { fetch(QueueSource.ARTIST) { MusicBackend.searchMusic(artist.name) } })
        }

        val likedSample = liked.shuffled().take(12).map { QueueCandidate(it, QueueSource.LIKED, Random.nextDouble()) }
        jobs.awaitAll().flatten() + likedSample
    }

    private suspend fun fetch(source: QueueSource, load: suspend () -> List<MusicTrack>): List<QueueCandidate> {
        val tracks = try {
            withTimeoutOrNull(SOURCE_TIMEOUT_MS) { load() }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        return tracks.mapIndexed { index, track ->
            QueueCandidate(track, source, index.toDouble() / tracks.size)
        }
    }
}
