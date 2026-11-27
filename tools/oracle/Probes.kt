package org.starficz.combataitweaks.oracle

// Offline only, pure. Danger probes before the tree (docs/oracle-design.md §5.3a.2; brief B scope 8, assumption 2):
// - per ship, its allowed directions flown [SearchConfig.probeSeconds] s with defaults (focus target, efficient fire,
//   normal flux, the facing rule);
// - each probe sim gives every controlled ship a different direction, rotated over [SearchConfig.probeSims] sims per
//   salt, so a round costs probeSims x salts sims, not directions x ships x salts; all 8 directions not vetoed at the
//   root, plus one all-attack baseline sim per salt (decision P1: 8 + 1 = 9 sims, 4 salts, 10 s);
// - a ship's probe value is its danger: minus its own effective HP lost, and a death flag (decision P2);
// - a direction is vetoed when catastrophic by a wide margin against that ship's best probe direction: its value more
//   than [SearchConfig.probeZ] SE below the best's (paired over salts), or a death in more than
//   [SearchConfig.probeDeathShare] of the probe salts where the best direction has none. Probes never pick the winner.

import kotlin.math.sqrt

internal object Probes {
    /**
     * The schedule: per probe sim (of one salt), per ship, the direction it flies: ship s in sim k flies
     * dirs[s][(k + s) mod size] (a Latin-square rotation: ships with the same set fly different directions in one sim,
     * each ship covers its set; a smaller set repeats; decision P1).
     */
    fun schedule(dirs: List<IntArray>, sims: Int): Array<IntArray> =
        Array(sims) { k -> IntArray(dirs.size) { s -> val d = dirs[s]; if (d.isEmpty()) -1 else d[(k + s) % d.size] } }

    /** One ship's probe outcomes: per direction, per salt, the values and deaths of its runs (minus its own effective HP lost, decision P2). */
    class ShipProbes {
        private val v = HashMap<Int, HashMap<Int, SaltAcc>>()
        private val died = HashMap<Int, HashMap<Int, Boolean>>()

        fun add(dir: Int, salt: Int, value: Double, dead: Boolean) {
            v.getOrPut(dir) { HashMap() }.getOrPut(salt) { SaltAcc() }.let { it.n++; it.v += value }
            died.getOrPut(dir) { HashMap() }.merge(salt, dead) { a, b -> a || b }
        }

        val dirs: Set<Int> get() = v.keys

        fun mean(dir: Int): Double = v[dir]?.values?.let { s -> s.sumOf { it.mean } / s.size } ?: Double.NaN

        /** Salts where it died under [dir], over the salts [dir] was flown. */
        fun deathShare(dir: Int): Double = died[dir]?.let { m -> m.values.count { it }.toDouble() / m.size } ?: 0.0

        fun deaths(dir: Int): Int = died[dir]?.values?.count { it } ?: 0

        /** [a]'s paired gain over [b] on the salts both were flown. */
        fun gain(a: Int, b: Int): Paired {
            val va = v[a] ?: return Paired(0.0, Double.NaN, 0); val vb = v[b] ?: return Paired(0.0, Double.NaN, 0)
            val common = va.keys.filter { it in vb }
            val k = common.size
            if (k == 0) return Paired(0.0, Double.NaN, 0)
            var s = 0.0; var s2 = 0.0
            for (x in common) { val d = va[x]!!.mean - vb[x]!!.mean; s += d; s2 += d * d }
            val m = s / k
            val sd = if (k < 2) Double.NaN else sqrt(maxOf(0.0, (s2 - k * m * m) / (k - 1)))
            return Paired(m, sd / sqrt(k.toDouble()), k)
        }

        /** The best direction by mean value (ties: the lower code). */
        fun best(): Int = dirs.sortedWith(compareBy<Int>({ -mean(it) }, { it })).firstOrNull() ?: -1
    }

    /** One direction's probe result: its mean, paired gain on the best ± SE, death share, and whether it is vetoed and why. */
    class Result(val dir: Int, val mean: Double, val gain: Double, val se: Double, val salts: Int, val deathShare: Double,
                 val vetoed: Boolean, val why: String)

    /** The probe vetoes of one ship (§5.3a.2, brief B assumption 2). */
    fun vetoes(p: ShipProbes, z: Double, deathShare: Double): List<Result> {
        val best = p.best()
        if (best < 0) return emptyList()
        val bestDeaths = p.deaths(best)
        return p.dirs.sorted().map { d ->
            val g = if (d == best) Paired(0.0, 0.0, 0) else p.gain(d, best)
            val ds = p.deathShare(d)
            val byValue = d != best && g.n >= 2 && !g.se.isNaN() && g.mean < -z * g.se
            val byDeath = d != best && bestDeaths == 0 && ds > deathShare
            Result(d, p.mean(d), g.mean, g.se, g.n, ds, byValue || byDeath,
                if (byValue && byDeath) "value+death" else if (byValue) "value" else if (byDeath) "death" else "-")
        }
    }
}
