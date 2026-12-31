package desktop.data.backup

import com.prism.music.data.TransferEntry
import com.prism.music.data.TransferManifest
import com.prism.music.data.TransferWire
import desktop.data.TestDatabases
import desktop.sync.AdbResult
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Base64

private val testJson = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }

/** USB transfer from a phone: the first transfer sends everything compatible; later ones send only changed entries. */
class PhoneUsbTransferTest {

    private class FakePhone(val entries: MutableMap<String, ByteArray>, var parts: List<String> = listOf("SETTINGS", "LIBRARY", "HISTORY")) : PhoneTransferAdb {
        val requested = mutableListOf<List<String>?>()
        val requestedOffsets = mutableListOf<Long>()
        var deviceLine = "List of devices attached\nPHONE123\tdevice model:Pixel_9\n"
        var authorityFound = true
        /** Cut the next bundle stream after this many payload bytes of this entry, as an unplugged cable would. */
        var cutEntry: String? = null
        var cutAfter: Int = 0

        private fun manifest(): TransferManifest = TransferManifest(
            parts = parts,
            entries = entries.filterKeys { it != PhoneBackup.MANIFEST }.map { (name, bytes) ->
                TransferEntry(name, bytes.size.toLong(), sha(bytes))
            },
        )

        private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        override fun listDevices(adb: String): AdbResult = AdbResult(0, deviceLine)

        override fun capture(adb: String, args: List<String>): AdbResult = AdbResult(0, "package:com.prismatica.music\n")

        override fun stream(adb: String, args: List<String>, timeoutMs: Long, read: (InputStream) -> Unit): AdbResult {
            val uri = URI(args[args.indexOf("--uri") + 1])
            val path = uri.path.trim('/')
            if (!authorityFound || uri.authority != "com.prismatica.music.transfer") return AdbResult(0, "Error: provider not found")
            if (path == "manifest") {
                val bytes = testJson.encodeToString(TransferManifest.serializer(), manifest()).toByteArray()
                read(ByteArrayInputStream(bytes))
                return AdbResult(0, "")
            }
            val params = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate { p ->
                val i = p.indexOf('=')
                if (i < 0) p to "" else p.substring(0, i) to p.substring(i + 1)
            }
            val names: List<String>? = if (params["all"] == "1") null else {
                val q = params["names"].orEmpty()
                if (q.isEmpty()) emptyList() else String(Base64.getUrlDecoder().decode(q), Charsets.UTF_8).lines().filter { it.isNotEmpty() }
            }
            val offset = params["offset"]?.toLongOrNull() ?: 0L
            requested += names
            requestedOffsets += offset
            val out = ByteArrayOutputStream()
            val d = DataOutputStream(out)
            d.write(TransferWire.MAGIC.toByteArray(Charsets.UTF_8))
            var cutAt = -1
            fun put(name: String, bytes: ByteArray, start: Long) {
                val nb = name.toByteArray(Charsets.UTF_8)
                d.writeInt(nb.size)
                d.write(nb)
                d.writeLong(bytes.size.toLong())
                d.writeLong(start)
                if (name == cutEntry) cutAt = out.size() + cutAfter
                d.write(bytes, start.toInt(), bytes.size - start.toInt())
            }
            val manifestBytes = entries.getValue(PhoneBackup.MANIFEST)
            put(TransferWire.MANIFEST_ENTRY, manifestBytes, 0L)
            val wanted = names ?: entries.keys.filter { it != PhoneBackup.MANIFEST }
            for (name in wanted) {
                val bytes = entries[name] ?: continue
                val start = if (names != null && names.size == 1) offset else 0L
                put(name, bytes, start)
            }
            d.flush()
            val all = out.toByteArray()
            if (cutEntry != null) {
                cutEntry = null
                val send = all.copyOfRange(0, minOf(cutAt, all.size))
                read(ByteArrayInputStream(send))
                return AdbResult(-1, "device offline")
            }
            read(ByteArrayInputStream(all))
            return AdbResult(0, "")
        }
    }

