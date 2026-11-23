package app.grabdrop.core.json

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JsonTest {
    @Test
    fun parsesEveryValueType() {
        val v = Json.parse("""{"s":"x","i":-42,"d":1.5e3,"t":true,"f":false,"n":null,"a":[1,"two",[3]],"o":{"k":"v"}}""")
        @Suppress("UNCHECKED_CAST")
        val m = v as Map<String, Any?>
        assertEquals("x", m["s"])
        assertEquals(-42L, m["i"])
        assertEquals(1500.0, m["d"])
        assertEquals(true, m["t"])
        assertEquals(false, m["f"])
        assertTrue(m.containsKey("n") && m["n"] == null)
        assertEquals(listOf(1L, "two", listOf(3L)), m["a"])
        assertEquals(mapOf("k" to "v"), m["o"])
    }

    @Test
    fun preservesKeyOrder() {
        val m = Json.parse("""{"z":1,"a":2,"m":3}""") as Map<*, *>
        assertEquals(listOf("z", "a", "m"), m.keys.toList())
    }

    @Test
    fun decodesEscapesAndSurrogatePairs() {
        assertEquals("a\"b\\c/d\b\u000C\n\r\t", Json.parse("\"a\\\"b\\\\c\\/d\\b\\f\\n\\r\\t\""))
        assertEquals("é😀", Json.parse("\"\\u00e9\\ud83d\\ude00\""))
        assertEquals("😀", Json.parse("\"😀\""))
    }

    @Test
    fun roundTripsTrickyStrings() {
        val samples = listOf("", "plain", "quote\"back\\slash", "ctrl\u0000\u0001\u001f\u007f", "line\u2028sep\u2029", "emoji 🙂👨‍👩‍👧", "日本語", "tab\tnew\nline")
        for (s in samples) assertEquals(s, Json.parse(Json.stringify(s)), "round trip of ${s.map { it.code }}")
    }

    @Test
    fun writerReplacesLoneSurrogates() {
        assertEquals("a\uFFFDb", Json.parse(Json.stringify("a\uD800b")))
        assertEquals("\uFFFD", Json.parse(Json.stringify("\uDC00")))
    }

    @Test
    fun numbers() {
        assertEquals(0L, Json.parse("0"))
        assertEquals(Long.MAX_VALUE, Json.parse("9223372036854775807"))
        assertEquals(Long.MIN_VALUE, Json.parse("-9223372036854775808"))
        assertEquals(-0.5, Json.parse("-0.5"))
        assertEquals(1e-7, Json.parse("1E-7"))
        assertEquals("[1,2.5,-3]", Json.stringify(listOf(1, 2.5, -3L)))
        for (bad in listOf("01", "-", "1.", ".5", "1e", "+1", "0x10", "9223372036854775808", "1e999", "NaN", "Infinity")) {
            assertFailsWith<JsonException>(bad) { Json.parse(bad) }
        }
        assertFailsWith<JsonException> { Json.stringify(Double.NaN) }
        assertFailsWith<JsonException> { Json.stringify(Double.POSITIVE_INFINITY) }
    }

    @Test
    fun rejectsMalformedDocuments() {
        val bad = listOf(
            "", " ", "{", "}", "[", "[1,]", "{\"a\":1,}", "{'a':1}", "{a:1}", "{\"a\" 1}", "[1 2]",
            "\"unterminated", "\"bad \\x escape\"", "\"\\u12\"", "\"\\uZZZZ\"", "\"raw\u0001control\"",
            "\"\\ud800\"", "\"\\udc00\"", "\"\\ud800\\u0041\"", "tru", "nul", "true false", "{} []", "// c\n{}",
            "{\"a\":1}x", "[\"a\"]]",
        )
        for (s in bad) assertFailsWith<JsonException>("should reject: $s") { Json.parse(s) }
    }

    @Test
    fun rejectsDuplicateKeys() {
        val e = assertFailsWith<JsonException> { Json.parse("""{"t":"offer","t":"claim"}""") }
        assertTrue(e.message!!.contains("duplicate"))
    }

    @Test
    fun enforcesDepthLimit() {
        val ok = "[".repeat(Json.MAX_DEPTH) + "]".repeat(Json.MAX_DEPTH)
        Json.parse(ok)
        val tooDeep = "[".repeat(Json.MAX_DEPTH + 1) + "]".repeat(Json.MAX_DEPTH + 1)
        assertFailsWith<JsonException> { Json.parse(tooDeep) }
        val objects = "{\"a\":".repeat(Json.MAX_DEPTH + 1) + "1" + "}".repeat(Json.MAX_DEPTH + 1)
        assertFailsWith<JsonException> { Json.parse(objects) }
    }

    @Test
    fun allowsWhitespaceAroundTokens() {
        assertEquals(mapOf("a" to listOf(1L, 2L)), Json.parse(" \t\r\n{ \"a\" : [ 1 , 2 ] } \n"))
    }

    @Test
    fun typedAccessorsValidate() {
        val o = Json.parseObject("""{"s":"x","i":5,"big":99999999999,"b":true,"l":[1,2],"sl":["a"],"o":{"k":1},"ol":[{"k":1}],"n":null}""")
        assertEquals("x", o.string("s"))
        assertEquals(5, o.int("i"))
        assertEquals(99999999999L, o.long("big"))
        assertFailsWith<JsonException> { o.int("big") }
        assertTrue(o.bool("b"))
        assertEquals(listOf(1, 2), o.intList("l"))
        assertEquals(listOf("a"), o.stringList("sl"))
        assertEquals(1L, o.obj("o").long("k"))
        assertEquals(1, o.objList("ol").size)
        assertNull(o.optString("missing"))
        assertNull(o.optString("n"))
        assertEquals(7L, o.optLong("missing", 7))
        assertEquals(false, o.optBool("missing", false))
        assertFailsWith<JsonException> { o.string("i") }
        assertFailsWith<JsonException> { o.long("s") }
        assertFailsWith<JsonException> { o.bool("s") }
        assertFailsWith<JsonException> { o.list("s") }
        assertFailsWith<JsonException> { o.stringList("l") }
        assertFailsWith<JsonException> { o.intList("sl") }
        assertFailsWith<JsonException> { o.string("missing") }
        assertFailsWith<JsonException> { o.optString("i") }
        assertFailsWith<JsonException> { Json.parseObject("[1]") }
    }

    @Test
    fun stringifyRejectsUnsupportedValues() {
        assertFailsWith<JsonException> { Json.stringify(Any()) }
        assertFailsWith<JsonException> { Json.stringify(mapOf(1 to "x")) }
    }
}
