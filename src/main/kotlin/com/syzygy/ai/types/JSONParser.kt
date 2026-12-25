package com.syzygy.ai.types

// Error messages give only a position: the text being parsed may hold secrets.
internal class JSONParser(private val text: String) {
    private var position = 0
    private var depth = 0

    fun parseDocument(): JSONValue {
        val value = parseValue()
        skipWhitespace()
        if (position != text.length) fail()
        return value
    }

    private fun fail(): Nothing = throw IllegalArgumentException("Invalid JSON at position $position")

    private fun skipWhitespace() {
        while (position < text.length && text[position] in " \t\r\n") position++
    }

    private fun consume(char: Char): Boolean {
        skipWhitespace()
        if (position >= text.length || text[position] != char) return false
        position++
        return true
    }

    private fun parseValue(): JSONValue {
        skipWhitespace()
        if (position >= text.length) fail()
        return when (text[position]) {
            '{' -> nested { parseObject() }
            '[' -> nested { parseArray() }
            '"' -> JSONValue.StringValue(parseString())
            't' -> literal("true", JSONValue.Bool(true))
            'f' -> literal("false", JSONValue.Bool(false))
            'n' -> literal("null", JSONValue.Null)
            else -> parseNumber()
        }
    }

    private fun nested(block: () -> JSONValue): JSONValue {
        if (++depth > MAX_DEPTH) fail()
        val value = block()
        depth--
        return value
    }

    private fun literal(
        word: String,
        value: JSONValue,
    ): JSONValue {
        if (!text.startsWith(word, position)) fail()
        position += word.length
        return value
    }

    private fun parseObject(): JSONValue {
        position++
        val entries = LinkedHashMap<String, JSONValue>()
        if (consume('}')) return JSONValue.Object(entries)
        do {
            skipWhitespace()
            if (position >= text.length || text[position] != '"') fail()
            val key = parseString()
            if (!consume(':')) fail()
            entries[key] = parseValue()
        } while (consume(','))
        if (!consume('}')) fail()
        return JSONValue.Object(entries)
    }

    private fun parseArray(): JSONValue {
        position++
        val items = mutableListOf<JSONValue>()
        if (consume(']')) return JSONValue.Array(items)
        do {
            items.add(parseValue())
        } while (consume(','))
        if (!consume(']')) fail()
        return JSONValue.Array(items)
    }

    private fun parseString(): String {
        position++
        val out = StringBuilder()
        while (true) {
            if (position >= text.length) fail()
            val char = text[position++]
            when {
                char == '"' -> return out.toString()
                char == '\\' -> out.append(parseEscape())
                char < ' ' -> fail()
                else -> out.append(char)
            }
        }
    }

    private fun parseEscape(): Char {
        if (position >= text.length) fail()
        return when (text[position++]) {
            '"' -> '"'
            '\\' -> '\\'
            '/' -> '/'
            'b' -> '\b'
            'f' -> '\u000c'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> parseUnicode()
            else -> fail()
        }
    }

    private fun parseUnicode(): Char {
        if (position + 4 > text.length) fail()
        var code = 0
        repeat(4) {
            val digit = Character.digit(text[position++], 16)
            if (digit < 0) fail()
            code = code * 16 + digit
        }
        return code.toChar()
    }

    private fun parseNumber(): JSONValue {
        val match = NUMBER.matchAt(text, position) ?: fail()
        position += match.value.length
        return JSONValue.Number(match.value.toDouble())
    }

    private companion object {
        const val MAX_DEPTH = 256
        val NUMBER = Regex("""-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")
    }
}
