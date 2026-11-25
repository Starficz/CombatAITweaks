package org.starficz.combataitweaks.plan2

// Pure: no game API. The fitted v4 models from their JSON text (tools/v4/fit_rollout.py, tools/v4/futures.py): the
// game reads the text through its own loader (planner V4Models, data/config/combataitweaks/v4/), the replay from a
// file; both parse it here. Numbers parse as the offline reader does (double, then float, then double), so a model read
// in game is bit-identical to tools/replay/V4Models.kt's.

/** A minimal JSON reader (objects, arrays, numbers, strings, true / false / null): the models' format only. */
class ModelJson(private val s: String) {
    private var i = 0

    fun parseObj(): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return value() as? Map<String, Any?> ?: throw IllegalArgumentException("model JSON: not an object")
    }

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
            else -> if (c == '-' || c.isDigit()) num() else throw IllegalArgumentException("model JSON: bad value at $i")
        }
    }

    private fun obj(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        i++; ws()
        if (s[i] == '}') { i++; return m }
        while (true) {
            ws(); val k = str(); ws(); i++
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
        i++
        while (true) {
            when (val c = s[i++]) {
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

    companion object {
        private fun d(v: Any?): Double = when (v) {
            is Number -> v.toFloat().toDouble()
            "NaN" -> Double.NaN
            else -> throw IllegalArgumentException("model JSON: not a number: $v")
        }
        private fun arr(o: Map<String, Any?>, k: String): DoubleArray =
            (o[k] as? List<*> ?: throw IllegalArgumentException("model JSON: no array $k")).map { d(it) }.toDoubleArray()
        private fun mat(o: Map<String, Any?>, k: String): Array<DoubleArray> =
            (o[k] as? List<*> ?: throw IllegalArgumentException("model JSON: no matrix $k")).map { r -> (r as List<*>).map { d(it) }.toDoubleArray() }.toTypedArray()

        /** The rollout stand-in ([RolloutModel]); its feature lists must match [RolloutFeatures]. */
        fun rollout(text: String, name: String): RolloutModel {
            val o = ModelJson(text).parseObj()
            require(o["base"] == RolloutFeatures.BASE && o["cand"] == RolloutFeatures.CAND) {
                "rollout model $name: feature lists differ from RolloutFeatures" }
            return RolloutModel(arr(o, "mean"), arr(o, "std"), mat(o, "stanceW"), arr(o, "stanceB"), mat(o, "fluxW"), arr(o, "fluxB"),
                arr(o, "sysW"), d(o["sysB"]), arr(o, "cMean"), arr(o, "cStd"), arr(o, "candW"), name)
        }

        /** The terminal value ([TerminalModel]); its names must match [TerminalFeatures]. */
        fun terminal(text: String, name: String): TerminalModel {
            val o = ModelJson(text).parseObj()
            require(o["names"] == TerminalFeatures.NAMES) { "terminal model $name: feature names differ" }
            return TerminalModel(arr(o, "mean"), arr(o, "std"), arr(o, "w"), d(o["b"]), d(o["scale"]), name)
        }
    }
}
