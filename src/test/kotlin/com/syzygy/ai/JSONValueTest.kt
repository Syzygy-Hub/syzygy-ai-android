package com.syzygy.ai

import com.syzygy.ai.types.JSONValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class JSONValueTest {
    @Test
    fun `parse and stringify round trip`() {
        val text = """{"a":[1,2.5,-3,true,false,null],"b":{"c":"q\"\\\n\t é 🌍"},"d":{}}"""
        assertEquals(text, JSONValue.parse(text).stringify())
    }

    @Test
    fun `whole numbers have no decimal point`() {
        assertEquals("1", JSONValue.Number(1.0).stringify())
        assertEquals("100000000000000000000", JSONValue.parse("1e20").stringify())
        assertEquals("null", JSONValue.Number(Double.NaN).stringify())
    }

    @Test
    fun `escapes are decoded`() {
        assertEquals("é/\b", JSONValue.parse(""" "é\/\b" """).stringOrNull)
    }

    @Test
    fun `invalid text is rejected`() {
        for (text in listOf("", "{", "[1,]", "{a:1}", "01", "\"\u0001\"", "nul", "1 2", "[".repeat(10_000))) {
            assertFailsWith<IllegalArgumentException>(text.take(20)) { JSONValue.parse(text) }
            assertNull(JSONValue.parseOrNull(text))
        }
    }

    @Test
    fun `typed accessors return null for other types`() {
        val value = JSONValue.parse("""{"n":2,"f":2.5,"s":"x","b":true,"a":[]}""").objectOrNull!!
        assertEquals(2, value["n"]?.intOrNull)
        assertNull(value["f"]?.intOrNull)
        assertEquals(2.5, value["f"]?.numberOrNull)
        assertEquals("x", value["s"]?.stringOrNull)
        assertEquals(true, value["b"]?.boolOrNull)
        assertEquals(emptyList(), value["a"]?.arrayOrNull)
        assertNull(value["s"]?.objectOrNull)
    }
}
