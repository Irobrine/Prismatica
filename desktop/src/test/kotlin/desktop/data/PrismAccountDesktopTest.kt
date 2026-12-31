package desktop.data

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.math.abs

/** The desktop PrismAccount: the phone's account/profile.json + picture.jpg, atomic writes, square 720 JPEG pictures. */
class PrismAccountDesktopTest {
    private fun newDir(): File = Files.createTempDirectory("prism-account-").toFile()

    private fun png(dir: File, w: Int = 1000, h: Int = 500): File {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.color = Color.RED
            g.fillRect(0, 0, w / 2, h)
            g.color = Color.BLUE
            g.fillRect(w / 2, 0, w - w / 2, h)
        } finally {
            g.dispose()
        }
        val f = File(dir, "source-${w}x$h.png")
        ImageIO.write(img, "png", f)
        return f
    }

    @Test fun createAndRenameKeepNameTrimmedAndAtMost40() {
        val dir = newDir()
        val account = PrismAccount(dir, clock = { 1234L })
        assertNull(account.profile.value)
        account.create("   ")
        assertNull("a blank name makes no account", account.profile.value)
        account.create("  Luna  ")
        val p = account.profile.value!!
        assertEquals("Luna", p.name)
        assertEquals(1234L, p.createdAt)
        assertEquals(0L, p.picture)
        assertNull(p.avatar)
        assertEquals(0L, p.broughtAt)

        account.rename("x".repeat(60))
        assertEquals(40, account.profile.value!!.name.length)
        assertEquals(1234L, account.profile.value!!.createdAt)

        // Stored as the phone's profile.json, and read back by a fresh store.
        val file = File(dir, "account/profile.json")
        assertTrue(file.isFile)
        val json = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals("x".repeat(40), json["name"]!!.jsonPrimitive.content)
        assertEquals("1234", json["createdAt"]!!.jsonPrimitive.content)
        assertEquals("x".repeat(40), PrismAccount(dir).profile.value!!.name)
    }

    @Test fun avatarMustBeKnownAndClearsThePhoto() {
        val dir = newDir()
        val account = PrismAccount(dir)
        account.create("Sam")
        account.setAvatar("ring")
        assertEquals("ring", account.profile.value!!.avatar)
        assertEquals(0L, account.profile.value!!.picture)

        account.setAvatar("not-an-avatar")
        assertEquals("keeps the known avatar on an unknown id", "ring", account.profile.value!!.avatar)

        // A photo replaces the avatar; an avatar deletes the photo file.
        val photo = png(dir, 300, 300)
        assertTrue(account.setPicture(photo))
        assertNull(account.profile.value!!.avatar)
        assertTrue(account.pictureFile.isFile)
        account.setAvatar("dawn")
        assertEquals("dawn", account.profile.value!!.avatar)
        assertEquals(0L, account.profile.value!!.picture)
        assertFalse("the photo is gone", account.pictureFile.exists())

        // Clearing and deleting.
        account.clearPicture()
        assertNull(account.profile.value!!.avatar)
        assertEquals(0L, account.profile.value!!.picture)
        account.delete()
        assertNull(account.profile.value)
        assertFalse(File(dir, "account/profile.json").exists())
        assertFalse(account.pictureFile.exists())
    }

    @Test fun setPictureNeedsAProfileAndCutsACentred720JpegAtomically() {
        val dir = newDir()
        val photo = png(dir, 2000, 1000)
        val sourceBytes = photo.readBytes()
        val account = PrismAccount(dir, clock = { 777L })
        assertFalse("no profile yet", account.setPicture(photo))
        assertFalse("the picture file wasn't written", account.pictureFile.exists())

        account.create("Alex")
        assertTrue(account.setPicture(photo.toPath()))
        assertEquals(777L, account.profile.value!!.picture)
        assertNull(account.profile.value!!.avatar)
        assertTrue(account.pictureFile.isFile)
        assertTrue("the original is untouched", photo.readBytes().contentEquals(sourceBytes))

        val saved = ImageIO.read(account.pictureFile)
        assertNotNull(saved)
        assertEquals(720, saved.width)
        assertEquals(720, saved.height)
        // Centred crop: left side comes from the red half, right side from the blue half.
        val left = Color(saved.getRGB(100, 360))
        val right = Color(saved.getRGB(620, 360))
        assertTrue("left is red: $left", left.red > left.blue + 80)
        assertTrue("right is blue: $right", right.blue > right.red + 80)
        // JPEG (not PNG) and no temporary file left behind.
        val magic = account.pictureFile.readBytes().take(2).map { it.toInt() and 0xFF }
        assertEquals(listOf(0xFF, 0xD8), magic)
        assertTrue(File(dir, "account").listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test fun setPictureRejectsNonPicturesWithoutChangingTheProfile() {
        val dir = newDir()
        val account = PrismAccount(dir, clock = { 500L })
        account.create("Jordan")
        val bad = File(dir, "notes.png").apply { writeText("not a picture") }
        assertFalse(account.setPicture(bad))
        assertEquals(0L, account.profile.value!!.picture)
        assertFalse(account.pictureFile.exists())
        assertFalse(account.setPicture(File(dir, "missing.jpg")))
    }

    @Test fun largePhotosAreScaledDownAndSmallOnesKeptWhole() {
        val dir = newDir()
        val account = PrismAccount(dir)
        account.create("Kim")
        val big = png(dir, 1600, 1200)
        assertTrue(account.setPicture(big))
        val saved = ImageIO.read(account.pictureFile)
        assertEquals(720, saved.width)
        assertEquals(720, saved.height)

        val small = png(dir, 120, 80)
        assertTrue(account.setPicture(small))
        val kept = ImageIO.read(account.pictureFile)
        assertEquals(80, kept.width)
        assertEquals(80, kept.height)
        // No data loss in the small crop check: the middle is the boundary of the two halves; colors are red/blue.
        val px = Color(kept.getRGB(10, 40))
        assertTrue(abs(px.blue - px.red) > 20 || px.red > 150 || px.blue > 150)
    }

    @Test fun phoneProfileFixtureReadsAndReloads() {
        val dir = newDir()
        val accountDir = File(dir, "account").apply { mkdirs() }
        File(accountDir, "profile.json").writeText(
            """{"name":"Casey","createdAt":111,"picture":222,"avatar":null,"brought":{"VLabc":"prism:1"},"broughtAt":333,"unknown":1}""",
        )
        val account = PrismAccount(dir)
        val p = account.profile.value!!
        assertEquals("Casey", p.name)
        assertEquals(111L, p.createdAt)
        assertEquals(222L, p.picture)
        assertNull(p.avatar)
        assertEquals(mapOf("VLabc" to "prism:1"), p.brought)
        assertEquals(333L, p.broughtAt)

        // A restore / sync writes the file; reload reads it.
        File(accountDir, "profile.json").writeText("""{"name":"Changed","createdAt":111}""")
        account.reload()
        assertEquals("Changed", account.profile.value!!.name)
        assertEquals(0L, account.profile.value!!.picture)

        // A damaged file reads as no profile, never throws.
        File(accountDir, "profile.json").writeText("{broken")
        account.reload()
        assertNull(account.profile.value)
    }

    @Test fun bringOverUsesTheInjectedHookAndRecordsWhenItRan() = runBlocking {
        val dir = newDir()
        val progress = ArrayList<String>()
        val account = PrismAccount(
            dir,
            clock = { 999L },
            bringOverHook = { report ->
                report("Playlists: 1 of 2")
                PrismAccount.Brought(2, 3, 4, 1)
            },
        )
        account.create("Riley")
        val result = account.bringOver { progress += it }
        assertEquals(PrismAccount.Brought(2, 3, 4, 1), result)
        assertEquals(listOf("Playlists: 1 of 2"), progress)
        assertEquals(999L, account.profile.value!!.broughtAt)

        // With no hook (signed out / not wired), nothing is copied or recorded.
        val plain = PrismAccount(newDir())
        plain.create("Robin")
        assertEquals(PrismAccount.Brought(0, 0, 0, 0), plain.bringOver())
        assertEquals(0L, plain.profile.value!!.broughtAt)
    }

    @Test fun broughtCopiesAreNotedCountedAndCleared() {
        val dir = newDir()
        val account = PrismAccount(dir)
        account.create("Morgan")
        account.noteBrought("VL1", "prism:one")
        account.noteBrought("VL2", "prism:two")
        assertEquals(mapOf("VL1" to "prism:one", "VL2" to "prism:two"), account.profile.value!!.brought)

        val deleted = ArrayList<String>()
        // Only the copy that still exists is counted and removed; the mapping still clears.
        val removed = account.clearBroughtCopies(setOf("prism:two")) { deleted += it }
        assertEquals(1, removed)
        assertEquals(listOf("prism:two"), deleted)
        assertTrue(account.profile.value!!.brought.isEmpty())
        assertEquals(0L, account.profile.value!!.broughtAt)
    }

    @Test fun mirrorAndShadowedCopyRulesMatchThePhone() {
        assertTrue(PrismAccount.isPrismMirror("VLabc", null, setOf("abc")))
        assertTrue(PrismAccount.isPrismMirror("abc", null, setOf("abc")))
        assertTrue(PrismAccount.isPrismMirror("other", "Made with Prism (prism:abc)", emptySet()))
        assertFalse(PrismAccount.isPrismMirror("other", "Just a playlist", emptySet()))

        val brought = mapOf("VLabc" to "prism:1", "def" to "prism:2", "VLghi" to "prism:3")
        assertEquals(
            setOf("prism:1", "prism:2"),
            PrismAccount.shadowedCopies(brought, setOf("abc", "def"), signedIn = true),
        )
        assertTrue(PrismAccount.shadowedCopies(brought, setOf("abc", "def"), signedIn = false).isEmpty())
        assertTrue(PrismAccount.shadowedCopies(brought, emptySet(), signedIn = true).isEmpty())
    }
}
