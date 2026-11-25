package org.starficz.combataitweaks.plan2

// Pure: no game API. v4's fleet layer, M2 structure (docs/v4-design.md §5.4, §5.7, §6.5): the tactical layer's feedback
// per engagement and its history, each fight's balance of power, the walls (a fight with no progress and rising cost,
// or one already won) that free ships, the freed ships' new goals, and the per-battle bias calibration. Offline only for
// now (the replay's REPLAY_V4_FLEET / REPLAY_V4_CALIB): nothing in the game reads it yet.

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import org.starficz.combataitweaks.config.V4Tuning
import org.starficz.combataitweaks.sim.model.Snapshot

/** One engagement cluster's outcome under the published intents in one tactical cycle (§5.7), from its K draws. */
class ClusterFeedback(
    val time: Float, val cluster: Int, val ships: List<String>, val enemies: Set<String>,
    /** Mean over the draws of the cluster's ships' summed value, and the mean less the worst draw (risk). */
    val trade: Double, val risk: Double,
    /** Share of draws with a death among the cluster's ships; share where all its enemies die. */
    val deathP: Double, val killAllP: Double,
    /** The best gain a rejected candidate of the cluster showed (NaN: none tried). */
    val runnerUp: Double,
    /** Hull and armor points per second over the horizon: its enemies' lost, its own ships' lost. */
    val enemyRate: Double, val ownRate: Double,
    /** Every candidate rejected and a death in most draws (§5.7). */
    val unwinnable: Boolean,
) {
    /** Progress: enemy lost per own lost (∞ when it loses nothing). */
    val progress: Double get() = if (ownRate <= 0.0) Double.POSITIVE_INFINITY else enemyRate / ownRate
}

/** One CAT ship's part of the feedback: its mean value and death share under the published intents. */
class ShipFeedback(val id: String, val cluster: Int, val value: Double, val deathP: Double)

/** Builds the feedback of one decision. */
object Feedback {
    fun of(d: Decision, horizon: Float): Pair<List<ClusterFeedback>, Map<String, ShipFeedback>> {
        val opts = d.options
        val draws = d.finalDraws
        val k = max(1, draws.size)
        val ships = HashMap<String, ShipFeedback>()
        for (id in opts.ships.keys) {
            val v = draws.map { (it.ships[id]?.value ?: 0f).toDouble() }
            ships[id] = ShipFeedback(id, opts.cluster[id] ?: -1, Score.mean(v.toDoubleArray()),
                draws.count { it.ships[id]?.died == true }.toDouble() / k)
        }
        val out = ArrayList<ClusterFeedback>()
        for ((c, ids) in opts.members) {
            val enemies = ids.flatMapTo(HashSet()) { clusterEnemies(opts, it) }
            val per = DoubleArray(draws.size) { j -> ids.sumOf { (draws[j].ships[it]?.value ?: 0f).toDouble() } }
            val m = Score.mean(per)
            val deathP = draws.count { dr -> ids.any { dr.ships[it]?.died == true } }.toDouble() / k
            val killAll = if (enemies.isEmpty()) 0.0 else draws.count { dr -> enemies.all { e -> dead(opts.snap, dr, e) } }.toDouble() / k
            val tried = d.tried.filter { it.cluster == c }
            val runnerUp = tried.filter { !it.verdict.accepted }.maxOfOrNull { it.gain } ?: Double.NaN
            val eRate = draws.sumOf { dr -> enemies.sumOf { (dr.lost[it] ?: 0f).toDouble() } } / k / horizon
            val oRate = draws.sumOf { dr -> ids.sumOf { (dr.lost[it] ?: 0f).toDouble() } } / k / horizon
            val unwin = tried.isNotEmpty() && tried.none { it.verdict.accepted } && deathP > V4Tuning.v4UnwinDeath
            out += ClusterFeedback(opts.snap.time, c, ids, enemies, m, if (per.isEmpty()) 0.0 else m - per.min(), deathP, killAll,
                runnerUp, eRate, oRate, unwin)
        }
        return out to ships
    }

    /** The enemies in [id]'s fight: within reach plus the cluster's closing time (as [Options.clusters]). */
    fun clusterEnemies(opts: Options, id: String): List<String> {
        val byId = opts.snap.ships.associateBy { it.id }
        val a = byId[id] ?: return emptyList()
        return opts.ships[id]?.enemies.orEmpty().filter { e ->
            val b = byId[e] ?: return@filter false
            hypot(a.x - b.x, a.y - b.y) - a.collisionRadius - b.collisionRadius <=
                max(a.gunReach, b.gunReach) + (a.maxSpeed + b.maxSpeed) * V4Tuning.v4ClusterTime
        }
    }

