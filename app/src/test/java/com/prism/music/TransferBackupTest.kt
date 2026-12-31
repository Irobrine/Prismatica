package com.prism.music

import com.prism.music.data.Backup
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

/** USB transfer to the desktop: everything compatible, never Accounts or phone-only models, and only changed entries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TransferBackupTest {
    private val app = RuntimeEnvironment.getApplication()
    private val files = app.filesDir
    private val data = files.parentFile!!

    private fun put(rel: String, text: String) = File(data, rel).apply { parentFile?.mkdirs(); writeText(text) }
    private fun xml(body: String) = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n$body</map>\n"

    private fun zipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory) out[e.name] = z.readBytes()
            }
        }
        return out
    }

    @Test fun transferManifestAndBundlesExcludeSignInsModelsAndOnlySendRequestedEntries(): Unit = runBlocking {
        val c = AppContainer(app)
        try {
            put("shared_prefs/looks.xml", xml("    <string name=\"basis\">phone-look</string>\n"))
            put("shared_prefs/spotify.xml", xml("    <string name=\"client_id\">made-up</string>\n"))
            put("shared_prefs/lastfm.xml", xml("    <string name=\"session\">made-up</string>\n"))
            put("files/library/prism.json", """{"playlists":[{"id":"PL1","name":"Mine"}]}""")
            put("files/account/prism-account.json", """{"secret":"made-up"}""")
            put("files/models/model.bin", "phone-only model")
            put("files/looks/my-one.json", """{"id":"my-one"}""")
            put("files/stems/song1.pcm", "stem")
            put("files/scan_files.json", """{"files":[]}""")
            put("files/lyrics-enhance/jobs.json", "in-progress")
            put("databases/prism_dedup.db", "dedup")
            val manifest = c.backup.transferManifest()
            assertFalse("Accounts never travel", "ACCOUNTS" in manifest.parts)
            val names = manifest.entries.map { it.name }.toSet()
            assertTrue("files/library/prism.json" in names)
            assertTrue("shared_prefs/looks.xml" in names)
            assertTrue("files/looks/my-one.json" in names)
            assertTrue("files/stems/song1.pcm" in names)
            for (bad in listOf(
                "files/account/prism-account.json", "shared_prefs/spotify.xml", "shared_prefs/lastfm.xml",
                "files/models/model.bin", "files/scan_files.json", "files/lyrics-enhance/jobs.json", "databases/prism_dedup.db",
            )) {
                assertFalse("$bad is not compatible with a computer", bad in names)
            }

            // A subset bundle holds the manifest and only the entries asked for.
            val subset = ByteArrayOutputStream()
            c.backup.exportTransfer(subset, setOf("files/library/prism.json"))
            val sub = zipEntries(subset.toByteArray())
            assertEquals(setOf("prism-backup.json", "files/library/prism.json"), sub.keys)
            val manifestText = sub.getValue("prism-backup.json").decodeToString()
            assertFalse("the backup manifest never names Accounts", "\"ACCOUNTS\"" in manifestText)
            assertFalse("a transfer has no trailing integrity list to mismatch its subset", "\"integrity\":1" in manifestText)
            assertFalse("settings and sign-in files stay out of a subset", "settings.json" in sub)

            // The first transfer (all entries) has the stems and looks, and still no sign-ins or models.
            val full = ByteArrayOutputStream()
            c.backup.exportTransfer(full, null)
            val all = zipEntries(full.toByteArray())
            assertTrue("files/looks/my-one.json" in all)
            assertTrue("files/stems/song1.pcm" in all)
            assertTrue("shared_prefs/looks.xml" in all)
            assertFalse(all.keys.any { it.startsWith("files/account/") || it.startsWith("files/models/") || it == "shared_prefs/spotify.xml" })

            // A changed file gets a new fingerprint so the next transfer sends only it.
            val before = manifest.entries.first { it.name == "files/library/prism.json" }.sig
            val library = File(data, "files/library/prism.json")
            library.writeText("""{"playlists":[{"id":"PL2","name":"Changed"}]}""")
            library.setLastModified(library.lastModified() + 2_000)
            val after = c.backup.transferManifest().entries.first { it.name == "files/library/prism.json" }.sig
            assertNotEquals(before, after)
            assertTrue(Backup.TRANSFER_PARTS.none { it.name == "ACCOUNTS" })
        } finally {
            lazyOf(c).closeAfterTest()
        }
    }
}
