package org.starficz.combataitweaks.oracle

// Offline only, pure: one bandit of the tactical oracle's tree (docs/oracle-design.md §5.2-5.4): one ship's choice of
// one channel group at one decision point (open-loop: the node is the history of that group's choices before it),
// over its arms in prior order, widened as visits grow (§5.5), raced over roll salts (§5.3): every value is kept per
// salt, so arms compare paired on the salts they share (common random numbers among siblings), and an arm whose paired
// gain on the node's best is clearly negative (a one-sided bound) is dropped. Selection within a salt balances the
// live arms (each live arm sampled about equally on every salt), ties going to the upper confidence bound.

import kotlin.math.ln
import kotlin.math.sqrt

/** The search's statistical knobs (env-settable by the runner). */
class BanditConfig(
    /** Live arms at first, and the widening rate: live arms = [k0] + [widen] x sqrt(visits) (§5.5). */
    val k0: Int = 2,
    val widen: Float = 0.5f,
    /** Salts two arms must share before the race may drop one (§5.3). */
    val minSalts: Int = 8,
    /** The race's one-sided bound in standard errors. */
    val z: Float = 3f,
    /** The upper-confidence bonus's weight (ties within a salt only). */
    val ucb: Float = 1f,
    /**
     * Second chance for dropped arms (oracle-speed, off by default): at every race a dropped arm whose paired gain on
     * the node's best now (on the salts they share) is no longer clearly negative at [z] comes back live.
     */
    val revive: Boolean = false,
)

/** An arm's sums on one salt. */
class SaltAcc { var n = 0; var v = 0.0; var t = 0.0; val mean get() = v / n }

/** A paired comparison's mean, standard error and number of salts. */
class Paired(val mean: Double, val se: Double, val n: Int)

