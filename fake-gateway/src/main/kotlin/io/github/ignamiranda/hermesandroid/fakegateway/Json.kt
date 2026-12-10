package io.github.ignamiranda.hermesandroid.fakegateway

/**
 * The smallest JSON the fake needs: flat request bodies (`{code, code_verifier}`, `{socket, count}`,
 * `{sockets: [...]}`) and the responses it writes.
 *
 * Hand-rolled on purpose. The module is also on the app's test classpaths, so every dependency it
 * adds is one the APK's test build has to resolve, and a serialization compiler plugin for four
 * flat objects is not worth that. [parse] is a complete RFC 8259 parser for objects, arrays,
 * strings, numbers, booleans and null; anything else is a [JsonParseException].
 */
internal object Json {

    /** Encodes [value] (Map, Iterable, String, Number, Boolean, null) as JSON text. */
    fun encode(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    /** A JSON object literal, in insertion order. */
    fun obj(vararg pairs: Pair<String, Any?>): String {
        val ordered = LinkedHashMap<String, Any?>(pairs.size)
        pairs.forEach { (key, value) -> ordered[key] = value }
        return encode(ordered)
    }

    /** Parses a JSON object, or returns `null` when the text is not one (a malformed body). */
    fun parseObject(text: String): Map<String, Any?>? {
        val parsed = try {
            parse(text)
        } catch (_: JsonParseException) {
            return null
        }
        val map = parsed as? Map<*, *> ?: return null
        return map.entries.associate { (it.key as String) to it.value }
    }

    fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.readValue()
        reader.skipWhitespace()
        if (!reader.atEnd()) throw JsonParseException("trailing content at offset ${reader.offset}")
        return value
    }

    /** The string member [key], or `null` when absent, JSON null, or not a string. */
    fun string(obj: Map<String, Any?>, key: String): String? = obj[key] as? String

    /** The integer member [key], or `null` when absent or not a number. */
    fun int(obj: Map<String, Any?>, key: String): Int? = (obj[key] as? Number)?.toInt()

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> writeString(out, value)
            is Boolean -> out.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> out.append(value.toString())
            is Number -> out.append(value.toString())
            is Map<*, *> -> {
                out.append('{')
                var first = true
                value.forEach { (key, member) ->
                    if (!first) out.append(',')
                    first = false
                    writeString(out, key.toString())
                    out.append(':')
                    write(out, member)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (member in value) {
                    if (!first) out.append(',')
                    first = false
                    write(out, member)
                }
                out.append(']')
            }
            else -> writeString(out, value.toString())
        }
    }

    private fun writeString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else ->
                    if (ch < ' ') out.append("\\u%04x".format(ch.code)) else out.append(ch)
            }
        }
        out.append('"')
    }

    private class Reader(private val text: String) {
        var offset = 0
            private set

        fun atEnd(): Boolean = offset >= text.length

        fun skipWhitespace() {
            while (offset < text.length && text[offset].isWhitespace()) offset++
        }

        fun readValue(): Any? {
            skipWhitespace()
            if (atEnd()) throw JsonParseException("unexpected end of input at offset $offset")
            return when (val ch = text[offset]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                else ->
                    if (ch == '-' || ch.isDigit()) readNumber()
                    else throw JsonParseException("unexpected '$ch' at offset $offset")
            }
        }

        private fun readObject(): Map<String, Any?> {
            expect('{')
            val members = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                offset++
                return members
            }
            while (true) {
                skipWhitespace()
                val key = readString()
                skipWhitespace()
                expect(':')
                members[key] = readValue()
                skipWhitespace()
                when (val ch = next()) {
                    ',' -> continue
                    '}' -> return members
                    else -> throw JsonParseException("unexpected '$ch' at offset ${offset - 1}")
                }
            }
        }

        private fun readArray(): List<Any?> {
            expect('[')
            val items = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                offset++
                return items
            }
            while (true) {
                items.add(readValue())
                skipWhitespace()
                when (val ch = next()) {
                    ',' -> continue
                    ']' -> return items
                    else -> throw JsonParseException("unexpected '$ch' at offset ${offset - 1}")
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                val ch = next()
                when (ch) {
                    '"' -> return out.toString()
                    '\\' ->
                        when (val escaped = next()) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (offset + 4 > text.length) throw JsonParseException("truncated \\u escape")
                                val hex = text.substring(offset, offset + 4)
                                offset += 4
                                out.append(hex.toIntOrNull(16)?.toChar()
                                    ?: throw JsonParseException("bad \\u escape '$hex'"))
                            }
                            else -> throw JsonParseException("bad escape '\\$escaped'")
                        }
                    else -> {
                        if (ch < ' ') throw JsonParseException("raw control character in string")
                        out.append(ch)
                    }
                }
            }
        }

        private fun readNumber(): Any {
            val start = offset
            if (!atEnd() && text[offset] == '-') offset++
            while (!atEnd() && text[offset].isDigit()) offset++
            var integral = true
            if (!atEnd() && text[offset] == '.') {
                integral = false
                offset++
                while (!atEnd() && text[offset].isDigit()) offset++
            }
            if (!atEnd() && (text[offset] == 'e' || text[offset] == 'E')) {
                integral = false
                offset++
                if (!atEnd() && (text[offset] == '+' || text[offset] == '-')) offset++
                while (!atEnd() && text[offset].isDigit()) offset++
            }
            val raw = text.substring(start, offset)
            if (raw.isEmpty() || raw == "-") throw JsonParseException("bad number at offset $start")
            return if (integral) {
                raw.toLongOrNull() ?: throw JsonParseException("bad number '$raw'")
            } else {
                raw.toDoubleOrNull() ?: throw JsonParseException("bad number '$raw'")
            }
        }

        private fun <T> readLiteral(literal: String, value: T): T {
            if (!text.startsWith(literal, offset)) throw JsonParseException("unexpected token at offset $offset")
            offset += literal.length
            return value
        }

        private fun peek(): Char? {
            skipWhitespace()
            return if (atEnd()) null else text[offset]
        }

        private fun next(): Char {
            if (atEnd()) throw JsonParseException("unexpected end of input")
            return text[offset++]
        }

        private fun expect(ch: Char) {
            if (peek() != ch) throw JsonParseException("expected '$ch' at offset $offset")
            offset++
        }
    }
}

internal class JsonParseException(message: String) : Exception(message)
