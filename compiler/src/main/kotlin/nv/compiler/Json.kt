package nv.compiler

/**
 * JSON, as much of it as `nv` writes and reads: the language server's messages and the `--json`
 * output of the commands. A value is null, a Boolean, a Number, a String, a List or a Map with
 * String keys, and that is also what [parse] gives. Whatever writes JSON gets the text of a string
 * from [string]: there is one statement of how a string is escaped.
 */
object Json {
    /** Text that is JSON already, to stand as it is inside a value. */
    class Raw(val text: String) { override fun toString() = text }

    /** [s] between quotes, with what a JSON string cannot hold as it is escaped. */
    fun string(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append("\\u%04x".format(c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }

    /** The text of a value, with no white space. */
    fun write(value: Any?): String = StringBuilder().also { write(value, it) }.toString()

    private fun write(value: Any?, out: StringBuilder) {
        when (value) {
            null -> out.append("null")
            is Boolean, is Int, is Long -> out.append(value.toString())
            // A number that JSON has no way to write is null, as in JavaScript.
            is Number -> out.append(value.toDouble().let { if (it.isFinite()) value.toString() else "null" })
            is String -> out.append(string(value))
            is Raw -> out.append(value.text)
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((k, v) in value) { if (!first) out.append(','); first = false; out.append(string(k as String)).append(':'); write(v, out) }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (v in value) { if (!first) out.append(','); first = false; write(v, out) }
                out.append(']')
            }
            else -> throw IllegalArgumentException("no JSON for a ${value::class.simpleName}")
        }
    }

    /** An object written member by member: `Json.obj { str("name", n); obj("range") { … } }`. */
    class Obj {
        val members = LinkedHashMap<String, Any?>()
        fun put(key: String, value: Any?) { members[key] = value }
        fun str(key: String, value: String?) = put(key, value)
        fun num(key: String, value: Number?) = put(key, value)
        fun bool(key: String, value: Boolean?) = put(key, value)
        fun nil(key: String) = put(key, null)
        fun obj(key: String, block: Obj.() -> Unit) = put(key, Json.obj(block))
        fun arr(key: String, items: List<Any?>) = put(key, items)
        /** A member whose value is JSON text already. */
        fun raw(key: String, json: String) = put(key, Raw(json))
    }

    fun obj(block: Obj.() -> Unit): Map<String, Any?> = Obj().apply(block).members

    /**
     * The value that [text] is. Numbers without a fraction are Long, others Double. It reads what a
     * correct writer wrote and does not report what is wrong with any other text: what it cannot
     * read comes out as null or cut short.
     */
    fun parse(text: String): Any? = Reader(text).value()

    private class Reader(private val src: String) {
        private var pos = 0

        fun value(): Any? {
            skipWs()
            if (pos >= src.length) return null
            return when (src[pos]) {
                '{' -> obj()
                '[' -> array()
                '"' -> string()
                't' -> { pos += 4; true }
                'f' -> { pos += 5; false }
                'n' -> { pos += 4; null }
                else -> number()
            }
        }

        private fun obj(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            while (pos < src.length && src[pos] != '}') {
                skipWs()
                val key = string()
                skipWs()
                if (pos < src.length && src[pos] == ':') pos++
                map[key] = value()
                skipWs()
                if (pos < src.length && src[pos] == ',') pos++
                skipWs()
            }
            if (pos < src.length) pos++ // '}'
            return map
        }

        private fun array(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            while (pos < src.length && src[pos] != ']') {
                list += value()
                skipWs()
                if (pos < src.length && src[pos] == ',') pos++
                skipWs()
            }
            if (pos < src.length) pos++ // ']'
            return list
        }

        private fun string(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length && src[pos] != '"') {
                if (src[pos] == '\\' && pos + 1 < src.length) {
                    pos++
                    when (src[pos]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            // One UTF-16 unit; a character outside the first plane is two of these, which together are its pair.
                            val hex = src.substring(pos + 1, (pos + 5).coerceAtMost(src.length))
                            sb.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                            pos += 4
                        }
                        else -> sb.append(src[pos])     // a quote, a backslash, a slash
                    }
                } else sb.append(src[pos])
                pos++
            }
            if (pos < src.length) pos++ // '"'
            return sb.toString()
        }

        private fun number(): Any? {
            val start = pos
            while (pos < src.length && (src[pos].isDigit() || src[pos] in ".eE+-")) pos++
            // Whatever this is, it is passed: a reader that stood still would never end.
            if (pos == start) { pos++; return null }
            val text = src.substring(start, pos)
            return text.toLongOrNull() ?: text.toDoubleOrNull()
        }

        private fun skipWs() { while (pos < src.length && src[pos].isWhitespace()) pos++ }
    }
}
