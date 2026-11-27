package org.starficz.combataitweaks.sim

// The draft-3 search's executor-independent pieces (tools/oracle, brief B): focus assignment (start times, the
// clear-winners greedy, the HP cap, kill times, candidates), fights (cluster rule plus assigned-target links),
// movement order and vetoes, the paired race and the aggressive-first line search, the release pass's order and test,
// the danger probes' schedule and vetoes, the missile schedule, debt, time on target and fire rule, and the logs.

import kotlin.math.abs
import org.starficz.combataitweaks.oracle.Assign
import org.starficz.combataitweaks.oracle.AssignInput
import org.starficz.combataitweaks.oracle.CpuSplit
import org.starficz.combataitweaks.oracle.DecisionLog
import org.starficz.combataitweaks.oracle.Dir
import org.starficz.combataitweaks.oracle.Fight
import org.starficz.combataitweaks.oracle.FightPlan
import org.starficz.combataitweaks.oracle.FightSetup
import org.starficz.combataitweaks.oracle.PassSearch
import org.starficz.combataitweaks.oracle.SimOut
import org.starficz.combataitweaks.plan.FireStance
import org.starficz.combataitweaks.oracle.Fights
import org.starficz.combataitweaks.oracle.LineLog
import org.starficz.combataitweaks.oracle.LineSearch
import org.starficz.combataitweaks.oracle.MissileLedger
import org.starficz.combataitweaks.oracle.MissileMath
import org.starficz.combataitweaks.oracle.MissileWeapon
import org.starficz.combataitweaks.oracle.Moves
import org.starficz.combataitweaks.oracle.ObstacleView
import org.starficz.combataitweaks.oracle.Paired
import org.starficz.combataitweaks.oracle.PairedRace
import org.starficz.combataitweaks.oracle.Probes
import org.starficz.combataitweaks.oracle.RaceEnd
import org.starficz.combataitweaks.oracle.Release
import org.starficz.combataitweaks.oracle.ReleaseLog
import org.starficz.combataitweaks.oracle.SalvoCall
import org.starficz.combataitweaks.oracle.SalvoLog
import org.starficz.combataitweaks.oracle.SalvoRule
import org.starficz.combataitweaks.oracle.SearchConfig
import org.starficz.combataitweaks.oracle.SearchView
import org.starficz.combataitweaks.oracle.ShipView
import org.starficz.combataitweaks.oracle.Stop
import org.starficz.combataitweaks.oracle.Veto

private fun sv(agent: Int, owner: Int, x: Float, y: Float, facing: Float = 0f, ctl: Boolean = owner == 0, vx: Float = 0f, vy: Float = 0f,
               radius: Float = 50f, speed: Float = 100f, turn: Float = 30f, reach: Float = 500f, dps: Float = 100f, hp: Float = 5000f,
               best: Float = 0f, target: Int = -1, accel: Float = 100f) =
    ShipView(agent, "s$agent", owner, ctl, true, x, y, vx, vy, facing, radius, speed, turn, accel, accel, 0.6f, reach, dps, hp, best, target)

