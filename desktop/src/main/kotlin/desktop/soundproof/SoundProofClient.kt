package desktop.soundproof

import com.prism.music.data.OfflineMode
import com.prism.music.data.soundproof.SoundProofStatus
import com.prism.music.data.soundproof.normalizeArtistKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * SoundProof's HTTP calls on the desktop: the phone's [com.prism.music.data.soundproof.SoundProofClient] adapted to
 * OkHttp passed in from the app ([desktop.net] / `net.http`), with Offline mode checked before every request and the
 * endpoints injectable so tests can point at a local server.
 */
class SoundProofClient(
    private val http: OkHttpClient,
    /** Whether requests may go out (Offline mode stops them before they leave). */
    private val online: () -> Boolean = { !OfflineMode.active },
    private val statusUrl: String = "$SUPABASE_URL/rest/v1/rpc/get_artist_status",
    private val voteUrl: String = "$SUPABASE_URL/rest/v1/rpc/handle_vote",
    private val dumpFullUrl: String = DUMP_FULL_URL,
    private val dumpRecentUrl: String = DUMP_RECENT_URL,
) {
    @Serializable
    data class DumpArtistEntry(
        val id: String = "",
        val name: String = "",
        val verified: Boolean = false,
        val votes: Int = 0,
        @SerialName("human_votes") val humanVotes: Int = 0,
        @SerialName("ai_votes") val aiVotes: Int = 0,
        val platform: String = "music",
    )

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseStatusJson(raw: String): SoundProofStatus {
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return SoundProofStatus()
        val obj = when (root) {
            is JsonArray -> root.firstOrNull() as? JsonObject ?: return SoundProofStatus()
            is JsonObject -> root
            else -> return SoundProofStatus()
        }
        return SoundProofStatus(
            humanVotes = obj.intVal("out_human", 0),
            aiVotes = obj.intVal("out_ai", 0),
            score = obj.intVal("out_score", 0),
            verified = obj.boolVal("out_verified", false),
            myVote = obj.strVal("my_current_vote"),
            platform = obj.strVal("out_platform") ?: "music",
        )
    }

    fun parseDumpJson(raw: String): List<DumpArtistEntry> =
        runCatching { json.decodeFromString<List<DumpArtistEntry>>(raw) }.getOrDefault(emptyList())

    suspend fun fetchArtistStatus(artistName: String, platform: String = "music"): Result<SoundProofStatus> =
        withContext(Dispatchers.IO) {
            if (!online()) return@withContext Result.failure(IOException("SoundProof: offline"))
            runCatching {
                val payload = buildJsonObject {
                    put("target_id", normalizeArtistKey(artistName))
                    put("platform_input", platform)
                }.toString()
                val req = Request.Builder()
                    .url(statusUrl)
                    .header("apikey", SUPABASE_KEY)
                    .header("Authorization", "Bearer $SUPABASE_KEY")
                    .header("Accept", "application/json")
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) error("SoundProof status HTTP ${res.code}")
                    parseStatusJson(res.body?.string().orEmpty())
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

    suspend fun castVote(artistName: String, voteType: String, platform: String = "music"): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (!online()) return@withContext Result.failure(IOException("SoundProof: offline"))
            runCatching {
                val payload = buildJsonObject {
                    put("artist_id_input", normalizeArtistKey(artistName))
                    put("vote_type_input", voteType)
                    put("platform_input", platform)
                }.toString()
                val req = Request.Builder()
                    .url(voteUrl)
                    .header("apikey", SUPABASE_KEY)
                    .header("Authorization", "Bearer $SUPABASE_KEY")
                    .header("Accept", "application/json")
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) error("SoundProof vote HTTP ${res.code}")
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

    /** The community dump ([recentOnly]: only what changed lately), parsed with unknown fields ignored. */
    suspend fun fetchDump(recentOnly: Boolean): Result<List<DumpArtistEntry>> =
        withContext(Dispatchers.IO) {
            if (!online()) return@withContext Result.failure(IOException("SoundProof: offline"))
            runCatching {
                val url = if (recentOnly) dumpRecentUrl else dumpFullUrl
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) error("SoundProof dump HTTP ${res.code}")
                    val raw = res.body?.string() ?: error("SoundProof dump empty body")
                    parseDumpJson(raw)
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

    private fun JsonObject.intVal(key: String, default: Int): Int {
        val p = this[key] as? JsonPrimitive ?: return default
        if (p is JsonNull) return default
        return p.content.toIntOrNull() ?: p.content.toDoubleOrNull()?.toInt() ?: default
    }

    private fun JsonObject.boolVal(key: String, default: Boolean): Boolean {
        val p = this[key] as? JsonPrimitive ?: return default
        if (p is JsonNull) return default
        return p.content.toBooleanStrictOrNull() ?: default
    }

    private fun JsonObject.strVal(key: String): String? {
        val p = this[key] as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.content.takeIf { it.isNotBlank() }
    }

    companion object {
        const val SUPABASE_URL = "https://solsneywdlhvwbtghopw.supabase.co"
        const val SUPABASE_KEY = "sb_publishable_dlFufI-1QXA4VJdGoMWxMw_ouWHyl3k"
        const val DUMP_FULL_URL = "https://raw.githubusercontent.com/NuclearBlox/SoundProof-Dumps/main/data/artists.json"
        const val DUMP_RECENT_URL = "https://raw.githubusercontent.com/NuclearBlox/SoundProof-Dumps/main/data/recent_changes.json"
        const val WIKI_HOW_IT_WORKS = "https://github.com/NuclearBlox/SoundProof-extension/wiki/How-songs-status-gets-decided"
        const val WIKI_APPEAL = "https://github.com/NuclearBlox/SoundProof-extension/wiki/Appealing-an-incorrect-rating"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
