package com.syzygy.ai.types

import java.math.BigDecimal

/** A JSON value. [parse] reads JSON text and [stringify] writes it. */
sealed class JSONValue {
    object Null : JSONValue() {
        override fun toString(): String = "Null"
    }

    data class Bool(val value: Boolean) : JSONValue()

    data class Number(val value: Double) : JSONValue()

    data class StringValue(val value: String) : JSONValue()

    data class Array(val value: List<JSONValue>) : JSONValue()

    data class Object(val value: Map<String, JSONValue>) : JSONValue()

    val stringOrNull: String? get() = (this as? StringValue)?.value

    val numberOrNull: Double? get() = (this as? Number)?.value

    /** The number as an [Int], or `null` if it is not a whole number that fits. */
    val intOrNull: Int?
        get() = numberOrNull?.takeIf { it % 1.0 == 0.0 && it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.toInt()

    val boolOrNull: Boolean? get() = (this as? Bool)?.value

    val arrayOrNull: List<JSONValue>? get() = (this as? Array)?.value

    val objectOrNull: Map<String, JSONValue>? get() = (this as? Object)?.value

    /** Compact JSON text. Whole numbers have no ".0"; NaN and infinity are written as `null`. */
    fun stringify(): String = StringBuilder().also { write(this, it) }.toString()

    companion object {
        /**
         * Parses one JSON document.
         *
         * @throws IllegalArgumentException if [text] is not valid JSON or is nested too deeply.
         */
        fun parse(text: String): JSONValue = JSONParser(text).parseDocument()

        /** Like [parse], but returns `null` instead of throwing. */
        fun parseOrNull(text: String): JSONValue? =
            try {
                parse(text)
            } catch (_: IllegalArgumentException) {
                null
            }

        private fun write(
            value: JSONValue,
            out: StringBuilder,
        ) {
            when (value) {
                Null -> out.append("null")
                is Bool -> out.append(value.value)
                is Number -> writeNumber(value.value, out)
                is StringValue -> writeString(value.value, out)
                is Array -> {
                    out.append('[')
                    value.value.forEachIndexed { index, item ->
                        if (index > 0) out.append(',')
                        write(item, out)
                    }
                    out.append(']')
                }
                is Object -> {
                    out.append('{')
                    value.value.entries.forEachIndexed { index, (key, item) ->
                        if (index > 0) out.append(',')
                        writeString(key, out)
                        out.append(':')
                        write(item, out)
                    }
                    out.append('}')
                }
            }
        }

        private fun writeNumber(
            number: Double,
            out: StringBuilder,
        ) {
            when {
                number.isNaN() || number.isInfinite() -> out.append("null")
                number % 1.0 == 0.0 -> out.append(BigDecimal(number).toBigInteger().toString())
                else -> out.append(number)
            }
        }

        private fun writeString(
            text: String,
            out: StringBuilder,
        ) {
            out.append('"')
            text.forEachIndexed { index, char ->
                when {
                    char == '"' -> out.append("\\\"")
                    char == '\\' -> out.append("\\\\")
                    char == '\n' -> out.append("\\n")
                    char == '\r' -> out.append("\\r")
                    char == '\t' -> out.append("\\t")
                    char < ' ' || text.isLoneSurrogate(index) -> out.append("\\u%04x".format(char.code))
                    else -> out.append(char)
                }
            }
            out.append('"')
        }

        private fun String.isLoneSurrogate(index: Int): Boolean {
            val char = this[index]
            return when {
                char.isHighSurrogate() -> index + 1 >= length || !this[index + 1].isLowSurrogate()
                char.isLowSurrogate() -> index == 0 || !this[index - 1].isHighSurrogate()
                else -> false
            }
        }
    }
}

typealias JSONObject = Map<String, JSONValue>
typealias JSONArray = List<JSONValue>
