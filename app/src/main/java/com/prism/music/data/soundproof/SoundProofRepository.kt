package com.prism.music.data.soundproof

import android.content.Context
import android.util.Log
import com.prism.music.AppContainer
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.SoundProofPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class SoundProofSyncState(
    val syncing: Boolean = false,
    val artistCount: Int = 0,
    val lastSyncMs: Long = 0L,
    val lastError: String? = null,
)

class SoundProofRepository(private val c: AppContainer) {
    @Serializable
    private data class CachedStatus(
        val status: SoundProofStatus,
        val expiresAtMs: Long,
    )

    private val client = SoundProofClient(c.http)
    private val json = Json { ignoreUnknownKeys = true }
    private val localPrefs = c.app.getSharedPreferences("soundproof_local", Context.MODE_PRIVATE)
    private val metaPrefs = c.app.getSharedPreferences("soundproof_meta", Context.MODE_PRIVATE)

    private val dir = File(c.app.filesDir, "soundproof")
    private val rpcCacheFile = File(dir, "rpc_cache.json")
    private val dumpIndexFile = File(dir, "dump_index.tsv")

    private val rpcCache = ConcurrentHashMap<String, CachedStatus>()
    private val dumpByKey = ConcurrentHashMap<String, SoundProofStatus>()
    private val dumpBySlug = ConcurrentHashMap<String, SoundProofStatus>()
    private val dumpKeyToSlug = ConcurrentHashMap<String, String>()