private fun assignTests() {
    val a = sv(0, 0, 0f, 0f)
    check(abs(Assign.startTime(a, sv(1, 1, 1100f, 0f)) - 5.0) < 1e-6, "search assign: start = (gap - reach) / top speed")
    check(abs(Assign.startTime(a, sv(1, 1, 0f, 1100f)) - 8.0) < 1e-4, "search assign: start adds the turn to the best-dps angle / turn rate")
    check(abs(Assign.startTime(sv(0, 0, 0f, 0f, best = 90f), sv(1, 1, 0f, 1100f)) - 5.0) < 1e-4, "search assign: the best-dps offset counted in the turn")
    check(Assign.startTime(a, sv(1, 1, 300f, 0f)) == 0.0, "search assign: inside reach, no closing time")

    // clear winners first: ship 0's gap 900 placed before ship 1's 200; each to its best
    val i1 = AssignInput(doubleArrayOf(100.0, 100.0), doubleArrayOf(5000.0, 5000.0), arrayOf(doubleArrayOf(0.0, 9.0), doubleArrayOf(2.0, 0.0)))
    val g1 = Assign.greedy(i1, 10.0)
    check(g1.target.toList() == listOf(0, 1) && g1.steps[0].ship == 0 && abs(g1.steps[0].gap - 900.0) < 1e-9 && g1.steps[1].ship == 1,
        "search assign: the largest gap first, each ship to its best enemy") { g1.steps.map { "${it.ship}>${it.enemy} ${it.gap}" }.toString() }
    // the cap: e0's HP is used up by ship 0, so ship 1 (better on e0 uncapped) goes to e1
    val i2 = AssignInput(doubleArrayOf(100.0, 100.0), doubleArrayOf(1000.0, 5000.0), arrayOf(doubleArrayOf(0.0, 9.0), doubleArrayOf(0.0, 5.0)))
    val g2 = Assign.greedy(i2, 10.0)
    check(g2.target.toList() == listOf(0, 1), "search assign: value capped by the HP still left after the ships already assigned") {
        g2.target.toList().toString() }
    // every ship gets a target, all on the only enemy
    val i3 = AssignInput(doubleArrayOf(50.0, 60.0, 70.0), doubleArrayOf(100.0), arrayOf(doubleArrayOf(0.0), doubleArrayOf(0.0), doubleArrayOf(20.0)))
    check(Assign.greedy(i3, 10.0).target.all { it == 0 }, "search assign: every ship always gets a target (out of the horizon too)")
    // restricted greedy
    val r = Assign.greedy(i1, 10.0, booleanArrayOf(false, true), "x")
    check(r.target.all { it == 1 } && r.label == "x", "search assign: the restricted greedy only uses the allowed enemies")

    // kill time: ship 0 alone for 5 s (500), then both at 200/s for the 1000 left -> 10 s
    val k = AssignInput(doubleArrayOf(100.0, 100.0), doubleArrayOf(1500.0), arrayOf(doubleArrayOf(0.0), doubleArrayOf(5.0)))
    check(abs(Assign.killTime(k, 0) - 10.0) < 1e-9, "search assign: fleet kill time with staggered starts") { "${Assign.killTime(k, 0)}" }
    val k2 = AssignInput(doubleArrayOf(100.0, 100.0), doubleArrayOf(300.0), arrayOf(doubleArrayOf(0.0), doubleArrayOf(5.0)))
    check(abs(Assign.killTime(k2, 0) - 3.0) < 1e-9, "search assign: a kill before the second ship starts")
    check(Assign.killTime(AssignInput(doubleArrayOf(0.0), doubleArrayOf(10.0), arrayOf(doubleArrayOf(0.0))), 0).isInfinite(),
        "search assign: no dps, no kill")

    // candidates: greedy spreads; fast1 piles everything on the quickest kill (e1); fast2 = greedy here (deduped)
    val c = AssignInput(doubleArrayOf(100.0, 100.0), doubleArrayOf(3000.0, 500.0), arrayOf(doubleArrayOf(0.0, 1.0), doubleArrayOf(0.0, 1.0)))
    val cs = Assign.candidates(c, 10.0, 8, intArrayOf(1, 2, 3))
    check(cs.map { it.label } == listOf("greedy", "fast1") && cs[1].target.all { it == 1 },
        "search assign: candidates are the greedy and the distinct restricted greedies") { cs.map { it.label + it.target.toList() }.toString() }
    check(Assign.candidates(c, 10.0, 1, intArrayOf(1, 2, 3)).size == 1, "search assign: at most K candidates")
    check(cs[0].target.toList() == listOf(0, 0) && abs(Assign.slowestKill(c, cs[0]) - 15.0) < 1e-9,
        "search assign: slowest kill of an assignment over its assigned ships")
}

private fun fightTests() {
    val ships = listOf(sv(0, 0, 0f, 0f), sv(1, 0, 0f, 300f), sv(2, 0, 20000f, 0f),
        sv(3, 1, 800f, 0f), sv(4, 1, 20800f, 0f))
    val v = SearchView(0f, ships)
    val f = Fights.of(v, 2f)
    check(f.size == 2 && f[0].ships.toList() == listOf(0, 1) && f[0].enemies.toList() == listOf(3) && f[1].ships.toList() == listOf(2),
        "search fights: v4's cluster rule (a shared enemy in reach)") { f.map { it.ships.toList() to it.enemies.toList() }.toString() }
    val fl = Fights.of(v, 2f, mapOf(2 to listOf(3)))
    check(fl.size == 1 && fl[0].ships.toList() == listOf(0, 1, 2) && fl[0].enemies.toList() == listOf(3, 4),
        "search fights: a ship's assigned target links it into that target's fight") { fl.map { it.ships.toList() to it.enemies.toList() }.toString() }
}

