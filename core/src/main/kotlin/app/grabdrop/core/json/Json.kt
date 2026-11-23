package app.grabdrop.core.json

/** Raised for malformed JSON or for a field that is missing or has the wrong type. */
class JsonException(message: String) : RuntimeException(message)

/**
 * A small, strict JSON codec for protocol control messages.
 *
 * Every control message arrives from another device, so the parser is deliberately
 * unforgiving: no comments, no trailing commas, no duplicate keys, no lone surrogates,
 * no raw control characters, integers must fit in a Long, and nesting is capped.
 *
 * Parsed values are: Map<String, Any?> (insertion ordered), List<Any?>, String, Long,
 * Double, Boolean and null.
 */
object Json {
    const val MAX_DEPTH = 32

    fun parse(text: String, maxDepth: Int = MAX_DEPTH): Any? = Parser(text, maxDepth).document()

    fun parseObject(text: String, maxDepth: Int = MAX_DEPTH): JsonObject {
        val value = parse(text, maxDepth)
        if (value !is Map<*, *>) throw JsonException("expected a JSON object")
        @Suppress("UNCHECKED_CAST")
        return JsonObject(value as Map<String, Any?>)
    }

    fun stringify(value: Any?): String {
        val sb = StringBuilder()
        write(sb, value, 0)
        return sb.toString()
    }

    private fun write(sb: StringBuilder, value: Any?, depth: Int) {
        if (depth > MAX_DEPTH) throw JsonException("value nested deeper than $MAX_DEPTH")
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is String -> quote(sb, value)
            is Int, is Long, is Short, is Byte -> sb.append((value as Number).toLong())
            is Float, is Double -> {
                val d = (value as Number).toDouble()
                if (d.isNaN() || d.isInfinite()) throw JsonException("JSON cannot represent $d")
                sb.append(d)
            }
            is JsonObject -> write(sb, value.map, depth)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (k !is String) throw JsonException("object keys must be strings")
                    if (!first) sb.append(',')
                    first = false
                    quote(sb, k)
                    sb.append(':')
                    write(sb, v, depth + 1)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (v in value) {
                    if (!first) sb.append(',')
                    first = false
                    write(sb, v, depth + 1)
                }
                sb.append(']')
            }
            is Array<*> -> write(sb, value.asList(), depth)
            is IntArray -> write(sb, value.asList(), depth)
            is LongArray -> write(sb, value.asList(), depth)
            else -> throw JsonException("cannot encode ${value.javaClass.name} as JSON")
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c == '\b' -> sb.append("\\b")
                c == '\u000C' -> sb.append("\\f")
                c < ' ' || c == '\u007f' || c == ' ' || c == ' ' -> unicodeEscape(sb, c)
                Character.isHighSurrogate(c) -> {
                    if (i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) {
                        sb.append(c).append(s[i + 1])
                        i++
                    } else {
                        sb.append('�') // a lone surrogate cannot be encoded as UTF-8
                    }
                }
                Character.isLowSurrogate(c) -> sb.append('�')
                else -> sb.append(c)
            }
            i++
        }
        sb.append('"')
    }

    private fun unicodeEscape(sb: StringBuilder, c: Char) {
        val h = Integer.toHexString(c.code)
        sb.append("\\u")
        for (k in h.length until 4) sb.append('0')
        sb.append(h)
    }

    private class Parser(private val s: String, private val maxDepth: Int) {
        private var pos = 0

        fun document(): Any? {
            skipWhitespace()
            val v = value(0)
            skipWhitespace()
            if (pos != s.length) fail("unexpected trailing content")
            return v
        }

        private fun value(depth: Int): Any? {
            if (pos >= s.length) fail("unexpected end of input")
            return when (val c = s[pos]) {
                '{' -> obj(depth + 1)
                '[' -> arr(depth + 1)
                '"' -> str()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else fail("unexpected character '$c'")
            }
        }

        private fun obj(depth: Int): Map<String, Any?> {
            if (depth > maxDepth) fail("nesting deeper than $maxDepth")
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("expected a string key")
                val key = str()
                if (map.containsKey(key)) fail("duplicate key '$key'")
                skipWhitespace()
                if (next() != ':') fail("expected ':'")
                skipWhitespace()
                map[key] = value(depth)
                skipWhitespace()
                when (next()) {
                    ',' -> continue
                    '}' -> return map
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            if (depth > maxDepth) fail("nesting deeper than $maxDepth")
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                skipWhitespace()
                list.add(value(depth))
                skipWhitespace()
                when (next()) {
                    ',' -> continue
                    ']' -> return list
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        private fun str(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) fail("unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> escape(sb)
                    c < ' ' -> fail("raw control character in string")
                    Character.isHighSurrogate(c) -> {
                        if (pos >= s.length || !Character.isLowSurrogate(s[pos])) fail("unpaired surrogate")
                        sb.append(c).append(s[pos++])
                    }
                    Character.isLowSurrogate(c) -> fail("unpaired surrogate")
                    else -> sb.append(c)
                }
            }
        }

        private fun escape(sb: StringBuilder) {
            if (pos >= s.length) fail("unterminated escape")
            when (val e = s[pos++]) {
                '"' -> sb.append('"')
                '\\' -> sb.append('\\')
                '/' -> sb.append('/')
                'b' -> sb.append('\b')
                'f' -> sb.append('\u000C')
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                'u' -> {
                    val unit = hex4()
                    when {
                        Character.isHighSurrogate(unit) -> {
                            if (pos + 1 >= s.length || s[pos] != '\\' || s[pos + 1] != 'u') fail("unpaired surrogate")
                            pos += 2
                            val low = hex4()
                            if (!Character.isLowSurrogate(low)) fail("unpaired surrogate")
                            sb.append(unit).append(low)
                        }
                        Character.isLowSurrogate(unit) -> fail("unpaired surrogate")
                        else -> sb.append(unit)
                    }
                }
                else -> fail("invalid escape '\\$e'")
            }
        }

        private fun hex4(): Char {
            if (pos + 4 > s.length) fail("truncated \\u escape")
            var v = 0
            for (k in 0 until 4) {
                val c = s[pos++]
                v = v * 16 + when (c) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> fail("invalid hex digit '$c'")
                }
            }
            return v.toChar()
        }

        private fun num(): Any {
            val start = pos
            if (peek() == '-') pos++
            when {
                peek() == '0' -> pos++
                peek() in '1'..'9' -> while (peek() in '0'..'9') pos++
                else -> fail("invalid number")
            }
            var integral = true
            if (peek() == '.') {
                integral = false
                pos++
                if (peek() !in '0'..'9') fail("expected digit after '.'")
                while (peek() in '0'..'9') pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                integral = false
                pos++
                if (peek() == '+' || peek() == '-') pos++
                if (peek() !in '0'..'9') fail("expected digit in exponent")
                while (peek() in '0'..'9') pos++
            }
            val text = s.substring(start, pos)
            if (integral) return text.toLongOrNull() ?: fail("integer out of range")
            val d = text.toDouble()
            if (d.isInfinite()) fail("number out of range")
            return d
        }

        private fun word(literal: String, value: Any?): Any? {
            if (!s.startsWith(literal, pos)) fail("invalid literal")
            pos += literal.length
            return value
        }

        private fun skipWhitespace() {
            while (pos < s.length) {
                val c = s[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++ else break
            }
        }

        private fun peek(): Char = if (pos < s.length) s[pos] else '\u0000'

        private fun next(): Char = if (pos < s.length) s[pos++] else fail("unexpected end of input")

        private fun fail(message: String): Nothing = throw JsonException("$message at offset $pos")
    }
}

