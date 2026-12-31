package desktop.soundproof

import android.content.FilePrefs
import com.prism.music.data.OfflineMode
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.SoundProofPrefs
import com.prism.music.data.soundproof.LocalOverride
import com.prism.music.data.soundproof.SoundProofStatus
import com.prism.music.data.soundproof.SoundProofSurface
import com.prism.music.data.soundproof.normalizeArtistKey
import com.prism.music.data.soundproof.normalizeArtistSlug
import com.prism.music.data.soundproof.shouldBlockArtist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** How a dump sync is going (the phone's [com.prism.music.data.soundproof.SoundProofSyncState]). */
data class SoundProofSyncState(
    val syncing: Boolean = false,
    val artistCount: Int = 0,
    val lastSyncMs: Long = 0L,
    val lastError: String? = null,
)

/**
 * Desktop SoundProof engine: the phone's [com.prism.music.data.soundproof.SoundProofRepository] adapted to the
 * computer:
 * - HTTP through the app's OkHttp client passed in ([SoundProofClient]);
 * - the phone's prefs names kept as desktop files: `<data>/prefs/soundproof_local.json` (local whitelist/blacklist)
 *   and `<data>/prefs/soundproof_meta.json` (last sync times and artist count), both [FilePrefs];
 * - the dump index and RPC cache under `<data>/soundproof` (`dump_index.tsv`, `rpc_cache.json`);
 * - Offline mode / an injected [online] check stops every network call before it leaves;
 * - every disk or network access runs on [Dispatchers.IO]; in-memory lookups ([statusSync], [blocks],
 *   [overrideOf], [setOverride]) are lock-free or short and safe from any thread.
 *
 * [blocks] covers all surfaces via the phone's [SoundProofPrefs.blocks]: AUTOPLAY, MIXES, QUICK_PICKS and
 * SMART_DOWNLOADS. Callers inject `{ song, surface -> repo.blocks(song, surface) }` where the phone asks
 * `c.soundProof.blocks(song, surface)`.
 */
class SoundProofRepository(
    http: OkHttpClient,
    private val dataDir: File,
    /** Current SoundProof preferences (the app's settings; defaults to the phone's defaults). */
    private val settings: () -> SoundProofPrefs = { AppSettings().soundProof },
    /** Offline mode guard: requests are refused while false. */
    private val online: () -> Boolean = { !OfflineMode.active },
    private val now: () -> Long = System::currentTimeMillis,
    private val client: SoundProofClient = SoundProofClient(http, online),
    private val localPrefs: FilePrefs = FilePrefs(File(File(dataDir, "prefs"), "soundproof_local.json")),
    private val metaPrefs: FilePrefs = FilePrefs(File(File(dataDir, "prefs"), "soundproof_meta.json")),
) {
    @Serializable
    private data class CachedStatus(
        val status: SoundProofStatus,
        val expiresAtMs: Long,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val cacheSerializer = MapSerializer(String.serializer(), CachedStatus.serializer())

    private val dir = File(dataDir, "soundproof")
    private val rpcCacheFile = File(dir, "rpc_cache.json")
    private val dumpIndexFile = File(dir, "dump_index.tsv")

    private val rpcCache = ConcurrentHashMap<String, CachedStatus>()
    private val dumpByKey = ConcurrentHashMap<String, SoundProofStatus>()
    private val dumpBySlug = ConcurrentHashMap<String, SoundProofStatus>()
    private val dumpKeyToSlug = ConcurrentHashMap<String, String>()

    private val warmMutex = Mutex()
    private val syncMutex = Mutex()
    private val prefsLock = Any()
    @Volatile private var dumpLoaded = false
    @Volatile private var rpcLoaded = false

    private val _revision = MutableStateFlow(0L)
    /** Goes up whenever statuses, overrides or the dump change: badges look again. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private val _overrides = MutableStateFlow(readOverrides())
    /** Local whitelist/blacklist by normalized artist key ("white"/"black" in the phone's prefs). */
    val overrides: StateFlow<Map<String, LocalOverride>> = _overrides.asStateFlow()

    private val _syncState = MutableStateFlow(
        SoundProofSyncState(
            syncing = false,
            artistCount = metaPrefs.getInt(KEY_ARTIST_COUNT, 0),
            lastSyncMs = metaPrefs.getLong(KEY_LAST_SYNC_MS, 0L),
            lastError = null,
        ),
    )
    val syncState: StateFlow<SoundProofSyncState> = _syncState.asStateFlow()

    private fun readOverrides(): Map<String, LocalOverride> {
        val out = LinkedHashMap<String, LocalOverride>()
        runCatching {
            for ((k, v) in localPrefs.all) {
                when (v as? String) {
                    "white" -> out[k] = LocalOverride.WHITELIST
                    "black" -> out[k] = LocalOverride.BLACKLIST
                }
            }
        }.onFailure { log("couldn't read local overrides", it) }
        return out
    }

    fun overrideOf(artistName: String): LocalOverride =
        _overrides.value[normalizeArtistKey(artistName)] ?: LocalOverride.NONE

    fun setOverride(artistName: String, override: LocalOverride) {
        val key = normalizeArtistKey(artistName)
        if (key.isBlank()) return
        synchronized(prefsLock) {
            val editor = localPrefs.edit()
            when (override) {
                LocalOverride.WHITELIST -> editor.putString(key, "white")
                LocalOverride.BLACKLIST -> editor.putString(key, "black")
                LocalOverride.NONE -> editor.remove(key)
            }
            editor.apply()
            _overrides.value = readOverrides()
        }
        bumpRevision()
    }

    suspend fun warm() {
        if (dumpLoaded && rpcLoaded) return
        warmMutex.withLock {
            if (!rpcLoaded) {
                withContext(Dispatchers.IO) { loadRpcCache() }
                rpcLoaded = true
            }
            if (!dumpLoaded) {
                withContext(Dispatchers.IO) { loadDumpIndex() }
                dumpLoaded = true
            }
        }
    }

    /** Cached status for [artistName] if known (fresh RPC cache, else the dump), without asking the network. */
    fun statusSync(artistName: String): SoundProofStatus? {
        val key = normalizeArtistKey(artistName)
        if (key.isBlank()) return null
        val t = now()
        rpcCache[key]?.let { cached ->
            if (t < cached.expiresAtMs) return cached.status
            rpcCache.remove(key, cached)
        }
        dumpByKey[key]?.let { return it }
        val slug = normalizeArtistSlug(artistName)
        if (slug.isNotBlank()) {
            dumpBySlug[slug]?.let { return it }
        }
        return null
    }

    /**
     * Whether [song] is blocked on [surface]: false when SoundProof is off or the surface isn't filtered; otherwise
     * true when any of the song's artists is blocked by its local override, or by its status at the cutoff/min votes.
     * Reads only what is cached (call [getStatusLive] or [syncDump] to learn more); never blocks on the network.
     */
    fun blocks(
        song: Song,
        surface: SoundProofSurface,
        prefs: SoundProofPrefs = settings(),
    ): Boolean {
        if (!prefs.blocks(surface)) return false
        val artists = song.artists.map { it.name }.ifEmpty { listOf(song.primaryArtist) }
        return artists.any { name ->
            name.isNotBlank() && shouldBlockArtist(
                status = statusSync(name),
                override = overrideOf(name),
                cutoffPercent = prefs.cutoffPercent,
                minVotes = prefs.minVotes,
            )
        }
    }

    /**
     * The artist's status, asking SoundProof when no fresh cache holds it (or when [forceRefresh]). Network failures
     * fall back to whatever is cached, else an empty status; offline never asks.
     */
    suspend fun getStatusLive(artistName: String, forceRefresh: Boolean = false): SoundProofStatus {
        warm()
        val key = normalizeArtistKey(artistName)
        if (key.isBlank()) return SoundProofStatus()
        if (!forceRefresh) {
            val t = now()
            rpcCache[key]?.let { cached ->
                if (t < cached.expiresAtMs) return cached.status
                rpcCache.remove(key, cached)
            }
        }
        val fetched = client.fetchArtistStatus(artistName)
        return fetched.fold(
            onSuccess = { status ->
                val ttl = ttlMs(status)
                if (ttl > 0L) {
                    rpcCache[key] = CachedStatus(status, now() + ttl)
                    withContext(Dispatchers.IO) { saveRpcCache() }
                }
                dumpByKey[key] = status
                val slug = normalizeArtistSlug(artistName)
                if (slug.isNotBlank()) dumpBySlug[slug] = status
                bumpRevision()
                status
            },
            onFailure = { err ->
                log("fetchArtistStatus($artistName) failed: ${err.message ?: err.javaClass.simpleName}")
                statusSync(artistName) ?: SoundProofStatus()
            },
        )
    }

    /** Sends a vote ("human"/"ai"), then fetches the artist's fresh status. */
    suspend fun vote(artistName: String, voteType: String): Result<SoundProofStatus> {
        val voted = client.castVote(artistName, voteType)
        if (voted.isFailure) return Result.failure(voted.exceptionOrNull() ?: IllegalStateException("Vote failed"))
        val fresh = getStatusLive(artistName, forceRefresh = true)
        return Result.success(fresh)
    }

    /**
     * Syncs the community dump: the full list the first time and weekly, the recent-changes list otherwise. Entries
     * go in memory and in `soundproof/dump_index.tsv`; meta prefs remember the count and last sync times.
     */
    suspend fun syncDump(forceFull: Boolean = false): Result<Int> = syncMutex.withLock {
        warm()
        if (!online()) {
            _syncState.update { it.copy(lastError = "Offline") }
            return@withLock Result.failure(IOException("SoundProof: offline"))
        }
        _syncState.update { it.copy(syncing = true, lastError = null) }
        val t = now()
        val lastFull = metaPrefs.getLong(KEY_LAST_FULL_SYNC_MS, 0L)
        val doFull = forceFull || !dumpIndexFile.exists() || dumpByKey.isEmpty() || (t - lastFull > FULL_SYNC_INTERVAL_MS)
        val result = client.fetchDump(recentOnly = !doFull)
        result.fold(
            onSuccess = { entries ->
                withContext(Dispatchers.IO) {
                    if (doFull) {
                        dumpByKey.clear()
                        dumpBySlug.clear()
                        dumpKeyToSlug.clear()
                    }
                    for (entry in entries) {
                        val key = normalizeArtistKey(entry.name.ifBlank { entry.id })
                        if (key.isBlank()) continue
                        val slug = entry.id.lowercase().trim().ifBlank { normalizeArtistSlug(entry.name) }
                        val status = SoundProofStatus(
                            humanVotes = entry.humanVotes,
                            aiVotes = entry.aiVotes,
                            score = entry.votes,
                            verified = entry.verified,
                            myVote = null,
                            platform = entry.platform.ifBlank { "music" },
                        )
                        dumpByKey[key] = status
                        if (slug.isNotBlank()) {
                            dumpBySlug[slug] = status
                            dumpKeyToSlug[key] = slug
                        }
                    }
                    saveDumpIndex()
                }
                val count = dumpByKey.size
                withContext(Dispatchers.IO) {
                    metaPrefs.edit().apply {
                        putLong(KEY_LAST_SYNC_MS, t)
                        if (doFull) putLong(KEY_LAST_FULL_SYNC_MS, t)
                        putInt(KEY_ARTIST_COUNT, count)
                    }.apply()
                }
                _syncState.value = SoundProofSyncState(
                    syncing = false,
                    artistCount = count,
                    lastSyncMs = t,
                    lastError = null,
                )
                bumpRevision()
                log("synced dump (full=$doFull, entries=${entries.size}, total=$count)")
                Result.success(count)
            },
            onFailure = { err ->
                log("dump sync failed: ${err.message ?: err.javaClass.simpleName}")
                _syncState.update { it.copy(syncing = false, lastError = err.message ?: "Sync failed") }
                Result.failure(err)
            },
        )
    }

    private fun loadRpcCache() {
        if (!rpcCacheFile.exists()) return
        runCatching {
            val raw = rpcCacheFile.readText()
            val decoded = json.decodeFromString(cacheSerializer, raw)
            val t = now()
            decoded.forEach { (k, v) -> if (t < v.expiresAtMs) rpcCache[k] = v }
        }.onFailure { log("failed to load rpc_cache.json", it) }
    }

    private fun saveRpcCache() {
        runCatching {
            val t = now()
            val live = rpcCache.entries.filter { t < it.value.expiresAtMs }.associate { it.key to it.value }
            writeAtomically(rpcCacheFile, json.encodeToString(cacheSerializer, live))
        }.onFailure { log("failed to save rpc_cache.json", it) }
    }

    private fun loadDumpIndex() {
        if (!dumpIndexFile.exists()) return
        runCatching {
            dumpIndexFile.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val parts = line.split('\t')
                    if (parts.size < 5) return@forEach
                    val key = parts[0]
                    val slug = parts[1]
                    val human = parts[2].toIntOrNull() ?: 0
                    val ai = parts[3].toIntOrNull() ?: 0
                    val verified = parts[4] == "1"
                    val status = SoundProofStatus(
                        humanVotes = human,
                        aiVotes = ai,
                        score = ai - human,
                        verified = verified,
                    )
                    if (key.isNotBlank()) dumpByKey[key] = status
                    if (slug.isNotBlank()) {
                        dumpBySlug[slug] = status
                        if (key.isNotBlank()) dumpKeyToSlug[key] = slug
                    }
                }
            }
            if (dumpByKey.isNotEmpty() && _syncState.value.artistCount == 0) {
                _syncState.update { it.copy(artistCount = dumpByKey.size) }
            }
        }.onFailure { log("failed to load dump_index.tsv", it) }
    }

    private fun saveDumpIndex() {
        runCatching {
            val sb = StringBuilder()
            for ((key, st) in dumpByKey) {
                val slug = dumpKeyToSlug[key].orEmpty()
                val cleanKey = key.replace('\t', ' ').replace('\n', ' ')
                val cleanSlug = slug.replace('\t', ' ').replace('\n', ' ')
                sb.append(cleanKey).append('\t').append(cleanSlug).append('\t')
                    .append(st.humanVotes).append('\t').append(st.aiVotes).append('\t')
                    .append(if (st.verified) "1" else "0").append('\n')
            }
            writeAtomically(dumpIndexFile, sb.toString())
        }.onFailure { log("failed to save dump_index.tsv", it) }
    }

    private fun writeAtomically(file: File, text: String) {
        if (!dir.exists()) dir.mkdirs()
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun bumpRevision() {
        _revision.update { it + 1L }
    }

    private fun log(message: String, err: Throwable? = null) {
        System.err.println(if (err == null) "SoundProof: $message" else "SoundProof: $message (${err.message ?: err.javaClass.simpleName})")
    }

    companion object {
        private const val KEY_LAST_SYNC_MS = "last_sync_ms"
        private const val KEY_LAST_FULL_SYNC_MS = "last_full_sync_ms"
        private const val KEY_ARTIST_COUNT = "artist_count"
        private const val FULL_SYNC_INTERVAL_MS = 7L * 24 * 3600 * 1000L

        /** How long a fetched status stays fresh, by how settled the community's verdict is (the phone's). */
        internal fun ttlMs(status: SoundProofStatus): Long {
            val margin = abs(status.score)
            return when {
                status.verified -> 20L * 24 * 3600 * 1000L
                margin >= 10 -> 5L * 24 * 3600 * 1000L
                margin >= 3 -> 1L * 24 * 3600 * 1000L
                margin >= 1 -> 3L * 3600 * 1000L
                else -> 0L
            }
        }
    }
}
