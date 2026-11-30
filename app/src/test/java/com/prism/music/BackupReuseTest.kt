package com.prism.music

import android.net.Uri
import com.prism.music.data.Backup
import com.prism.music.data.BackupPart
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * A restore onto the phone that made the backup doesn't unpack a second copy of the files it already holds as they are
 * (the downloads, above all): a 15.8 GB backup with the downloads failed on a phone with 10 GB free, because the
 * restore staged every file beside the one it would replace (2026-11-30). Those files are put back from where the
 * apply moves the phone's own aside; a file that changed since is still unpacked and restored as the backup has it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BackupReuseTest {
    private val app = RuntimeEnvironment.getApplication()
    private val files = app.filesDir
    private val data = files.parentFile!!
    private val staging get() = File(files, "restore_pending")

    private fun container(): AppContainer = AppContainer(app)
    private fun close(c: AppContainer) = lazyOf(c).closeAfterTest()

    /** Bytes that span several of the restore's 64 KB reads, so a difference late in the file is past the first. */
    private fun bytes(size: Int, seed: Int) = ByteArray(size) { ((it * 31 + seed) % 251).toByte() }
    private fun put(rel: String, content: ByteArray) = File(files, rel).apply { parentFile?.mkdirs(); writeBytes(content) }

    private val same1 = bytes(300_000, 1)
    private val same2 = bytes(200_000, 2)
    private val same3 = bytes(5, 3)
    private val changedInBackup = bytes(400_000, 4)

    /** Picked covers (files/covers) stand in for the downloads: the same kind of file, without a download manager tidying them. */
    private fun backUp(): File {
        put("covers/a.jpg", same1)
        put("covers/b.jpg", same2)
        put("covers/c.jpg", same3)
        put("covers/changed.jpg", changedInBackup)
        val file = File(app.cacheDir, "library.zip")
        runBlocking { container().let { c -> c.backup.export(Uri.fromFile(file), setOf(BackupPart.LIBRARY), "a long enough password".toCharArray()); close(c) } }
        return file
    }

    private fun stage(file: File) = runBlocking {
        container().let { c -> c.backup.stage(Uri.fromFile(file), "a long enough password".toCharArray()); close(c) }
    }

    @Test fun filesThePhoneHasUnchangedAreNotUnpackedAgainButStillRestored() {
        val file = backUp()
        // The phone moves on: one download's end changes (past the first read), one is added after the backup.
        val changedHere = changedInBackup.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        put("covers/changed.jpg", changedHere)
        put("covers/added-later.jpg", bytes(1_000, 9))

        stage(file)
        assertFalse("an unchanged file isn't staged a second time", File(staging, "files/covers/a.jpg").exists())
        assertFalse(File(staging, "files/covers/b.jpg").exists())
        assertTrue("a changed one is", File(staging, "files/covers/changed.jpg").isFile)
        assertArrayEquals("as the backup has it", changedInBackup, File(staging, "files/covers/changed.jpg").readBytes())
        val reused = Json.parseToJsonElement(File(staging, ".reused.json").readText()).jsonObject.keys.filter { it.startsWith("files/covers/") }.toSet()
        assertEquals(setOf("files/covers/a.jpg", "files/covers/b.jpg", "files/covers/c.jpg"), reused)

        Backup.applyPending(app)
        assertFalse("the restore is over", staging.exists())
        assertArrayEquals(same1, File(files, "covers/a.jpg").readBytes())
        assertArrayEquals(same2, File(files, "covers/b.jpg").readBytes())
        assertArrayEquals(same3, File(files, "covers/c.jpg").readBytes())
        assertArrayEquals("the backup's version of the changed one", changedInBackup, File(files, "covers/changed.jpg").readBytes())
        assertFalse("the part is replaced as the backup has it", File(files, "covers/added-later.jpg").exists())
        assertFalse("nothing is left aside", File(data, "restore_old").exists())
    }

    /** A phone file the restore meant to keep is gone by the time it's applied: everything is put back as it was. */
    @Test fun aReusedFileGoneBeforeTheApplyRollsEverythingBack() {
        val file = backUp()
        val changedHere = changedInBackup.copyOf().also { it[0] = (it[0] + 1).toByte() }
        put("covers/changed.jpg", changedHere)
        stage(file)
        // The last one the apply puts back, so the ones before it were already moved in when it fails.
        val reused = Json.parseToJsonElement(File(staging, ".reused.json").readText()).jsonObject.keys.toList()
        val gone = reused.last { it.startsWith("files/covers/") }
        File(data, gone).delete()

        Backup.applyPending(app)
        assertFalse("the restore is dropped", staging.exists())
        assertFalse("nothing is left aside", File(data, "restore_old").exists())
        assertFalse(File(data, "restore_journal.json").exists())
        val phone = mapOf("files/covers/a.jpg" to same1, "files/covers/b.jpg" to same2, "files/covers/c.jpg" to same3)
        for ((rel, content) in phone) {
            if (rel == gone) assertFalse(File(data, rel).exists())
            else assertArrayEquals("$rel is the phone's, in place", content, File(data, rel).readBytes())
        }
        assertArrayEquals("the phone's own changed file stays", changedHere, File(files, "covers/changed.jpg").readBytes())
    }

    @After fun after() {
        staging.deleteRecursively()
        File(files, "covers").deleteRecursively()
        File(data, "restore_old").deleteRecursively()
        File(data, "restore_journal.json").delete()
        File(data, "restore_applied").delete()
        app.deleteDatabase("prism.db")
    }
}
