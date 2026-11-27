package org.starficz.combataitweaks.oracle

// Offline only, pure. Focus assignment, the default plan at every tree node (docs/oracle-design.md §5.4.1, user
// 2026-11-27; brief B scope 2):
// - start time of ship i on enemy j = max(0, distance - the executor's "in range") / base top speed + the turn to its
//   best-dps angle on j / max turn rate (decision A5);
// - value of i on j = useful damage within the horizon, dps_i x max(0, H - start), capped by j's effective HP still
//   left after the ships already assigned to j;
// - clear winners first: for each unassigned ship, gap = best value - second-best value; the ship with the largest gap
//   goes to its best enemy; recompute, repeat until every ship is placed. Enemies nobody clearly wants stay unassigned.
// - every ship always gets a target; no reach window;
// - candidates (at most K): this greedy, plus the same greedy restricted to the 1, 2 or 3 enemies the whole fleet could
//   kill fastest, where they differ.

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

/** The assignment's inputs: [dps] per ship, [hp] per enemy (effective HP now), [start] per ship per enemy (seconds). */
internal class AssignInput(val dps: DoubleArray, val hp: DoubleArray, val start: Array<DoubleArray>) {
    val ships get() = dps.size
    val enemies get() = hp.size
}

/** One assignment step: the ship placed, its enemy, its value there, its gap (best - second best). */
internal class AssignStep(val ship: Int, val enemy: Int, val value: Double, val gap: Double)

/** An assignment: per ship its enemy (index into the input's enemies), the steps in order, and its label. */
internal class Assignment(val label: String, val target: IntArray, val steps: List<AssignStep>) {
    /** Same targets. */
    fun sameAs(o: Assignment): Boolean = target.contentEquals(o.target)
}

internal object Assign {
    /** Normalised to (-180, 180]. */
    fun wrap(deg: Float): Float { var d = deg % 360f; if (d > 180f) d -= 360f; if (d <= -180f) d += 360f; return d }

    /** Degrees [a] must turn to put [e] at its best-dps angle (its nose at the bearing less the offset). */
    fun turnTo(a: ShipView, e: ShipView): Float {
        val bearing = Math.toDegrees(atan2((e.y - a.y).toDouble(), (e.x - a.x).toDouble())).toFloat()
        return abs(wrap(bearing - a.bestDps - a.facing))
    }

    /** The pure tests' "in range": gun reach plus both radii, centre to centre (the sim's is the executor's). */
    val reachRange: (ShipView, ShipView) -> Float = { a, e -> a.gunReach + a.radius + e.radius }

    /** Start time of [a] on [e], seconds (§5.4.1): [range] the in-range centre distance (decision A5). */
    fun startTime(a: ShipView, e: ShipView, range: Float = reachRange(a, e)): Double {
        val d = kotlin.math.hypot(a.x - e.x, a.y - e.y)
        val close = max(0f, d - range) / max(1f, a.baseSpeed)
        val turn = turnTo(a, e) / max(1f, a.maxTurnRate)
        return (close + turn).toDouble()
    }

    /** The inputs for [ships] on [enemies] of [v]. */
    fun input(ships: List<ShipView>, enemies: List<ShipView>, range: (ShipView, ShipView) -> Float = reachRange): AssignInput = AssignInput(
        DoubleArray(ships.size) { ships[it].dps.toDouble() }, DoubleArray(enemies.size) { enemies[it].effHp.toDouble() },
        Array(ships.size) { i -> DoubleArray(enemies.size) { j -> startTime(ships[i], enemies[j], range(ships[i], enemies[j])) } })

    /** Useful damage of ship [i] on enemy [j] within [h], uncapped. */
    fun useful(inp: AssignInput, i: Int, j: Int, h: Double): Double = inp.dps[i] * max(0.0, h - inp.start[i][j])

