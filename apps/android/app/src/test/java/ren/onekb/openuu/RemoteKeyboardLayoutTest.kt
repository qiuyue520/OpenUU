package ren.onekb.openuu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import ren.onekb.openuu.MacKeyCodes as Key
import ren.onekb.openuu.MacModifiers as Mod

class RemoteKeyboardLayoutTest {
    private data class Event(val code: Int, val down: Boolean, val mods: Int = 0, val repeat: Boolean = false)

    private fun tap(os: String, code: Int, mods: Int, repeat: Boolean = false) = buildList {
        dispatchDockTap(os, code, mods, repeat) { key, down, repeated, flags ->
            add(Event(key, down, flags, repeated))
        }
    }

    private fun shortcut(os: String, label: String): List<Event> {
        val key = RemoteKeyboardLayout(os).shortcuts.flatten().single { it.label == label }
        return tap(os, requireNotNull(key.code), key.modifiers)
    }

    @Test
    fun bothWidthsHaveQwertyRowsAndAllPrintableKeysAcrossFullAndFunctionPages() {
        val layout = RemoteKeyboardLayout("windows")
        for (wide in listOf(false, true)) {
            val rows = layout.full(wide)
            val letters = rows.map { row ->
                row.mapNotNull { it.label.singleOrNull()?.takeIf(Char::isLetter) }.joinToString("")
            }.filter { it.isNotEmpty() }
            assertEquals(listOf("QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM"), letters)

            // Compare every printed symbol with the key and Shift mask used by the IME.
            val keys = (rows + layout.function).flatten()
            for (char in '!'..'~') {
                val key = keys.first { it.label == char.uppercase() || it.shiftedLabel == char.toString() }
                val shift = if (char.isUpperCase() || key.shiftedLabel == char.toString()) Mod.SHIFT else 0
                assertEquals("wide=$wide char=$char", Key.asciiToKeyAndShift(char), key.code to (key.modifiers or shift))
            }
            assertTrue(keys.any { it.code == Key.SPACE && it.repeatable })
            assertTrue(keys.any { it.code == Key.CAPS_LOCK && !it.repeatable })
        }
    }

    @Test
    fun functionKeysUseNonSequentialProtocolCodesAndCompactImeKeepsNavigation() {
        val layout = RemoteKeyboardLayout("windows")
        val functionCodes = listOf(122, 120, 99, 118, 96, 97, 98, 100, 101, 109, 103, 111)
        for (page in listOf(layout.function, layout.full(wide = true))) {
            functionCodes.forEachIndexed { i, code ->
                assertEquals(code, page.flatten().single { it.label == "F${i + 1}" }.code)
            }
        }
        for (key in listOf(Key.DELETE, Key.LEFT, Key.UP, Key.DOWN, Key.RIGHT)) {
            assertTrue(layout.compact.single { it.code == key }.repeatable)
        }
        assertEquals(listOf("Ctrl", "Alt", "Shift"), layout.compact.filter { it.code == null }.map { it.label })
    }

    @Test
    fun shortcutsMatchTheRemoteDesktopAndSendBalancedPairs() {
        fun pair(code: Int, mods: Int) = listOf(Event(code, true, mods), Event(code, false, mods))
        assertEquals(pair(Key.C, Mod.CONTROL), shortcut("windows", "Ctrl+C"))
        assertEquals(pair(Key.Y, Mod.CONTROL), shortcut("windows", "Ctrl+Y"))
        assertEquals(pair(Key.TAB, Mod.OPTION), shortcut("windows", "Alt+Tab"))
        assertEquals(pair(Key.F4, Mod.OPTION), shortcut("linux", "Alt+F4"))
        assertEquals(pair(Key.C, Mod.COMMAND), shortcut("macos", "⌘C"))
        assertEquals(pair(Key.Z, Mod.COMMAND or Mod.SHIFT), shortcut("macos", "⌘⇧Z"))
        assertEquals(pair(Key.LEFT_COMMAND, 0), shortcut("windows", "Win"))
        assertEquals(
            listOf(Event(55, true), Event(Key.E, true), Event(Key.E, false), Event(55, false)),
            shortcut("windows", "Win+E")
        )
    }

    @Test
    fun pcMetaWrapsOnlyTheTargetAndOnlyTheTargetDownRepeats() {
        for (os in listOf("windows", "linux")) {
            val modifiers = RemoteKeyboardLayout(os).full(wide = false).flatten()
                .filter { it.code == null }.associate { it.label to it.modifiers }
            val meta = modifiers.getValue(if (os == "windows") "Win" else "Super")
            val flags = modifiers.getValue("Shift") or modifiers.getValue("Ctrl") or modifiers.getValue("Alt")
            assertEquals(Mod.SHIFT or Mod.CONTROL or Mod.OPTION, flags)
            assertEquals(
                listOf(
                    Event(55, true), Event(Key.RIGHT, true, flags, repeat = true),
                    Event(Key.RIGHT, false, flags), Event(55, false)
                ),
                tap(os, Key.RIGHT, meta or flags, repeat = true)
            )
        }
    }

    @Test
    fun winIsReleasedEvenIfTheTargetTapFails() {
        val events = mutableListOf<Event>()
        assertThrows(IllegalStateException::class.java) {
            dispatchDockTap("windows", Key.D, Mod.COMMAND, repeat = false) { key, down, repeat, mods ->
                if (key == Key.D) error("Simulated send failure")
                events.add(Event(key, down, mods, repeat))
            }
        }
        assertEquals(listOf(Event(55, true), Event(55, false)), events)
    }
}