    private fun phoneEntries(work: File): MutableMap<String, ByteArray> {
        val db = TestDatabases.phoneBuilt(File(work, "phone-db/prism.db"))
        val entries = linkedMapOf<String, ByteArray>()
        entries[PhoneBackup.MANIFEST] = """{"format":2,"app":"com.prismatica.music","versionCode":1015,"versionName":"1.9.1","createdAt":1,"withDownloads":false,"downloads":[],"parts":["SETTINGS","LIBRARY","HISTORY"],"scans":1}""".toByteArray()
        entries[PhoneBackup.SETTINGS_ENTRY] = """{"made_up_choice":"s:teal","made_up_switch":"b:false","made_up_count":"i:3"}""".toByteArray()
        entries[PhoneBackup.DB_ENTRY] = db.readBytes()
        entries["files/library/prism.json"] = """{"playlists":[{"id":"phone-made-up","name":"Phone list"}]}""".toByteArray()
        entries["files/library/tags.json"] = """{"tags":[]}""".toByteArray()
        entries["files/library/transitions.json"] = """{"rows":[]}""".toByteArray()
        entries["files/library/blends.json"] = """{"rows":[]}""".toByteArray()
        entries["files/library/video_songs.json"] = """[]""".toByteArray()
        entries["files/rewind/2025.json"] = """{"phone":"made-up"}""".toByteArray()
        entries["shared_prefs/looks.xml"] = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><string name="basis">phone-look</string></map>
""".toByteArray()
        return entries
    }

    @Test fun firstTransferStagesEverythingThenOnlyChangedEntriesAreSent() {
        val work = File(BackupKit.newDataDir("phone-usb-work"), "work").apply { mkdirs() }
        val data = BackupKit.newDataDir("phone-usb-data")
        val entries = phoneEntries(work)
        val phone = FakePhone(entries)
        val transfer = PhoneUsbTransfer(data, findAdb = { "adb" }, adb = phone)

        val first = transfer.sync()
        assertTrue(first is PhoneTransferOutcome.Staged)
        assertEquals(entries.size - 1, (first as PhoneTransferOutcome.Staged).updated)
        assertEquals(listOf<String?>(null), phone.requested)
        assertTrue(BackupRestore.isPending(data))
        val restored = PendingRestore.apply(data)
        assertTrue(restored is PendingRestore.Result.Done)
        assertEquals(setOf("SETTINGS", "LIBRARY", "HISTORY"), (restored as PendingRestore.Result.Done).staged.partSet.map { it.name }.toSet())
        assertEquals("phone-look", DesktopBackup.readPrefs(File(data, "looks/looks.json"))?.get("basis"))

        // Nothing changed on the phone: no bundle is asked for at all.
        val second = transfer.sync()
        assertEquals(PhoneTransferOutcome.UpToDate, second)
        assertEquals(1, phone.requested.size)

        // One file changed: only that entry (and the manifest) is transferred.
        phone.entries["files/library/prism.json"] = """{"playlists":[{"id":"phone-made-up","name":"Changed list"}]}""".toByteArray()
        val third = transfer.sync()
        assertTrue(third is PhoneTransferOutcome.Staged)
        assertEquals(1, (third as PhoneTransferOutcome.Staged).updated)
        assertEquals(listOf(listOf("files/library/prism.json")), phone.requested.drop(1))
        assertTrue(PendingRestore.apply(data) is PendingRestore.Result.Done)
        assertTrue(File(data, "library/prism.json").readText().contains("Changed list"))
    }

    @Test fun anInterruptedTransferResumesThePartialEntryAndSkipsCompletedOnes() {
        val work = File(BackupKit.newDataDir("phone-usb-resume-work"), "work").apply { mkdirs() }
        val data = BackupKit.newDataDir("phone-usb-resume")
        val entries = phoneEntries(work)
        val big = ByteArray(300_000) { (it % 251).toByte() }
        entries["files/looks/big.bin"] = big
        val phone = FakePhone(entries)
        val transfer = PhoneUsbTransfer(data, findAdb = { "adb" }, adb = phone)

        phone.cutEntry = "files/looks/big.bin"
        phone.cutAfter = 123_456
        val interrupted = runCatching { transfer.sync() }
        assertTrue(interrupted.exceptionOrNull() is PhoneTransferException)
        assertFalse("nothing was staged from a cut-short transfer", BackupRestore.isPending(data))
        assertFalse("the cut entry isn't complete yet", File(data, "phone-transfer/entries/files/looks/big.bin").exists())
        val partial = File(data, "phone-transfer/partials/files/looks/big.bin")
        assertTrue("the partial entry was kept", partial.isFile)
        assertEquals(123_456L, partial.length())

        val progress = ArrayList<PhoneTransferProgress>()
        val resumed = transfer.sync { progress += it }
        assertTrue(resumed is PhoneTransferOutcome.Staged)
        assertEquals(1, (resumed as PhoneTransferOutcome.Staged).updated)
        assertEquals(listOf(null, listOf("files/looks/big.bin")), phone.requested)
        assertEquals(listOf(0L, 123_456L), phone.requestedOffsets)
        assertTrue("the resumed request sent only the remaining bytes", resumed.bytes < big.size)
        assertTrue(progress.isNotEmpty())
        assertTrue("progress reports resuming", progress.any { it.resumed })
        assertEquals(big.size.toLong(), progress.last().bytesDone)
        assertTrue(progress.last().bytesTotal >= big.size)
        assertTrue(PendingRestore.apply(data) is PendingRestore.Result.Done)
        assertTrue(File(data, "looks/big.bin").readBytes().contentEquals(big))
    }

    @Test fun noPhoneOrUnauthorizedIsSaidPlainly() {
        val data = BackupKit.newDataDir("phone-usb-none")
        val phone = FakePhone(mutableMapOf())
        phone.deviceLine = "List of devices attached\n"
        val e1 = runCatching { PhoneUsbTransfer(data, findAdb = { "adb" }, adb = phone).sync() }.exceptionOrNull()
        assertTrue(e1 is PhoneTransferException)
        phone.deviceLine = "List of devices attached\nPHONE123\tunauthorized\n"
        val e2 = runCatching { PhoneUsbTransfer(data, findAdb = { "adb" }, adb = phone).sync() }.exceptionOrNull()
        assertTrue(e2 is PhoneTransferException)
        val e3 = runCatching { PhoneUsbTransfer(data, findAdb = { null }, adb = phone).sync() }.exceptionOrNull()
        assertTrue(e3 is PhoneTransferException)
    }

    @Test fun aTransferManifestNeverRestoresAccountsEvenIfNamed() {
        val work = File(BackupKit.newDataDir("phone-usb-acct-work"), "work").apply { mkdirs() }
        val data = BackupKit.newDataDir("phone-usb-acct")
        val entries = phoneEntries(work)
        // A manifest naming Accounts and carrying sign-in values must not put them in place through a USB transfer.
        entries[PhoneBackup.MANIFEST] = """{"format":2,"app":"com.prismatica.music","versionCode":1015,"versionName":"1.9.1","createdAt":1,"withDownloads":false,"downloads":[],"parts":["SETTINGS","LIBRARY","HISTORY","ACCOUNTS"],"scans":1}""".toByteArray()
        entries[PhoneBackup.SETTINGS_ENTRY] = """{"made_up_choice":"s:teal","cookie":"s:SAPISID=secret"}""".toByteArray()
        val phone = FakePhone(entries, parts = listOf("SETTINGS", "LIBRARY", "HISTORY", "ACCOUNTS"))
        val transfer = PhoneUsbTransfer(data, findAdb = { "adb" }, adb = phone)
        transfer.sync()
        val r = PendingRestore.apply(data) as PendingRestore.Result.Done
        assertFalse("accounts aren't restored", r.staged.accounts)
        assertFalse("the phone's sign-in isn't restored", File(data, "shared_prefs/account.xml").exists())
    }
}
