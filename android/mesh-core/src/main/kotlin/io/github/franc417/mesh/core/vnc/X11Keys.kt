package io.github.franc417.mesh.core.vnc

/**
 * VNC sends keys as X11 "keysyms". The keyboard view names keys like a browser does ("KeyC", "ArrowLeft", "ShiftLeft"), so this
 * is the translation. A letter is sent as the character's own keysym: the server presses Shift itself when the character needs it.
 */
object X11Keys {
    const val RETURN = 0xFF0D
    const val TAB = 0xFF09

    private val named: Map<String, Int> = buildMap {
        for (c in 'A'..'Z') put("Key$c", c.lowercaseChar().code)
        for (d in '0'..'9') put("Digit$d", d.code)
        for (n in 1..12) put("F$n", 0xFFBD + n)
        for (d in 0..9) put("Numpad$d", 0xFFB0 + d)
        putAll(
            mapOf(
                "Enter" to RETURN, "NumpadEnter" to 0xFF8D, "Escape" to 0xFF1B, "Backspace" to 0xFF08, "Tab" to TAB, "Space" to 0x20,
                "ArrowLeft" to 0xFF51, "ArrowUp" to 0xFF52, "ArrowRight" to 0xFF53, "ArrowDown" to 0xFF54,
                "Home" to 0xFF50, "End" to 0xFF57, "PageUp" to 0xFF55, "PageDown" to 0xFF56, "PgUp" to 0xFF55, "PgDn" to 0xFF56,
                "Insert" to 0xFF63, "Delete" to 0xFFFF, "PrintScreen" to 0xFF61, "ContextMenu" to 0xFF67, "CapsLock" to 0xFFE5,
                "ShiftLeft" to 0xFFE1, "ShiftRight" to 0xFFE2, "ControlLeft" to 0xFFE3, "ControlRight" to 0xFFE4,
                "AltLeft" to 0xFFE9, "AltRight" to 0xFFEA, "MetaLeft" to 0xFFEB, "MetaRight" to 0xFFEC, "Meta" to 0xFFEB,
                "Minus" to '-'.code, "Equal" to '='.code, "BracketLeft" to '['.code, "BracketRight" to ']'.code, "Backslash" to '\\'.code,
                "Semicolon" to ';'.code, "Quote" to '\''.code, "Backquote" to '`'.code, "Comma" to ','.code, "Period" to '.'.code, "Slash" to '/'.code,
                "NumpadAdd" to 0xFFAB, "NumpadSubtract" to 0xFFAD, "NumpadMultiply" to 0xFFAA, "NumpadDivide" to 0xFFAF, "NumpadDecimal" to 0xFFAE,
            ),
        )
    }

    /** The keysym for a browser-style key name, or null for one that has none (the caller ignores it). */
    fun forCode(code: String): Int? = named[code]

    /** The keysym for typing one character: Latin-1 is its own code, everything else is the Unicode code point plus 0x01000000, a newline is Return. */
    fun forChar(codePoint: Int): Int? = when {
        codePoint == '\n'.code || codePoint == '\r'.code -> RETURN
        codePoint == '\t'.code -> TAB
        codePoint < 0x20 || codePoint == 0x7F -> null
        codePoint in 0x20..0x7E || codePoint in 0xA0..0xFF -> codePoint
        codePoint in 0x80..0x9F -> null
        codePoint > 0x10FFFF -> null
        else -> 0x01000000 + codePoint
    }
}
