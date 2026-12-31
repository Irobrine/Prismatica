package desktop.scan.dedup

import androidx.room.Room
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.prism.music.data.dedup.DedupDatabase
import desktop.data.SafeCloseDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * The desktop's duplicate-hiding database: the phone's separate `prism_dedup.db` schema (version 1), kept beside
 * `prism.db` in the data folder. It is never part of `prism.db`'s schema or migrations.
 */
object DesktopDedupDatabase {
    const val FILE_NAME = "prism_dedup.db"

    /** Room's own threads, never Dispatchers.IO's (as DesktopDatabase: blocking write/read callers may fill IO). */
    private val databaseThreads = Dispatchers.IO.limitedParallelism(4, "prism-dedup-db")

    fun fileIn(dataDir: File): File = File(dataDir, FILE_NAME)

    fun open(file: File): DedupDatabase {
        file.parentFile?.mkdirs()
        return Room.databaseBuilder<DedupDatabase>(name = file.absolutePath)
            .setDriver(SafeCloseDriver(BundledSQLiteDriver()))
            .setQueryCoroutineContext(databaseThreads)
            .build()
    }

    /** Folds the write-ahead log into the main file (for a backup copy made while Prism runs). Blocking. */
    fun checkpoint(db: DedupDatabase) {
        runBlocking {
            db.useWriterConnection { t ->
                t.usePrepared("PRAGMA wal_checkpoint(FULL)") { st -> st.step() }
            }
        }
    }
}
