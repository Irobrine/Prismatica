package desktop.os

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shell identity and Jump List pure logic; no real COM or registry calls. */
class ShellIdentityTest {
    @Test fun identityIsOnlySetByTheInstalledWindowsApp() {
        var called: String? = null
        assertFalse(ShellIdentity.apply(appPath = null, dataDirProperty = null, windows = true) { called = it; true })
        assertFalse(ShellIdentity.apply(appPath = "/tmp/Prism.exe", dataDirProperty = "C:/tmp/data", windows = true) { called = it; true })
        assertFalse(ShellIdentity.apply(appPath = "/tmp/Prism.exe", dataDirProperty = null, windows = false) { called = it; true })
        assertEquals(null, called)
        assertTrue(ShellIdentity.apply(appPath = "/tmp/Prism.exe", dataDirProperty = null, windows = true) { called = it; true })
        assertEquals(ShellIdentity.APP_USER_MODEL_ID, called)
        // A failure is swallowed.
        assertFalse(ShellIdentity.apply(appPath = "/tmp/Prism.exe", dataDirProperty = null, windows = true) { throw IllegalStateException("no") })
    }

    @Test fun jumpListTaskMappingIsPure() {
        val tasks = jumpListTasks { kind -> "Title ${kind.id}" }
        assertEquals(JumpTaskKind.entries, tasks.map { it.kind })
        assertEquals(listOf("--play-pause"), tasks.first { it.kind == JumpTaskKind.PLAY_PAUSE }.args)
        assertEquals(listOf("--next"), tasks.first { it.kind == JumpTaskKind.NEXT }.args)
        assertEquals(listOf("--previous"), tasks.first { it.kind == JumpTaskKind.PREVIOUS }.args)
        assertEquals(listOf("--ambient"), tasks.first { it.kind == JumpTaskKind.AMBIENT }.args)
        assertEquals(listOf("prism://recognize"), tasks.first { it.kind == JumpTaskKind.RECOGNIZE }.args)
        assertEquals("Title play_pause", tasks.first().title)
        assertTrue(tasks.all { it.title.isNotBlank() && it.description == it.title })
        assertEquals(JumpTaskKind.AMBIENT, JumpTaskKind.fromId("ambient"))
        assertEquals(JumpTaskKind.NEXT, JumpTaskKind.fromId("NEXT"))
        assertEquals(null, JumpTaskKind.fromId("nope"))
    }

    @Test fun jumpListWritesOnlyWhenInstalledAndSwallowsFailures() {
        val tasks = jumpListTasks { it.id }
        var wrote = false
        assertFalse(JumpList.applyIfInstalled(tasks, exe = null, dataDirProperty = null, windows = true) { _, _, _ -> wrote = true })
        assertFalse(JumpList.applyIfInstalled(tasks, exe = "C:/Prism.exe", dataDirProperty = "data", windows = true) { _, _, _ -> wrote = true })
        assertFalse(JumpList.applyIfInstalled(tasks, exe = "C:/Prism.exe", dataDirProperty = null, windows = false) { _, _, _ -> wrote = true })
        assertFalse(wrote)
        assertTrue(JumpList.applyIfInstalled(tasks, exe = "C:/Prism.exe", dataDirProperty = null, windows = true) { _, _, _ -> wrote = true })
        assertTrue(wrote)
        assertFalse(JumpList.applyIfInstalled(tasks, exe = "C:/Prism.exe", dataDirProperty = null, windows = true) { _, _, _ -> throw IllegalStateException("no") })
    }
}
