package com.prism.music

import android.app.Application
import com.prism.music.data.StorageBreakdown
import com.prism.music.data.StorageCategory
import com.prism.music.data.StorageResources
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ResourceManagementTest {
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made

    @After
    fun close() = made.closeAfterTest()

    @Test
    fun storageBreakdownSumsAllCategories() {
        val b = StorageBreakdown(
            downloads = 100L,
            smartDownloads = 200L,
            modelsAndDictionaries = 300L,
            animatedCovers = 400L,
            vocalsAndStems = 500L,
            imageAndAppCache = 600L,
        )
        assertEquals(2100L, b.total)
        assertEquals(100L, b.bytesOf(StorageCategory.DOWNLOADS))
        assertEquals(200L, b.bytesOf(StorageCategory.SMART_DOWNLOADS))
        assertEquals(300L, b.bytesOf(StorageCategory.MODELS_AND_DICTIONARIES))
        assertEquals(400L, b.bytesOf(StorageCategory.ANIMATED_COVERS))
        assertEquals(500L, b.bytesOf(StorageCategory.VOCALS_AND_STEMS))
        assertEquals(600L, b.bytesOf(StorageCategory.IMAGE_AND_APP_CACHE))
    }

    @Test
    fun measureAndClearModelsVocalsAndCacheIndependently() = runBlocking {
        val app = c.app
        val modelFile = File(app.filesDir, "models/ja-ipadic/dict.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(2048) { 1 })
        }
        val enhanceModelFile = File(app.filesDir, "enhance-models/aligner/model.onnx").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1024) { 2 })
        }
        val stemFile = File(app.filesDir, "stems/song1.pcm").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(4096) { 3 })
        }
        val shareFile = File(app.cacheDir, "share/card.png").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(512) { 4 })
        }

        val before = StorageResources.measure(c)
        assertEquals(3072L, before.modelsAndDictionaries)
        assertEquals(4096L, before.vocalsAndStems)
        assertTrue(before.imageAndAppCache >= 512L)

        // Clearing models & dictionaries leaves stems and cache intact.
        StorageResources.clear(c, StorageCategory.MODELS_AND_DICTIONARIES)
        val afterModels = StorageResources.measure(c)
        assertEquals(0L, afterModels.modelsAndDictionaries)
        assertEquals(4096L, afterModels.vocalsAndStems)
        assertTrue(stemFile.exists())
        assertTrue(shareFile.exists())
        assertTrue(!modelFile.exists() && !enhanceModelFile.exists())

        // Clearing vocals & stems leaves cache intact.
        StorageResources.clear(c, StorageCategory.VOCALS_AND_STEMS)
        val afterStems = StorageResources.measure(c)
        assertEquals(0L, afterStems.vocalsAndStems)
        assertTrue(shareFile.exists())

        // Clearing image & app cache empties share cache.
        StorageResources.clear(c, StorageCategory.IMAGE_AND_APP_CACHE)
        assertTrue(!shareFile.exists())
    }
}
