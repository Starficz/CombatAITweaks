package org.starficz.combataitweaks.replay

import java.io.PrintWriter
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import kotlin.math.hypot
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan2.Decision
import org.starficz.combataitweaks.plan2.Intent
import org.starficz.combataitweaks.plan2.Options
import org.starficz.combataitweaks.plan2.Score
import org.starficz.combataitweaks.plan2.Stance
import org.starficz.combataitweaks.plan2.TerminalFeatures
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.SimParams
import org.starficz.combataitweaks.sim.model.Snapshot

/**
 * REPLAY_V4_BACKDIAG=<file> (with REPLAY_V4_LABEL_ONLY=1): why v4 backs off. For every CAT ship v4 published as "back
 * off", its published intents against the same with that ship pressing, under fresh salts, at the 10 s horizon and at
 * twice it (no terminal value there). Per pair: the fleet's value, the ship's own dealt / cost / death, the terminal
 * value's part, and where the backing ship ends (gap to the nearest live enemy less that enemy's weapon reach: > 0 out
 * of its reach) and the share of steps it spent inside any enemy's reach. One JSON line per ship-snapshot.
 */
class V4BackDiag(private val pool: ExecutorService?, private val out: PrintWriter, private val salts: List<Int>) {
    private class Run(val fleet: Double, val term: Double, val shipV: Double, val dealt: Double, val cost: Double,
                      val died: Boolean, val deaths: Int, val endGap: Double, val inReach: Double, val raw: Double, val dealtRaw: Double,
                      /** Every enemy's own cost (Judge.ownCost: the same weights as CAT's) less every CAT ship's: a symmetric value. */
                      val sym: Double, /** CAT's dealt less its own cost, the same pieces: the current (asymmetric) value. */ val asym: Double,
                      /** Enemies' flux levels summed at the end, enemy overloads begun, CAT's flux put on enemy shields. */
                      val eFlux: Double, val eOvl: Double, val shF: Double)

    private fun sim(opts: Options, snap: Snapshot, m: Map<String, Intent>, salt: Int, id: String, terminal: Boolean): Run {
        val r = VanillaSim(snap, VanillaSimParams(rollSalt = salt), catPolicy = opts.policy(m)).run()
        val tm = opts.terminal
        val own = snap.ships.firstOrNull { it.id in snap.cat }?.owner ?: 0
        val term = if (tm == null || !terminal) 0.0 else tm.value(TerminalFeatures.vector(TerminalFeatures.ships(snap, r), own))
        val sd = opts.ships.keys.associateWith { Score.ship(it, r) }
        val me = r[id]
        val tl = me?.timeline
        val byId = snap.ships.associateBy { it.id }
        val enemies = opts.ships[id]?.enemies.orEmpty().mapNotNull { byId[it] }
        val self = byId[id]
        var endGap = Double.NaN; var inside = 0; var steps = 0
        if (tl != null && self != null && tl.steps > 0) {
            for (i in 0 until tl.steps) {
                steps++
                if (enemies.any { e -> val et = r[e.id]?.timeline ?: return@any false
                        hypot(et.x[i] - tl.x[i], et.y[i] - tl.y[i]) - e.collisionRadius - self.collisionRadius <= e.weaponReach }) inside++
            }
            val last = tl.steps - 1
            endGap = enemies.filter { Judge.deathTime(it.id, r) < 0f }.minOfOrNull { e -> val et = r[e.id]?.timeline ?: return@minOfOrNull Double.MAX_VALUE
                (hypot(et.x[last] - tl.x[last], et.y[last] - tl.y[last]) - e.collisionRadius - self.collisionRadius - e.weaponReach).toDouble() } ?: Double.NaN
        }
        val ownSide = snap.ships.firstOrNull { it.id == id }?.owner ?: 0
        fun cost(x: String) = Judge.ownCost(x, r, overload = false).toDouble().let { if (it.isFinite()) it else 0.0 }
        val sym = snap.ships.filter { it.owner in 0..1 && it.owner != ownSide && !it.isFighter && !it.isModule && r[it.id]?.defense != null }.sumOf { cost(it.id) } -
            opts.ships.keys.sumOf { cost(it) }
        val foes = snap.ships.filter { it.owner in 0..1 && it.owner != ownSide && !it.isFighter && !it.isModule }.mapNotNull { r[it.id] }
        val eFlux = foes.sumOf { e -> val o = e.outcome; if (o == null || o.steps <= 0) 0.0 else (o.flux[o.steps - 1] / maxOf(1f, e.defense?.maxFlux ?: 1f)).toDouble() }
        val eOvl = foes.count { e -> val o = e.outcome; val d = e.defense; o != null && d != null && d.overloadLeft <= 0f && o.overloadStart > 0f }.toDouble()
        val shF = opts.ships.keys.sumOf { (r[it]?.shieldFluxDealt ?: 0f).toDouble() }
        val asym = opts.ships.keys.sumOf { Judge.dealtAtEnd(it, r).toDouble() - cost(it) }
        return Run(sd.values.sumOf { it.value.toDouble() } + term, term, (sd[id]?.value ?: 0f).toDouble(),
            Judge.dealtAtEnd(id, r).toDouble(), Judge.ownCost(id, r).toDouble().let { if (it.isFinite()) it else 0.0 },
            sd[id]?.died == true, sd.values.count { it.died }, endGap, if (steps > 0) inside.toDouble() / steps else 0.0,
            me?.rawAll?.lastOrNull()?.toDouble() ?: 0.0, me?.dealtAll?.sum()?.toDouble() ?: 0.0, sym, asym, eFlux, eOvl, shF)
    }

