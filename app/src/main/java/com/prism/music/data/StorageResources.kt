package com.prism.music.data

import coil3.SingletonImageLoader
import com.prism.music.AppContainer
import com.prism.music.data.enhance.EnhanceModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Categories shown in Settings → Downloads & data → Resource management. */
enum class StorageCategory {
    DOWNLOADS,
    SMART_DOWNLOADS,
    MODELS_AND_DICTIONARIES,
    ANIMATED_COVERS,
    VOCALS_AND_STEMS,
    IMAGE_AND_APP_CACHE,
}

/** Subcategories under [StorageCategory.VOCALS_AND_STEMS]. */
enum class StemCategory {
    SING_FULL,
    SING_QUICK,
    ENHANCE_VOCALS,
    ENHANCE_GENERATED,
    ENHANCE_EXTERNAL,
}

/** Storage breakdown of the five vocal/stem directories, in bytes. */
data class StemBreakdown(
    val singFull: Long = 0L,
    val singQuick: Long = 0L,
    val enhanceVocals: Long = 0L,
    val enhanceGenerated: Long = 0L,
    val enhanceExternal: Long = 0L,
) {
    val total: Long
        get() = singFull + singQuick + enhanceVocals + enhanceGenerated + enhanceExternal

    fun bytesOf(category: StemCategory): Long = when (category) {
        StemCategory.SING_FULL -> singFull
        StemCategory.SING_QUICK -> singQuick
        StemCategory.ENHANCE_VOCALS -> enhanceVocals
        StemCategory.ENHANCE_GENERATED -> enhanceGenerated
        StemCategory.ENHANCE_EXTERNAL -> enhanceExternal
    }
}

/** Snapshot of app storage usage across each clearable resource category, in bytes. */
data class StorageBreakdown(
    val downloads: Long = 0L,
    val smartDownloads: Long = 0L,
    val modelsAndDictionaries: Long = 0L,
    val animatedCovers: Long = 0L,
    val stems: StemBreakdown = StemBreakdown(),
    val vocalsAndStems: Long = stems.total,
    val imageAndAppCache: Long = 0L,
) {
    val total: Long
        get() = downloads + smartDownloads + modelsAndDictionaries + animatedCovers + vocalsAndStems + imageAndAppCache

    fun bytesOf(category: StorageCategory): Long = when (category) {
        StorageCategory.DOWNLOADS -> downloads
        StorageCategory.SMART_DOWNLOADS -> smartDownloads
        StorageCategory.MODELS_AND_DICTIONARIES -> modelsAndDictionaries
        StorageCategory.ANIMATED_COVERS -> animatedCovers
        StorageCategory.VOCALS_AND_STEMS -> vocalsAndStems
        StorageCategory.IMAGE_AND_APP_CACHE -> imageAndAppCache
    }
}

/**
 * Measures and clears Prismatica's stored resources by category for Settings → Downloads & data → Resource management.
 * Measuring reads sizes safely on IO without eagerly starting heavy services when their folders are absent; clearing
 * delegates to each store's own owner so caches, indices, and runtime state stay consistent.
 */
object StorageResources {
    private fun dirBytes(dir: File): Long = if (dir.exists()) runCatching { AppCaches.dirBytes(dir) }.getOrDefault(0L) else 0L

    private fun imageCache(c: AppContainer) = runCatching { SingletonImageLoader.get(c.app).diskCache }.getOrNull()

    fun measure(c: AppContainer): StorageBreakdown {
        val filesDir = c.app.filesDir
        val cacheDir = c.app.cacheDir

        val downloads = runCatching { c.downloads.manualBytes() }.getOrDefault(0L).coerceAtLeast(0L)
        val smartDownloads = (
            runCatching { c.downloads.smartPickBytes() }.getOrDefault(0L) +
                runCatching { c.songCacheBytes() }.getOrDefault(0L)
            ).coerceAtLeast(0L)
        val modelsAndDictionaries = (
            dirBytes(File(filesDir, "models")) +
                dirBytes(File(filesDir, "enhance-models"))
            ).coerceAtLeast(0L)
        val animatedCovers = (
            runCatching { c.canvasStore.savedBytes }.getOrDefault(0L) +
                runCatching { c.clipFiles.savedBytes }.getOrDefault(0L) +
                runCatching { c.canvasStore.recentBytes }.getOrDefault(0L) +
                runCatching { c.clipFiles.recentBytes }.getOrDefault(0L)
            ).coerceAtLeast(0L)
        val stems = StemBreakdown(
            singFull = dirBytes(File(filesDir, "stems")).coerceAtLeast(0L),
            singQuick = dirBytes(File(filesDir, "stems-quick")).coerceAtLeast(0L),
            enhanceVocals = dirBytes(File(filesDir, "enhance-vocals")).coerceAtLeast(0L),
            enhanceGenerated = dirBytes(File(filesDir, "enhance-instrumentals")).coerceAtLeast(0L),
            enhanceExternal = dirBytes(File(filesDir, "enhance-external")).coerceAtLeast(0L),
        )
        val imageAndAppCache = (
            runCatching { imageCache(c)?.size ?: 0L }.getOrDefault(0L) +
                dirBytes(File(cacheDir, "share")) +
                dirBytes(File(cacheDir, "updates")) +
                dirBytes(File(filesDir, "waves"))
            ).coerceAtLeast(0L)

        return StorageBreakdown(
            downloads = downloads,
            smartDownloads = smartDownloads,
            modelsAndDictionaries = modelsAndDictionaries,
            animatedCovers = animatedCovers,
            stems = stems,
            vocalsAndStems = stems.total,
            imageAndAppCache = imageAndAppCache,
        )
    }