private fun moveTests() {
    val a = sv(0, 0, 0f, 0f)
    val t = sv(9, 1, 1000f, 0f)
    val o = Moves.closingOrder(a, t)
    check(o.toList().take(5) == listOf(Dir.F, Dir.FL, Dir.FR, Dir.L, Dir.R), "search moves: closing order straight at it, forward diagonals, sideways") {
        o.map { Dir.NAMES[it] }.toString() }
    check(Moves.attackOrder(a, t, 5).size == 5, "search moves: an attacking ship has the 5 most closing directions")
    // target 22.5 deg off the nose: the 5th most closing direction opens the range, so only 4 (cos >= 0, decision M1)
    val t22 = sv(9, 1, 1000f * kotlin.math.cos(Math.toRadians(22.5)).toFloat(), 1000f * kotlin.math.sin(Math.toRadians(22.5)).toFloat())
    check(Moves.attackOrder(a, t22, 5).toSet() == setOf(Dir.F, Dir.FL, Dir.FR, Dir.L), "search moves: only closing or sideways directions attack") {
        Moves.attackOrder(a, t22, 5).map { Dir.NAMES[it] }.toString() }
    // a true 45-degree diagonal (the executor's PWM)
    val pd = Moves.path(sv(0, 0, 0f, 0f, speed = 1000f), Dir.FL, 1f, 0.25f)
    check(abs(pd[0].last() - pd[1].last()) < 1e-3 && pd[0].last() > 0f, "search moves: diagonals fly at true 45 degrees") { "${pd[0].last()} ${pd[1].last()}" }
    // padding: a ship whose surface is 120 su ahead clears without the pad and is vetoed with 50 su
    val vp = SearchView(0f, listOf(sv(0, 0, 0f, 0f, accel = 0f), sv(1, 0, 220f, 0f, ctl = false)))
    check(Moves.veto(vp, vp.ship(0), Dir.F, 1.5f, 0.25f, 0f) { -1 } == Veto.NONE && Moves.veto(vp, vp.ship(0), Dir.F, 1.5f, 0.25f, 50f) { -1 } == Veto.NONE,
        "search moves: a stationary ship 120 su clear is not vetoed")
    val vp2 = SearchView(0f, listOf(sv(0, 0, 0f, 0f, accel = 0f), sv(1, 0, 140f, 0f, ctl = false)))
    check(Moves.veto(vp2, vp2.ship(0), Dir.F, 1.5f, 0.25f, 0f) { -1 } == Veto.NONE && Moves.veto(vp2, vp2.ship(0), Dir.F, 1.5f, 0.25f, 50f) { -1 } == Veto.SHIP,
        "search moves: the 50 su padding")
    // a target off the nose at the best-dps angle: the order turns with the bearing
    val o2 = Moves.closingOrder(sv(0, 0, 0f, 0f, facing = -90f), t)
    check(o2[0] == Dir.L, "search moves: the order is relative to the facing") { o2.map { Dir.NAMES[it] }.toString() }
    // released: back-off toward the nearest enemy outside the fight (behind-left), else away from the threat
    val out = sv(8, 1, -1000f, 1000f)
    val v = SearchView(0f, listOf(a, t, out))
    val rel = Moves.releasedOrder(v, a, t, 5, Fight(intArrayOf(0), intArrayOf(9)))
    check(rel.size == 8 && rel[5] == Dir.BL, "search moves: a released ship's back-off toward the nearest enemy outside its fight") {
        rel.map { Dir.NAMES[it] }.toString() }
    val v2 = SearchView(0f, listOf(a, t))
    val rel2 = Moves.releasedOrder(v2, a, t, 5, Fight(intArrayOf(0), intArrayOf(9)))
    check(rel2[5] == Dir.B, "search moves: with none outside, back-off away from the dps-weighted threat") { rel2.map { Dir.NAMES[it] }.toString() }

    // path: speed held to the top speed
    val p = Moves.path(sv(0, 0, 0f, 0f, vx = 100f), Dir.F, 2f, 0.25f)
    check(abs(p[0].last() - 200f) < 1e-3, "search moves: the path's speed capped at the top speed") { "${p[0].last()}" }

    // collision veto with a ship ahead
    val vc = SearchView(0f, listOf(sv(0, 0, 0f, 0f, vx = 50f), sv(1, 0, 180f, 0f, ctl = false)))
    val me = vc.ship(0)
    check(Moves.veto(vc, me, Dir.F, 1.5f, 0.25f, 50f) { -1 } == Veto.SHIP && Moves.veto(vc, me, Dir.B, 1.5f, 0.25f, 50f) { -1 } == Veto.NONE,
        "search moves: a direction into a ship vetoed, away allowed")
    val vo = SearchView(0f, listOf(sv(0, 0, 0f, 0f, vx = 50f)), listOf(ObstacleView(180f, 0f, 0f, 0f, 60f)))
    check(Moves.veto(vo, vo.ship(0), Dir.F, 1.5f, 0.25f, 50f) { -1 } == Veto.OBSTACLE, "search moves: a direction into an obstacle vetoed")
    // an ally's line of fire (ally below aiming up through x = 0); the ship to the left moving right
    val vf = SearchView(0f, listOf(sv(0, 0, -200f, 0f, vx = 100f, speed = 200f), sv(1, 0, 0f, -500f, ctl = false, reach = 800f, target = 2),
        sv(2, 1, 0f, 500f)))
    val tg = { s: ShipView -> s.target }
    check(Moves.veto(vf, vf.ship(0), Dir.F, 1.5f, 0.25f, 50f, tg) == Veto.FIRE_LINE, "search moves: entering an ally's line of fire vetoed")
    check(Moves.veto(vf, vf.ship(0), Dir.B, 1.5f, 0.25f, 50f, tg) == Veto.NONE, "search moves: staying out of it allowed")
    val vfFar = SearchView(0f, listOf(sv(0, 0, -200f, 0f, vx = 100f, speed = 200f), sv(1, 0, 0f, -500f, ctl = false, reach = 100f, target = 2),
        sv(2, 1, 0f, 500f)))
    check(Moves.veto(vfFar, vfFar.ship(0), Dir.F, 1.5f, 0.25f, 50f, tg) == Veto.NONE, "search moves: the line only within the ally's weapon reach")
    val al = Moves.allowed(vc, me, intArrayOf(Dir.F, Dir.B), 1.5f, 0.25f, 50f, { -1 })
    check(al.allowed.toList() == listOf(Dir.B) && !al.allVetoed && al.vetoes[Dir.F] == Veto.SHIP, "search moves: allowed directions in order with vetoes")
}

