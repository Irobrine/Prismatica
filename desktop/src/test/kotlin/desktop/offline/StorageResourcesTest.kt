package desktop.offline

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Wave 5 storage resources: read-only breakdown, safe clears, hooks, absent folders and owned folders only. */
class StorageResourcesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun write(data: File, path: String, size: Int) =
        File(data, path).apply { parentFile?.mkdirs(); writeBytes(ByteArray(size) { 1 }) }

    @Test fun measurementCountsTheDesktopFoldersAndClearsOnlyTheCategoryChosen() = runBlocking {
        val data = tmp.newFolder("data")
        val outside = tmp.newFile("outside.bin").apply { writeBytes(ByteArray(500)) }
        write(data, "models/yamnet/model.onnx", 100)
        write(data, "enhance/models/sep.bin", 50)
        write(data, "dictionaries/dict.txt", 25)
        write(data, "cache/covers/c.bin", 30)
        write(data, "cache/share/s.bin", 10)
        write(data, "cache/updates/u.bin", 20)
        write(data, "waves/w.bin", 15)
        write(data, "sing/stems/a.pcm", 40)
        write(data, "sing/stems-quick/q.pcm", 10)
        write(data, "stems/full.pcm", 5)
        write(data, "enhance-vocals/v.pcm", 7)
        write(data, "canvas/saved/cover.mp4", 60)
        write(data, "canvas/clips_saved/l.mp4", 20)
        write(data, "canvas/clips_recent/r.mp4", 30)

        val resources = StorageResources(data)
        val b = resources.measure()
        assertEquals(175L, b.modelsAndDictionaries)
        assertEquals(110L, b.animatedCovers)
        assertEquals(45L, b.stems.singFull)
        assertEquals(10L, b.stems.singQuick)
        assertEquals(7L, b.stems.enhanceVocals)
        assertEquals(62L, b.vocalsAndStems)
        assertEquals(75L, b.imageAndAppCache)
        assertEquals(0L, b.downloads)
        assertEquals(b.downloads + b.smartDownloads + b.modelsAndDictionaries + b.animatedCovers + b.vocalsAndStems + b.imageAndAppCache, b.total)
        assertEquals(175L, b.bytesOf(StorageCategory.MODELS_AND_DICTIONARIES))
        // Measuring touches nothing.
        assertTrue(File(data, "models/yamnet/model.onnx").isFile)
        assertTrue(outside.isFile)

        // Clearing one stem subcategory leaves the others intact.
        resources.clearStem(StemCategory.SING_QUICK)
        assertFalse(File(data, "sing/stems-quick/q.pcm").exists())
        assertTrue(File(data, "stems/full.pcm").isFile)
        assertTrue(File(data, "sing/stems/a.pcm").isFile)

        resources.clear(StorageCategory.MODELS_AND_DICTIONARIES)
        assertEquals(0L, resources.measure().modelsAndDictionaries)
        assertTrue("stems untouched by clearing models", File(data, "stems/full.pcm").isFile)

        resources.clear(StorageCategory.IMAGE_AND_APP_CACHE)
        assertEquals(0L, resources.measure().imageAndAppCache)
        assertTrue(File(data, "models/yamnet/model.onnx").exists() == false)

        resources.clear(StorageCategory.ANIMATED_COVERS)
        assertEquals(0L, resources.measure().animatedCovers)
        assertTrue(File(data, "enhance-vocals/v.pcm").isFile)

        resources.clear(StorageCategory.VOCALS_AND_STEMS)
        assertEquals(0L, resources.measure().vocalsAndStems)
        assertTrue("nothing outside the data folder is deleted", outside.isFile)
        assertEquals(500L, outside.length())
    }

    @Test fun injectableHooksReplaceTheSafeFolderClearAndAbsentFoldersAreFine() = runBlocking {
        val data = tmp.newFolder("data-hooks")
        val model = write(data, "models/yamnet/model.onnx", 100)
        val stem = write(data, "sing/stems/a.pcm", 40)
        val cover = write(data, "cache/covers/c.bin", 30)
        var models = 0; var stems = 0; var images = 0
        val resources = StorageResources(
            data,
            clearModels = { models++ },
            clearStems = { stems++ },
            clearImageCache = { images++ },
        )
        resources.clear(StorageCategory.MODELS_AND_DICTIONARIES)
        resources.clear(StorageCategory.VOCALS_AND_STEMS)
        resources.clear(StorageCategory.IMAGE_AND_APP_CACHE)
        assertEquals(1, models); assertEquals(1, stems); assertEquals(1, images)
        assertTrue("the hook owns the clear", model.isFile && stem.isFile && cover.isFile)
        // Absent folders measure 0 and clear without throwing.
        val emptyData = tmp.newFolder("empty")
        val empty = StorageResources(emptyData)
        assertEquals(0L, empty.measure().total)
        empty.clear(StorageCategory.MODELS_AND_DICTIONARIES)
        empty.clear(StorageCategory.ANIMATED_COVERS)
        empty.clearStem(StemCategory.ENHANCE_EXTERNAL)
        assertEquals(0L, empty.measure().total)
    }
}
