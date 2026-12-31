package desktop.offline

import com.prism.music.data.model.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * A finished phone download waiting to be put in this computer's download list (a restore of a phone backup's
 * Downloads part). Its audio is already in `<data>/downloads/<file>`; [DesktopDownloads] takes it in at the next start,
 * after [DesktopDownloads.recover] has put the existing list and files right.
 */
@Serializable
data class PendingDownload(
    val id: String,
    val song: Song,
    /** The file's name directly in the desktop's default downloads folder (`<data>/downloads`). */
    val file: String,
    val mime: String,
    val itag: Int = 0,
    val bitrate: Int = 0,
    val bytes: Long,
    val addedAt: Long = 0,
)

/** The small hand-over file between a staged restore and [DesktopDownloads]. */
object DownloadImport {
    const val FILE = "downloads_import.json"
    const val STAGED = "downloads_import.json"
    const val STAGED_DIR = "downloads"

    private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val LIST = ListSerializer(PendingDownload.serializer())

    fun encode(entries: List<PendingDownload>): String = JSON.encodeToString(LIST, entries)
    fun decode(text: String): List<PendingDownload> = JSON.decodeFromString(LIST, text)
}