    private val warmMutex = Mutex()
    private val syncMutex = Mutex()
    @Volatile private var dumpLoaded = false
    @Volatile private var rpcLoaded = false

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private val _overrides = MutableStateFlow(readOverrides())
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
        for ((k, v) in localPrefs.all) {
            when (v as? String) {
                "white" -> out[k] = LocalOverride.WHITELIST
                "black" -> out[k] = LocalOverride.BLACKLIST
            }
        }
        return out
    }

    fun overrideOf(artistName: String): LocalOverride =
        _overrides.value[normalizeArtistKey(artistName)] ?: LocalOverride.NONE

    fun setOverride(artistName: String, override: LocalOverride) {
        val key = normalizeArtistKey(artistName)
        if (key.isBlank()) return
        val editor = localPrefs.edit()
        when (override) {
            LocalOverride.WHITELIST -> editor.putString(key, "white")
            LocalOverride.BLACKLIST -> editor.putString(key, "black")
            LocalOverride.NONE -> editor.remove(key)
        }
        editor.apply()
        _overrides.value = readOverrides()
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

    fun statusSync(artistName: String): SoundProofStatus? {
        val key = normalizeArtistKey(artistName)
        if (key.isBlank()) return null
        val now = System.currentTimeMillis()
        rpcCache[key]?.let { cached ->
            if (now < cached.expiresAtMs) return cached.status
            rpcCache.remove(key)
        }
        dumpByKey[key]?.let { return it }
        val slug = normalizeArtistSlug(artistName)
        if (slug.isNotBlank()) {
            dumpBySlug[slug]?.let { return it }
        }
        return null
    }

    fun blocks(
        song: Song,
        surface: SoundProofSurface,
        prefs: SoundProofPrefs = c.settings.current.soundProof,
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

    suspend fun getStatusLive(artistName: String, forceRefresh: Boolean = false): SoundProofStatus {
        warm()
        val key = normalizeArtistKey(artistName)
        if (key.isBlank()) return SoundProofStatus()
        if (!forceRefresh) {
            val now = System.currentTimeMillis()
            rpcCache[key]?.takeIf { now < it.expiresAtMs }?.let { return it.status }
        }
        val fetched = client.fetchArtistStatus(artistName)
        return fetched.fold(
            onSuccess = { status ->
                val ttl = ttlMs(status)
                if (ttl > 0L) {
                    rpcCache[key] = CachedStatus(status, System.currentTimeMillis() + ttl)
                    withContext(Dispatchers.IO) { saveRpcCache() }
                }
                dumpByKey[key] = status
                val slug = normalizeArtistSlug(artistName)
                if (slug.isNotBlank()) dumpBySlug[slug] = status
                bumpRevision()
                status
            },
            onFailure = { err ->
                Log.w(TAG, "fetchArtistStatus($artistName) failed", err)
                statusSync(artistName) ?: SoundProofStatus()
            },
        )
    }

    suspend fun vote(artistName: String, voteType: String): Result<SoundProofStatus> {
        val voted = client.castVote(artistName, voteType)
        if (voted.isFailure) return Result.failure(voted.exceptionOrNull() ?: IllegalStateException("Vote failed"))
        val fresh = getStatusLive(artistName, forceRefresh = true)
        return Result.success(fresh)
    }

    suspend fun syncDump(forceFull: Boolean = false): Result<Int> = syncMutex.withLock {
        warm()
        _syncState.update { it.copy(syncing = true, lastError = null) }
        val now = System.currentTimeMillis()
        val lastFull = metaPrefs.getLong(KEY_LAST_FULL_SYNC_MS, 0L)
        val doFull = forceFull || !dumpIndexFile.exists() || dumpByKey.isEmpty() || (now - lastFull > FULL_SYNC_INTERVAL_MS)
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
                metaPrefs.edit().apply {
                    putLong(KEY_LAST_SYNC_MS, now)
                    if (doFull) putLong(KEY_LAST_FULL_SYNC_MS, now)
                    putInt(KEY_ARTIST_COUNT, count)
                }.apply()
                _syncState.value = SoundProofSyncState(
                    syncing = false,
                    artistCount = count,
                    lastSyncMs = now,
                    lastError = null,
                )
                bumpRevision()
                Log.i(TAG, "Synced SoundProof dump (full=$doFull, entries=${entries.size}, total=$count)")
                Result.success(count)
            },
            onFailure = { err ->
                Log.w(TAG, "SoundProof dump sync failed", err)
                _syncState.update { it.copy(syncing = false, lastError = err.message ?: "Sync failed") }
                Result.failure(err)
            },
        )
    }

    private fun loadRpcCache() {
        if (!rpcCacheFile.exists()) return
        runCatching {
            val raw = rpcCacheFile.readText()
            val decoded = json.decodeFromString<Map<String, CachedStatus>>(raw)
            val now = System.currentTimeMillis()
            decoded.forEach { (k, v) -> if (now < v.expiresAtMs) rpcCache[k] = v }
        }.onFailure { Log.w(TAG, "Failed to load rpc_cache.json", it) }
    }

    private fun saveRpcCache() {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val now = System.currentTimeMillis()
            val live = rpcCache.entries.filter { now < it.value.expiresAtMs }.associate { it.key to it.value }
            val tmp = File(dir, "rpc_cache.json.tmp")
            tmp.writeText(json.encodeToString(live))
            tmp.renameTo(rpcCacheFile)
        }.onFailure { Log.w(TAG, "Failed to save rpc_cache.json", it) }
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
        }.onFailure { Log.w(TAG, "Failed to load dump_index.tsv", it) }
    }

    private fun saveDumpIndex() {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val tmp = File(dir, "dump_index.tsv.tmp")
            tmp.bufferedWriter().use { out ->
                for ((key, st) in dumpByKey) {
                    val slug = dumpKeyToSlug[key].orEmpty()
                    val cleanKey = key.replace('\t', ' ').replace('\n', ' ')
                    val cleanSlug = slug.replace('\t', ' ').replace('\n', ' ')
                    out.write(cleanKey)
                    out.write('\t'.code)
                    out.write(cleanSlug)
                    out.write('\t'.code)
                    out.write(st.humanVotes.toString())
                    out.write('\t'.code)
                    out.write(st.aiVotes.toString())
                    out.write('\t'.code)
                    out.write(if (st.verified) "1" else "0")
                    out.newLine()
                }
            }
            tmp.renameTo(dumpIndexFile)
        }.onFailure { Log.w(TAG, "Failed to save dump_index.tsv", it) }
    }

    private fun bumpRevision() {
        _revision.update { it + 1L }
    }

    companion object {
        private const val TAG = "SoundProof"
        private const val KEY_LAST_SYNC_MS = "last_sync_ms"
        private const val KEY_LAST_FULL_SYNC_MS = "last_full_sync_ms"
        private const val KEY_ARTIST_COUNT = "artist_count"
        private const val FULL_SYNC_INTERVAL_MS = 7L * 24 * 3600 * 1000L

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