private fun raceTests() {
    val c = SearchConfig()
    fun race(delta: Double, noise: Double, salts: Int): Pair<RaceEnd, Int> {
        val r = PairedRace(c)
        for (s in 0 until salts) {
            val base = 1000.0 * (s % 7)
            r.addIncumbent(s, base)
            r.addChallenger(s, base + delta + noise * ((s * 37 % 11) - 5) / 5.0)
            val v = r.verdict()
            if (v != RaceEnd.RUNNING) return v to s + 1
        }
        return r.verdict(budgetLeft = false) to salts
    }
    val w = race(10.0, 1.0, 40)
    check(w.first == RaceEnd.WON && w.second == 8, "search race: a clear win replaces at 8 shared salts") { "$w" }
    check(race(-10.0, 1.0, 40).first == RaceEnd.LOST, "search race: a clear loss stops early")
    check(race(0.0, 5.0, 40).first == RaceEnd.TIE, "search race: undecided at max salts, the incumbent stays")
    check(race(1.0, 5.0, 10).first == RaceEnd.BUDGET, "search race: budget out with the winner uncertain")
    check(race(2.0, 1.0, 40).first == RaceEnd.WON && race(0.1, 1.0, 40).first != RaceEnd.WON, "search race: only more than 3 SE replaces")

    // the rule's false-accept rate on a null difference (Gaussian noise, checked after every salt from 8 to 32): printed
    val rng = java.util.Random(7)
    var falseWins = 0
    val nNull = 4000
    repeat(nNull) {
        val r = PairedRace(c)
        var s = 0
        while (r.verdict() == RaceEnd.RUNNING) { r.addIncumbent(s, rng.nextGaussian()); r.addChallenger(s, rng.nextGaussian()); s++ }
        if (r.verdict() == RaceEnd.WON) falseWins++
    }
    println("  search race: null false-accept rate %.4f (%d of %d races, replace at 3 SE on >= 8 salts, looks every salt to 32)".format(
        falseWins.toDouble() / nNull, falseWins, nNull))
    check(falseWins < nNull / 10, "search race: null false accepts rare")

    // the line search: aggressive first, earliest node first, each rank against the current incumbent
    val ls = LineSearch(2, intArrayOf(3, 2))
    check(ls.incumbent.toList() == listOf(0, 0), "search line: the first line is the most aggressive at every node")
    val c1 = ls.next()!!
    check(c1.toList() == listOf(1, 0) && ls.trying() == (0 to 1), "search line: backtracking starts at the earliest node")
    ls.resolve(c1, RaceEnd.LOST, Paired(-5.0, 1.0, 8), 16)
    val c2 = ls.next()!!
    check(c2.toList() == listOf(2, 0), "search line: the next rank at the same node")
    ls.resolve(c2, RaceEnd.WON, Paired(5.0, 1.0, 8), 16)
    check(ls.incumbent.toList() == listOf(2, 0), "search line: a winner replaces the incumbent")
    val c3 = ls.next()!!
    check(c3.toList() == listOf(2, 1), "search line: then the next node, under the new incumbent")
    ls.resolve(c3, RaceEnd.TIE, Paired(0.0, 1.0, 32), 64)
    check(ls.next() == null && ls.done && ls.races.size == 3 && ls.incumbent.toList() == listOf(2, 0),
        "search line: done after every rank of every node; a tie keeps the incumbent")
    // from a later incumbent: every other rank (rank 0 first), the challenger keeping the incumbent's later ranks (L2)
    val ls2 = LineSearch(3, intArrayOf(3, 2, 2), start = intArrayOf(1, 1, 0))
    val d1 = ls2.next()!!
    check(d1.toList() == listOf(0, 1, 0), "search line: a sweep from the incumbent tries rank 0 first, keeping its later ranks") { d1.toList().toString() }
    ls2.resolve(d1, RaceEnd.LOST, Paired(-1.0, 0.1, 8), 8)
    check(ls2.next()!!.toList() == listOf(2, 1, 0), "search line: the incumbent's own rank skipped")
    val ls3 = LineSearch(2, intArrayOf(2, 2), incumbentSuffix = false, start = intArrayOf(0, 1))
    check(ls3.next()!!.toList() == listOf(1, 0), "search line: the rank-0-suffix variant")

    // release pass
    check(Release.order(doubleArrayOf(100.0, 900.0, 300.0), doubleArrayOf(1000.0, 3000.0, 600.0)).toList() == listOf(2, 1, 0),
        "search release: most endangered first (damage taken / effective HP)")
    check(Release.keep(Paired(4.0, 1.0, 8), 3.0, 8) && !Release.keep(Paired(2.9, 1.0, 8), 3.0, 8) && !Release.keep(Paired(9.0, 1.0, 7), 3.0, 8),
        "search release: kept only above 3 SE on at least 8 shared salts")
}

