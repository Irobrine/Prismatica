package desktop.app

import desktop.data.DesktopPaths
import desktop.signin.SignInPaths
import org.junit.Assert.assertEquals
import org.junit.Test

/** The lock, the window state, the moods cache, the sign-in and the database all live in one folder. */
class OneDataFolderTest {
    @Test
    fun singleInstanceUsesTheAppsDataFolder() {
        assertEquals(DesktopPaths.dataDir.canonicalFile, SingleInstance.defaultDataDir().canonicalFile)
    }

    @Test
    fun signInLivesInTheAppsDataFolder() {
        assertEquals(DesktopPaths.dataDir.canonicalFile, SignInPaths.dataDir().canonicalFile)
    }
}
