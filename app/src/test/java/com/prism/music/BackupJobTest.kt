package com.prism.music

import android.net.Uri
import android.os.Looper
import com.prism.music.data.BackupJob
import com.prism.music.data.BackupPart
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * A backup or restore runs in the background ([BackupJob]), says how far it is, and a backup that fails says "Backup
 * errored" (and leaves no half-written file behind) until the next one starts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BackupJobTest {
    private val app = RuntimeEnvironment.getApplication()
    private val files = app.filesDir

    private fun container(): AppContainer = AppContainer(app)
    private fun close(c: AppContainer) = lazyOf(c).closeAfterTest()

    /** Until the job is over: its end is said on the main thread, which a test has to let run. */
    private fun awaitIdle(job: BackupJob) {
        val until = System.currentTimeMillis() + 20_000
        while (job.progress.value != null && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("the job is over", job.progress.value)
    }

    @Test fun aFailedBackupSaysBackupErroredAndLeavesNoFile() {
        val c = container()
        val file = File(app.cacheDir, "errored.zip").apply { writeText("an earlier file at the same place") }
        var done: Boolean? = null
        // The sign-in without a password is refused before anything is written: one way for a backup to fail.
        assertTrue(c.backupJob.backUp(Uri.fromFile(file), setOf(BackupPart.ACCOUNTS), null) { done = it })
        awaitIdle(c.backupJob)
        assertEquals(false, done)
        val failed = c.backupJob.failed.value
        assertNotNull("the failure stays to be shown", failed)
        assertEquals(BackupJob.Kind.BACKUP, failed!!.kind)
        assertFalse("no half-written file is left looking like a backup", file.exists())
        close(c)
    }

    @Test fun aBackupThatWorksSaysHowFarItGotAndClearsAnEarlierError() {
        val c = container()
        File(files, "covers").mkdirs()
        File(files, "covers/big.jpg").writeBytes(ByteArray(3_000_000) { (it % 251).toByte() })
        // An earlier one that errored.
        c.backupJob.backUp(Uri.fromFile(File(app.cacheDir, "x.zip")), setOf(BackupPart.ACCOUNTS), null)
        awaitIdle(c.backupJob)
        assertNotNull(c.backupJob.failed.value)

        val seen = mutableListOf<BackupJob.Progress>()
        val file = File(app.cacheDir, "works.zip")
        var done: Boolean? = null
        c.backupJob.start(BackupJob.Kind.BACKUP, onDone = { done = it }) { report ->
            c.backup.export(Uri.fromFile(file), setOf(BackupPart.LIBRARY), null) { d, t ->
                report(d, t)
                c.backupJob.progress.value?.let { seen += it }
            }
            null
        }
        assertNull("starting clears the error", c.backupJob.failed.value)
        awaitIdle(c.backupJob)
        assertEquals(true, done)
        assertTrue(file.length() > 0)
        assertTrue("it said how far it was", seen.any { it.total >= 3_000_000 && it.done > 0 })
        assertTrue("never past the end", seen.all { it.done <= it.total })
        assertTrue("counting up", seen.zipWithNext().all { (a, b) -> b.done >= a.done })
        assertTrue(BackupJob.progressText(seen.last()).isNotBlank())
        close(c)
    }

    @Test fun onlyOneAtATime() = runBlocking {
        val c = container()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        assertTrue(c.backupJob.start(BackupJob.Kind.BACKUP) { gate.await(); null })
        assertFalse("a second waits its turn", c.backupJob.restore(Uri.fromFile(File(app.cacheDir, "none.zip")), null))
        c.backupJob.stop()
        awaitIdle(c.backupJob)
        assertNull("a stopped one isn't an error", c.backupJob.failed.value)
        close(c)
    }

    @After fun after() {
        File(files, "covers").deleteRecursively()
        File(files, "restore_pending").deleteRecursively()
        app.deleteDatabase("prism.db")
    }
}
