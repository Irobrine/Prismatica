package desktop.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Auto picture-in-picture policy and restoring the previous view. */
class AutoPipTest {
    @Test fun dueOnlyForAnAutoPlayingFullWindowVideoWhenPrismLosesFocus() {
        assertTrue(autoPipDue(true, true, true, MusicVideos.Where.FULL_WINDOW, appFocused = false, minimized = false))
        assertTrue(autoPipDue(true, true, true, MusicVideos.Where.FULL_WINDOW, appFocused = true, minimized = true))
        assertFalse(autoPipDue(false, true, true, MusicVideos.Where.FULL_WINDOW, appFocused = false, minimized = false))
        assertFalse(autoPipDue(true, false, true, MusicVideos.Where.FULL_WINDOW, appFocused = false, minimized = false))
        assertFalse(autoPipDue(true, true, false, MusicVideos.Where.FULL_WINDOW, appFocused = false, minimized = false))
        assertFalse(autoPipDue(true, true, true, MusicVideos.Where.PLAYER, appFocused = false, minimized = false))
        assertFalse(autoPipDue(true, true, true, MusicVideos.Where.SMALL_WINDOW, appFocused = false, minimized = false))
        assertFalse(autoPipDue(true, true, true, MusicVideos.Where.FULL_WINDOW, appFocused = true, minimized = false))
    }

    @Test fun previousWhereRestoresWhatAutoPipChanged() {
        assertEquals(MusicVideos.Where.FULL_WINDOW, previousWhere(MusicVideos.Where.FULL_WINDOW, autoPip = true))
        assertEquals(MusicVideos.Where.PLAYER, previousWhere(MusicVideos.Where.PLAYER, autoPip = true))
        assertNull(previousWhere(MusicVideos.Where.SMALL_WINDOW, autoPip = true))
        assertNull(previousWhere(MusicVideos.Where.FULL_WINDOW, autoPip = false))
        assertEquals(MusicVideos.Where.FULL_WINDOW, restoreWhere(MusicVideos.Where.FULL_WINDOW))
        assertEquals(MusicVideos.Where.PLAYER, restoreWhere(null))
    }
}
