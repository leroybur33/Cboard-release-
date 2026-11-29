package com.example.keyboard

import com.example.data.KeyboardLanguage

enum class KeyboardPage {
    LETTERS,
    SYMBOLS_1,
    SYMBOLS_2,
    EMOJI
}

enum class ShiftState {
    OFF,
    ONCE,
    CAPS_LOCK
}

object CboardLayouts {

    val numberRow = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")

    val row2Hints = mapOf(
        "a" to "@",
        "s" to "#",
        "d" to "$",
        "f" to "_",
        "g" to "&",
        "h" to "-",
        "j" to "+",
        "k" to "(",
        "l" to ")"
    )

    val row3Hints = mapOf(
        "z" to "*",
        "x" to "\"",
        "c" to "'",
        "v" to ":",
        "b" to ";",
        "n" to "!",
        "m" to "?"
    )

    fun hintForKey(key: String, rowIndex: Int, colIndex: Int, showNumberRow: Boolean): String? {
        return when (rowIndex) {
            0 -> if (!showNumberRow && colIndex in numberRow.indices) numberRow[colIndex] else null
            1 -> row2Hints[key]
            2 -> row3Hints[key]
            else -> null
        }
    }

    fun letterRows(language: KeyboardLanguage): List<List<String>> = when (language) {
        KeyboardLanguage.EN_US -> listOf(
            listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
            listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
            listOf("z", "x", "c", "v", "b", "n", "m")
        )
        KeyboardLanguage.ES_ES -> listOf(
            listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
            listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "ñ"),
            listOf("z", "x", "c", "v", "b", "n", "m")
        )
        KeyboardLanguage.FR_FR -> listOf(
            listOf("a", "z", "e", "r", "t", "y", "u", "i", "o", "p"),
            listOf("q", "s", "d", "f", "g", "h", "j", "k", "l", "m"),
            listOf("w", "x", "c", "v", "b", "n")
        )
        KeyboardLanguage.DE_DE -> listOf(
            listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p"),
            listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
            listOf("y", "x", "c", "v", "b", "n", "m")
        )
        KeyboardLanguage.PT_BR -> listOf(
            listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
            listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "ç"),
            listOf("z", "x", "c", "v", "b", "n", "m")
        )
    }

    val symbolsPage1 = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/"),
        listOf("*", "\"", "'", ":", ";", "!", "?")
    )

    val symbolsPage2 = listOf(
        listOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "Δ"),
        listOf("£", "¢", "€", "¥", "^", "°", "=", "{", "}", "\\"),
        listOf("%", "©", "®", "™", "✓", "[", "]")
    )

    val longPressAccents = mapOf(
        "a" to listOf("@", "á", "à", "â", "ä", "ã", "å"),
        "s" to listOf("#", "ß", "š"),
        "d" to listOf("$"),
        "f" to listOf("_"),
        "g" to listOf("&"),
        "h" to listOf("-"),
        "j" to listOf("+"),
        "k" to listOf("("),
        "l" to listOf(")"),
        "z" to listOf("*"),
        "x" to listOf("\""),
        "c" to listOf("'", "ç"),
        "v" to listOf(":"),
        "b" to listOf(";"),
        "n" to listOf("!", "ñ"),
        "m" to listOf("?"),
        "e" to listOf("é", "è", "ê", "ë"),
        "i" to listOf("í", "ì", "î", "ï"),
        "o" to listOf("ó", "ò", "ô", "ö", "õ"),
        "u" to listOf("ú", "ù", "û", "ü"),
        "?" to listOf("¿"),
        "!" to listOf("¡")
    )
}