class OBandit(
    /** Each arm's channel codes (the group's channels in order), prior order. */
    val arms: List<IntArray>,
    /** 0: the root decision point. */
    val depth: Int,
) {
    val size = arms.size
    var added = 0
        private set
    val alive = BooleanArray(size)
    /** Visits when the race dropped an arm (-1: live or never added). */
    val droppedAt = IntArray(size) { -1 }
    val n = IntArray(size)
    val sum = DoubleArray(size)
    val sum2 = DoubleArray(size)
    val sumT = DoubleArray(size)
    val bySalt = Array(size) { HashMap<Int, SaltAcc>() }
    /** Every visit's value per salt (the node's own mean per salt: the advantage's baseline). */
    val node = HashMap<Int, SaltAcc>()
    var visits = 0
        private set
    private var nodeSum = 0.0
    private var nodeSum2 = 0.0
    /** The next decision point's bandits, by this one's arm. */
    val children = HashMap<Int, OBandit>()
    private var waveSalt = Int.MIN_VALUE
    private val waveCount = IntArray(size)
    /** The arm every visit takes from now on (oracle-speed: a settled node frozen; -1: not frozen). */
    var frozen = -1

    fun liveCount(): Int = alive.count { it }

    /** Widening (§5.5): arms join in prior order while fewer live than [BanditConfig.k0] + widen x sqrt(visits). */
    fun widen(c: BanditConfig) {
        val want = minOf(size, c.k0 + (c.widen * sqrt(visits.toDouble())).toInt())
        while (added < size && liveCount() < want) { alive[added] = true; added++ }
    }

    /** The arm for one more visit under [salt] in this wave: fewest on this salt, then the upper bound, then prior order. */
    fun select(salt: Int, c: BanditConfig): Int {
        if (salt != waveSalt) { waveSalt = salt; waveCount.fill(0) }
        if (frozen >= 0) { waveCount[frozen]++; return frozen }
        widen(c)
        if (size == 0) return -1
        var best = -1; var bestCount = Int.MAX_VALUE; var bestU = Double.NEGATIVE_INFINITY
        val scale = scale()
        val lnN = ln(visits + 1.0)
        for (a in 0 until added) {
            if (!alive[a]) continue
            val cnt = waveCount[a] + (bySalt[a][salt]?.n ?: 0)
            val u = if (n[a] == 0) Double.POSITIVE_INFINITY else advantage(a).mean + c.ucb * scale * sqrt(lnN / n[a])
            if (cnt < bestCount || (cnt == bestCount && u > bestU)) { best = a; bestCount = cnt; bestU = u }
        }
        if (best < 0) best = 0
        waveCount[best]++
        return best
    }

    /** One visit of arm [a] under [salt]: its value [v] and its symmetric team value [t] (the second label). */
    fun record(a: Int, salt: Int, v: Double, t: Double) {
        n[a]++; sum[a] += v; sum2[a] += v * v; sumT[a] += t
        bySalt[a].getOrPut(salt) { SaltAcc() }.let { it.n++; it.v += v; it.t += t }
        node.getOrPut(salt) { SaltAcc() }.let { it.n++; it.v += v; it.t += t }
        visits++; nodeSum += v; nodeSum2 += v * v
    }

    /** The node's spread of values (the upper bound's scale); 1 before two visits. */
    fun scale(): Double {
        if (visits < 2) return 1.0
        val m = nodeSum / visits
        return sqrt(maxOf(0.0, nodeSum2 / visits - m * m)).coerceAtLeast(1.0)
    }

    fun mean(a: Int): Double = if (n[a] == 0) Double.NaN else sum[a] / n[a]
    fun teamMean(a: Int): Double = if (n[a] == 0) Double.NaN else sumT[a] / n[a]

    /** Arm [a]'s paired advantage over the node: per salt its mean less the node's mean, over the salts it has. */
    fun advantage(a: Int): Paired = pairedOver(bySalt[a].keys) { s -> bySalt[a][s]!!.mean - node[s]!!.mean }

    /** Arm [a]'s paired gain over arm [b] on the salts both have. */
    fun gain(a: Int, b: Int): Paired {
        val common = bySalt[a].keys.filter { it in bySalt[b] }
        return pairedOver(common) { s -> bySalt[a][s]!!.mean - bySalt[b][s]!!.mean }
    }

    /** The same for the team value (the second label). */
    fun teamGain(a: Int, b: Int): Paired {
        val common = bySalt[a].keys.filter { it in bySalt[b] }
        return pairedOver(common) { s -> bySalt[a][s]!!.t / bySalt[a][s]!!.n - bySalt[b][s]!!.t / bySalt[b][s]!!.n }
    }

    private inline fun pairedOver(salts: Collection<Int>, d: (Int) -> Double): Paired {
        val k = salts.size
        if (k == 0) return Paired(0.0, Double.NaN, 0)
        var s = 0.0; var s2 = 0.0
        for (x in salts) { val v = d(x); s += v; s2 += v * v }
        val m = s / k
        val sd = if (k < 2) Double.NaN else sqrt(maxOf(0.0, (s2 - k * m * m) / (k - 1)))
        return Paired(m, sd / sqrt(k.toDouble()), k)
    }

    /** The best live arm: the highest paired advantage among those on at least minSalts salts, else the first live one. */
    fun best(c: BanditConfig): Int {
        if (frozen >= 0) return frozen
        var best = -1; var bestM = Double.NEGATIVE_INFINITY
        for (a in 0 until added) {
            if (!alive[a] || bySalt[a].size < c.minSalts) continue
            val m = advantage(a).mean
            if (m > bestM) { bestM = m; best = a }
        }
        if (best >= 0) return best
        for (a in 0 until added) if (alive[a]) return a
        return if (size > 0) 0 else -1
    }

    /** The race (§5.3): every live arm whose paired gain over the best is clearly negative on enough shared salts is dropped. */
    fun race(c: BanditConfig): Int {
        val b = best(c)
        if (b < 0) return 0
        var dropped = 0
        for (a in 0 until added) {
            if (a == b || !alive[a]) continue
            val g = gain(a, b)
            if (g.n < c.minSalts) continue
            val bound = if (g.se.isNaN()) g.mean else g.mean + c.z * g.se
            if (bound < 0.0) { alive[a] = false; droppedAt[a] = visits; dropped++ }
        }
        if (c.revive) for (a in 0 until added) {
            if (a == b || alive[a]) continue
            val g = gain(a, b)
            if (g.n < c.minSalts || g.se.isNaN()) continue
            if (g.mean + c.z * g.se >= 0.0) { alive[a] = true; droppedAt[a] = -1; revived++ }
        }
        return dropped
    }

    /** Arms brought back by [BanditConfig.revive] (diagnostics). */
    var revived = 0
        private set

    /**
     * Whether the node is settled (oracle-speed's stopping rule): every arm tried, and every live arm but the best within
     * [eps] of it at [z] standard errors (paired, on at least minSalts shared salts). Returns the arm to keep (the best;
     * with [preferDefault], the prior's first arm when it is live and so within [eps]), or -1: not settled.
     */
    fun settled(c: BanditConfig, eps: Double, z: Double, preferDefault: Boolean): Int {
        if (frozen >= 0) return frozen
        if (size <= 1) return if (size == 1) 0 else -1
        if (added < size) return -1
        val b = best(c)
        if (b < 0 || bySalt[b].size < c.minSalts) return -1
        for (a in 0 until added) {
            if (a == b || !alive[a]) continue
            val g = gain(a, b)
            if (g.n < c.minSalts || g.se.isNaN() || g.mean + z * g.se >= eps) return -1
        }
        return if (preferDefault && alive[0]) 0 else b
    }

    /** The next decision point's bandit under arm [a] (made on first use with [arms] in prior order). */
    fun child(a: Int, arms: () -> List<IntArray>): OBandit = children.getOrPut(a) { OBandit(arms(), depth + 1) }

    /** This node and every node under it. */
    fun walk(f: (OBandit) -> Unit) { f(this); for (ch in children.values) ch.walk(f) }
}
