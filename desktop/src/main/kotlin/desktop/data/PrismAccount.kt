package desktop.data

import com.prism.music.data.mirror.MirrorMarker
import com.prism.music.ui.theme.PrismAvatar
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Path
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.ImageOutputStream
import kotlin.math.min

/**
 * A Prism Account on this computer: who the listener is in Prism, kept only here (and in their backups). There's no
 * Prism server, so it's not a sign-in anywhere: a name and a picture that Prism uses wherever it names them, and the
 * owner of what Prism keeps here. Kept in `<data>/account/profile.json` and `<data>/account/picture.jpg`, the phone's
 * own `files/account/` files and JSON fields, so backups move it between the phone and the computer as they are.
 */
class PrismAccount(
    dataDir: File = DesktopPaths.dataDir,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Optional YouTube Music library copy hook (the desktop's wiring supplies the account read/import). */
    private val bringOverHook: (suspend (progress: (String) -> Unit) -> Brought)? = null,
) {
    @Serializable
    data class Profile(
        val name: String,
        val createdAt: Long,
        /** Moves on when the picture changes (so pictures showing it reload); 0 when there's none. */
        val picture: Long = 0,
        /** One of Prism's own pictures ([PrismAvatar] id), when no photo is picked. */
        val avatar: String? = null,
        /** YouTube Music playlist id -> the Prism playlist it was copied into. */
        val brought: Map<String, String> = emptyMap(),
        val broughtAt: Long = 0,
    )

    /** [failed]: playlists that couldn't be read, or not to their end. */
    data class Brought(val playlists: Int, val albums: Int, val artists: Int, val failed: Int) {
        val isEmpty: Boolean get() = playlists == 0 && albums == 0 && artists == 0 && failed == 0
    }

    val dir: File = File(dataDir, "account")
    val file: File = File(dir, "profile.json")
    val pictureFile: File = File(dir, "picture.jpg")

    private val _profile = MutableStateFlow(read())
    val profile: StateFlow<Profile?> = _profile.asStateFlow()

    /** One library copy at a time: two at once would each copy every playlist. */
    private val bringing = Mutex()

    private fun read(): Profile? = runCatching {
        if (!file.isFile) return null
        JSON.decodeFromString(Profile.serializer(), file.readText())
    }.getOrNull()

    @Synchronized
    private fun write(p: Profile?) {
        _profile.value = p
        runCatching {
            if (p == null) {
                file.delete()
                return@runCatching
            }
            dir.mkdirs()
            writeWhole(file, JSON.encodeToString(Profile.serializer(), p))
        }.onFailure { System.err.println("account: couldn't save profile: $it") }
    }

    /** Re-reads the profile (after a backup is restored or sync wrote it). */
    @Synchronized
    fun reload() {
        _profile.value = read()
    }

    fun create(name: String) {
        val clean = name.trim().take(MAX_NAME)
        if (clean.isBlank()) return
        write(_profile.value?.copy(name = clean) ?: Profile(clean, clock()))
    }

    fun rename(name: String) = create(name)

    /**
     * Cuts [source] to a centred square at most [SIZE] px and keeps it as a JPEG in [pictureFile] (written beside it,
     * then put in place in one rename). The original is never touched. False when there's no profile yet, or the file
     * isn't a picture that can be read/written.
     */
    fun setPicture(source: File): Boolean {
        val p = _profile.value ?: return false
        if (!saveSquare(source, pictureFile, SIZE)) return false
        write(p.copy(picture = clock(), avatar = null))
        return true
    }

    fun setPicture(source: Path): Boolean = setPicture(source.toFile())

    /** One of Prism's own pictures instead of a photo (the photo, if any, goes). Unknown ids are ignored. */
    fun setAvatar(id: String) {
        if (PrismAvatar.of(id) == null) return
        val p = _profile.value ?: return
        pictureFile.delete()
        write(p.copy(picture = 0, avatar = id))
    }

    fun clearPicture() {
        pictureFile.delete()
        _profile.value?.let { write(it.copy(picture = 0, avatar = null)) }
    }

    /** Removes the name and picture only: the music, likes, playlists and history on this computer stay. */
    fun delete() {
        pictureFile.delete()
        write(null)
    }

    // ------------------------------------------------------------ YouTube Music library into Prism

    /**
     * Copies the signed-in YouTube Music library into Prism, when the desktop wiring supplied a [bringOverHook]. Records
     * when it last ran. With no hook (signed out, or a build without one) it copies nothing.
     */
    suspend fun bringOver(progress: (String) -> Unit = {}): Brought {
        val hook = bringOverHook ?: return Brought(0, 0, 0, 0)
        return bringing.withLock {
            val result = hook(progress)
            _profile.value?.let { write(it.copy(broughtAt = clock())) }
            result
        }
    }

    /** Records one copied playlist in the profile (YouTube Music playlist id -> the Prism playlist's id). */
    fun noteBrought(ytPlaylistId: String, prismPlaylistId: String) {
        _profile.value?.let { write(it.copy(brought = it.brought + (ytPlaylistId to prismPlaylistId))) }
    }

    /**
     * #653: deletes the kept Prism playlist copies recorded in the profile and clears their mapping. When [existingIds]
     * is given only copies still present are counted and passed to [delete]; otherwise every recorded copy is. Returns
     * how many kept copies were cleared (or deleted).
     */
    fun clearBroughtCopies(existingIds: Set<String>? = null, delete: (String) -> Unit = {}): Int {
        val p = _profile.value ?: return 0
        val ids = p.brought.values.distinct().filter { existingIds == null || it in existingIds }
        ids.forEach { runCatching { delete(it) } }
        if (p.brought.isNotEmpty() || p.broughtAt != 0L) write(p.copy(brought = emptyMap(), broughtAt = 0))
        return ids.size
    }

    companion object {
        const val MAX_NAME = 40
        const val SIZE = 720
        private const val JPEG_QUALITY = 0.90f

        private val JSON = Json { ignoreUnknownKeys = true; isLenient = true }

        /** Cuts [source] to a centred square at most [size] px and writes it to [dest] as a JPEG, atomically. */
        internal fun saveSquare(source: File, dest: File, size: Int = SIZE): Boolean = runCatching {
            if (!source.isFile) return false
            val original: BufferedImage = ImageIO.read(source) ?: return false
            if (original.width <= 0 || original.height <= 0) return false
            val side = min(original.width, original.height)
            val x = (original.width - side) / 2
            val y = (original.height - side) / 2
            val target = if (side > size) size else side
            val cut = BufferedImage(target, target, BufferedImage.TYPE_INT_RGB)
            val g = cut.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                // JPEG has no alpha: composite transparent photos on white, never a dark/odd channel.
                g.color = Color.WHITE
                g.fillRect(0, 0, target, target)
                g.drawImage(original, 0, 0, target, target, x, y, x + side, y + side, null)
            } finally {
                g.dispose()
            }
            dest.absoluteFile.parentFile?.let { it.mkdirs() }
            val tmp = File.createTempFile(dest.name + ".", ".tmp", dest.absoluteFile.parentFile)
            try {
                val writer = ImageIO.getImageWritersByFormatName("jpeg").let { if (it.hasNext()) it.next() else null }
                    ?: return false
                val out: ImageOutputStream = ImageIO.createImageOutputStream(tmp) ?: return false
                try {
                    writer.output = out
                    val param = writer.defaultWriteParam
                    if (param.canWriteCompressed()) {
                        param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                        param.compressionQuality = JPEG_QUALITY
                    }
                    writer.write(null, IIOImage(cut, null, null), param)
                    out.flush()
                } finally {
                    runCatching { writer.dispose() }
                    runCatching { out.close() }
                }
                moveIntoPlace(tmp, dest)
                true
            } finally {
                tmp.delete()
            }
        }.getOrElse {
            System.err.println("account: couldn't save picture: $it")
            false
        }

        /**
         * Release check 1.9.0 B3: one of Prism's own YouTube mirrors ("Keep Prism's playlists in your YouTube account"),
         * known by this device's links ([mirrorIds]) or by Prism's marker in its [description]. Bring over leaves it
         * alone, so a mirror never comes back in as a new Prism playlist.
         */
        fun isPrismMirror(id: String, description: String?, mirrorIds: Set<String>): Boolean =
            id.removePrefix("VL") in mirrorIds || MirrorMarker.prismIdIn(description) != null

        /**
         * #653: Prism playlist ids that are kept copies of playlists currently in the signed-in YouTube Music account.
         * Hidden while the original is present so each playlist shows once; if the listener signs out or the original
         * leaves the account, the kept copy shows up again.
         */
        fun shadowedCopies(
            brought: Map<String, String>,
            accountPlaylistIds: Set<String>,
            signedIn: Boolean,
        ): Set<String> {
            if (!signedIn || brought.isEmpty() || accountPlaylistIds.isEmpty()) return emptySet()
            val norm = accountPlaylistIds.mapTo(HashSet()) { it.removePrefix("VL") }
            return brought.entries.mapNotNull { (ytId, prismId) ->
                if (ytId in accountPlaylistIds || ytId.removePrefix("VL") in norm) prismId else null
            }.toSet()
        }
    }
}
