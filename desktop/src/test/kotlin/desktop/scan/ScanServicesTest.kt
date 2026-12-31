package desktop.scan

import android.content.FilePrefsContext
import com.prism.music.data.prefs.SettingsRepository
import desktop.offline.LocalTrack
import desktop.player.SongScanner
import desktop.test.TestSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** ScanServices wiring: the measure normalization-ready gate, the analysis normalization gate, form resolution and dedup restore. */
class ScanServicesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun service(
        dir: File,
        scanner: SongScanner,
        settings: SettingsRepository = TestSettings.fresh(),
        formOf: (String) -> String = { it },
        analysisNeeds: (String) -> Boolean = { true },
        dedup: DedupWork? = null,
    ): ScanServices = ScanServices.create(
        dataDir = dir,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        settings = settings,
        scanner = { scanner },
        online = { true },
        onlineFlow = MutableStateFlow(true),
        playing = MutableStateFlow(false),
        visible = MutableStateFlow(true),
        localTracks = MutableStateFlow<List<LocalTrack>>(emptyList()),
        likedIds = MutableStateFlow<Set<String>>(emptySet()),
        likedSongs = { emptyList() },
        downloadedIds = MutableStateFlow<Set<String>>(emptySet()),
        downloadsSongs = { emptyList() },
        recentPlay = MutableStateFlow<String?>(null),
        librarySongs = { emptyList() },
        songsByIds = { emptyList() },
        lyrics = FakeLyricsProvider(),
        dedup = dedup,
        analysisNeeds = analysisNeeds,
        formOf = formOf,
    )

    private fun scanner(dir: File): SongScanner =
        SongScanner.create(dir, null, open = { error("not opened") }, busy = { false })

    private suspend fun setSettings(settings: SettingsRepository, normalize: Boolean, albums: Boolean) {
        settings.setNormalize(normalize)
        settings.setNormalizeAlbums(albums)
        withTimeout(3_000) { settings.flow.first { it.normalize == normalize && it.sound.normalizeAlbums == albums } }
    }

    @Test fun measurePendingRequiresAPeakNotJustCurrentLoudness() {
        val dir = tmp.newFolder("scans-measure")
        val sc = scanner(dir)
        val prefs = FilePrefsContext.shared(File(dir, "prefs"))
        val services = service(dir, sc, analysisNeeds = { false })
        try {
            prefs.getSharedPreferences("song_loudness", 0).edit().putFloat("peakless", -10f).apply()
            prefs.getSharedPreferences("song_loudness_version", 0).edit().putInt("peakless", 2).apply()
            assertTrue(sc.loudnessCurrent("peakless"))
            assertEquals(
                "current loudness without a peak is still work",
                listOf("peakless" to "peakless"),
                services.measureSongs.pending(listOf("peakless")),
            )
            prefs.getSharedPreferences("song_peak", 0).edit().putFloat("peakless", -0.5f).apply()
            assertTrue("with its peak it is ready", services.measureSongs.pending(listOf("peakless")).isEmpty())
        } finally {
            services.close()
            sc.close()
        }
    }

    @Test fun analysisPendingRequiresNormalizationReadyForNormalizeOrAlbumsOnly() {
        val dir = tmp.newFolder("scans-analysis-gate")
        val sc = scanner(dir)
        val settings = TestSettings.fresh()
        val services = service(dir, sc, settings = settings, analysisNeeds = { false })
        try {
            val prefs = FilePrefsContext.shared(File(dir, "prefs"))
            // No normalization figure yet, but the analysis itself is current.
            runBlocking { setSettings(settings, normalize = false, albums = false) }
            assertTrue("all off: analysis current is enough", services.analyseSongs.pending(listOf("f")).isEmpty())
            runBlocking { setSettings(settings, normalize = false, albums = true) }
            assertEquals(
                "normalizeAlbums-only requires the normalization figure",
                listOf("f" to "f"),
                services.analyseSongs.pending(listOf("f")),
            )
            prefs.getSharedPreferences("song_loudness", 0).edit().putFloat("f", -11f).apply()
            prefs.getSharedPreferences("song_loudness_version", 0).edit().putInt("f", 2).apply()
            prefs.getSharedPreferences("song_peak", 0).edit().putFloat("f", -1f).apply()
            assertTrue("ready figure: done", services.analyseSongs.pending(listOf("f")).isEmpty())
            prefs.getSharedPreferences("song_peak", 0).edit().remove("f").apply()
            runBlocking { setSettings(settings, normalize = true, albums = false) }
            assertEquals(
                "Normalize on requires the figure (peak missing)",
                listOf("f" to "f"),
                services.analyseSongs.pending(listOf("f")),
            )
            runBlocking { setSettings(settings, normalize = false, albums = false) }
            assertTrue("off again: analysis current is enough", services.analyseSongs.pending(listOf("f")).isEmpty())
        } finally {
            services.close()
            sc.close()
        }
    }

    @Test fun measureAndAnalyseUseTheSharedFormResolverForPickedAndMatchedLocalForms() {
        val dir = tmp.newFolder("scans-forms")
        val sc = scanner(dir)
        val forms = mapOf("pickedSong" to "pickedVersion", "matchedSong" to "local:abc")
        val services = service(dir, sc, formOf = { forms[it] ?: it }, analysisNeeds = { true })
        try {
            assertEquals(listOf("pickedVersion" to "pickedSong"), services.measureSongs.pending(listOf("pickedSong")))
            assertEquals(listOf("local:abc" to "matchedSong"), services.measureSongs.pending(listOf("matchedSong")))
            assertEquals(listOf("pickedVersion" to "pickedSong"), services.analyseSongs.pending(listOf("pickedSong")))
            assertEquals(listOf("local:abc" to "matchedSong"), services.analyseSongs.pending(listOf("matchedSong")))
        } finally {
            services.close()
            sc.close()
        }
    }

    @Test fun restoreInterruptedIncludesStandaloneDedupCheckpoint() {
        val dir = tmp.newFolder("scans-dedup-restore")
        val sc = scanner(dir)
        val dedup = FakeDedup().apply { restoreReturns = true }
        val services = service(dir, sc, dedup = dedup)
        try {
            assertTrue("the restored dedup checkpoint counts", runBlocking { services.restoreInterrupted() })
            assertEquals(1, dedup.restores)
            assertNull("standalone restore has no FullScan owner", dedup.lastRestoreOwner)
        } finally {
            services.close()
            sc.close()
        }
    }
}