private fun probeTests() {
    val all = IntArray(8) { it }
    val sch = Probes.schedule(listOf(all, all, all), 9)
    check(sch.size == 9 && sch.all { s -> s.toSet().size == 3 }, "search probes: every ship a different direction in each sim")
    check((0 until 3).all { s -> sch.map { it[s] }.toSet().size == 8 }, "search probes: each ship covers its directions over the rotation")
    check(Probes.schedule(listOf(intArrayOf(2, 4)), 3).map { it[0] } == listOf(2, 4, 2), "search probes: a smaller set repeats")

    val p = Probes.ShipProbes()
    for (s in 0 until 4) {
        val base = 100.0 * s
        p.add(0, s, base + 10.0, false)
        p.add(1, s, base + 9.0 + (if (s % 2 == 0) 2.0 else -2.0), false)
        p.add(2, s, base - 100.0 + s, false)
        p.add(3, s, base + 9.5 + (if (s % 2 == 0) 1.0 else -1.0), s < 3)
    }
    val res = Probes.vetoes(p, 5.0, 0.5).associateBy { it.dir }
    check(!res[0]!!.vetoed && !res[1]!!.vetoed, "search probes: the best and a near one kept")
    check(res[2]!!.vetoed && res[2]!!.why == "value", "search probes: more than 5 SE below the best vetoed") { "${res[2]!!.gain} ${res[2]!!.se}" }
    check(res[3]!!.vetoed && res[3]!!.why == "death", "search probes: deaths in more than half the salts where the best has none vetoed")
}

