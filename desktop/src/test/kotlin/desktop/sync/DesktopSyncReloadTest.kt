package desktop.sync

import com.prism.music.data.PrismLibrary
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.sync.RegisterKind
import com.prism.music.sync.SyncKinds
import desktop.data.ArtistPrefs
import desktop.data.DesktopSettings
import desktop.data.Dislikes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Wave 5 sync reloads: synced dislikes and starred artists reach the live desktop stores immediately. */
class DesktopSyncReloadTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun end() { scope.cancel() }

    @Test
    fun syncedDislikesAndStarredArtistsReloadTheLiveStores() {
        val dir = Files.createTempDirectory("sync-reload-").toFile()
        val prefsContext = DesktopSettings.prefsContext(dir)
        val dislikes = Dislikes(prefsContext.getSharedPreferences(Dislikes.PREFS, 0))
        val artistPrefs = ArtistPrefs(dir)
        val settings: SettingsRepository = DesktopSettings.open(dir, scope)
        val parts = DesktopSync.Parts(
            library = PrismLibrary(File(dir, "library")),
            settings = settings,
            prefs = { name -> prefsContext.getSharedPreferences(name, 0) },
            artistPrefs = { artistPrefs },
        )
        val sync = DesktopSync(dir, parts, scope, debounceMs = 100, firstSyncYields = false)

        val dislikeKind = sync.kinds.first { it.name == SyncKinds.DISLIKE } as RegisterKind
        dislikeKind.applyIncoming(mapOf("vidMadeUp1" to "1"))
        assertTrue(dislikes.isDisliked("vidMadeUp1"))
        assertEquals(setOf("vidMadeUp1"), dislikes.dislikedIds.value)

        val favoriteKind = sync.kinds.first { it.name == SyncKinds.FAVORITE_ARTIST } as RegisterKind
        favoriteKind.applyIncoming(
            mapOf("UCmadeup" to """{"id":"UCmadeup","name":"Made-up Star","thumbnail":null,"at":7}"""),
        )
        assertEquals(listOf("UCmadeup"), artistPrefs.favorites.value.map { it.id })
        assertEquals("Made-up Star", artistPrefs.favorites.value.single().name)

        // Removing them syncs back out as empty.
        dislikeKind.applyIncoming(mapOf("vidMadeUp1" to null))
        assertTrue(dislikes.dislikedIds.value.isEmpty())
        favoriteKind.applyIncoming(mapOf("UCmadeup" to null))
        assertTrue(artistPrefs.favorites.value.isEmpty())
    }
}
