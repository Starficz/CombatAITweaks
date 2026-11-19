package org.starficz.combataitweaks.sim.model

// Pure: no game API. A minimal JSON writer and reader for sim snapshots (Snapshot.kt): the game blocks file I/O and
// reflection for mods, so snapshots are text written through the settings API and read back by the detached runner.

/** Writes JSON into [sb]. Non-finite floats are written as the strings "NaN", "Infinity" and "-Infinity". */
class JsonW(val sb: StringBuilder = StringBuilder(1 shl 16)) {
    private val first = ArrayList<Boolean>()

    private fun sep() {
        if (first.isEmpty()) return
        if (first[first.size - 1]) first[first.size - 1] = false else sb.append(',')
    }

    private var pendingKey = false

    /** Before a value: the comma, unless a key was just written. */
    private fun value() {
        if (pendingKey) pendingKey = false else sep()
    }

    fun key(k: String): JsonW { sep(); str0(k); sb.append(':'); pendingKey = true; return this }

    fun beginObj(): JsonW { value(); sb.append('{'); first += true; return this }
    fun endObj(): JsonW { first.removeAt(first.size - 1); sb.append('}'); return this }
    fun beginArr(): JsonW { value(); sb.append('['); first += true; return this }
    fun endArr(): JsonW { first.removeAt(first.size - 1); sb.append(']'); return this }

    fun num(v: Float): JsonW {
        value()
        when {
            v.isNaN() -> sb.append("\"NaN\"")
            v == Float.POSITIVE_INFINITY -> sb.append("\"Infinity\"")
            v == Float.NEGATIVE_INFINITY -> sb.append("\"-Infinity\"")
            else -> sb.append(v.toString())
        }
        return this
    }

    fun int(v: Int): JsonW { value(); sb.append(v); return this }
    fun bool(v: Boolean): JsonW { value(); sb.append(if (v) "true" else "false"); return this }
    fun nul(): JsonW { value(); sb.append("null"); return this }
    fun str(v: String): JsonW { value(); str0(v); return this }

    fun floats(a: FloatArray): JsonW { beginArr(); for (v in a) num(v); return endArr() }
    fun ints(a: IntArray): JsonW { beginArr(); for (v in a) int(v); return endArr() }

    private fun str0(v: String) {
        sb.append('"')
        for (c in v) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
        sb.append('"')
    }

    override fun toString() = sb.toString()
}

/** A parsed JSON object, with typed getters that fail loudly on a missing key. */
class JObj(val map: Map<String, Any?>) {
    fun has(k: String) = map.containsKey(k)
    fun isNull(k: String) = map[k] == null
    private fun get(k: String): Any? = if (map.containsKey(k)) map[k] else throw IllegalArgumentException("missing key $k")

    fun f(k: String): Float = toFloat(get(k))
    fun fOr(k: String, d: Float): Float = if (has(k) && map[k] != null) toFloat(map[k]) else d
    fun i(k: String): Int = (get(k) as Number).toInt()
    fun b(k: String): Boolean = get(k) as Boolean
    fun s(k: String): String = get(k) as String
    fun sOrNull(k: String): String? = map[k] as String?
    fun obj(k: String): JObj = JObj(@Suppress("UNCHECKED_CAST") (get(k) as Map<String, Any?>))
    fun arr(k: String): List<Any?> = @Suppress("UNCHECKED_CAST") (get(k) as List<Any?>)
    fun objs(k: String): List<JObj> = arr(k).map { JObj(@Suppress("UNCHECKED_CAST") (it as Map<String, Any?>)) }
    fun floats(k: String): FloatArray = arr(k).let { l -> FloatArray(l.size) { toFloat(l[it]) } }
    fun ints(k: String): IntArray = arr(k).let { l -> IntArray(l.size) { (l[it] as Number).toInt() } }

    companion object {
        fun toFloat(v: Any?): Float = when (v) {
            is Number -> v.toFloat()
            "NaN" -> Float.NaN
            "Infinity" -> Float.POSITIVE_INFINITY
            "-Infinity" -> Float.NEGATIVE_INFINITY
            else -> throw IllegalArgumentException("not a number: $v")
        }
    }
}

/** A recursive-descent JSON reader: objects become maps, arrays lists, numbers doubles. */
class JsonR(private val s: String) {
    private var i = 0

    fun parse(): Any? { val v = value(); ws(); return v }

    fun parseObj(): JObj = JObj(@Suppress("UNCHECKED_CAST") (parse() as Map<String, Any?>))

    private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

    private fun value(): Any? {
        ws()
        return when (val c = s[i]) {
            '{' -> obj()
            '[' -> arr()
            '"' -> str()
            't' -> { i += 4; true }
            'f' -> { i += 5; false }
            'n' -> { i += 4; null }
            else -> if (c == '-' || c.isDigit()) num() else throw IllegalArgumentException("bad JSON at $i: $c")
        }
    }

    private fun obj(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        i++; ws()
        if (s[i] == '}') { i++; return m }
        while (true) {
            ws(); val k = str(); ws(); i++ // ':'
            m[k] = value(); ws()
            if (s[i++] == '}') return m
        }
    }

    private fun arr(): List<Any?> {
        val l = ArrayList<Any?>()
        i++; ws()
        if (s[i] == ']') { i++; return l }
        while (true) {
            l += value(); ws()
            if (s[i++] == ']') return l
        }
    }

    private fun str(): String {
        val sb = StringBuilder()
        i++ // opening quote
        while (true) {
            val c = s[i++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> when (val e = s[i++]) {
                    'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                    'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                    else -> sb.append(e)
                }
                else -> sb.append(c)
            }
        }
    }

    private fun num(): Double {
        val start = i
        while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
        return s.substring(start, i).toDouble()
    }
}