    private fun dead(snap: Snapshot, d: Draw, id: String): Boolean = id in d.dead
}

/** A fight's balance of power at a snapshot (§5.4): fleet points weighted by hull, flux headroom, the last sims' rates. */
class Balance(val cluster: Int, val ownPower: Double, val enemyPower: Double, val ownHeadroom: Double, val enemyHeadroom: Double,
              val ownRate: Double, val enemyRate: Double) {
    /** Own power over enemy power (∞ with no enemy power). */
    val ratio: Double get() = if (enemyPower <= 0.0) Double.POSITIVE_INFINITY else ownPower / enemyPower

    companion object {
        /** Power: each ship's worth (hull x 3 + armor) x its hull level; headroom: the flux it has left, a share of max. */
        fun of(snap: Snapshot, fb: ClusterFeedback): Balance {
            val defs = snap.fullInputs().defenses
            fun power(ids: Collection<String>) = ids.sumOf { id -> defs[id]?.let { (it.worth * it.hull / max(1f, it.maxHull)).toDouble() } ?: 0.0 }
            fun head(ids: Collection<String>): Double {
                val ds = ids.mapNotNull { defs[it] }
                return if (ds.isEmpty()) 0.0 else ds.sumOf { ((it.maxFlux - it.flux) / max(1f, it.maxFlux)).toDouble() } / ds.size
            }
            return Balance(fb.cluster, power(fb.ships), power(fb.enemies), head(fb.ships), head(fb.enemies), fb.ownRate, fb.enemyRate)
        }
    }
}

/** A CAT ship's goal from the fleet layer (§5.1); M2 sets ENGAGE elsewhere (a target in another fight) only. */
class Goal(val id: String, val code: Int, val target: String?, val reason: String) {
    companion object { const val ENGAGE = 0; const val HUNT = 1 }
}

/** Why a fight frees a ship (§5.4). */
enum class Wall { NONE, WALLED, WON }

/**
 * The fleet layer's state over a battle: each engagement's feedback history (keyed by its enemies, followed across
 * snapshots by overlap), its walls and the goals it hands out. One per battle; [reset] at a new one.
 */
class Fleet {
    /** One engagement's history: its key's feedback, oldest first, at most [V4Tuning.v4FleetHistory] s. */
    class Engagement(val key: String) {
        val history = ArrayList<ClusterFeedback>()
        val span: Float get() = if (history.size < 2) 0f else history.last().time - history.first().time
    }

    val engagements = HashMap<String, Engagement>()
    /** The goals in force (ship -> goal), renewed at each fleet cycle. */
    val goals = HashMap<String, Goal>()
    private var lastCycle = -Float.MAX_VALUE

    fun reset() { engagements.clear(); goals.clear(); lastCycle = -Float.MAX_VALUE }

    /** The engagement [fb] continues (most shared enemies, at least half of the smaller set), else a new one. */
    private fun engagementOf(fb: ClusterFeedback): Engagement {
        var best: Engagement? = null; var bestShare = 0.0
        for (e in engagements.values) {
            val prev = e.history.lastOrNull()?.enemies ?: continue
            val shared = prev.count { it in fb.enemies }
            val share = shared.toDouble() / max(1, minOf(prev.size, fb.enemies.size))
            if (share > bestShare) { bestShare = share; best = e }
        }
        if (best != null && bestShare >= 0.5) return best
        val key = fb.enemies.sorted().joinToString(",").ifEmpty { "c" + fb.cluster + "@" + fb.time }
        return engagements.getOrPut(key) { Engagement(key) }
    }

    /** The feedback of one decision into the history; returns each cluster's engagement. */
    fun feed(fbs: List<ClusterFeedback>): Map<Int, Engagement> {
        val out = HashMap<Int, Engagement>()
        for (fb in fbs) {
            val e = engagementOf(fb)
            e.history += fb
            e.history.removeAll { it.time < fb.time - V4Tuning.v4FleetHistory }
            out[fb.cluster] = e
        }
        val now = fbs.maxOfOrNull { it.time } ?: return out
        engagements.values.removeAll { (it.history.lastOrNull()?.time ?: now) < now - V4Tuning.v4FleetHistory }
        return out
    }

