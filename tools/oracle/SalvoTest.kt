package org.starficz.combataitweaks.oracle

// Offline only. The salvo test (docs/oracle-design.md §4.3b; decisions C7, S1-S5): at the decision on each
// [SearchConfig.salvoEvery] s boundary, after the passes converge, against the final plan:
// - the battle's books accrue the schedule since the last test (from the battle's start, S1);
// - the targets: the [SearchConfig.salvoTargets] focus targets with the most assigned gun dps (S4);
// - per target: every CAT ship's missile weapons that reach it and may fire within the debt limit, launches offset so
//   all arrive together (host time), checked once in the sim and corrected from its measured flight times when they
//   spread more than [SearchConfig.totSpread] s (S5);
// - the gain: the fleet's Lanchester value with and without the salvo, paired over [SearchConfig.salvoSalts] salts
//   (the "without" sims shared by every target);
// - the call on the test's best gain (S2: one history entry per test, fleet-wide): a spike, or banked missiles piling
//   up and a positive gain; firing adds the launches to the root's actions and books them;
// - every tested target logged ([SalvoLog]), fired or not.

import kotlin.math.hypot
import org.starficz.combataitweaks.plan.MissileLaunch

internal class SalvoTest(private val cfg: SearchConfig, private val drive: SearchDrive, private val books: Books) {
    /** The battle's missile books: the schedule ledger, the gains' history, the last accrual (battle seconds). */
    class Books(debtLimit: Double) {
        val ledger = MissileLedger(debtLimit)
        val history = ArrayList<Double>()
        var lastAccrue = 0f
    }

    private class Tested(val target: Int, val fight: Int, val weapons: List<MissileWeapon>, val launches: List<MissileLaunch>,
                         val offsets: FloatArray, val spread: Float, val gain: Paired)

    /** Runs the test on [plans] at host time [t0] ([elapsed] battle seconds); a fired salvo's launches into [out]; log lines into [logs]; the sims spent. */
    fun run(saltBase: Int, plans: Array<FightPlan>, t0: Float, elapsed: Float, out: MutableMap<Int, MutableList<MissileLaunch>>,
            logs: MutableList<String>): Int {
        val run0 = drive.rootRun
        val agents = (0 until drive.fightCount).flatMap { drive.fightAgents(it).toList() }
        val act = actOf()
        val weapons = agents.flatMap { ag -> act.missiles(run0, run0.sim.agents[ag]) }
        val rest = MissileMath.rest(drive.slowestKill(plans), elapsed, cfg.battleCap)
        val dt = (elapsed - books.lastAccrue).toDouble()
        if (dt > 0.0) for (w in weapons) books.ledger.accrue(w, dt, rest)
        books.lastAccrue = elapsed
        if (weapons.isEmpty()) return 0
        val targets = targets(plans)
        var sims = 0
        // the "without" sims, shared by every target
        val without = drive.runAll((0 until cfg.salvoSalts).map { q -> { drive.sample(saltBase + 1 + q, plans) } })
        sims += without.size
        val tested = ArrayList<Tested>()
        for ((t, f) in targets) {
            val dist = { ag: Int -> distance(ag, t) }
            val (ws, off0) = SalvoRule.salvo(weapons, dist, books.ledger)
            if (ws.isEmpty()) continue
            val est = FloatArray(ws.size) { MissileMath.flightTime(ws[it], dist(ws[it].ship)) }
            // the sim's own flight times on one run (S5), offsets corrected when the arrivals spread too much
            val l0 = launches(ws, off0, t0, t)
            val (_, cal) = drive.sampleWithRun(saltBase, plans, byShip(ws, l0))
            sims++
            val measured = FloatArray(ws.size) { k -> act.arrivals(cal, l0[k]).filter { it.isFinite() }.let { if (it.isEmpty()) Float.NaN else it.average().toFloat() } }
            val spread = MissileMath.spread(MissileMath.arrivals(off0, measured))
            val off = MissileMath.corrected(off0, est, measured, cfg.totSpread)
            val ls = launches(ws, off, t0, t)
            val with = drive.runAll((0 until cfg.salvoSalts).map { q -> { drive.sample(saltBase + 1 + q, plans, launches = byShip(ws, ls)) } })
            sims += with.size
            val race = PairedRace(cfg)
            for (q in 0 until cfg.salvoSalts) { race.addIncumbent(q, without[q].fleet); race.addChallenger(q, with[q].fleet) }
            tested += Tested(t, f, ws, ls, off, spread, race.gain())
        }
        if (tested.isEmpty()) return sims
        val best = tested.maxBy { it.gain.mean }
        val (base, sd) = SalvoRule.baseline(books.history, cfg.spikeWindow)
        val (bs, bd, fd) = SalvoRule.bank(weapons, books.ledger)
        val call = SalvoRule.call(best.gain.mean, books.history, cfg.spikeWindow, cfg.spikeSd, bs, cfg.bankShips, bd, fd, cfg.bankShare)
        books.history += best.gain.mean
        for (x in tested) {
            val fired = call != SalvoCall.NO && x === best
            val ships = x.weapons.mapIndexed { k, w -> SalvoLog.SalvoShip(drive.id(w.ship), w.weapon, books.ledger.debt(w), books.ledger.banked(w), x.offsets[k]) }
            logs += SalvoLog(t0, x.fight, drive.id(x.target), ships, x.gain.mean, x.gain.se, x.gain.n, base, sd, if (x === best) call else SalvoCall.NO,
                fired, x.spread).json()
        }
        if (call != SalvoCall.NO) {
            for ((ag, l) in byShip(best.weapons, best.launches)) out.getOrPut(ag) { ArrayList() } += l
            for (w in best.weapons) books.ledger.fired(w)
        }
        return sims
    }

    private fun actOf(): SearchActuator = drive.actuator

    /** The focus targets with the most assigned gun dps (S4), with their fight. */
    private fun targets(plans: Array<FightPlan>): List<Pair<Int, Int>> {
        val dps = HashMap<Int, Double>(); val fightOf = HashMap<Int, Int>()
        for (f in 0 until drive.fightCount) for ((k, ag) in drive.fightAgents(f).withIndex()) {
            val t = drive.targetOf(f, plans[f].assign, k)
            if (t < 0) continue
            dps[t] = (dps[t] ?: 0.0) + drive.gunDpsOf(ag); fightOf[t] = f
        }
        return dps.entries.sortedWith(compareBy<Map.Entry<Int, Double>>({ -it.value }, { it.key })).take(cfg.salvoTargets).map { it.key to fightOf[it.key]!! }
    }

    /** How far [ag]'s missiles fly to [t]: centre distance less the target's collision radius. */
    private fun distance(ag: Int, t: Int): Float {
        val s = drive.rootRun.sim
        val a = s.agents[ag].body; val e = s.agents[t]
        return maxOf(0f, hypot(a.x - e.body.x, a.y - e.body.y) - e.ship.collisionRadius)
    }

    private fun launches(ws: List<MissileWeapon>, off: FloatArray, t0: Float, t: Int): List<MissileLaunch> =
        ws.indices.map { MissileLaunch(ws[it].slotId, t0 + off[it], drive.id(t)) }

    private fun byShip(ws: List<MissileWeapon>, ls: List<MissileLaunch>): Map<Int, List<MissileLaunch>> {
        val m = HashMap<Int, MutableList<MissileLaunch>>()
        for (k in ws.indices) m.getOrPut(ws[k].ship) { ArrayList() } += ls[k]
        return m
    }
}