    /**
     * The coordination check: every backing ship of one cluster pressing together (and every backing ship of the fleet),
     * against the published intents, same salts, 10 s and 20 s. One line per variant, "joint": the cluster (-1: all).
     */
    private fun joint(snap: Snapshot, long: Snapshot, opts: Options, d4: Decision, backs: List<String>) {
        val groups = backs.groupBy { opts.cluster[it] ?: -2 }.filterValues { it.size > 1 }.toMutableMap()
        if (backs.size > 1 && groups.values.none { it.size == backs.size }) groups[-1] = backs
        if (groups.isEmpty()) return
        val vs = groups.entries.sortedBy { it.key }
        val jobs = ArrayList<() -> Run>()
        for ((_, ids) in vs) {
            val press = d4.intents + ids.associateWith { opts.normalize(it, d4.intents[it]!!.copy(stance = Stance.PRESS)) }
            for ((sn, t) in listOf(snap to true, long to false)) for (m in listOf(d4.intents, press)) for (s in salts)
                jobs += { sim(opts, sn, m, s, ids[0], t) }
        }
        val p = pool
        val res = if (p == null) jobs.map { it() } else jobs.map { j -> p.submit(Callable { j() }) }.map { it.get() }
        val k = salts.size
        for ((q, e) in vs.withIndex()) {
            fun blk(i: Int) = res.subList(q * 4 * k + i * k, q * 4 * k + (i + 1) * k)
            fun d(f: (Run) -> Double, x: List<Run>, y: List<Run>) = (0 until k).sumOf { f(y[it]) - f(x[it]) } / k
            val a10 = blk(0); val p10 = blk(1); val a20 = blk(2); val p20 = blk(3)
            val fa = DoubleArray(k) { a10[it].fleet }; val fp = DoubleArray(k) { p10[it].fleet }
            out.println(("{\"t\":%.2f,\"joint\":%d,\"n\":%d,\"size\":%d,\"dFleet\":%.1f,\"verdict\":\"%s\",\"dSym\":%.1f,\"dAsym\":%.1f," +
                "\"dDeaths\":%.2f,\"dFleet20\":%.1f,\"dSym20\":%.1f,\"dAsym20\":%.1f,\"dDeaths20\":%.2f}").format(snap.time, e.key, e.value.size,
                opts.members[e.key]?.size ?: opts.ships.size, d({ it.fleet }, a10, p10), Score.accept(fa, fp).name, d({ it.sym }, a10, p10),
                d({ it.asym }, a10, p10), d({ it.deaths.toDouble() }, a10, p10), d({ it.fleet }, a20, p20), d({ it.sym }, a20, p20),
                d({ it.asym }, a20, p20), d({ it.deaths.toDouble() }, a20, p20)))
        }
    }

