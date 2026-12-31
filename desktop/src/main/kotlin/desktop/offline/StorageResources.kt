package desktop.offline

import desktop.canvas.DesktopCanvasStore
import desktop.canvas.DesktopClips
import java.io.File
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet

/** Categories shown in Settings -> Downloads & data -> Resource management (the phone's StorageCategory). */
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

/** Storage breakdown of the vocal/stem directories, in bytes. */
data class StemBreakdown(
    val singFull: Long = 0L,
    val singQuick: Long = 0L,
    val enhanceVocals: Long = 0L,
    val enhanceGenerated: Long = 0L,
    val enhanceExternal: Long = 0L,
) {
    val total: Long get() = singFull + singQuick + enhanceVocals + enhanceGenerated + enhanceExternal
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
    val total: Long get() = downloads + smartDownloads + modelsAndDictionaries + animatedCovers + vocalsAndStems + imageAndAppCache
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
 * Measures and clears Prism's stored resources on the desktop (the phone's StorageResources). All folders are under
 * [dataDir] (`%LOCALAPPDATA%\Prism` or `-Dprism.data`); symbolic links are never followed and nothing outside the data
 * folder is touched. Measurement is read-only. Cleaning delegates to the owning stores when given
 * ([downloads], [videoDownloads], [canvasStore], [clips]) and to injectable hooks (Sing, analysis, enhance, image
 * cache, updates, waves) with safe folder-clearing defaults for everything else. Absent folders and locked files are
 * skipped without throwing.
 *
 * `Offline` exposes settable `clearStems`, `clearModels`, `clearImageCache` hooks and a bound instance through
 * `Offline.storageResources()`.
 */