    /**
     * An engagement's wall over its history (§5.4): WON when its enemies all die in most draws of the last cycle; WALLED
     * when the history spans at least [V4Tuning.v4WallSpan] s, its enemies lose less than [V4Tuning.v4WallRatio] of what
     * its ships lose (mean rates over the window), and the own loss rate is not falling (later half >= earlier half).
     */
    fun wall(e: Engagement): Wall {
        val h = e.history
        val last = h.lastOrNull() ?: return Wall.NONE
        if (last.killAllP > V4Tuning.v4WonShare) return Wall.WON
        if (e.span < V4Tuning.v4WallSpan) return Wall.NONE
        val eRate = h.sumOf { it.enemyRate } / h.size
        val oRate = h.sumOf { it.ownRate } / h.size
        val half = h.size / 2
        val early = h.subList(0, max(1, half)).sumOf { it.ownRate } / max(1, half)
        val late = h.subList(half, h.size).sumOf { it.ownRate } / max(1, h.size - half)
        return if (oRate > 0.0 && eRate < V4Tuning.v4WallRatio * oRate && late >= early) Wall.WALLED else Wall.NONE
    }

    /**
     * One fleet cycle (every [V4Tuning.v4FleetEvery] s, or at once when a fight is unwinnable): the walls, the ships
     * they free (a walled fight frees every ship; a won one its least valuable ship, when it has two or more), and a goal
     * for each freed ship (the best alternative, [reassign]). Returns the cycle's record for the replay's dump; null
     * when no cycle ran.
     */
    fun cycle(d: Decision, fbs: List<ClusterFeedback>, ships: Map<String, ShipFeedback>): FleetCycle? {
        val byCluster = feed(fbs)
        val now = d.options.snap.time
        if (now - lastCycle < V4Tuning.v4FleetEvery && fbs.none { it.unwinnable }) return null
        lastCycle = now
        goals.keys.retainAll(d.options.ships.keys)
        val walls = HashMap<Int, Wall>()
        val freed = ArrayList<String>()
        for (fb in fbs) {
            val w = byCluster[fb.cluster]?.let { wall(it) } ?: Wall.NONE
            walls[fb.cluster] = w
            when (w) {
                Wall.WALLED -> freed += fb.ships
                Wall.WON -> if (fb.ships.size >= 2) fb.ships.minByOrNull { ships[it]?.value ?: 0.0 }?.let { freed += it }
                Wall.NONE -> {}
            }
        }
        val bal = fbs.associate { it.cluster to Balance.of(d.options.snap, it) }
        for (id in freed) reassign(d, id, fbs, bal, walls)?.let { goals[id] = it } ?: goals.remove(id)
        // a goal whose target is dead or whose ship's fight is no longer walled or won lapses
        goals.values.removeAll { g -> g.target !in (d.options.ships[g.id]?.enemies ?: emptySet<String>()) }
        return FleetCycle(now, walls, freed, HashMap(goals), bal)
    }

    /**
     * A freed ship's best alternative (§5.4): the weakest point of another fight (its weakest-hull enemy), scored by
     * the help that fight needs (enemy power over own) less the travel (seconds at its top speed x
     * [V4Tuning.v4TravelCost] x its worth / 1000) and the risk of disengaging (its death share x its worth). Null: none.
     */
    fun reassign(d: Decision, id: String, fbs: List<ClusterFeedback>, bal: Map<Int, Balance>, walls: Map<Int, Wall>): Goal? {
        val snap = d.options.snap
        val byId = snap.ships.associateBy { it.id }
        val me = byId[id] ?: return null
        val defs = snap.fullInputs().defenses
        val worth = (defs[id]?.worth ?: 0f).toDouble()
        val own = d.options.cluster[id]
        var best: Goal? = null; var bestScore = 0.0
        for (fb in fbs) {
            if (fb.cluster == own || walls[fb.cluster] == Wall.WON) continue
            val b = bal[fb.cluster] ?: continue
            val target = fb.enemies.minByOrNull { e -> defs[e]?.let { it.hull / max(1f, it.maxHull) } ?: 1f } ?: continue
            val t = byId[target] ?: continue
            val travel = max(0f, hypot(t.x - me.x, t.y - me.y) - me.gunReach) / max(1f, me.maxSpeed)
            val need = b.enemyPower - b.ownPower
            val score = need - travel * V4Tuning.v4TravelCost * worth / 1000.0 - (fb.deathP * worth)
            if (score > bestScore) { bestScore = score; best = Goal(id, Goal.ENGAGE, target, "help c${fb.cluster} need %.0f".format(need)) }
        }
        return best
    }
}