    /** [s] with [id] flown by the vanilla mimic (out of CAT's set). */
    private fun without(s: Snapshot, id: String) = Snapshot(s.time, s.ships, s.params, s.targetingRadius, s.ownTargetRadius, s.inputs,
        s.cat.filterTo(LinkedHashSet()) { it != id }, s.extraDefenses, s.extraPointDefense, s.settings, s.vanilla, s.mapHalfW, s.mapHalfH,
        s.obstacles, s.avoid0, s.avoid1, s.aitSettings)

    /**
     * The press stance's own quality: each backing ship flown by vanilla's AI (the mimic) instead of backing off, against
     * the published intents, 10 s and 20 s. One line per ship, "vflown": 1.
     */
    private fun vanillaFlown(snap: Snapshot, long: Snapshot, opts: Options, d4: Decision, backs: List<String>) {
        val jobs = ArrayList<() -> Run>()
        for (id in backs) for (sn in listOf(snap, long)) {
            val t = sn === snap
            for (s in salts) jobs += { sim(opts, sn, d4.intents, s, id, t) }
            val v = without(sn, id)
            for (s in salts) jobs += { sim(opts, v, d4.intents, s, id, t) }
        }
        val p = pool
        val res = if (p == null) jobs.map { it() } else jobs.map { j -> p.submit(Callable { j() }) }.map { it.get() }
        val k = salts.size
        for ((q, id) in backs.withIndex()) {
            fun blk(i: Int) = res.subList(q * 4 * k + i * k, q * 4 * k + (i + 1) * k)
            fun d(f: (Run) -> Double, x: List<Run>, y: List<Run>) = (0 until k).sumOf { f(y[it]) - f(x[it]) } / k
            fun mn(f: (Run) -> Double, x: List<Run>) = x.sumOf(f) / k
            val a10 = blk(0); val v10 = blk(1); val a20 = blk(2); val v20 = blk(3)
            out.println(("{\"t\":%.2f,\"vflown\":1,\"id\":\"%s\",\"dFleet\":%.1f,\"dSym\":%.1f,\"dShip\":%.1f,\"dDealt\":%.1f,\"dCost\":%.1f," +
                "\"dFleet20\":%.1f,\"dSym20\":%.1f,\"dDealt20\":%.1f,\"dCost20\":%.1f,\"rawA\":%.0f,\"rawV\":%.0f,\"hitA\":%.0f,\"hitV\":%.0f,\"inV\":%.2f}").format(
                snap.time, id, d({ it.fleet }, a10, v10), d({ it.sym }, a10, v10), d({ it.shipV }, a10, v10), d({ it.dealt }, a10, v10),
                d({ it.cost }, a10, v10), d({ it.fleet }, a20, v20), d({ it.sym }, a20, v20), d({ it.dealt }, a20, v20), d({ it.cost }, a20, v20),
                mn({ it.raw }, a10), mn({ it.raw }, v10), mn({ it.dealtRaw }, a10), mn({ it.dealtRaw }, v10), mn({ it.inReach }, v10)))
        }
    }