private fun missileTests() {
    val w = MissileWeapon(0, 1, ammo = 10, maxAmmo = 10, regen = 0f, burst = 2, refire = 4f, salvoDamage = 500f,
        launchSpeed = 100f, maxSpeed = 300f, accel = 100f, range = 2000f)
    check(MissileMath.usable(w, 100.0) == 10.0 && MissileMath.salvos(w, 100.0) == 5.0 && MissileMath.fireTime(w, 100.0) == 20.0 &&
        abs(MissileMath.rate(w, 100.0) - 0.05) < 1e-12, "search missiles: usable ammo, salvos, fire time, schedule rate")
    val rg = MissileWeapon(0, 2, ammo = 3, maxAmmo = 3, regen = 0.1f, burst = 1, refire = 2f, salvoDamage = 200f,
        launchSpeed = 100f, maxSpeed = 100f, accel = 0f, range = 1000f)
    check(abs(MissileMath.usable(rg, 50.0) - 8.0) < 1e-4 && MissileMath.full(rg), "search missiles: regeneration in usable ammo; full regenerating")
    check(MissileMath.rest(1000.0, 100f, 600f) == 500.0 && MissileMath.rest(30.0, 100f, 600f) == 30.0, "search missiles: rest of battle capped")
    check(abs(MissileMath.flightTime(w, 1000f) - 4f) < 1e-4 && abs(MissileMath.flightTime(w, 150f) - 1f) < 1e-4, "search missiles: flight time")
    val off = MissileMath.offsets(floatArrayOf(4f, 1f, 2f))
    check(off.toList() == listOf(0f, 3f, 2f), "search missiles: time-on-target launch offsets")
    val corr = MissileMath.corrected(off, floatArrayOf(4f, 1f, 2f), floatArrayOf(4f, 2f, 2f), 0.5f)
    check(corr.toList() == listOf(0f, 2f, 2f), "search missiles: offsets corrected from the sim's flight times when arrivals spread") { corr.toList().toString() }
    check(MissileMath.corrected(off, floatArrayOf(4f, 1f, 2f), floatArrayOf(4f, 1.2f, 2f), 0.5f) === off, "search missiles: a tight salvo kept")

    val led = MissileLedger(1.0)
    led.accrue(w, 40.0, 100.0)
    check(abs(led.balance(w) - 2.0) < 1e-9 && abs(led.banked(w) - 2.0) < 1e-9, "search missiles: salvos behind schedule banked")
    led.fired(w, 3)
    check(abs(led.debt(w) - 1.0) < 1e-9 && !led.mayFire(w), "search missiles: one salvo of debt is the limit")
    check(led.banked(rg) == 1.0, "search missiles: a full regenerating weapon counts as banked")
    val (fw, fo) = SalvoRule.salvo(listOf(rg, MissileWeapon(1, 0, 4, 4, 0f, 1, 3f, 300f, 100f, 300f, 100f, 3000f)), { 1500f }, led)
    check(fw.size == 1 && fw[0].ship == 1 && fo.size == 1, "search missiles: only weapons in reach and within debt fire")
    val (bs, bd, fd) = SalvoRule.bank(listOf(w, rg), led)
    check(bs == 1 && bd == 200.0 && fd == 700.0, "search missiles: bank counts") { "$bs $bd $fd" }

    val hist = listOf(1.0, 1.1, 0.9, 1.0, 1.05, 0.95, 1.0, 1.0, 1.1, 0.9)
    check(SalvoRule.call(5.0, hist, 10, 2.0, 0, 3, 0.0, 1.0, 1.0 / 3) == SalvoCall.SPIKE, "search missiles: a spike fires")
    check(SalvoRule.call(0.5, hist, 10, 2.0, 3, 3, 0.0, 1.0, 1.0 / 3) == SalvoCall.BANK, "search missiles: banked ships pile up, positive gain fires")
    check(SalvoRule.call(0.5, hist, 10, 2.0, 1, 3, 400.0, 1000.0, 1.0 / 3) == SalvoCall.BANK, "search missiles: a third of the fleet's missile damage banked")
    check(SalvoRule.call(-0.5, hist, 10, 2.0, 3, 3, 0.0, 1.0, 1.0 / 3) == SalvoCall.NO, "search missiles: no fire on a negative gain")
    check(SalvoRule.call(1.0, hist, 10, 2.0, 0, 3, 0.0, 1.0, 1.0 / 3) == SalvoCall.NO, "search missiles: an ordinary gain without a bank holds")
    val js = SalvoLog(5f, 0, "e1", listOf(SalvoLog.SalvoShip("s0", 1, 0.0, 1.0, 0.5f)), 0.1, 0.02, 8, 0.01, 0.03, SalvoCall.SPIKE, true).json()
    check(js.startsWith("{\"k\":\"salvo\"") && js.contains("\"call\":\"spike\"") && js.count { it == '{' } == js.count { it == '}' },
        "search missiles: the salvo log line") { js }
}