class StorageResources(
    private val dataDir: File,
    private val downloads: DesktopDownloads? = null,
    private val videoDownloads: VideoDownloads? = null,
    private val canvasStore: DesktopCanvasStore? = null,
    private val clips: DesktopClips? = null,
    /** Model clear that can also close taggers/engines and refresh UI; null: safe folder clear of the model folders. */
    private val clearModels: (() -> Unit)? = null,
    /** Vocal/stem clear that can also stop Sing/Enhance; null: safe folder clear of the stem folders. */
    private val clearStems: (() -> Unit)? = null,
    /** Image cache clear (the image loader's disk cache may be open); null: safe folder clear. */
    private val clearImageCache: (() -> Unit)? = null,
    private val clearSing: (() -> Unit)? = null,
    private val clearAnalysis: (() -> Unit)? = null,
    private val clearEnhance: (() -> Unit)? = null,
    private val clearUpdates: (() -> Unit)? = null,
    private val clearWaves: (() -> Unit)? = null,
    /** Exact bytes of the image loader's disk cache when it can be asked; null: folder size. */
    private val imageCacheBytes: (() -> Long)? = null,
) {
    private val lock = Any()

    // ------------------------------------------------------------------ Paths (all under dataDir)

    private fun dir(path: String): File {
        val f = File(dataDir, path)
        val base = runCatching { dataDir.toPath().toAbsolutePath().normalize().toRealPath() }.getOrNull() ?: return f
        val p = runCatching { f.toPath().toAbsolutePath().normalize() }.getOrNull() ?: return f
        return if (p.startsWith(base)) f else File(dataDir, "__invalid__")
    }

    private fun realInside(dir: File): Boolean = runCatching {
        if (!dir.exists() || Files.isSymbolicLink(dir.toPath())) return false
        val base = dataDir.toPath().toAbsolutePath().normalize().toRealPath()
        val p = dir.toPath().toAbsolutePath().normalize()
        p.startsWith(base) && p.toRealPath().startsWith(base)
    }.getOrDefault(false)

    /** Bytes of regular files under [dir] (read-only; never follows symbolic links; 0 when absent/outside). */
    private fun dirBytes(dir: File): Long {
        if (!realInside(dir) || !dir.isDirectory) return 0L
        var total = 0L
        runCatching {
            Files.walkFileTree(dir.toPath(), EnumSet.noneOf(FileVisitOption::class.java), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult =
                    if (Files.isSymbolicLink(d) || !Files.isDirectory(d)) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile && !Files.isSymbolicLink(file)) total += runCatching { attrs.size() }.getOrDefault(0L)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
        }
        return total.coerceAtLeast(0L)
    }

    /** Deletes the children of [dir] (never [dir] itself, never through a link, only inside dataDir). */
    private fun emptyDir(dir: File) {
        if (!realInside(dir)) return
        runCatching {
            Files.walkFileTree(dir.toPath(), EnumSet.noneOf(FileVisitOption::class.java), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult =
                    if (d != dir.toPath() && (Files.isSymbolicLink(d) || !Files.isDirectory(d))) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!Files.isSymbolicLink(file)) runCatching { Files.deleteIfExists(file) }
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(d: Path, exc: java.io.IOException?): FileVisitResult {
                    if (d != dir.toPath() && !Files.isSymbolicLink(d)) runCatching { Files.deleteIfExists(d) }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
        }
    }

    private fun bytesOf(vararg paths: String): Long = paths.sumOf { dirBytes(dir(it)) }

    // Paths (in the data folder) of each category's stores.
    private val modelDirs = listOf("models", "enhance-models", "enhance/models", "dictionaries", "dict")
    private val stemDirs = listOf("stems", "stems-quick", "sing/stems", "sing/stems-quick", "enhance-vocals", "enhance-instrumentals", "enhance-external")

    // ------------------------------------------------------------------ Measure

    fun measure(): StorageBreakdown {
        val manual = (runCatching { downloads?.manualBytes() }.getOrNull() ?: 0L) +
            (runCatching { videoDownloads?.totalBytes }.getOrNull() ?: 0L)
        val smart = (runCatching { downloads?.smartPickBytes() }.getOrNull() ?: 0L) +
            (runCatching { downloads?.cacheBytes() }.getOrNull() ?: 0L)
        val models = bytesOf(*modelDirs.toTypedArray())
        val cs = canvasStore
        val canvas = if (cs != null) {
            (runCatching { cs.savedBytes }.getOrNull() ?: 0L) + (runCatching { cs.recentBytes }.getOrNull() ?: 0L)
        } else {
            bytesOf("canvas/saved", "canvas/clips_saved", "canvas/clips_recent") +
                (runCatching { clips?.files?.savedBytes }.getOrNull() ?: 0L) + (runCatching { clips?.files?.recentBytes }.getOrNull() ?: 0L)
        }
        val stems = StemBreakdown(
            singFull = bytesOf("stems", "sing/stems"),
            singQuick = bytesOf("stems-quick", "sing/stems-quick"),
            enhanceVocals = dirBytes(dir("enhance-vocals")),
            enhanceGenerated = dirBytes(dir("enhance-instrumentals")),
            enhanceExternal = dirBytes(dir("enhance-external")),
        )
        val cache = (runCatching { imageCacheBytes?.invoke() }.getOrNull() ?: dirBytes(dir("cache/covers"))).coerceAtLeast(0L) +
            bytesOf("cache/share", "cache/updates", "waves")
        return StorageBreakdown(
            downloads = manual.coerceAtLeast(0L),
            smartDownloads = smart.coerceAtLeast(0L),
            modelsAndDictionaries = models.coerceAtLeast(0L),
            animatedCovers = canvas.coerceAtLeast(0L),
            stems = stems,
            vocalsAndStems = stems.total.coerceAtLeast(0L),
            imageAndAppCache = cache.coerceAtLeast(0L),
        )
    }

    // ------------------------------------------------------------------ Clear

    suspend fun clear(category: StorageCategory) = synchronized(lock) {
        when (category) {
            StorageCategory.DOWNLOADS -> {
                runCatching { downloads?.clearManual() }
                runCatching { videoDownloads?.clearAll() }
            }
            StorageCategory.SMART_DOWNLOADS -> {
                runCatching { downloads?.clearSmart() }
            }
            StorageCategory.MODELS_AND_DICTIONARIES -> {
                val hook = clearModels
                if (hook != null) runCatching { hook() } else {
                    runCatching { clearSing?.invoke() }
                    runCatching { clearAnalysis?.invoke() }
                    runCatching { clearEnhance?.invoke() }
                    modelDirs.forEach { emptyDir(dir(it)) }
                }
            }
            StorageCategory.ANIMATED_COVERS -> {
                val cs = canvasStore
                if (cs != null) {
                    runCatching { cs.clearSaved() }
                    runCatching { cs.clearRecent() }
                } else {
                    emptyDir(dir("canvas/saved"))
                    emptyDir(dir("canvas/clips_saved"))
                    emptyDir(dir("canvas/clips_recent"))
                }
                runCatching { clips?.files?.clearSaved() }
                runCatching { clips?.files?.clearRecent() }
            }
            StorageCategory.VOCALS_AND_STEMS -> {
                val hook = clearStems
                if (hook != null) runCatching { hook() } else stemDirs.forEach { emptyDir(dir(it)) }
            }
            StorageCategory.IMAGE_AND_APP_CACHE -> {
                val hook = clearImageCache
                if (hook != null) runCatching { hook() } else emptyDir(dir("cache/covers"))
                val updates = clearUpdates
                if (updates != null) runCatching { updates() } else emptyDir(dir("cache/updates"))
                val waves = clearWaves
                if (waves != null) runCatching { waves() } else emptyDir(dir("waves"))
                emptyDir(dir("cache/share"))
            }
        }
        Unit
    }

    /** Clears a single subcategory under VOCALS_AND_STEMS, leaving the other stem folders intact. */
    suspend fun clearStem(category: StemCategory) = synchronized(lock) {
        val dirs = when (category) {
            StemCategory.SING_FULL -> listOf("stems", "sing/stems")
            StemCategory.SING_QUICK -> listOf("stems-quick", "sing/stems-quick")
            StemCategory.ENHANCE_VOCALS -> listOf("enhance-vocals")
            StemCategory.ENHANCE_GENERATED -> listOf("enhance-instrumentals")
            StemCategory.ENHANCE_EXTERNAL -> listOf("enhance-external")
        }
        dirs.forEach { emptyDir(dir(it)) }
        Unit
    }
}
