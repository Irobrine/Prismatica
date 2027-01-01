package com.prism.music.data

import android.content.Context
import android.provider.MediaStore
import com.prism.music.AppContainer
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.local.LocalLossless
import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import java.io.File

/** One of the phone's own music files as a Scan results backup knew it: its id, size and when it was added. */
@Serializable
data class ScanFile(val id: String, val size: Long, val added: Long)

/** The phone's own music files when a Scan results backup was made ([ScanFilesCheck]). */
@Serializable
data class ScanFiles(val version: Int = 1, val files: List<ScanFile> = emptyList())

/**
 * The phone's own music files' scan results after a restore. Those files are named by their id in Android's media index
 * (`local:<id>`), which is this phone's alone: on another phone, or this one after a reset, the same id can be another
 * song, which would then take on the first one's loudness, sound analysis and lyrics. So a Scan results backup lists the
 * files it knew ([current]), and once Prism may look at the files again ([run]) a result is kept only for a file that is
 * the same one (same id, size and date added); the rest are dropped, and the scans do those files again. A reinstall on
 * the same phone keeps them all.
 *
 * Downloads and streamed songs are named by YouTube's ids, the same on any phone, so they're never touched; nor are the
 * duplicate fingerprints, which check their file's size and date themselves.
 */
object ScanFilesCheck {
    /** The restored list, under the app's files, until it has been checked. */
    const val FILE = "scan_files.json"

    /** This phone's music files now, by id (empty without the permission to read them). */
    fun current(context: Context): ScanFiles = ScanFiles(files = read(context).map { (id, f) -> ScanFile(id, f.first, f.second) })

    private fun read(context: Context): Map<String, Pair<Long, Long>> {
        if (context.checkSelfPermission(LocalLossless.permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) return emptyMap()
        val out = HashMap<String, Pair<Long, Long>>()
        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_ADDED),
                null, null, null,
            )?.use { c -> while (c.moveToNext()) out[Song.LOCAL_PREFIX + c.getLong(0)] = c.getLong(1) to c.getLong(2) }
        }
        return out
    }

    /**
     * Checks a restore's list, if there is one: once the phone's files have been read with the permission (it waits for
     * that, across launches if need be), drops the results of every file that isn't the one the backup knew.
     */
    suspend fun run(c: AppContainer) {
        val file = File(c.app.filesDir, FILE)
        if (!file.isFile) return
        val known = runCatching { InnerTube.json.decodeFromString(ScanFiles.serializer(), file.readText()) }.getOrNull()
        // Not one to read: nothing can be told about the results, so the phone's own files are scanned again.
        val backedUp = known?.files.orEmpty().associate { it.id to (it.size to it.added) }
        c.localMusic.scanned.first { it }
        val now = read(c.app)
        val same = backedUp.filter { (id, f) -> now[id] == f }.keys
        drop(c, same)
        file.delete()
    }

    /** Drops the scan results of the phone's own files other than [keep]. */
    internal suspend fun drop(c: AppContainer, keep: Set<String>) {
        val db = c.db.openHelper.writableDatabase
        val gone = HashSet<String>()
        for (table in listOf("song_analysis", "song_auto_tags", "song_traits", "lyrics", "sleep_votes", "song_signals", "video_songs")) {
            val ids = runCatching {
                db.query("SELECT DISTINCT songId FROM `$table` WHERE songId LIKE '${Song.LOCAL_PREFIX}%'").use { r ->
                    buildList { while (r.moveToNext()) add(r.getString(0)) }
                }
            }.getOrDefault(emptyList()).filter { it !in keep }
            gone += ids
            ids.chunked(500).forEach { chunk ->
                runCatching { db.execSQL("DELETE FROM `$table` WHERE songId IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray()) }
            }
        }
        // Readings are keyed "<song id>|…".
        val readings = runCatching {
            db.query("SELECT `key` FROM romanized WHERE `key` LIKE '${Song.LOCAL_PREFIX}%'").use { r ->
                buildList { while (r.moveToNext()) add(r.getString(0)) }
            }
        }.getOrDefault(emptyList()).filter { it.substringBefore('|') !in keep }
        readings.chunked(500).forEach { chunk ->
            runCatching { db.execSQL("DELETE FROM romanized WHERE `key` IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray()) }
        }
        for (name in BackupScans.SONG_PREFS) {
            val prefs = c.app.getSharedPreferences(name, Context.MODE_PRIVATE)
            val ids = prefs.all.keys.filter { it.startsWith(Song.LOCAL_PREFIX) && it !in keep }
            if (ids.isEmpty()) continue
            gone += ids
            prefs.edit().apply { ids.forEach { remove(it) } }.commit()
        }
        runCatching { c.analysis.forgetLoaded(gone) }
    }
}