private fun passTests() {
    // a known value function: a big salt effect (paired away), a small per-sim wobble, and
    //   fight 0: assignment 1 +0.5; ship a's node-0 rank 1 +0.3 only under assignment 1 (a later choice changes what an
    //   earlier one is worth); ship b released with node-0 rank 4 +0.4; ship a's node-0 fire ALL +0.2;
    //   fight 1 (ship c): its assignment 1 +0.6.
    val cfg = SearchConfig(raceMaxSalts = 12)
    val nodes = cfg.nodes.size
    fun opts(fireAlts: Boolean) = Array(nodes) { arrayOf(if (fireAlts) intArrayOf(1, 0, 2) else intArrayOf(1), intArrayOf(0), intArrayOf(0), intArrayOf(1)) }
    val f0 = FightSetup(0, listOf("a", "b"), intArrayOf(0, 1), 2, listOf("greedy", "fast1"), intArrayOf(3, 3), intArrayOf(5, 5),
        arrayOf(opts(true), opts(false)))
    val f1 = FightSetup(1, listOf("c"), intArrayOf(2), 1, listOf("greedy", "fast1"), intArrayOf(2), intArrayOf(2), arrayOf(opts(false)))
    var calls = 0
    fun mix(x0: Long): Long { var x = x0 + -0x61c8864680b583ebL; x = (x xor (x ushr 30)) * -0x40a7b892e31b1a47L
        x = (x xor (x ushr 27)) * -0x6b2fb644ecceee15L; return x xor (x ushr 31) }
    fun wobble(salt: Int, key: String): Double = (mix(key.hashCode() * 1_000_003L + salt) ushr 11) * (1.0 / (1L shl 53)) * 0.1 - 0.05
    fun v0(p: FightPlan): Double {
        val a = p.ships[0]; val b = p.ships[1]
        var v = 0.0
        if (p.assign == 1) v += 0.5
        if (p.assign == 1 && a.ranks[0] == 1) v += 0.3
        if (b.released && b.ranks[0] == 4) v += 0.4
        if (a.fire[0] == FireStance.ALL) v += 0.2
        return v
    }
    fun key(p: FightPlan) = p.assign.toString() + p.ships.joinToString("|") { s -> s.ranks.joinToString("") + s.released + s.fire.joinToString("") { it.name } }
    val sampler = { salt: Int, ps: Array<FightPlan> ->
        calls++
        val base = 10.0 * (salt % 5)
        SimOut(doubleArrayOf(base + v0(ps[0]) + wobble(salt, key(ps[0])), base + (if (ps[1].assign == 1) 0.6 else 0.0) + wobble(salt, key(ps[1]))),
            0.0, doubleArrayOf(100.0, 100.0, 100.0), doubleArrayOf(10.0, 50.0, 5.0), BooleanArray(3))
    }
    val ps = PassSearch(cfg, listOf(f0, f1), 200_000, sampler)
    val procs = ps.run(100, listOf(doubleArrayOf(0.1, 0.5), doubleArrayOf(0.05)))
    val p0 = procs[0]; val p1 = procs[1]
    val pl = p0.plan
    check(pl.assign == 1 && p1.plan.assign == 1, "search passes: the better assignment accepted in each fight (fights share sims)") {
        "${pl.assign} ${p1.plan.assign}" }
    check(pl.ships[0].ranks[0] == 1 && !pl.ships[0].released, "search passes: a line change that only pays under the new assignment found") {
        pl.ships[0].ranks.toList().toString() + " " + p0.passes.map { it.changes } }
    check(pl.ships[1].released && pl.ships[1].ranks[0] == 4, "search passes: a release kept when it beats attacking by 3 SE") {
        "${pl.ships[1].released} ${pl.ships[1].ranks.toList()} ${p0.releases.map { it.ship + " " + it.end + " " + it.gain }}" }
    // (only node 0's fire is checked: under the race rule a null item is accepted now and then, see the printed rate)
    check(pl.ships[0].fire[0] == FireStance.ALL, "search passes: a channel change raced against the full incumbent") { pl.ships[0].fire.toList().toString() }
    check(p0.stop == "converged" && p0.passes.last().changes.isEmpty() && p0.passes.size >= 2,
        "search passes: repeated until a full pass changes nothing") { "${p0.stop} ${p0.passes.map { it.changes }}" }
    check(p0.passes[0].changes.first() == "assign fast1" && p0.passes[1].dirty.contains("line a") && !p0.passes[1].dirty.contains("release a"),
        "search passes: the dirty items logged per pass; each release tested once") { p0.passes.map { it.dirty }.toString() }
    check(p0.releases.map { it.ship } == listOf("b", "a"), "search passes: most endangered first") { p0.releases.map { it.ship }.toString() }
    check(p0.stops.isNotEmpty() && p0.stops.all { it.end != RaceEnd.BUDGET && it.end != RaceEnd.RUNNING } && ps.sims == calls,
        "search passes: every race's stop logged; sims counted") { "${ps.sims} $calls" }
    check(p0.value().n > 0, "search passes: the incumbent's value logged")
    // the budget: stops mid-pass, the incumbent kept as it stands
    val small = PassSearch(cfg, listOf(f0, f1), 60, sampler).run(100, null)
    check(small.all { it.stop == "budget" } && small[0].stops.any { it.end == RaceEnd.BUDGET }, "search passes: the budget out mid-race logged as such") {
        small.map { it.stop }.toString() }
    val races = p0.stops.size; val wins = p0.stops.count { it.end == RaceEnd.WON }
    println("  search passes: ${ps.sims} sims, fight 0: $races race arms, $wins won (4 real effects); passes ${p0.passes.map { it.changes }}")
}

