package desktop.data.dedup

import com.prism.music.data.dedup.AudioFingerprint
import com.prism.music.data.dedup.DedupDatabase
import com.prism.music.data.dedup.DedupStore
import com.prism.music.data.dedup.Relation
import com.prism.music.data.dedup.RelationSet
import com.prism.music.data.dedup.RelationSource
import desktop.scan.dedup.DesktopDedupDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The desktop `prism_dedup.db`: Room on bundled SQLite, persisted across restarts with all dedup tables. */
class DedupDatabaseTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun open(name: String = "prism_dedup.db"): Pair<File, DedupDatabase> {
        val file = File(tmp.newFolder(), name)
        return file to DesktopDedupDatabase.open(file)
    }

    @Test
    fun fingerprintsAreCachedStaleAndFailedAsOnThePhone() = runBlocking {
        val (_, db) = open()
        try {
            val store = DedupStore(db.dao())
            val fp = AudioFingerprint(1, 12_000, 16_000, longArrayOf(1L, 2L, 3L))
            store.putFingerprint("local:1", fp, sizeBytes = 100, modifiedMs = 500, now = 1_000)
            assertTrue(store.fingerprint("local:1")!!.sameAs(fp))
            assertTrue(store.fingerprints().single().state == "ok")
            assertEquals(0, store.failedCount())
            store.markStale("local:1")
            assertEquals("stale", store.fingerprints().single().state)
            assertEquals(1, db.dao().unindexed().size)

            store.putFingerprint("local:2", fp, 100, 500, 1_001, error = "decode failed")
            assertEquals("failed", store.fingerprints().first { it.key == "local:2" }.state)
            assertEquals(2, db.dao().unindexed().size)
            assertEquals(1, store.failedCount())
        } finally {
            db.close()
        }
    }

    @Test
    fun rescanReplacesOnlyAutomaticRelationships() = runBlocking {
        val (_, db) = open()
        try {
            val store = DedupStore(db.dao())
            val set = RelationSet()
            set.confirm("a", "b", 9.0, 1L)
            set.separate("c", "d", 1L)
            set.replaceAuto(listOf(Relation("a", "c", RelationSource.AUTO, 30.0)))
            store.saveRelations(set)

            val loaded = store.relationSet()
            assertTrue(loaded.hasPair("a", "b", RelationSource.CONFIRMED))
            assertTrue(loaded.hasPair("c", "d", RelationSource.SEPARATED))
            assertTrue(loaded.hasPair("a", "c", RelationSource.AUTO))

            loaded.replaceAuto(listOf(Relation("b", "d", RelationSource.AUTO, 40.0)))
            store.saveRelations(loaded)
            val again = store.relationSet()
            assertFalse(again.hasPair("a", "c"))
            assertTrue(again.hasPair("b", "d", RelationSource.AUTO))
            assertTrue(again.hasPair("a", "b", RelationSource.CONFIRMED))
            assertTrue(again.hasPair("c", "d", RelationSource.SEPARATED))
            assertEquals(3, store.relationsFlow().first().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun exclusionsPinsAndMetaPersistAcrossReopen() = runBlocking {
        val file = File(tmp.newFolder(), "persist/prism_dedup.db")
        var db = DesktopDedupDatabase.open(file)
        try {
            val store = DedupStore(db.dao())
            val fp = AudioFingerprint(AudioFingerprint.VERSION, 30_000, 16_000, longArrayOf(4L, 5L, 6L))
            store.putFingerprint("local:9", fp, 1234, 42, 10L)
            store.setExclusion("local:9", true, "a cover I want to keep", 10L)
            store.setPin("video7", true, 12L)
            store.setMeta(DedupStore.META_INDEX_OUTDATED, "true")
            val set = RelationSet()
            set.addManual("video7", "s1", 3L)
            store.saveRelations(set)
            DesktopDedupDatabase.checkpoint(db)
        } finally {
            db.close()
        }

        db = DesktopDedupDatabase.open(file)
        try {
            val store = DedupStore(db.dao())
            assertTrue("local:9" in store.exclusions())
            assertEquals(setOf("video7"), store.pins())
            assertEquals("true", store.meta(DedupStore.META_INDEX_OUTDATED))
            assertTrue(store.fingerprint("local:9")!!.sameAs(AudioFingerprint(AudioFingerprint.VERSION, 30_000, 16_000, longArrayOf(4L, 5L, 6L))))
            assertTrue(store.relationSet().hasPair("video7", "s1", RelationSource.MANUAL))

            store.setExclusion("local:9", false, "", 11L)
            assertTrue(store.exclusions().isEmpty())
            store.setPin("video7", false, 13L)
            assertTrue(store.pins().isEmpty())
        } finally {
            db.close()
        }
    }
}
