package com.prism.music

import android.net.Uri
import com.prism.music.data.Backup
import com.prism.music.data.BackupPart
import com.prism.music.data.DataDownloads
import com.prism.music.data.ModelStore
import com.prism.music.data.enhance.EnhanceModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * A backup says which separate data downloads (the kanji readings dictionaries, Sing's and the enhancement's models)
 * were on the phone, never their files; a restore offers to download the ones this phone hasn't, until answered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DataDownloadsBackupTest {
    private val app = RuntimeEnvironment.getApplication()
    private val files = app.filesDir
    private val offer get() = File(files, Backup.RESTORE_DATA_DOWNLOADS)

    private fun container(): AppContainer = AppContainer(app)
    private fun close(c: AppContainer) = lazyOf(c).closeAfterTest()

    /** A model as [ModelStore] leaves one that's ready. */
    private fun ready(m: ModelStore.Model) = File(files, "models/${m.id}").apply { mkdirs(); File(this, ".ready").writeText(m.sha256) }

    @Test fun aRestoreOffersTheDataDownloadsTheBackedUpPhoneHad() = runBlocking {
        ready(ModelStore.Model.JAPANESE)
        ready(ModelStore.Model.SING_MODEL)
        val file = File(app.cacheDir, "with-models.zip")
        container().let { c -> c.backup.export(Uri.fromFile(file), setOf(BackupPart.SETTINGS)); close(c) }

        // Another phone: none of them downloaded.
        File(files, "models").deleteRecursively()
        container().let { c -> c.backup.stage(Uri.fromFile(file)); close(c) }
        Backup.applyPending(app)
        assertTrue("the offer waits for the next start", offer.isFile)
        assertFalse("the models' files never travel", File(files, "models").exists())

        val c = container()
        c.backup.loadDataDownloadsOffer()
        val offered = c.backup.dataDownloadsOffered.value.orEmpty()
        assertEquals(
            listOf(DataDownloads.Item.Model(ModelStore.Model.JAPANESE), DataDownloads.Item.Model(ModelStore.Model.SING_MODEL)),
            offered,
        )
        // Not now: asked once, then forgotten.
        c.backup.answerDataDownloads(false)?.join()
        assertNull(c.backup.dataDownloadsOffered.value)
        assertFalse(offer.exists())
        close(c)
    }

    @Test fun downloadsAlreadyHereAreNotOffered() = runBlocking {
        ready(ModelStore.Model.JAPANESE)
        val file = File(app.cacheDir, "with-ipadic.zip")
        container().let { c -> c.backup.export(Uri.fromFile(file), setOf(BackupPart.SETTINGS)); close(c) }
        container().let { c -> c.backup.stage(Uri.fromFile(file)); close(c) }
        Backup.applyPending(app)

        val c = container()
        c.backup.loadDataDownloadsOffer()
        assertNull("nothing to ask about", c.backup.dataDownloadsOffered.value)
        assertFalse(offer.exists())
        close(c)
    }

    @Test fun aBackupWithoutDataDownloadsOffersNothing() = runBlocking {
        val file = File(app.cacheDir, "no-models.zip")
        container().let { c -> c.backup.export(Uri.fromFile(file), setOf(BackupPart.SETTINGS)); close(c) }
        container().let { c -> c.backup.stage(Uri.fromFile(file)); close(c) }
        Backup.applyPending(app)
        assertFalse(offer.exists())
    }

    @Test fun idsReadAsThisPhonesDownloads() {
        val x86 = { ModelStore.Model.SING_RUNTIME_X86_64 }
        assertEquals(
            listOf(
                DataDownloads.Item.Model(ModelStore.Model.SUDACHI),
                // Sing's engine is the one for this phone's processor, whichever the backup named.
                DataDownloads.Item.Model(ModelStore.Model.SING_RUNTIME_X86_64),
                DataDownloads.Item.Enhance(EnhanceModel.SEPARATOR),
            ),
            DataDownloads.items(
                listOf("ja-sudachi-full", DataDownloads.SING_RUNTIME, "onnxruntime-arm64-v8a", "enhance:htdemucs-fp16weights", "not-a-model", "enhance:gone"),
                x86,
            ),
        )
        // A processor Sing can't run on is offered no engine.
        assertEquals(emptyList<DataDownloads.Item>(), DataDownloads.items(listOf(DataDownloads.SING_RUNTIME)) { null })
    }

    @After fun after() {
        File(files, "models").deleteRecursively()
        offer.delete()
        File(files, "restore_pending").deleteRecursively()
        File(files, "restore_settings.json").delete()
        File(files.parentFile, "restore_old").deleteRecursively()
        File(files.parentFile, "restore_journal.json").delete()
        File(files.parentFile, "restore_applied").delete()
    }
}