    /**
     * The clear-winners-first greedy over the enemies [allowed] (null: all). A ship whose every value is 0 (every
     * allowed enemy already covered, or out of the horizon) takes the allowed enemy with the largest uncapped useful
     * damage, then the earliest start (decision A3).
     */
    fun greedy(inp: AssignInput, h: Double, allowed: BooleanArray? = null, label: String = "greedy"): Assignment {
        val n = inp.ships; val m = inp.enemies
        val target = IntArray(n) { -1 }
        val left = inp.hp.copyOf()
        val steps = ArrayList<AssignStep>()
        val ok = BooleanArray(m) { allowed == null || allowed[it] }
        if (m == 0 || ok.none { it }) return Assignment(label, target, steps)
        repeat(n) {
            var pick = -1; var pickE = -1; var pickV = 0.0; var pickG = Double.NEGATIVE_INFINITY
            for (i in 0 until n) {
                if (target[i] >= 0) continue
                val (e, best, second) = bestTwo(inp, h, i, left, ok)
                val g = best - second
                if (g > pickG) { pick = i; pickE = e; pickV = best; pickG = g }
            }
            target[pick] = pickE
            left[pickE] = max(0.0, left[pickE] - pickV)
            steps += AssignStep(pick, pickE, pickV, pickG)
        }
        return Assignment(label, target, steps)
    }

    /** Ship [i]'s best enemy, its value and the second-best value (0 with one enemy), values capped by [left]. */
    private fun bestTwo(inp: AssignInput, h: Double, i: Int, left: DoubleArray, ok: BooleanArray): Triple<Int, Double, Double> {
        var e = -1; var best = -1.0; var second = 0.0; var eU = -1.0; var eS = Double.MAX_VALUE
        for (j in 0 until inp.enemies) {
            if (!ok[j]) continue
            val u = useful(inp, i, j, h)
            val v = min(u, left[j])
            val s = inp.start[i][j]
            // higher value; on a tie the larger uncapped useful damage, then the earlier start, then the lower index
            val better = e < 0 || v > best || (v == best && (u > eU || (u == eU && s < eS)))
            if (better) { if (e >= 0) second = max(second, best); e = j; best = v; eU = u; eS = s } else second = max(second, v)
        }
        return Triple(e, max(0.0, best), second)
    }

    /**
     * Seconds the whole fleet ([inp]'s ships, each from its start time at its dps) needs to kill enemy [j]: the least
     * T with sum dps_i x max(0, T - start_ij) >= hp_j (decision A2). Infinite without dps.
     */
    fun killTime(inp: AssignInput, j: Int, ships: IntArray? = null): Double {
        val idx = (ships ?: IntArray(inp.ships) { it }).filter { inp.dps[it] > 0.0 }.sortedBy { inp.start[it][j] }
        val hp = inp.hp[j]
        if (hp <= 0.0) return idx.firstOrNull()?.let { inp.start[it][j] } ?: 0.0
        var rate = 0.0; var dealt = 0.0; var t = 0.0
        for ((k, i) in idx.withIndex()) {
            val s = inp.start[i][j]
            if (k > 0) {
                val need = (hp - dealt) / rate
                if (t + need <= s) return t + need
                dealt += rate * (s - t)
            }
            t = s; rate += inp.dps[i]
        }
        return if (rate <= 0.0) Double.POSITIVE_INFINITY else t + (hp - dealt) / rate
    }

    /** The enemies in order of [killTime] (fastest first; ties by index). */
    fun fastestEnemies(inp: AssignInput): IntArray =
        (0 until inp.enemies).sortedWith(compareBy<Int>({ killTime(inp, it) }, { it })).toIntArray()

    /** The candidates (§5.4.1): the greedy, then the greedies restricted to the [fastest] fastest kills, distinct, at most [k]. */
    fun candidates(inp: AssignInput, h: Double, k: Int, fastest: IntArray): List<Assignment> {
        val out = ArrayList<Assignment>()
        fun add(a: Assignment) { if (out.size < k && out.none { it.sameAs(a) }) out += a }
        add(greedy(inp, h))
        val order = fastestEnemies(inp)
        for (n in fastest) {
            if (n <= 0 || n > inp.enemies) continue
            val allowed = BooleanArray(inp.enemies)
            for (q in 0 until n) allowed[order[q]] = true
            add(greedy(inp, h, allowed, "fast$n"))
        }
        return out
    }

    /**
     * The slowest kill time of [a]: per assigned enemy, the time its assigned ships need ([killTime] over them); the
     * longest (the missiles' expected rest of the battle, §4.3b). 0 with nothing assigned.
     */
    fun slowestKill(inp: AssignInput, a: Assignment): Double {
        var worst = 0.0
        for (j in a.target.distinct()) {
            if (j < 0) continue
            val ships = a.target.indices.filter { a.target[it] == j }.toIntArray()
            worst = max(worst, killTime(inp, j, ships))
        }
        return worst
    }
}
