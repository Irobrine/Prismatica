package com.prism.music.bridge

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * What the phone keeps of its library sync to the PC (docs/pc-library-sync.md, "The sync"; package 8), per PC library
 * (LIBRARY's id, a GUID): the run in progress (its plan, as the cursor: the songs left, in order), the transfer under
 * way, the last inventory revision seen, and what has been sent. One JSON file under the app's files, written whole and
 * atomically (a temporary file moved over the old one), so an app restart resumes where the last save left off.
 */

/** The whole state file. */
@Serializable
data class PcLibraryFile(
    val version: Int = 1,
    /** The library last connected to (LIBRARY's id): the Settings card shows only once there has been one. */
    val lastLibraryId: String? = null,
    val libraries: Map<String, PcLibraryRecord> = emptyMap(),
)

/** One PC library's sync. */
@Serializable
data class PcLibraryRecord(
    val libraryId: String,
    /** A run has finished at least once: the light check on a wired connection may run by itself from now on. */
    val synced: Boolean = false,
    /** The PC's inventory revision when the last run finished (LIBRARY's): a different one means look again. */
    val lastRevision: Long = -1,
    /** LIB_LISTS' and LIB_LIST_SONGS' revision, one more each run. */
    val listsRevision: Long = 0,
    /** When the last run finished (Unix ms), 0 never. */
    val lastDoneAt: Long = 0,
    /** The run in progress (also paused or waiting), null with none. */
    val run: PcSyncRun? = null,
    /** Each form's file as hashed last (form id → size and SHA-256), so a resumed transfer isn't hashed again. */
    val shas: Map<String, PcFileSha> = emptyMap(),
    /**
     * Songs in each list kind (LIB_LISTS' kinds) as the last run sent them: a kind that had songs that now comes back
     * empty means a list isn't loaded yet, so nothing is removed (the phone's own load may just be behind).
     */
    val lastKinds: Map<Int, Int> = emptyMap(),
    /** The lyrics sent for each song: the display lyrics' hash and the hash the PC was given with them. */
    val lyricsSent: Map<String, PcSentLyrics> = emptyMap(),
    /** Forms the PC couldn't decode (LIB_FILE_DONE 2): not sent as they are again (a FLAC fallback is a later step). */
    val cantDecode: Set<String> = emptySet(),
)

@Serializable
data class PcFileSha(val size: Long, val sha256: String)

/**
 * What the phone knows of a PC library's forms, kept apart from the run ([PcLibraryRecord]): the hashes of files already
 * hashed ([PcFileSha]) and the forms the PC couldn't decode. It survives a state reset or a model change — a run's shape
 * changing starts a new run, but every file mustn't be read again for its hash.
 */
@Serializable
data class PcKnownForms(
    val shas: Map<String, PcFileSha> = emptyMap(),
    val cantDecode: Set<String> = emptySet(),
)

@Serializable
data class PcSentLyrics(val display: String, val field: String)

/** A run of the sync: where it is, what's left, and its counts (LIB_STATUS's). */
@Serializable
data class PcSyncRun(
    /** LIB_CONTROL's scope bits (BridgeLibraryProtocol.SCOPE_*). */
    val scope: Int,
    /** [PHASE_LIST], [PHASE_COMPARE] or [PHASE_SEND]. */
    val phase: Int = PHASE_LIST,
    /** Paused by the listener or the PC (or a full disk, [diskFull]): it waits for Resume. */
    val paused: Boolean = false,
    /** Paused because the PC's library is full (LIBRARY state 2, or an answer saying no room). */
    val diskFull: Boolean = false,
    /** The cursor: the songs left, in the order they go, each with the steps it still needs. */
    val todo: List<PcSyncItem> = emptyList(),
    val songsDone: Long = 0,
    val songsToDo: Long = 0,
    val failed: Long = 0,
    /**
     * The forms this run tried and the PC refused ([failed] counts them): a form the phone already knows the PC can't
     * take ([PcLibraryRecord.cantDecode]) is skipped, not tried, so it never counts here.
     */
    val failedForms: List<String> = emptyList(),
    val bytesDone: Long = 0,
    val bytesToDo: Long = 0,
    /** The file transfer under way, kept so that a resume asks the PC for its offset with the same hash. */
    val transfer: PcTransfer? = null,
) {
    companion object {
        const val PHASE_LIST = 0
        const val PHASE_COMPARE = 1
        const val PHASE_SEND = 2
    }
}

/** A song of the plan: its form, title (for the status), what it still needs ([PcSyncPlan] STEP_ bits) and its file's size. */
@Serializable
data class PcSyncItem(val songId: String, val formId: String, val title: String, val steps: Int, val size: Long = 0)

/** A LIB_FILE transfer: its number, the song and form, the file's size and SHA-256 (hex). */
@Serializable
data class PcTransfer(val id: Int, val songId: String, val formId: String, val size: Long, val sha256: String)

/** Reads and writes the state file ([dir]/state.json) and each library's known forms ([dir]/known-<id>.json). */
class PcLibraryStore(private val dir: File) {
    // Tolerant: a field added or removed (an older or newer build) must not throw the whole run away; the known forms
    // live in their own file anyway. A wrong type still fails, and only the state goes (kept aside as state.json.bad).
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; coerceInputValues = true }
    private val file get() = File(dir, NAME)
    private fun knownFile(libraryId: String) = File(dir, "known-${libraryId.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json")
    private val writtenKnown = HashMap<String, PcKnownForms>()

    /**
     * The state as last saved, with each library's known forms merged in (`known-<id>.json`, which survives a state
     * reset). Empty when there's none, or when the state can't be read (kept aside as state.json.bad).
     */
    @Synchronized
    fun load(): PcLibraryFile {
        val f = file
        val state = if (!f.isFile) PcLibraryFile() else try {
            json.decodeFromString(PcLibraryFile.serializer(), f.readText())
        } catch (e: Exception) {
            runCatching { Files.move(f.toPath(), File(dir, "$NAME.bad").toPath(), StandardCopyOption.REPLACE_EXISTING) }
            PcLibraryFile()
        }
        return state.copy(libraries = state.libraries.mapValues { (id, record) ->
            writtenKnown[id] = loadKnown(id) // what's actually on disk; save() brings it up to date with the state
            withKnown(record)
        })
    }

    /** [record] with the library's known forms merged in (the known file's entries win for the same form). */
    @Synchronized
    fun withKnown(record: PcLibraryRecord): PcLibraryRecord {
        val known = loadKnown(record.libraryId)
        return record.copy(shas = record.shas + known.shas, cantDecode = record.cantDecode + known.cantDecode)
    }

    @Synchronized
    fun loadKnown(libraryId: String): PcKnownForms {
        val f = knownFile(libraryId)
        if (!f.isFile) return PcKnownForms()
        return try {
            json.decodeFromString(PcKnownForms.serializer(), f.readText())
        } catch (e: Exception) {
            PcKnownForms()
        }
    }

    /** Writes [known] for [libraryId] atomically (only when it changed since the last write of this store). */
    @Synchronized
    fun saveKnown(libraryId: String, known: PcKnownForms) {
        if (writtenKnown[libraryId] == known) return
        dir.mkdirs()
        writeJson(knownFile(libraryId), json.encodeToString(PcKnownForms.serializer(), known))
        writtenKnown[libraryId] = known
    }

    /** Writes [state] whole (and each library's known forms): a temporary file, flushed, then moved over the old one. */
    @Synchronized
    fun save(state: PcLibraryFile) {
        dir.mkdirs()
        writeJson(file, json.encodeToString(PcLibraryFile.serializer(), state))
        for ((id, record) in state.libraries) saveKnown(id, record.known())
    }

    private fun writeJson(target: File, text: String) {
        val tmp = File(dir, "${target.name}.tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            runCatching { out.fd.sync() }
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun PcLibraryRecord.known() = PcKnownForms(shas, cantDecode)

    companion object {
        const val NAME = "state.json"
    }
}
