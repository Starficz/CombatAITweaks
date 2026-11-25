package org.starficz.combataitweaks.ml

// Pure: no game API. A small evaluator for a LightGBM regression model (numerical splits only), from the flat text
// form .devtools/ml/export.py writes out of LightGBM's dump_model() JSON:
//   gbm 1
//   features <n>          then one name per line
//   trees <t>             then per tree: "tree <internal nodes> <leaves>", then lines feat / thr / left / right /
//                          dleft / mtype (one value per internal node) and leaf (one per leaf)
// Children: >= 0 an internal node, < 0 the leaf ~child. mtype: 0 none (NaN reads as 0), 1 zero, 2 NaN (LightGBM's
// missing types: the value goes the default way when missing).

class Gbm(val names: List<String>, private val trees: Array<Tree>) {
    class Tree(val feat: IntArray, val thr: DoubleArray, val left: IntArray, val right: IntArray, val dleft: BooleanArray,
               val mtype: IntArray, val leaf: DoubleArray)

    val nTrees get() = trees.size

    /** The model's output for the feature row [x] (columns in [names] order). */
    fun predict(x: FloatArray): Double {
        var s = 0.0
        for (t in trees) s += leafOf(t, x)
        return s
    }

    private fun leafOf(t: Tree, x: FloatArray): Double {
        if (t.feat.isEmpty()) return t.leaf[0]
        var n = 0
        while (true) {
            var v = x[t.feat[n]].toDouble()
            val m = t.mtype[n]
            val goLeft = if (m == 2 && v.isNaN()) t.dleft[n]
                else {
                    if (v.isNaN()) v = 0.0
                    if (m == 1 && v > -1e-35 && v < 1e-35) t.dleft[n] else v <= t.thr[n]
                }
            val c = if (goLeft) t.left[n] else t.right[n]
            if (c < 0) return t.leaf[c.inv()]
            n = c
        }
    }

    companion object {
        fun parse(text: String): Gbm {
            val ls = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.iterator()
            require(ls.next().startsWith("gbm")) { "not a gbm model" }
            val nf = ls.next().split(' ')[1].toInt()
            val names = List(nf) { ls.next() }
            val nt = ls.next().split(' ')[1].toInt()
            fun ints() = ls.next().split(' ').drop(1).map { it.toInt() }.toIntArray()
            fun dbls() = ls.next().split(' ').drop(1).map { it.toDouble() }.toDoubleArray()
            val trees = Array(nt) {
                ls.next()
                val feat = ints(); val thr = dbls(); val left = ints(); val right = ints()
                val dleft = ints().map { it != 0 }.toBooleanArray(); val mtype = ints(); val leaf = dbls()
                Tree(feat, thr, left, right, dleft, mtype, leaf)
            }
            return Gbm(names, trees)
        }
    }
}