/** Typed, validating access to a parsed JSON object. */
class JsonObject(val map: Map<String, Any?>) {
    fun has(key: String): Boolean = map.containsKey(key)

    fun string(key: String): String =
        map[key] as? String ?: throw JsonException("field '$key' must be a string")

    fun optString(key: String): String? = when (val v = map[key]) {
        null -> null
        is String -> v
        else -> throw JsonException("field '$key' must be a string")
    }

    fun long(key: String): Long =
        map[key] as? Long ?: throw JsonException("field '$key' must be an integer")

    fun optLong(key: String, default: Long): Long = when (val v = map[key]) {
        null -> default
        is Long -> v
        else -> throw JsonException("field '$key' must be an integer")
    }

    fun int(key: String): Int {
        val v = long(key)
        if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) throw JsonException("field '$key' is out of range")
        return v.toInt()
    }

    fun bool(key: String): Boolean =
        map[key] as? Boolean ?: throw JsonException("field '$key' must be a boolean")

    fun optBool(key: String, default: Boolean): Boolean = when (val v = map[key]) {
        null -> default
        is Boolean -> v
        else -> throw JsonException("field '$key' must be a boolean")
    }

    fun list(key: String): List<Any?> =
        map[key] as? List<Any?> ?: throw JsonException("field '$key' must be an array")

    fun optList(key: String): List<Any?>? = when (val v = map[key]) {
        null -> null
        is List<*> -> v
        else -> throw JsonException("field '$key' must be an array")
    }

    fun stringList(key: String): List<String> = list(key).map {
        it as? String ?: throw JsonException("field '$key' must contain only strings")
    }

    fun intList(key: String): List<Int> = list(key).map {
        val v = it as? Long ?: throw JsonException("field '$key' must contain only integers")
        if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) throw JsonException("field '$key' has an out-of-range value")
        v.toInt()
    }

    fun obj(key: String): JsonObject {
        val v = map[key] as? Map<*, *> ?: throw JsonException("field '$key' must be an object")
        @Suppress("UNCHECKED_CAST")
        return JsonObject(v as Map<String, Any?>)
    }

    fun objList(key: String): List<JsonObject> = list(key).map {
        val v = it as? Map<*, *> ?: throw JsonException("field '$key' must contain only objects")
        @Suppress("UNCHECKED_CAST")
        JsonObject(v as Map<String, Any?>)
    }
}
