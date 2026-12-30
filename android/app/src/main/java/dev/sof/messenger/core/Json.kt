package dev.sof.messenger.core

/**
 * Минимальная JSON-реализация: объекты -> LinkedHashMap<String, Any?>, массивы -> List<Any?>.
 * Своя, чтобы ядро оставалось чистым JVM-кодом (android.util и org.json в юнит-тестах недоступны,
 * а тянуть библиотеку ради десятка полей не хочется).
 */
object Json {

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.ws()
        val v = p.value()
        p.ws()
        if (p.pos != text.length) throw IllegalArgumentException("json: trailing data at ${p.pos}")
        return v
    }

    fun write(value: Any?): String {
        val sb = StringBuilder()
        writeValue(sb, value)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> writeString(sb, v)
            is Boolean -> sb.append(if (v) "true" else "false")
            is Int -> sb.append(v.toString())
            is Long -> sb.append(v.toString())
            is Short -> sb.append(v.toString())
            is Byte -> sb.append(v.toString())
            is Double -> {
                if (v == Math.floor(v) && Math.abs(v) < 9.0e15) sb.append(v.toLong().toString())
                else sb.append(v.toString())
            }
            is Float -> writeValue(sb, v.toDouble())
            is CharSequence -> writeString(sb, v.toString())
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, vv) in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    writeValue(sb, vv)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (vv in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, vv)
                }
                sb.append(']')
            }
            is Array<*> -> writeValue(sb, v.toList())
            is ByteArray -> writeString(sb, Crypto.hex(v))
            else -> writeString(sb, v.toString())
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch < ' ') sb.append("\\u").append(String.format("%04x", ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
    }

    private class Parser(val s: String) {
        var pos = 0

        fun ws() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun value(): Any? {
            ws()
            if (pos >= s.length) throw IllegalArgumentException("json: unexpected end")
            val c = s[pos]
            return when {
                c == '{' -> obj()
                c == '[' -> arr()
                c == '"' -> str()
                c == 't' -> {
                    expect("true"); true
                }
                c == 'f' -> {
                    expect("false"); false
                }
                c == 'n' -> {
                    expect("null"); null
                }
                c == '-' || c.isDigit() -> num()
                else -> throw IllegalArgumentException("json: unexpected '$c' at $pos")
            }
        }

        private fun expect(word: String) {
            if (!s.startsWith(word, pos)) throw IllegalArgumentException("json: expected $word at $pos")
            pos += word.length
        }

        private fun obj(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++ // {
            ws()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                ws()
                val key = str()
                ws()
                if (pos >= s.length || s[pos] != ':') throw IllegalArgumentException("json: expected ':' at $pos")
                pos++
                val v = value()
                map[key] = v
                ws()
                if (pos >= s.length) throw IllegalArgumentException("json: unterminated object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("json: expected ',' or '}' at $pos")
                }
            }
        }

        private fun arr(): List<Any?> {
            val list = ArrayList<Any?>()
            pos++ // [
            ws()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(value())
                ws()
                if (pos >= s.length) throw IllegalArgumentException("json: unterminated array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("json: expected ',' or ']' at $pos")
                }
            }
        }

        private fun str(): String {
            if (pos >= s.length || s[pos] != '"') throw IllegalArgumentException("json: expected string at $pos")
            pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val ch = s[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= s.length) throw IllegalArgumentException("json: bad escape")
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
                                if (pos + 4 > s.length) throw IllegalArgumentException("json: bad \\u")
                                val hex = s.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> throw IllegalArgumentException("json: bad escape '\\$e'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("json: unterminated string")
        }

        private fun num(): Any {
            val start = pos
            if (pos < s.length && (s[pos] == '-' || s[pos] == '+')) pos++
            var isDouble = false
            while (pos < s.length) {
                val c = s[pos]
                if (c.isDigit()) {
                    pos++
                } else if (c == '.' || c == 'e' || c == 'E' || c == '-' || c == '+') {
                    isDouble = true
                    pos++
                } else {
                    break
                }
            }
            val text = s.substring(start, pos)
            return if (isDouble) text.toDouble() else text.toLong()
        }
    }
}

// ---- удобные аксессоры -------------------------------------------------------

@Suppress("UNCHECKED_CAST")
fun Any?.asObj(): Map<String, Any?> = (this as? Map<String, Any?>) ?: emptyMap()

@Suppress("UNCHECKED_CAST")
fun Any?.asArr(): List<Any?> = (this as? List<Any?>) ?: emptyList()

fun Map<String, Any?>.str(key: String, def: String = ""): String = (this[key] as? String) ?: def

fun Map<String, Any?>.optStr(key: String): String? = this[key] as? String

fun Map<String, Any?>.anInt(key: String, def: Int = 0): Int = (this[key] as? Number)?.toInt() ?: def

fun Map<String, Any?>.aLong(key: String, def: Long = 0L): Long = (this[key] as? Number)?.toLong() ?: def

fun Map<String, Any?>.aBool(key: String, def: Boolean = false): Boolean = (this[key] as? Boolean) ?: def

fun Map<String, Any?>.obj(key: String): Map<String, Any?> = this[key].asObj()

fun Map<String, Any?>.arr(key: String): List<Any?> = this[key].asArr()

fun Map<String, Any?>.strList(key: String): List<String> = arr(key).mapNotNull { it as? String }
