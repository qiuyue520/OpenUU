package ren.onekb.openuu

import ren.onekb.openuu.MacKeyCodes as Key
import ren.onekb.openuu.MacModifiers as Mod

internal enum class KeyboardPage(val titleKey: String) {
    FULL("kbd.full"), FUNCTION("kbd.function"), SHORTCUTS("kbd.shortcuts"), IME("kbd.show_ime_short")
}

internal data class DockKey(
    val label: String,
    val code: Int? = null, // A modifier button latches locally until the next tap.
    val modifiers: Int = 0,
    val weight: Float = 1f,
    val shiftedLabel: String? = null,
    val subtitleKey: String? = null,
    val repeatable: Boolean = false
)

internal typealias KeyRows = List<List<DockKey>>

internal class RemoteKeyboardLayout(peerOs: String) {
    private val windows = peerOs == "windows"
    private val linux = peerOs == "linux"
    private val pc = windows || linux

    private val esc = DockKey("Esc", Key.ESCAPE)
    private val tab = DockKey("Tab", Key.TAB, weight = 1.25f)
    private val caps = DockKey("Caps", Key.CAPS_LOCK, weight = 1.45f)
    private val enter = DockKey("Enter", Key.RETURN, weight = 1.65f)
    private val backspace = DockKey("⌫", Key.DELETE, weight = 1.55f, repeatable = true)
    private val del = DockKey("Del", Key.FORWARD_DELETE, repeatable = true)
    private val ctrl = DockKey("Ctrl", modifiers = Mod.CONTROL, weight = 1.25f)
    private val alt = DockKey(if (pc) "Alt" else "Opt", modifiers = Mod.OPTION, weight = 1.15f)
    private val meta = DockKey(when {
        windows -> "Win"
        linux -> "Super"
        else -> "Cmd"
    }, modifiers = Mod.COMMAND, weight = if (linux) 1.6f else 1.25f)
    private val shift = DockKey("Shift", modifiers = Mod.SHIFT, weight = 1.5f)
    private val arrows = listOf(
        DockKey("←", Key.LEFT, repeatable = true), DockKey("↑", Key.UP, repeatable = true),
        DockKey("↓", Key.DOWN, repeatable = true), DockKey("→", Key.RIGHT, repeatable = true)
    )
    private val navigation = listOf(
        DockKey("Home", Key.HOME), DockKey("End", Key.END),
        DockKey("PgUp", Key.PAGE_UP, repeatable = true), DockKey("PgDn", Key.PAGE_DOWN, repeatable = true)
    )
    private val fKeys = listOf(
        Key.F1, Key.F2, Key.F3, Key.F4, Key.F5, Key.F6, Key.F7, Key.F8, Key.F9, Key.F10, Key.F11, Key.F12
    ).mapIndexed { i, code -> DockKey("F${i + 1}", code) }

    private fun characters(chars: String, shifted: String = "") = chars.mapIndexed { i, ch ->
        val (code, _) = requireNotNull(Key.asciiToKeyAndShift(ch))
        DockKey(ch.uppercaseChar().toString(), code, shiftedLabel = shifted.getOrNull(i)?.toString())
    }

    private val numbers = characters("1234567890", "!@#$%^&*()")
    private val top = characters("qwertyuiop")
    private val home = characters("asdfghjkl")
    private val bottom = characters("zxcvbnm")
    private val space = DockKey("Space", Key.SPACE, weight = 2.6f, repeatable = true)
    private val symbols = characters("`-=[]\\;'", "~_+{}|:\"")
    private val punctuation = characters(",./", "<>?")

    fun full(wide: Boolean): KeyRows = if (wide) {
        listOf(
            listOf(esc) + fKeys + del,
            symbols.take(1) + numbers + symbols.slice(1..2) + backspace,
            listOf(tab) + top + symbols.slice(3..5),
            listOf(caps) + home + symbols.takeLast(2) + enter,
            listOf(shift) + bottom + punctuation + arrows[1],
            listOf(ctrl, meta, alt, space.copy(weight = 5f)) + listOf(arrows[0], arrows[2], arrows[3])
        )
    } else {
        listOf(
            listOf(esc, tab) + navigation + del + backspace,
            numbers,
            top,
            home + enter,
            listOf(shift) + bottom + punctuation.take(2),
            listOf(ctrl, meta, alt, space) + arrows
        )
    }