    /** Clears all stored data in [category] through its owning repositories/stores, switching dispatchers as needed. */
    suspend fun clear(c: AppContainer, category: StorageCategory) {
        val filesDir = c.app.filesDir
        val cacheDir = c.app.cacheDir
        when (category) {
            StorageCategory.DOWNLOADS -> withContext(Dispatchers.Main.immediate) {
                runCatching { c.downloads.clearManualDownloads() }
            }
            StorageCategory.SMART_DOWNLOADS -> withContext(Dispatchers.Main.immediate) {
                runCatching { c.downloads.clearSmartDownloads() }
            }
            StorageCategory.MODELS_AND_DICTIONARIES -> {
                withContext(Dispatchers.Main.immediate) { runCatching { c.sing.setOn(false) } }
                withContext(Dispatchers.IO) {
                    runCatching { c.analysis.closeTagger() }
                    ModelStore.Model.entries.forEach { m -> runCatching { c.models.delete(m) } }
                    runCatching { AppCaches.emptyDir(File(filesDir, "models")) }
                    runCatching { c.models.refresh() }
                    val enhanceDir = File(filesDir, "enhance-models")
                    if (enhanceDir.exists()) {
                        EnhanceModel.entries.forEach { m -> runCatching { c.enhance.delete(m) } }
                        runCatching { AppCaches.emptyDir(enhanceDir) }
                        runCatching { c.enhance.models.refresh() }
                    }
                }
            }
            StorageCategory.ANIMATED_COVERS -> withContext(Dispatchers.IO) {
                runCatching { c.canvasStore.clearSaved() }
                runCatching { c.clipFiles.clearSaved() }
                runCatching { c.canvasStore.clearRecent() }
                runCatching { c.clipFiles.clearRecent() }
            }
            StorageCategory.VOCALS_AND_STEMS -> {
                withContext(Dispatchers.Main.immediate) { runCatching { c.sing.setOn(false) } }
                withContext(Dispatchers.IO) {
                    runCatching { c.sing.store.clear() }
                    runCatching { c.enhanceStore.vocals.clear() }
                    runCatching { c.enhanceStore.generated.clear() }
                    runCatching { c.enhanceStore.external.clear() }
                }
            }
            StorageCategory.IMAGE_AND_APP_CACHE -> withContext(Dispatchers.IO) {
                runCatching { imageCache(c)?.clear() }
                runCatching { AppCaches.emptyDir(File(cacheDir, "share")) }
                runCatching { AppCaches.emptyDir(File(cacheDir, "updates")) }
                runCatching { AppCaches.emptyDir(File(filesDir, "waves")) }
            }
        }
    }

    /** Clears a single subcategory under [StorageCategory.VOCALS_AND_STEMS], leaving the other stem folders intact. */
    suspend fun clearStem(c: AppContainer, category: StemCategory) {
        withContext(Dispatchers.Main.immediate) { runCatching { c.sing.setOn(false) } }
        withContext(Dispatchers.IO) {
            when (category) {
                StemCategory.SING_FULL -> runCatching { c.sing.store.clearOwn() }
                StemCategory.SING_QUICK -> runCatching { c.sing.store.quick?.clear() }
                StemCategory.ENHANCE_VOCALS -> runCatching { c.enhanceStore.vocals.clear() }
                StemCategory.ENHANCE_GENERATED -> runCatching { c.enhanceStore.generated.clear() }
                StemCategory.ENHANCE_EXTERNAL -> runCatching { c.enhanceStore.external.clear() }
            }
        }
    }
}