    fun run(snap: Snapshot, opts: Options, d4: Decision) {
        val backs = d4.intents.filter { it.value.stance == Stance.BACK }.keys.sorted()
        if (backs.isEmpty()) return
        val long = Snapshot(snap.time, snap.ships, SimParams(snap.params.steps * 2), snap.targetingRadius, snap.ownTargetRadius,
            snap.inputs, snap.cat, snap.extraDefenses, snap.extraPointDefense, snap.settings, snap.vanilla, snap.mapHalfW, snap.mapHalfH,
            snap.obstacles, snap.avoid0, snap.avoid1, snap.aitSettings)
        joint(snap, long, opts, d4, backs)
        vanillaFlown(snap, long, opts, d4, backs)
        val jobs = ArrayList<() -> Run>()
        for (id in backs) {
            val press = d4.intents + (id to opts.normalize(id, d4.intents[id]!!.copy(stance = Stance.PRESS)))
            for ((sn, t) in listOf(snap to true, long to false)) for (m in listOf(d4.intents, press)) for (s in salts)
                jobs += { sim(opts, sn, m, s, id, t) }
        }
        val p = pool
        val res = if (p == null) jobs.map { it() } else jobs.map { j -> p.submit(Callable { j() }) }.map { it.get() }
        val k = salts.size
        for ((q, id) in backs.withIndex()) {
            val b = q * 4 * k
            fun blk(i: Int) = res.subList(b + i * k, b + (i + 1) * k)
            val (a10, p10, a20, p20) = listOf(blk(0), blk(1), blk(2), blk(3))
            fun d(f: (Run) -> Double, x: List<Run>, y: List<Run>) = (0 until k).sumOf { f(y[it]) - f(x[it]) } / k
            fun mn(f: (Run) -> Double, x: List<Run>) = x.sumOf(f) / k
            val fleetA = DoubleArray(k) { a10[it].fleet }; val fleetP = DoubleArray(k) { p10[it].fleet }
            val def = opts.snap.fullInputs().defenses[id]
            out.println(("{\"t\":%.2f,\"id\":\"%s\",\"flux\":%.3f,\"hull\":%.3f,\"worth\":%.0f,\"dFleet\":%.1f,\"dScore\":%.1f,\"verdict\":\"%s\"," +
                "\"dTerm\":%.1f,\"dShip\":%.1f,\"dDealt\":%.1f,\"dCost\":%.1f,\"dieA\":%.2f,\"dieP\":%.2f,\"dDeaths\":%.2f," +
                "\"dFleet20\":%.1f,\"dShip20\":%.1f,\"dDealt20\":%.1f,\"dCost20\":%.1f,\"dieA20\":%.2f,\"dieP20\":%.2f," +
                "\"dSym\":%.1f,\"dSym20\":%.1f,\"dAsym\":%.1f,\"dAsym20\":%.1f,\"dEFlux\":%.3f,\"dEOvl\":%.3f,\"dShF\":%.0f,\"dEFlux20\":%.3f,\"dEOvl20\":%.3f,\"gapA\":%.0f,\"gapP\":%.0f,\"inA\":%.2f,\"inP\":%.2f,\"rawA\":%.0f,\"rawP\":%.0f,\"hitA\":%.0f,\"hitP\":%.0f}").format(
                snap.time, id, def?.let { it.flux / maxOf(1f, it.maxFlux) } ?: -1f, def?.let { it.hull / maxOf(1f, it.maxHull) } ?: -1f,
                def?.worth ?: 0f, d({ it.fleet }, a10, p10), Score.score(fleetP) - Score.score(fleetA), Score.accept(fleetA, fleetP).name,
                d({ it.term }, a10, p10), d({ it.shipV }, a10, p10), d({ it.dealt }, a10, p10), d({ it.cost }, a10, p10),
                mn({ if (it.died) 1.0 else 0.0 }, a10), mn({ if (it.died) 1.0 else 0.0 }, p10), d({ it.deaths.toDouble() }, a10, p10),
                d({ it.fleet }, a20, p20), d({ it.shipV }, a20, p20), d({ it.dealt }, a20, p20), d({ it.cost }, a20, p20),
                mn({ if (it.died) 1.0 else 0.0 }, a20), mn({ if (it.died) 1.0 else 0.0 }, p20),
                d({ it.sym }, a10, p10), d({ it.sym }, a20, p20), d({ it.asym }, a10, p10), d({ it.asym }, a20, p20), d({ it.eFlux }, a10, p10), d({ it.eOvl }, a10, p10),
                d({ it.shF }, a10, p10), d({ it.eFlux }, a20, p20), d({ it.eOvl }, a20, p20),
                mn({ it.endGap }, a10), mn({ it.endGap }, p10), mn({ it.inReach }, a10), mn({ it.inReach }, p10),
                mn({ it.raw }, a10), mn({ it.raw }, p10), mn({ it.dealtRaw }, a10), mn({ it.dealtRaw }, p10)))
        }
    }
}
