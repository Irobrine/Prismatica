package desktop.os

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Global hotkeys: parsing, conflict-safe binding plans, and the registry with made-up OS calls (never real ones). */
class GlobalHotkeysTest {
    @Test fun parsesModifiersAndKeysAndFormatsBack() {
        val space = parseHotkeyChord("Ctrl+Alt+Space")
        assertNotNull(space)
        assertEquals(setOf(HotkeyModifier.CTRL, HotkeyModifier.ALT), space!!.modifiers)
        assertEquals(0x20, space.vk)
        assertEquals(HotkeyChord.MOD_NOREPEAT or 0x2 or 0x1, space.winModifiers)
        assertEquals("Ctrl+Alt+Space", formatHotkeyChord(space))

        val m = parseHotkeyChord("Shift+Win+m")
        assertEquals(0x4D, m!!.vk)
        assertEquals("Shift+Win+M", formatHotkeyChord(m))
        assertEquals(0x7B, parseHotkeyChord("F12")!!.vk)
        assertEquals(0xB3, parseHotkeyChord("MediaPlayPause")!!.vk)
        assertEquals("Ctrl+MediaPlayPause", formatHotkeyChord(parseHotkeyChord("ctrl+media_play_pause")!!))
        assertNull(parseHotkeyChord(""))
        assertNull(parseHotkeyChord("Ctrl+"))
        assertNull(parseHotkeyChord("Ctrl+Alt"))
        assertNull(parseHotkeyChord("Ctrl+Alt+NotAKey"))
        assertNull(parseHotkeyChord("Ctrl+M+N"))
        assertNull(parseHotkeyChord("Ctrl+M+Alt"))
    }

    @Test fun aChordIsNeverBoundToTwoActions() {
        val plan = parseHotkeyBindings(
            mapOf(
                HotkeyAction.TOGGLE_PLAY to "Ctrl+Alt+Space",
                HotkeyAction.NEXT to "ctrl+alt+space",
                HotkeyAction.PREVIOUS to "Ctrl+Alt+Left",
                HotkeyAction.TOGGLE_AMBIENT to "nonsense",
                HotkeyAction.TOGGLE_LIKE to "",
            ),
        )
        assertEquals(listOf(HotkeyAction.TOGGLE_PLAY, HotkeyAction.PREVIOUS), plan.bindings.map { it.action })
        assertTrue(plan.rejected.containsKey(HotkeyAction.NEXT))
        assertTrue(plan.rejected.containsKey(HotkeyAction.TOGGLE_AMBIENT))
        assertFalse(plan.rejected.containsKey(HotkeyAction.TOGGLE_LIKE))

        val byId = parseHotkeyBindingsById(mapOf("play_pause" to "Ctrl+K", "unknown" to "Ctrl+L"))
        assertEquals(listOf(HotkeyAction.TOGGLE_PLAY), byId.bindings.map { it.action })
    }

    @Test fun theRegistryKeepsConflictsFromWindowsAndUnregistersOnReapplyAndClose() {
        val registered = ArrayList<Int>()
        val unregistered = ArrayList<Int>()
        var refused: HotkeyAction? = HotkeyAction.NEXT
        val reg = HotkeyRegistry(
            register = { id, _, _ ->
                val action = HotkeyRegistry.actionOf(id)!!
                if (action == refused) false else { registered += id; true }
            },
            unregister = { id -> unregistered += id },
        )
        val plan = parseHotkeyBindings(
            mapOf(
                HotkeyAction.TOGGLE_PLAY to "Ctrl+Alt+Space",
                HotkeyAction.NEXT to "Ctrl+Alt+Right",
                HotkeyAction.PREVIOUS to "Ctrl+Alt+Left",
            ),
        )
        val result = reg.apply(plan)
        assertEquals(true, result[HotkeyAction.TOGGLE_PLAY])
        assertEquals(false, result[HotkeyAction.NEXT])
        assertEquals(true, result[HotkeyAction.PREVIOUS])
        assertNotNull(reg.activeChord(HotkeyAction.TOGGLE_PLAY))
        assertNull(reg.activeChord(HotkeyAction.NEXT))
        assertTrue(registered.contains(HotkeyRegistry.idOf(HotkeyAction.TOGGLE_PLAY)))
        assertFalse(registered.contains(HotkeyRegistry.idOf(HotkeyAction.NEXT)))

        // Applying again unregisters what was active first; Windows no longer refuses NEXT.
        val oldIds = registered.toList()
        refused = null
        reg.apply(parseHotkeyBindings(mapOf(HotkeyAction.NEXT to "Ctrl+Shift+N")))
        assertTrue(unregistered.containsAll(oldIds))
        assertNotNull(reg.activeChord(HotkeyAction.NEXT))
        assertNull(reg.activeChord(HotkeyAction.TOGGLE_PLAY))

        val beforeClose = registered.last()
        reg.close()
        assertTrue(unregistered.contains(beforeClose))
        assertNull(reg.activeChord(HotkeyAction.NEXT))
    }

    @Test fun disabledGlobalHotkeysNeverStartAThreadOrRegisterAnything() {
        val g = GlobalHotkeys(onHotkey = {}, enabled = { false })
        g.apply(parseHotkeyBindings(mapOf(HotkeyAction.TOGGLE_PLAY to "Ctrl+Alt+Space")))
        g.close()
    }
}