private fun logTests() {
    val inp = AssignInput(doubleArrayOf(100.0), doubleArrayOf(500.0), arrayOf(doubleArrayOf(0.0)))
    val a = Assign.greedy(inp, 10.0)
    val d = DecisionLog(3f, 0, listOf("s0"), listOf("e1"), SearchConfig().describe(), listOf(a to (listOf("s0") to listOf("e1"))), "greedy",
        listOf(ReleaseLog("s0", 0.3, RaceEnd.LOST, -0.01, 0.002, 8, false)),
        listOf(LineLog("s0", false, intArrayOf(0, 0, 1, 0, 0), intArrayOf(0, 1, 7, 2, 6), intArrayOf(0, 1, 7), mapOf(2 to Veto.SHIP, 6 to Veto.FIRE_LINE),
            emptyList())), emptyList(), emptyList(), Paired(0.05, 0.01, 16), 2000, CpuSplit(1, 2, 3, 4),
        listOf(Stop("line s0 n0 r1", RaceEnd.BUDGET, 0.004, 0.003, 12, "fight3v2")))
    val js = d.json()
    check(js.startsWith("{\"k\":\"dec\"") && js.contains("\"tg\":{\"s0\":\"e1\"}") && js.contains("\"veto\":{\"L\":\"ship\",\"R\":\"fire\"}") &&
        js.contains("\"budget\"") && js.count { it == '{' } == js.count { it == '}' } && js.count { it == '[' } == js.count { it == ']' },
        "search log: the decision line") { js }
}

internal fun searchTests() {
    assignTests()
    fightTests()
    moveTests()
    raceTests()
    passTests()
    probeTests()
    missileTests()
    logTests()
}