/** One fleet cycle's record (the replay's dump). */
class FleetCycle(val time: Float, val walls: Map<Int, Wall>, val freed: List<String>, val goals: Map<String, Goal>, val balance: Map<Int, Balance>)

/**
 * The per-battle bias calibration (§6.5): each decision's forecast of the hull and armor lost per side over the
 * horizon, against what the snapshots show that much later, for the ships in both. Its running scale per side (log
 * mean at rate [V4Tuning.v4CalRate], within [V4Tuning.v4CalMin]..[V4Tuning.v4CalMax]) scales the damage landing on
 * that side in later forecasts ([Options.takenScale]). Samples per ship, the scale per side (not per engagement or delivery yet).
 */
class Calibration {
    private class Pending(val time: Float, val state: Map<String, Pair<Int, Float>>, val simLost: Map<String, Float>, val scale: FloatArray)
    private val pending = ArrayList<Pending>()
    val scale = floatArrayOf(1f, 1f)
    /** Matured samples, one per ship: (time, side, real, sim before scaling, scale applied to that forecast). */
    val samples = ArrayList<FloatArray>()

    fun reset() { pending.clear(); samples.clear(); scale[0] = 1f; scale[1] = 1f }

    /** Hull + armor points per ship (owner, points) at a snapshot. */
    private fun state(s: Snapshot): Map<String, Pair<Int, Float>> {
        val out = HashMap<String, Pair<Int, Float>>()
        for (sh in s.ships) {
            if (sh.isFighter || sh.isModule || sh.owner !in 0..1) continue
            val d = s.fullInputs().defenses[sh.id] ?: continue
            out[sh.id] = sh.owner to (d.hull + (d.armor?.cells?.sum() ?: 0f))
        }
        return out
    }

    /** The scale for the next forecast at [s]; first matures the forecasts [horizon] s old against [s]. */
    fun before(s: Snapshot, horizon: Float): FloatArray? {
        val now = state(s)
        val due = pending.filter { s.time >= it.time + horizon - 0.5f }
        for (p in due) {
            // per ship (2026-11-24: a whole side's sum per snapshot swung |ln real/sim| 1.4-2.0): each ship that lost or
            // was forecast to lose at least v4CalMinLoss is a sample; the side's scale moves by their mean log ratio
            val logs = Array(2) { ArrayList<Double>() }
            for ((id, v) in p.state) {
                val n = now[id] ?: continue
                val r = v.second - n.second; val f = p.simLost[id] ?: 0f
                if (!r.isFinite() || !f.isFinite()) continue
                // a ship can show more points later than before (armor or hull restored): no negative loss
                val real = max(0f, r); val sim = max(0f, f)
                if (sim < V4Tuning.v4CalMinLoss && real < V4Tuning.v4CalMinLoss) continue
                samples += floatArrayOf(p.time, v.first.toFloat(), real, sim, p.scale[v.first])
                logs[v.first] += ln((real + 1.0) / (sim + 1.0))
            }
            for (side in 0..1) {
                if (logs[side].isEmpty()) continue
                val l = (1 - V4Tuning.v4CalRate) * ln(scale[side].toDouble()) + V4Tuning.v4CalRate * logs[side].average()
                if (l.isFinite()) scale[side] = exp(l).toFloat().coerceIn(V4Tuning.v4CalMin, V4Tuning.v4CalMax)
            }
        }
        pending.removeAll(due.toSet())
        return if (scale[0] == 1f && scale[1] == 1f) null else scale.copyOf()
    }

    /** Records [d]'s forecast (its first planning draw's losses: the same sims the search ran, already scaled). */
    fun after(s: Snapshot, d: Decision) {
        val lost = HashMap<String, Float>()
        val k = max(1, d.finalDraws.size)
        for (dr in d.finalDraws) for ((id, v) in dr.lost) lost[id] = (lost[id] ?: 0f) + v / k
        // the sims ran scaled: what the unscaled sim would have said is the scaled one over the scale
        val sc = d.options.takenScale?.copyOf() ?: floatArrayOf(1f, 1f)
        val st = state(s)
        pending += Pending(s.time, st, lost.filterKeys { it in st }.mapValues { (id, v) -> v / sc[st[id]!!.first] }, sc)
    }
}
