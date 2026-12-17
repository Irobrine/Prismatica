package com.prism.music

import android.app.Application
import com.prism.music.data.StemBreakdown
import com.prism.music.data.StemCategory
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

    @Test
    fun measureAndClearEachStemSubcategoryIndependently() = runBlocking {
        val files = c.app.filesDir
        val singFull = File(files, "stems/a.pcm").apply { parentFile?.mkdirs(); writeBytes(ByteArray(1000)) }
        val singQuick = File(files, "stems-quick/a.pcm").apply { parentFile?.mkdirs(); writeBytes(ByteArray(2000)) }
        val enhanceVocals = File(files, "enhance-vocals/a.pcm").apply { parentFile?.mkdirs(); writeBytes(ByteArray(3000)) }
        val enhanceGen = File(files, "enhance-instrumentals/a.pcm").apply { parentFile?.mkdirs(); writeBytes(ByteArray(4000)) }
        val enhanceExt = File(files, "enhance-external/a.pcm").apply { parentFile?.mkdirs(); writeBytes(ByteArray(5000)) }

        val initial = StorageResources.measure(c).stems
        assertEquals(
            StemBreakdown(
                singFull = 1000L,
                singQuick = 2000L,
                enhanceVocals = 3000L,
                enhanceGenerated = 4000L,
                enhanceExternal = 5000L,
            ),
            initial,
        )
        assertEquals(15_000L, initial.total)

        // Clearing full Sing vocals keeps quick-pass stand-ins and all enhancement stems intact.
        StorageResources.clearStem(c, StemCategory.SING_FULL)
        val afterFull = StorageResources.measure(c).stems
        assertEquals(0L, afterFull.singFull)
        assertEquals(2000L, afterFull.singQuick)
        assertTrue(!singFull.exists() && singQuick.exists())

        // Clearing quick-pass stand-ins leaves enhancement stems intact.
        StorageResources.clearStem(c, StemCategory.SING_QUICK)
        val afterQuick = StorageResources.measure(c).stems
        assertEquals(0L, afterQuick.singQuick)
        assertEquals(3000L, afterQuick.enhanceVocals)
        assertTrue(!singQuick.exists() && enhanceVocals.exists())

        // Clearing enhancement vocals leaves generated and imported instrumentals intact.
        StorageResources.clearStem(c, StemCategory.ENHANCE_VOCALS)
        val afterEnhVocals = StorageResources.measure(c).stems
        assertEquals(0L, afterEnhVocals.enhanceVocals)
        assertEquals(4000L, afterEnhVocals.enhanceGenerated)
        assertEquals(5000L, afterEnhVocals.enhanceExternal)

        // Clearing generated instrumentals leaves imported instrumentals intact.
        StorageResources.clearStem(c, StemCategory.ENHANCE_GENERATED)
        val afterGen = StorageResources.measure(c).stems
        assertEquals(0L, afterGen.enhanceGenerated)
        assertEquals(5000L, afterGen.enhanceExternal)
        assertTrue(!enhanceGen.exists() && enhanceExt.exists())

        // Clearing imported instrumentals zeroes out the rest.
        StorageResources.clearStem(c, StemCategory.ENHANCE_EXTERNAL)
        val afterAll = StorageResources.measure(c).stems
        assertEquals(0L, afterAll.total)
        assertTrue(!enhanceExt.exists())
    }
}