    val function: KeyRows = fKeys.chunked(6) + listOf(
        symbols.take(6), symbols.takeLast(2) + punctuation + caps,
        navigation + del + backspace, listOf(ctrl, meta, alt, shift) + arrows
    )

    // Keep the phone IME usable in landscape with only one row of extra keys.
    val compact = listOf(esc, tab, if (pc) ctrl else meta, alt, shift, backspace) + arrows
    val collapsed = listOf(esc, tab, ctrl, meta, alt, shift, backspace) + arrows

    private val primary = if (pc) Mod.CONTROL else Mod.COMMAND
    private fun shortcut(label: String, action: String, code: Int, mods: Int = primary) =
        DockKey(label, code, modifiers = mods, subtitleKey = "kbd.$action")

    val shortcuts: KeyRows = buildList {
        val prefix = if (pc) "Ctrl+" else "⌘"
        add(listOf(
            shortcut("${prefix}C", "copy", Key.C), shortcut("${prefix}V", "paste", Key.V),
            shortcut("${prefix}X", "cut", Key.X), shortcut("${prefix}A", "select_all", Key.A)
        ))
        add(listOf(
            shortcut("${prefix}Z", "undo", Key.Z),
            if (windows) shortcut("Ctrl+Y", "redo", Key.Y)
            else shortcut("${prefix}⇧Z", "redo", Key.Z, primary or Mod.SHIFT),
            shortcut("${prefix}S", "save", Key.S), shortcut("${prefix}F", "find", Key.F)
        ))
        add(listOf(
            shortcut("${prefix}T", "new_tab", Key.T), shortcut("${prefix}W", "close_win", Key.W),
            shortcut("${prefix}N", "new_doc", Key.N), shortcut("${prefix}R", "refresh", Key.R)
        ))
        if (pc) {
            add(listOf(
                shortcut("Alt+Tab", "switch_app", Key.TAB, Mod.OPTION),
                shortcut("Alt+←", "back", Key.LEFT, Mod.OPTION),
                shortcut("Alt+→", "forward", Key.RIGHT, Mod.OPTION),
                shortcut("Alt+F4", "quit_app", Key.F4, Mod.OPTION)
            ))
            if (windows) add(listOf(
                shortcut("Win", "start", Key.LEFT_COMMAND, 0),
                shortcut("Win+D", "desktop", Key.D, Mod.COMMAND),
                shortcut("Win+E", "explorer", Key.E, Mod.COMMAND),
                shortcut("Win+R", "run", Key.R, Mod.COMMAND)
            ))
        } else {
            add(listOf(
                shortcut("⌘Tab", "switch_app", Key.TAB), shortcut("⌘[", "back", Key.LEFT_BRACKET),
                shortcut("⌘]", "forward", Key.RIGHT_BRACKET), shortcut("⌘Q", "quit_app", Key.Q)
            ))
            add(listOf(
                shortcut("⌘Space", "search", Key.SPACE), shortcut("⌃←", "left_space", Key.LEFT, Mod.CONTROL),
                shortcut("⌃→", "right_space", Key.RIGHT, Mod.CONTROL), shortcut("⌃↑", "mission_ctrl", Key.UP, Mod.CONTROL)
            ))
        }
    }
}

// Windows and Linux translate the Command flag into Ctrl. Send physical Meta events
// around the whole tap instead, with the same window target for all four events.
internal inline fun dispatchDockTap(
    peerOs: String, code: Int, modifiers: Int, repeat: Boolean,
    emit: (code: Int, down: Boolean, repeat: Boolean, modifiers: Int) -> Unit
) {
    val physicalMeta = (peerOs == "windows" || peerOs == "linux") &&
        modifiers and Mod.COMMAND != 0 && code != Key.LEFT_COMMAND
    val flags = if (physicalMeta) modifiers and Mod.COMMAND.inv() else modifiers
    if (physicalMeta) emit(Key.LEFT_COMMAND, true, false, 0)
    try {
        emit(code, true, repeat, flags)
        emit(code, false, false, flags)
    } finally {
        if (physicalMeta) emit(Key.LEFT_COMMAND, false, false, 0)
    }
}
