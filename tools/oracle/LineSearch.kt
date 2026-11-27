package org.starficz.combataitweaks.oracle

// Offline only, pure. The movement search's framework (docs/oracle-design.md §5.4.3-4; brief B scope 4-5):
// - a paired race of a challenger against an incumbent over shared salts: the challenger replaces it only by more than
//   [SearchConfig.replaceZ] SE on at least [SearchConfig.replaceMinSalts] shared salts (ties go to the incumbent,
//   attacking); clearly worse ones stop early; undecided at [SearchConfig.raceMaxSalts] salts, the incumbent stays;
// - one ship's line: a direction per decision point, as a rank in that node's order of allowed directions (rank 0 the
//   most aggressive allowed one; OPEN QUESTION Q-L1: lines as ranks, resolved in each sim at each node);
// - aggressive-first depth-first: the first line is rank 0 at every node; backtracking from the earliest node first,
//   each next rank there raced against the incumbent;
// - the release pass's order (most endangered first) and its acceptance test.
// Nothing here runs a sim: the caller feeds the paired values.

import kotlin.math.sqrt

/** Why a race ended. */
internal enum class RaceEnd(val key: String) {
    /** The challenger beat the incumbent by more than replaceZ SE on enough salts. */
    WON("won"),
    /** The challenger clearly worse (gain + dropZ SE < 0) on enough salts. */
    LOST("lost"),
    /** Undecided at raceMaxSalts: the incumbent stays (a tie goes to attacking). */
    TIE("tie"),
    /** The budget ran out first, the winner uncertain: the incumbent stays. */
    BUDGET("budget"),
    RUNNING("running"),
}

/** A challenger's paired values against an incumbent, per salt (each the mean over its runs on that salt). */
internal class PairedRace(val minSalts: Int, val replaceZ: Double, val dropZ: Double, val maxSalts: Int) {
    constructor(c: SearchConfig) : this(c.replaceMinSalts, c.replaceZ, c.dropZ, c.raceMaxSalts)

    private val ch = HashMap<Int, SaltAcc>()
    private val inc = HashMap<Int, SaltAcc>()

    fun addChallenger(salt: Int, v: Double) { ch.getOrPut(salt) { SaltAcc() }.let { it.n++; it.v += v } }
    fun addIncumbent(salt: Int, v: Double) { inc.getOrPut(salt) { SaltAcc() }.let { it.n++; it.v += v } }

    /** The challenger's paired gain on the incumbent over the salts both have. */
    fun gain(): Paired {
        val common = ch.keys.filter { it in inc }
        val k = common.size
        if (k == 0) return Paired(0.0, Double.NaN, 0)
        var s = 0.0; var s2 = 0.0
        for (x in common) { val d = ch[x]!!.mean - inc[x]!!.mean; s += d; s2 += d * d }
        val m = s / k
        val sd = if (k < 2) Double.NaN else sqrt(maxOf(0.0, (s2 - k * m * m) / (k - 1)))
        return Paired(m, sd / sqrt(k.toDouble()), k)
    }

    /** The race's state now; [budgetLeft] false: out of budget (an undecided race ends as [RaceEnd.BUDGET]). */
    fun verdict(budgetLeft: Boolean = true): RaceEnd {
        val g = gain()
        if (g.n >= minSalts && !g.se.isNaN()) {
            if (g.mean - replaceZ * g.se > 0.0) return RaceEnd.WON
            if (g.mean + dropZ * g.se < 0.0) return RaceEnd.LOST
        }
        if (g.n >= maxSalts) return RaceEnd.TIE
        return if (budgetLeft) RaceEnd.RUNNING else RaceEnd.BUDGET
    }
}

/** One finished race of a line search: the node and rank tried, how it ended, its gain ± SE on how many salts, its sims. */
internal class LineRace(val node: Int, val rank: Int, val end: RaceEnd, val gain: Double, val se: Double, val salts: Int, val sims: Int)

/**
 * One ship's aggressive-first depth-first line search over [depth] decision points with [options] ranks open at each
 * (the size of its direction set there: attacking or released; a rank past a node's allowed ones resolves in the sim,
 * OPEN QUESTION Q-L3). A challenger is the incumbent up to the node tried, the rank tried there, then rank 0 below it
 * ([incumbentSuffix] false: OPEN QUESTION Q-L2) or the incumbent's own ranks below it ([incumbentSuffix] true).
 */
internal class LineSearch(val depth: Int, private val options: IntArray, private val incumbentSuffix: Boolean = false) {
    /** The incumbent: rank per node (the first line: 0 everywhere). */
    var incumbent = IntArray(depth)
        private set
    val races = ArrayList<LineRace>()
    private var node = 0
    private var rank = 1

    /** The next challenger line, or null when every node's every rank has been tried. */
    fun next(): IntArray? {
        while (node < depth && rank >= options[node]) { node++; rank = 1 }
        if (node >= depth) return null
        val c = IntArray(depth)
        for (d in 0 until node) c[d] = incumbent[d]
        c[node] = rank
        for (d in node + 1 until depth) c[d] = if (incumbentSuffix) incumbent[d] else 0
        return c
    }

    /** The node and rank [next] is trying. */
    fun trying(): Pair<Int, Int> = node to rank

    /** The race of [next]'s challenger ended ([end], [g] its paired gain, [sims] spent): it replaces the incumbent if it won. */
    fun resolve(challenger: IntArray, end: RaceEnd, g: Paired, sims: Int) {
        races += LineRace(node, rank, end, g.mean, g.se, g.n, sims)
        if (end == RaceEnd.WON) incumbent = challenger.copyOf()
        rank++
    }

    /** Every node's every rank tried. */
    val done: Boolean get() = next() == null
}

/** The release pass's pure parts (§5.4.3). */
internal object Release {
    /**
     * Most endangered first: damage taken in the all-attack rollout ([taken], per ship) over its effective HP ([hp]);
     * ties by index (OPEN QUESTION Q-R3: which damage measure). Returns ship indices.
     */
    fun order(taken: DoubleArray, hp: DoubleArray): IntArray =
        taken.indices.sortedWith(compareBy<Int>({ -(taken[it] / maxOf(1e-9, hp[it])) }, { it })).toIntArray()

    /** Kept only if its best line beat "keep attacking" by more than [z] SE on at least [minSalts] shared salts. */
    fun keep(g: Paired, z: Double, minSalts: Int): Boolean = g.n >= minSalts && !g.se.isNaN() && g.mean - z * g.se > 0.0
}
