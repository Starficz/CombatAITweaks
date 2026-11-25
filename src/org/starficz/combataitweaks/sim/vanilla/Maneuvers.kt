package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.roundToInt
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.RETARGET_STEPS
import org.starficz.combataitweaks.plan.STEER_STEPS
import org.starficz.combataitweaks.plan.Steer
import org.starficz.combataitweaks.plan.SteerMode
import org.starficz.combataitweaks.plan.SteerView
import org.starficz.combataitweaks.plan.TargetRule
import org.starficz.combataitweaks.plan.TargetScene
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.VanillaSim.Cmd
import org.starficz.combataitweaks.sim.VanillaSim.Companion.CORNER_STANDOFF
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.weapons.*

// Target picking, the maneuver choice and the strafe maneuver: hold, press, back off, escape (docs/vanilla-ai/decisions.md, movement.md); CAT ships' shadow strafe.
// Part of the vanilla-mimic sim ([VanillaSim]): extension functions on it, moved out of VanillaSim.kt in v3.5
// (pure code motion; the per-ship state is [VanillaSim.Agent]). Translation of obfuscated code: see the specs.

// ---------------------------------------------------------------------------------------------- decisions

internal fun VanillaSim.decide(a: Agent, time: Float) {
    val dt = DT * a.tm()
    // 6.7 Hz decision cadence with 20 Hz physics integration: reuse last Cmd + desiredFacing for up to 2 steps
    // whenever no timed module (stats/vent/maneuver expiry) or target death requires a full decision pass.
    if (time >= DT * 0.5f && a.decideReady && a.decideSkipCount > 0 && !a.phased &&
        a.maneuverLeft > dt && time < a.nextStat && time < a.nextVentCheck &&
        DecisionLog.out == null && SimDebug.mvLog == null && SimDebug.ship == null &&
        // the learned controller's ship decides every step (its movement channel hooks the full pass's applyAndTurn)
        (shipOverride == null || overrideOf(a) == null)) {
        val tgtAlive = when (a.mv) {
            MV_ESCORT -> a.escortee >= 0 && alive(agents[a.escortee])
            MV_MOVE, MV_RETREAT -> true
            else -> { val c = tgtCode(a); c != -1 && codeAlive(c) }
        }
        if (tgtAlive) {
            a.decideSkipCount--
            a.maneuverLeft -= dt
            if (a.flux() > 0.7f) a.highT += dt else { a.highT = 0f; a.highTLimit = 4f + 6f * roll(a, time, 9) }
            a.approachT = max(0f, a.approachT - dt)
            a.backingOff = time < a.backingOffUntil
            var mask = a.cmdMask
            var df = a.decideFacing
            a.mob?.let { run ->
                if (run.noAccel) mask = mask and (16 or 32 or 64).inv()
                if (run.forward) mask = (mask and (32 or 64).inv()) or 16
                if (run.noStrafe) mask = mask and (4 or 8).inv()
                if (run.noTurn) df = a.body.facing
            }
            applyPhysicsAndTurn(a, mask, df, dt, time, a.decideRate)
            return
        }
    }
    a.decideSkipCount = if (time < DT * 0.5f) a.index % 3 else 2
    // the admiral's per-ship retreat on its ~1 s tick (the statistics' cadence)
    if (time >= a.nextStat) admiralRetreat(a, time)
    sampleStats(a, time)
    stalledBackOff(a, time)
    if (time < 1e-3f) resumeAvoidance(a)
    collisionCheck(a, time)
    updateThreat(a, time)
    // the vent module (decisions.md §5.1): high-flux timer every step, the checks every 0.5-1 s
    if (a.flux() > 0.7f) a.highT += dt else { a.highT = 0f; a.highTLimit = 4f + 6f * roll(a, time, 9) }
    if (time >= a.nextVentCheck) {
        a.nextVentCheck = time + 0.75f
        ventModule(a, time)
        DecisionLog.out?.let { decisionEvent(a, time, "vent") }
    }
    // the maneuver: a new pick when it ends (decisions.md §1)
    a.maneuverLeft -= dt
    val tgtGone = when (a.mv) {
        MV_ESCORT -> !alive(agents[a.escortee])
        MV_MOVE, MV_RETREAT -> false
        else -> { val c = tgtCode(a); c == -1 || !codeAlive(c) }
    }
    if (a.aiTarget == -9) a.aiTarget = tgtCode(a)
    if (a.pursuing && !a.inPursuit && time >= a.pursuingUntil) a.pursuing = false
    if (a.maneuverLeft <= 0f || tgtGone) {
        a.orderNoTarget = false
        pickManeuver(a, time)
        a.aiTarget = if (a.orderNoTarget) -1 else tgtCode(a)
        // (BasicShipAI.target stays the pick's: a resumed strafe's own target is the strafe's, its MANEUVER_TARGET)
        if (time < 1e-3f) resumeManeuver(a)
        DecisionLog.out?.let { decisionEvent(a, time, "pick") }
    }
    SimDebug.ship?.let { pre -> if (a.id.startsWith(pre) && ((time / DT).toInt() % 10 == 0)) debugManeuver(a, time) }
    SimDebug.mvLog?.let { log -> mvLogStep(log, a, time) }
    when (a.mv) {
        MV_RETREAT -> { retreatMove(a, time); return }
        MV_ESCORT -> { escortMove(a, time); return }
        MV_MOVE -> { moveToMove(a, time); return }
    }
    if (a.target < 0 && a.ftgt < 0) { a.decideReady = false; Motion.step(a.body, a.lim, 0f, 0f, true, DT); return }
    // the strafe's slow update every 0.5-1 s (StrafeTargetManeuverV2.java:376-466, RC7): the re-pick clears badTarget
    // and sets it only from a pick (a null pick keeps the target); the pursuit keeps its target (maneuvers/super.java)
    if (time >= a.nextRepick) {
        a.nextRepick = time + 0.75f
        // (an ordered target is kept: keepTarget, StrafeTargetManeuverV2.java:380-383)
        if (!a.inPursuit && (a.target < 0 || orderTarget(a) != a.target)) {
            a.badTarget = false
            cluster(a, time)?.let { (t, bad) -> setTgtCode(a, t); a.badTarget = bad }
        }
        DecisionLog.out?.let { decisionEvent(a, time, "repick") }
    }
    if (time >= a.nextSlow) {
        a.nextSlow = time + 0.75f
        slowGeometry(a, time)
        if (!a.inPursuit) orbitPick(a, time + 0.001f)
        DecisionLog.out?.let { decisionEvent(a, time, "slow") }
    }
    if (a.inPursuit) pursue(a, time) else { orbitUpdate(a, time); strafe(a, time) }
}

/**
 * The cluster picker (OO0O.java:1635-1866, RC7; decisions.md §2.1). Returns (target code, badTarget) or null when it
 * has no say: under two candidates, or none exposed. Candidates are enemy ships and, for frigates and destroyers, the
 * leaders of enemy fighter wings ([clusterFighter]); a code is an agent index or -2 - a fighter's index. badTarget is
 * the nearest's partial min dot (the inner loop stops at the first other candidate outside it) under 0.5.
 */
internal fun VanillaSim.cluster(a: Agent, time: Float): Pair<Int, Boolean>? {
    val cand = clusterCands(a)
    val n = cand.size
    if (n < 2) return null
    var sx = 0f; var sy = 0f; var sw = 0f
    for (k in 0 until n) {
        val c = cand[k]; val b = tBody(c)
        // (Misc.getSizeNum: fighters 1)
        val w = if (c >= 0) sizeNum(agents[c]) else 1f
        sx += b.x * w; sy += b.y * w; sw += w
    }
    val cx = sx / sw; val cy = sy / sw
    var nearest = -1; var nearestD = Float.MAX_VALUE; var nearestBad = false
    var facing = -1; var bestDiff = Float.MAX_VALUE
    for (k in 0 until n) {
        val e = tBody(cand[k])
        var exposed = true; var minDot = Float.MAX_VALUE
        val ux = cx - e.x; val uy = cy - e.y; val ul = max(1e-3f, length(ux, uy))
        for (k2 in 0 until n) {
            if (k2 == k) continue
            val e2 = tBody(cand[k2])
            val vx = e2.x - e.x; val vy = e2.y - e.y; val vl = max(1e-3f, length(vx, vy))
            val dd = (ux * vx + uy * vy) / (ul * vl)
            if (dd <= 0f) { exposed = false; break }
            minDot = min(minDot, dd)
        }
        val d = length(e.x - a.body.x, e.y - a.body.y)
        if (d < nearestD) { nearestD = d; nearest = cand[k]; nearestBad = minDot < 0.5f }
        if (exposed) {
            val diff = abs(shortestRotation(angleOf(e.x - cx, e.y - cy), angleOf(a.body.x - e.x, a.body.y - e.y)))
            if (diff < bestDiff) { bestDiff = diff; facing = cand[k] }
        }
    }
    if (facing == -1) return null
    // the facing ship with the nearest's flag; the nearest instead (bad) when the facing one isn't already its target
    var tgt = facing
    var bad = nearestBad
    if (facing != tgtCode(a) && nearest != -1 && nearest != facing && a.borderUntil < time) { tgt = nearest; bad = true }
    if (a.reckless) bad = false
    return tgt to bad
}

/** A cluster-picker candidate: an enemy ship within 2200, at most two sizes smaller (destroyers always). */
private fun VanillaSim.clusterCand(a: Agent, e: Agent) = e.owner != a.owner && e.owner in 0..1 && alive(e) &&
    (e.ord() >= a.ord() - 2 || e.ship.hullClass == HullClass.DESTROYER) && dist(a, e) < 2200f

/**
 * A fighter as a cluster-picker candidate (OO0O.java:1666-1720, RC7): an enemy wing's leader (or a fighter without a
 * wing) in space, not a drone (the drone branch adds nothing), not within its carrier's radius + 700 while the carrier
 * pulls its fighters back, not within 750 (a frigate) / 1250 (a destroyer) of [a]'s edge, within 2200; a fighter is
 * at most two sizes smaller than frigates and destroyers only. Drones: a sight radius of 0 (MotionCapture's mark).
 */
internal fun VanillaSim.clusterFighter(a: Agent, fk: Int): Boolean {
    val f = fighterList[fk]
    if (f.dead || f.returning || f.ship.owner == a.owner || f.ship.owner !in 0..1) return false
    val hc = a.ship.hullClass
    if (hc != HullClass.FRIGATE && hc != HullClass.DESTROYER) return false
    if (isDrone(f)) return false
    val w = f.wing
    if (w != null && w.leader !== f) return false
    val c = w?.carrier
    if (c != null && alive(c) && carriers.getOrNull(c.index)?.pullBack == true &&
        length(f.body.x - c.body.x, f.body.y - c.body.y) < c.ship.collisionRadius + 700f) return false
    val d = length(f.body.x - a.body.x, f.body.y - a.body.y)
    if (d - a.ship.collisionRadius < (if (hc == HullClass.FRIGATE) 750f else 1250f)) return false
    return d < 2200f
}

/** A drone (Ship.isDrone: launched by a drone launcher system); the capture marks them with a sight radius of 0. */
internal fun isDrone(f: VanillaSim.Fighter) = f.ship.sightRadius == 0f

/** The cluster picker's candidates as target codes: ships ([clusterCand]) then fighters ([clusterFighter]). */
private fun VanillaSim.clusterCands(a: Agent): IntArray {
    var n = 0
    for (e in agents) if (clusterCand(a, e)) n++
    val small = a.ship.hullClass == HullClass.FRIGATE || a.ship.hullClass == HullClass.DESTROYER
    if (small) for (fk in fighterList.indices) if (clusterFighter(a, fk)) n++
    val out = IntArray(n)
    var k = 0
    for (e in agents) if (clusterCand(a, e)) out[k++] = e.index
    if (small) for (fk in fighterList.indices) if (clusterFighter(a, fk)) out[k++] = -2 - fk
    return out
}

/**
 * pickManeuver's fallbacks when the cluster picker has no say (BasicShipAI.java:869-921, RC7; OO0O.java:624-966), as
 * a target code: a cruiser or capital takes the nearest enemy cruiser / capital (not an AVOID task's target:
 * N.java:220-261, 648-675) within its longest range + 500; then a frigate the nearest enemy ship or fighter (not a
 * drone; a fighter near its carrier pulling its fighters back: the nearest ship instead), the others the nearest enemy
 * ship of any size, both AVOID-filtered and within [Agent.maxAttack]; then the nearest fighter or drone within it; then
 * the nearest enemy ship or fighter (not a drone) within it, unfiltered.
 */
internal fun VanillaSim.fallbackTarget(a: Agent): Int {
    val big = a.ship.hullClass == HullClass.CRUISER || a.ship.hullClass == HullClass.CAPITAL
    // (the AVOID filter lets a retreating ship or one with an escort order take them)
    val skip = if (a.retreatOrder || orderEscortee(a) >= 0) null else avoided(a.owner)
    if (big) {
        val e = nearestEnemy(a, 4, skip)
        val reach = a.shooter?.maxRange ?: a.ship.weaponReach
        if (e >= 0 && dist(a, agents[e]) <= reach + 500f) return e
    }
    val maxA = a.maxAttack
    // the others: the nearest non-fighter enemy of any size, AVOID-filtered (OO0O.String(ship, true), OO0O.java:624-653,
    // RC7). Not "destroyer or bigger": a destroyer fighting a lone frigate switched to a cruiser 3,400 away (n vv2 seed 1)
    var t = if (a.ship.hullClass != HullClass.FRIGATE) nearestEnemy(a, 0, skip) else {
        val n = nearestAnyEnemy(a, skip)
        if (n <= -2 && fighterNearPulledCarrier(fighterList[-2 - n])) nearestEnemy(a, 0, skip) else n
    }
    if (t != -1 && codeDist(a, t) > maxA) t = -1
    if (t == -1) { t = nearestEnemyFighter(a); if (t != -1 && codeDist(a, t) > maxA) t = -1 }
    if (t == -1) { t = nearestAnyEnemy(a, null); if (t != -1 && codeDist(a, t) > maxA) t = -1 }
    return t
}

/** Distance from [a] to the target [code]. */
internal fun VanillaSim.codeDist(a: Agent, code: Int): Float = tBody(code).let { length(it.x - a.body.x, it.y - a.body.y) }

/** [f] is within its carrier's radius + 700 while the carrier pulls its fighters back (OO0O.java:1680-1686, RC7). */
private fun VanillaSim.fighterNearPulledCarrier(f: VanillaSim.Fighter): Boolean {
    val c = f.wing?.carrier ?: return false
    return alive(c) && carriers.getOrNull(c.index)?.pullBack == true &&
        length(f.body.x - c.body.x, f.body.y - c.body.y) < c.ship.collisionRadius + 700f
}

/** The nearest enemy ship (not one flagged in [skip]) or fighter in space, not a drone, as a code (OO0O.java:760-784). */
internal fun VanillaSim.nearestAnyEnemy(a: Agent, skip: BooleanArray?): Int {
    var best = nearestEnemy(a, 0, skip)
    var bestD = if (best >= 0) dist(a, agents[best]) else Float.MAX_VALUE
    for (fk in fighterList.indices) {
        val f = fighterList[fk]
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1 || isDrone(f)) continue
        val d = length(f.body.x - a.body.x, f.body.y - a.body.y)
        if (d < bestD) { bestD = d; best = -2 - fk }
    }
    return best
}

/** The nearest enemy fighter or drone in space as a code, -1 none (OO0O.java:943-966). */
internal fun VanillaSim.nearestEnemyFighter(a: Agent): Int {
    var best = -1; var bestD = Float.MAX_VALUE
    for (fk in fighterList.indices) {
        val f = fighterList[fk]
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
        val d = length(f.body.x - a.body.x, f.body.y - a.body.y)
        if (d < bestD) { bestD = d; best = -2 - fk }
    }
    return best
}

/** The nearest live enemy ship of at least hull ordinal [minOrd] (not one flagged in [skip]), or -1. */
internal fun VanillaSim.nearestEnemy(a: Agent, minOrd: Int, skip: BooleanArray? = null): Int {
    var best = -1; var bestD = Float.MAX_VALUE
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ord() < minOrd || (skip != null && skip[e.index])) continue
        val d = dist(a, e); if (d < bestD) { bestD = d; best = e.index }
    }
    return best
}

/** The live (BasicShipAI) target the snapshot captured: an enemy agent still alive, or null. */
internal fun VanillaSim.liveTarget(a: Agent): Int? = a.ship.maneuverTargetId?.let { id ->
    agents.firstOrNull { it.id == id && it.owner != a.owner && it.owner in 0..1 && alive(it) }?.index
}

/** The captured live target as a code: an enemy ship ([liveTarget]) or an enemy fighter in space; -1 none. */
internal fun VanillaSim.liveCode(a: Agent): Int {
    liveTarget(a)?.let { return it }
    val id = a.ship.maneuverTargetId ?: return -1
    for (fk in fighterList.indices) {
        val f = fighterList[fk]
        if (f.id == id && !f.dead && f.ship.owner != a.owner && f.ship.owner in 0..1) return -2 - fk
    }
    return -1
}

/** pickManeuver's target (decisions.md §2.2): the captured live target first, then the cluster picker, then the fallbacks. */
internal fun VanillaSim.pickTarget(a: Agent, time: Float) {
    // the first pick of the run takes the live target the snapshot captured (maneuverLeft is already below 0 by
    // then: the step decrements it first, so "== 0" never held and every vanilla ship ignored its live target,
    // n46 seed 6: an Eagle fighting a Hammerhead 900 away switched to a cruiser 2,900 away and vented)
    val first = !a.picked
    a.picked = true
    val live = if (first) liveCode(a) else -1
    val pick = cluster(a, time)
    if (live != -1) { setTgtCode(a, live); a.badTarget = pick?.takeIf { it.first == live }?.second ?: false }
    else if (pick != null) { setTgtCode(a, pick.first); a.badTarget = pick.second }
    else { setTgtCode(a, fallbackTarget(a)); a.badTarget = false }
    // (BasicShipAI.java:943: the order's range cap lasts until a pick)
    a.maxAttack = Float.MAX_VALUE
}

/**
 * The range R pickManeuver passes the strafe (BasicShipAI.java:1050-1150, RC7; decisions.md §3.4). [harass] is
 * vanilla's var126 on entry, [moveIn] its HARASS_MOVE_IN (a harasser moves in to its longest gun's range).
 */
internal fun VanillaSim.maneuverRange(a: Agent, t: Tgt, harass: Boolean, moveIn: Boolean, time: Float): Float {
    val r = a.ranges!!
    val tThreat = t.threatRange()
    // the live attacking group's range (its shortest weapon), else the primary group's (BasicShipAI.java:1053-1057)
    val g = gunFor(a)
    // (the attack module's live plan: AttackState since the attack branch, its group's weapons)
    val atk = g?.atk
    val group = if (g != null && atk != null && atk.group >= 0 && time < atk.until)
        atk.groups[atk.group].minOf { g.shooter.weapons[it].range } else -1f
    // a missile boat (no guns, missiles outranging its shortest weapon, defensive) keeps its missile range, under
    // its forward system threat's reach (:1060-1084)
    val defensive = (a.defensive || harass) && !a.aggressive
    val missileBoat = !r.hasGuns && r.missile > r.minWeapon && defensive
    var range = if (missileBoat) (if (group > 0f) group else r.missile) else if (group > 0f) min(group, r.gun) else r.base
    a.info?.let { inf ->
        if (missileBoat && max(0f, inf.sysThreatAmount) > 0f && (inf.sysThreatArc >= 360f || abs(shortestRotation(inf.sysThreatAngle, 0f)) <= inf.sysThreatArc / 2f))
            range = min(range, 0.75f * (inf.sysThreatRange - 0.75f * a.ship.collisionRadius))
    }
    if (!a.down() && r.hasGuns && (t.disabled(5f, 5f) || (a.flux() <= 0.7f && (a.fluxAvailable() >= t.fluxAvailable() || t.flux() > 0.8f))))
        range = r.minWeapon
    range = min(range, tThreat + 200f)
    if (harass) {
        range = if (moveIn) max(r.maxGun, range)
            else tThreat + if (r.maxGun <= tThreat) 200f else (0.7f * (r.maxGun - tThreat)).coerceIn(50f, 200f)
    }
    if (a.aggressive) range = max(100f, min(max(0.7f * r.shortestForward, r.shortestForward - 200f), range))
    // a carrier without guns: 0.8 x the shorter of its missiles and strike wings' range (0.9 x wing range, >= 1500)
    // when that outranges its guns, at least 1500 when defensive; else 2000 (:1130-1146)
    if ((a.info?.carrier == true || a.ship.wingRange > 0f) && !r.hasGuns) {
        val wing = if (a.ship.wingRange > 0f) max(1500f, 0.9f * a.ship.wingRange) else 1500f
        val f = min(r.missile, wing)
        range = if (f > r.gun) (if (defensive) max(1500f, 0.8f * f) else 0.8f * f) else 2000f
    }
    if (!a.aggressive && !(harass && !moveIn)) range -= 100f
    return range
}

/**
 * pickManeuver after the target (BasicShipAI.java:1152-1590, RC7; decisions.md §3.5), in vanilla's order: friends in
 * the way (strafe to the side with more allied weight), flux hold, self down, cautious advance, facing it with allies
 * to one side, then far (the pursuit, or the strafe 500 outside its reach), near (the chase pursuit, the strafe 5 or
 * 8 s) and the target disabled (the pursuit when aligned). Durations get vanilla's +-0.5 s jitter (a stable roll).
 */
internal fun VanillaSim.pickManeuver(a: Agent, time: Float) {
    // (the flag outlives the pursuit by its 0.5 s)
    a.pursuing = time < a.pursuingUntil
    a.ventStandoff = true
    // before the run's first pick, the target vanilla's AI holds is the captured one: the orders and the map border
    // run before the new pick and read it (BasicShipAI.java:772-803, RC7: the border strafes it at 1200, and only
    // without one moves to the map centre; an Enforcer by the edge flew 1,100 to the centre, vv2 seed 1)
    if (!a.picked && tgtCode(a) == -1) setTgtCode(a, liveCode(a))
    if (pickOrders(a, time)) return
    pickTarget(a, time)
    // an ordered intercept / strike target within 2700 is forced (_c66.java; BasicShipAI.java:810-829)
    orderTarget(a).takeIf { it >= 0 && dist(a, agents[it]) < 2700f }?.let { setTgtCode(a, it); a.badTarget = false }
    val t = tgtOf(a) ?: return
    // a target the side neither sees (the fog) nor has seen (its seen-enemies list): the explore maneuver, 2-4 s
    // (BasicShipAI.java:936-941, OO0O.java:3483-3505, RC7; a fighter: the fog only)
    if (field.fogOn && (t.agent?.hidden ?: t.fighter!!.hidden) &&
        !(t.agent?.let { field.seenAgent(it, agents, time) } ?: field.seen(t.id, time))) { setExplore(a, time); return }
    if (autoEscort(a, time)) return
    val d = dist(a, t)
    val radii = radii(a, t)
    val tThreat = t.threatRange()
    val tf = Math.toRadians(t.body.facing.toDouble())
    val tfx = cos(tf).toFloat(); val tfy = sin(tf).toFloat()
    var behind = (tfx * (a.body.x - t.body.x) + tfy * (a.body.y - t.body.y)) / max(1f, d) < -0.25f
    // harass: a HARASS assignment, or cautious / timid / non-combat (isNonCombat(false), unless the target is too) vs
    // a ship its size or bigger (BasicShipAI.java:947-990)
    val nc = a.info?.nonCombat == true
    val tNc = t.info?.nonCombat == true
    val harass0 = (a.info?.assignment == "HARASS" ||
        ((a.personality == "cautious" || a.personality == "timid" || nc) && (nc || !tNc) && a.ord() <= t.ord())) &&
        !a.aggressive && a.info?.automated != true
    if (harass0) a.ventStandoff = false
    // HARASS_MOVE_IN (BasicShipAI.java:1093-1102): behind the target with a friend beyond it, for 3 + size s
    if (harass0 && time >= a.harassMoveInUntil && behind && friendsBeyond(a, t, d) > 0) a.harassMoveInUntil = time + 3f + a.ord()
    val moveIn = harass0 && time < a.harassMoveInUntil
    val harass = harass0 && !moveIn
    var range = maneuverRange(a, t, harass0, moveIn, time)
    // a non-combat ship (isNonCombat(true): carriers, civilians) vs a combat target holds 1,200 outside its reach, at
    // most 0.9 x its strike wings' range, and doesn't take the safe-vent hold (BasicShipAI.java:1184-1191, 1216-1222,
    // 1251-1258, RC7): Condors closed 180 su too far (vv4)
    val ncHold = a.info?.nonCombatOrders == true && (!tNc || (a.info?.carrier != true && t.info?.carrier == true))
    if (ncHold) {
        range = min(t.threatRange() + radii + NON_COMBAT_STANDOFF, wingStandoff(a))
        a.ventStandoff = false
    }
    val tgtDown = t.disabled(5f, 5f)
    val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    val sideReach = 2f * a.ship.collisionRadius + 500f +
        when (a.ship.hullClass) { HullClass.CRUISER -> 300f; HullClass.CAPITAL -> 700f; else -> 0f }
    // B1: friends between us and the target: strafe toward the side with more allied weight, else hold R if near
    if (alliesInArc(a, bearing, 90f, d) > 0) {
        val side = allySideWeight(a, bearing, sideReach)
        if (side != 0) { setStrafe(a, range, 2f, side, d, time); return }
        if (d < range + 1000f) { setStrafe(a, range, 2f, 0, d, time); return }
    }
    // B3 flux hold, B4 self down
    if (a.flux() > 0.7f && (a.fluxAvailable() < t.fluxAvailable() || a.ord() < t.ord()) && !tgtDown) { setStrafe(a, range, 3f, 0, d, time); return }
    if (a.down()) { setStrafe(a, max(range, d - 200f - radii), 3f, 0, d, time); return }
    // keep distance (var155): we outrange it, or harass, or BACK_OFF; not vs a disabled target or in reckless mode
    var keepDist = range > tThreat && tThreat > 0f && !tgtDown
    if (harass) keepDist = true
    if (ncHold) keepDist = true
    if (a.info?.nonCombatOrders != true && (t.info?.nonCombat == true || t.retreatOrder)) keepDist = false
    if (a.reckless) keepDist = false
    if (time < a.backOffFlagUntil) keepDist = true
    // B5 cautious advance: enemies outweigh friends toward it, an enemy behind us, an enemy by the target on our side
    val enemyAhead = arcWeight(a, t, enemies = true, arc = 120f, within = d + 1000f)
    val friendAhead = arcWeight(a, t, enemies = false, arc = 150f, within = d + 1500f)
    if (friendAhead <= 0f) behind = false
    var cautious = enemyAhead > friendAhead + max(5f, a.weight()) && d < max(tThreat, range) + radii + 750f
    if (enemyWeightIn(a, a.body.x, a.body.y, a.body.facing + 180f, 170f, max(1500f, d + 500f), null) > 0f) cautious = true
    if (d < max(2000f, 2f * range) && enemyWeightIn(a, t.body.x, t.body.y, angleOf(a.body.x - t.body.x, a.body.y - t.body.y),
            190f, max(1500f, d + 500f), t.agent) > 0f) cautious = true
    if (a.reckless) cautious = false
    if (cautious) { setStrafe(a, max(range, d - 200f - radii), 2f, 0, d, time); return }
    pickManeuverRest(a, t, time, range, keepDist, behind, enemyAhead)
}

/** pickManeuver's last branches (B6-B8, BasicShipAI.java:1311-1584, RC7), split off for the method-size limit. */
private fun VanillaSim.pickManeuverRest(a: Agent, t: Tgt, time: Float, range: Float, keepDist: Boolean, behind: Boolean,
                                       enemyAhead: Float) {
    val d = dist(a, t)
    val radii = radii(a, t)
    val tThreat = t.threatRange()
    val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    // maneuvers.V: is its best facing (nearly) nose-on? (5 deg frigates, 11 others); not: the strafe stands in for the pursuit
    a.broadside = broadsideOffset(a, time)
    val aligned = abs(a.broadside) <= if (a.ship.hullClass == HullClass.FRIGATE) 5f else 11f
    val noPursue = time < a.backOffFlagUntil || a.backingOff
    // B6: facing it within 60 deg and near: strafe toward the side with more allied weight
    if (abs(shortestRotation(bearing, a.body.facing)) < 60f && d < max(tThreat, range) + radii + 1500f) {
        val sideReach = 2f * a.ship.collisionRadius + 500f +
            when (a.ship.hullClass) { HullClass.CRUISER -> 300f; HullClass.CAPITAL -> 700f; else -> 0f }
        val side = allySideWeight(a, bearing, sideReach)
        if (side != 0) { setStrafe(a, max(range, d - 200f - radii), 2f, side, d, time); return }
    }
    val tFrigate = t.ship.hullClass == HullClass.FRIGATE
    if (!t.disabled(5f, 5f)) {
        if (d > range + radii + min(range, 1000f)) {
            // B7 far: the pursuit when behind it, at a frigate on a coin flip, or not under heavy threat and (it is
            // opening, or we are no frigate); else the strafe 500 outside its reach
            val separating = closingRate(a, t) < 0f
            val coin = roll(a, time, 1) > 0.5f
            if (!noPursue && (behind || (tFrigate && !keepDist && coin) ||
                    (a.threat <= THREAT_HEAVY && (separating || a.ship.hullClass != HullClass.FRIGATE)))) {
                val dur = if (tFrigate && !keepDist) 3f else 1.5f
                if (aligned) setPursuit(a, t, if (keepDist && d < range + radii + 500f) 0.25f else 1f, dur, d, time)
                else setStrafe(a, max(200f, 0.5f * range), dur, 0, d, time)
                return
            }
            setStrafe(a, max(range, min(tThreat + 500f, d - 300f - radii)), 2f, 0, d, time)
            return
        }
        // near: chase a target backing away from us when it is the nearest and not much faster (75 %)
        val tvx = t.body.vx; val tvy = t.body.vy; val tv = length(tvx, tvy)
        val tf = Math.toRadians(t.body.facing.toDouble())
        val backing = tv > 0f && (tvx * cos(tf).toFloat() + tvy * sin(tf).toFloat()) / tv < -0.1f
        // (never a fighter: it must be the nearest enemy frigate or bigger, BasicShipAI.java:1424-1430, RC7)
        val ta = t.agent
        val chase = ta != null && a.ord() >= ta.ord() && backing && ta.baseLim.maxSpeed + 50f > a.baseLim.maxSpeed &&
            enemyAhead <= ta.weight() && d > range + radii && nearestEnemyWithin(a, d + 200f) == ta.index &&
            roll(a, time, 2) > 0.25f
        if (chase && !noPursue) { setPursuit(a, t, 1f, 1.5f, d, time); return }
        // the strafe at R: 5 s for a third of fast, unshielded-front, non-capital ships, else 8 s
        val fast = a.baseLim.maxSpeed > 100f + 50f * roll(a, time, 3)
        val short = !noPursue && roll(a, time, 4) <= 0.33f && fast && d - radii >= 250f &&
            a.def?.shield != ShieldKind.FRONT && a.ship.hullClass != HullClass.CAPITAL
        setStrafe(a, range, if (short) 5f else 8f, 0, d, time)
        return
    }
    // B8: the target is disabled
    if (keepDist || !aligned) setStrafe(a, max(200f, 0.5f * range), 2f, 0, d, time)
    else setPursuit(a, t, 1f, 2f, d, time)
}

/** The captured maneuver's class as the sim's kind: 's' strafe, 'P' pursuit, 'e' escort, 'm' move-to / explore; null other. */
internal fun capturedManeuverKind(name: String): Char? = when {
    name == "StrafeTargetManeuverV2" -> 's'
    // (RC7's obfuscated pursuit, maneuvers/super.java, and move-to, ooOo...)
    name == "super" -> 'P'
    name == "EscortTargetManeuverV3" -> 'e'
    name == "ExploreManeuver" || name.startsWith("ooOo") -> 'm'
    else -> null
}

/** The sim's current maneuver as [capturedManeuverKind]'s kind. */
internal fun simManeuverKind(a: Agent): Char? = when (a.mv) {
    0 -> if (a.inPursuit) 'P' else 's'
    MV_ESCORT -> 'e'
    MV_MOVE -> 'm'
    else -> null
}

/**
 * The run's first pick continues the maneuver vanilla's AI was running at the capture: the queue entry ends it once
 * its time run passes its duration (maneuvers/I.java:104-108, RC7; [org.starficz.combataitweaks.sim.model.VanillaInfo.maneuverElapsed]),
 * and only then does BasicShipAI pick again. When the sim's pick is the same kind, it lasts the captured time left
 * (ship seconds: the AI's clock runs on the ship's time) instead of a fresh duration; every sim ship re-picked at 0
 * with a full 2-8 s (capture12: real strafes had 1.3 s left at the median).
 */
internal fun VanillaSim.resumeManeuver(a: Agent) {
    val inf = a.info ?: return
    if (inf.maneuverDuration <= 0f || inf.maneuverElapsed < 0f) return
    val kind = capturedManeuverKind(inf.maneuver) ?: return
    val simKind = simManeuverKind(a)
    // a captured explore with time left goes on whatever the sim would pick (BasicShipAI picks only when the queue's
    // maneuver ends, maneuvers/I.java:104-108, RC7; capture13: a Brawler exploring 1.6 s more, the sim pursued at once):
    // along the way it moves (its heading was fixed at its start), or faces when slow
    if (inf.maneuver == "ExploreManeuver" && simKind != 'm') {
        val h = if (a.body.speed < 10f) a.body.facing else angleOf(a.body.vx, a.body.vy)
        val r = Math.toRadians(h.toDouble())
        setMoveTo(a, a.body.x + cos(r).toFloat() * EXPLORE_REACH, a.body.y + sin(r).toFloat() * EXPLORE_REACH, 0f)
        a.pursuingUntil = a.capturedFlagLeft("PURSUING", 0.5f); a.pursuing = a.pursuingUntil > 0f
        a.maneuverLeft = max(0f, inf.maneuverDuration - inf.maneuverElapsed) * a.tm()
        return
    }
    // a captured strafe goes on as itself even when the sim also strafes: its own target, range and side (the sim's
    // pick may take another target, or pass an allied side; capture13: the strafe side disagreed at t+0 in 308 of
    // 386 bin-0 misses)
    if (kind == 's' && simKind == 's' && resumeStrafe(a)) { a.maneuverLeft = max(0f, inf.maneuverDuration - inf.maneuverElapsed) * a.tm(); return }
    if (simKind != kind) {
        // whatever the sim picked, the captured maneuver goes on until its time runs out (maneuvers/I.java:104-108):
        // the strafe on its own target at the range its MANEUVER_RANGE_FROM_TARGET flag held, less the radii; the
        // pursuit at full speed on the live target; the escort by its escortee (capture13: Moras and Drovers strafing
        // with time left escorted at t+0, the sim's mnv agreed less in 0-1 s than the captured state held)
        // (not over a retreat)
        val ok = simKind != null && when (kind) {
            's' -> resumeStrafe(a)
            'P' -> (simKind == 's' && liveCode(a) == tgtCode(a) || simKind == 'e' || simKind == 'm') && resumePursuit(a)
            'e' -> resumeEscort(a)
            else -> false
        }
        if (!ok) return
    }
    a.maneuverLeft = max(0f, inf.maneuverDuration - inf.maneuverElapsed) * a.tm()
}

/** [resumeManeuver]'s strafe: on the captured strafe's target (an enemy ship alive), else the picked one if the same. */
private fun VanillaSim.resumeStrafe(a: Agent): Boolean {
    val sid = a.info?.strafe?.targetId ?: return false
    agents.firstOrNull { it.id == sid && it.owner != a.owner && it.owner in 0..1 && alive(it) }?.let { setTgtCode(a, it.index) }
    val t = tgtOf(a) ?: return false
    val mr = a.ship.maneuverRange?.takeIf { sid == t.id } ?: return false
    a.mv = 0
    setStrafe(a, max(0f, mr - radii(a, t)), 1f, 0, dist(a, t), 0f)
    // the captured strafe holds no fresh PURSUING: only what the capture had left of it
    a.pursuingUntil = a.capturedFlagLeft("PURSUING", 0.5f); a.pursuing = a.pursuingUntil > 0f
    return true
}

/** [resumeManeuver]'s pursuit: on the captured live target. */
private fun VanillaSim.resumePursuit(a: Agent): Boolean {
    val c = liveCode(a)
    if (c == -1) return false
    setTgtCode(a, c)
    val t = tgtOf(a) ?: return false
    a.mv = 0
    setPursuit(a, t, 1f, 1f, dist(a, t), 0f)
    return true
}

/**
 * [resumeManeuver]'s escort: its ordered escortee, else (the auto-escort's escortee is not captured) the nearest
 * friendly ship at least its size, no phase ship, within the carrier's 2000 + radii.
 */
private fun VanillaSim.resumeEscort(a: Agent): Boolean {
    var best = orderEscortee(a)
    if (best < 0) {
        var bd = Float.MAX_VALUE
        for (x in agents) {
            if (x === a || x.owner != a.owner || !alive(x) || x.ord() < a.ord() || (x.ship.reallyPhaseShip ?: x.ship.isPhaseShip)) continue
            val d = dist(a, x)
            if (d <= 2000f + x.ship.collisionRadius + a.ship.collisionRadius && d < bd) { bd = d; best = x.index }
        }
    }
    if (best < 0) return false
    setEscort(a, best, 1f, 0f)
    return true
}

/** Starts the strafe at [arg] for [dur] (+-0.5 s), with an explicit strafe side ([side] != 0) until its slow update. */
internal fun VanillaSim.setStrafe(a: Agent, arg: Float, dur: Float, side: Int, d: Float, time: Float) {
    a.range = arg
    a.maneuverLeft = max(0.5f, dur + jitter(a, d))
    a.inPursuit = false
    // a new strafe: its geometry at construction (StrafeTargetManeuverV2.java:150-163), the side passed in
    slowGeometry(a, time)
    a.nextSlow = time + 0.5f + 0.5f * a.phase
    if (side != 0) a.sideCentroid = side
    // its offensive coin, once per strafe (StrafeTargetManeuverV2.java:151-152)
    a.offenseCoin = roll(a, time, 13) > 0.5f
    // a new orbit side: none yet, not flipped (its orbit update runs at construction)
    a.orbitSide = 0
    a.orbitFlipped = false
    a.orbitNext = 0f
    orbitUpdate(a, time)
    if (time < 1e-3f) seedStrafe(a, side)
}

/**
 * The run's first strafe on the target vanilla's strafe had at the capture continues that one ([StrafeState],
 * StrafeTargetManeuverV2.java:34-73, RC7): its pick's flag, what is behind it, the shield's cover, its side when none
 * was passed, the orbit update's coin, and both trackers' phases (the slow update with the re-pick, the orbit update).
 * Also the orbit side with its flip latch and the offensive coin when captured (else the update at construction stands).
 */
internal fun VanillaSim.seedStrafe(a: Agent, passedSide: Int) {
    val s = a.info?.strafe ?: return
    val t = tgtOf(a) ?: return
    if (s.targetId != t.id) return
    a.badTarget = s.pickFlag
    a.enemiesBehind = s.blockedBehind
    a.covers = s.shieldCovers
    if (passedSide == 0) a.sideCentroid = s.side.toInt()
    a.strafeRoll = s.armorCoin
    // its orbit side and flip latch (StrafeTargetManeuverV2.java:352-361) and its offensive coin (:151-152), not re-rolled
    if (s.orbitSide != 0f) { a.orbitSide = if (s.orbitSide > 0f) 1 else -1; a.orbitFlipped = s.orbitFlipped }
    if (s.offenseCoin >= 0) a.offenseCoin = s.offenseCoin == 1
    if (s.slowLeft >= 0f) { a.nextSlow = s.slowLeft; a.nextRepick = s.slowLeft }
    if (s.orbitLeft >= 0f) a.orbitNext = s.orbitLeft
}

/** Starts vanilla's pursuit (maneuvers/super.java, RC7) with speed cap [frac] for [dur] (+-0.5 s). */
internal fun VanillaSim.setPursuit(a: Agent, t: Tgt, frac: Float, dur: Float, d: Float, time: Float) {
    a.maneuverLeft = max(0.5f, dur + jitter(a, d))
    a.inPursuit = true
    a.pursuing = true
    a.pursuingUntil = max(a.pursuingUntil, time + 0.5f)
    a.pursueFrac = frac
    a.pursueNext = time + 0.5f + 0.5f * a.phase
    a.pursueHold0 = pursueHold0(a, t)
    a.pursueSide = 0
    a.pursueRetreat = false
}

/** Its hull level now (1 without a defence model). */
internal fun VanillaSim.hullLevelOf(e: Agent): Float {
    val st = e.stepper ?: return 1f
    val d = e.def ?: return 1f
    return st.hull / max(1f, d.maxHull)
}

/** setManeuver's +-0.5 s jitter, as a stable per-ship roll. */
internal fun VanillaSim.jitter(a: Agent, d: Float) = (hash(a.id + d.toInt() / 100) % 1000) / 1000f - 0.5f

/** A deterministic roll in [0, 1) per ship, time and [salt] (stands in for vanilla's Math.random()). */
internal fun VanillaSim.roll(a: Agent, time: Float, salt: Int): Float {
    var h = (a.phase * 1e6f).toInt() * -1640531535 + (time * 1000f).toInt() * 40503 + salt * 2654435
    h = h xor (h ushr 16); h *= -2048144789; h = h xor (h ushr 13); h *= -1028477387; h = h xor (h ushr 16)
    return (h and 0xFFFFFF) / 16777216f
}

/** The threat evaluator's "under heavy threat" (_c57.String(), RC7): the threat level over half its 2 + bravery (5). */
internal const val THREAT_HEAVY = 3.5f

/**
 * The pursuit's hold distance hold0 (maneuvers/super.java:36-57, 133-160, RC7): half of 1.5 x its shortest weapon
 * range (reckless mode: its shortest forward weapon) + 0.75 x both radii; kept out of a dying target's blast.
 */
private fun VanillaSim.pursueHold0(a: Agent, t: Tgt): Float {
    val r = a.ranges!!
    val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
    var h = 0.5f * (if (a.reckless) r.shortestForward else 1.5f * r.minWeapon) + rr
    val hl = hullLevelOf(t)
    if (hl < 0.25f) {
        val st = a.stepper
        val x = if (st == null || a.def?.shield == ShieldKind.NONE || a.flux() > 0.95f || !st.shieldUp) 400f else 200f
        h = max(h, a.ship.collisionRadius + t.ship.explosionRadius + x * (1f - hl / 0.25f))
    }
    return h
}

/**
 * Vanilla's pursuit maneuver (maneuvers/super.java, RC7; movement.md 6.1), each step: face the lead point (at its
 * group's projectile speed in range; far beyond 3000 an intercept at its own speed; else straight at it) and turn at
 * the target's bearing rate. Back off when its retreat flag is up or it is overloaded / venting; brake above its speed
 * cap; else inside the hold (0.75 x optimal gun range + 0.75 x radii, at least hold0, at most 1000 + 0.75 radii) back
 * off when inside the target's blast, it is a much bigger threat, or it closes over 30; beyond it thrust forward
 * (1.5 x hold0 unless much bigger, or past its gun range and hold0). Strafe: away from the enemy centroid when enemies
 * are behind, else (in gun range) the way the target drifts sideways. Every 0.5-1 s: hold0, the side and the retreat
 * flag (other enemies by the target on our side within max(1500, 2 x gun range + radii), or hard flux over the
 * strafe's back-off threshold).
 */
internal fun VanillaSim.pursue(a: Agent, time: Float) {
    val t = tgtOf(a)!!
    val dt = DT * a.tm()
    val r = a.ranges!!
    val d = dist(a, t)
    val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
    if (time >= a.pursueNext) {
        a.pursueNext = time + 0.5f + 0.5f * roll(a, time, 5)
        pursueSlow(a, t, d)
    }
    val inRange = d <= r.maxGun + 100f + t.ship.collisionRadius
    val proj = when {
        d <= r.maxGun + t.ship.collisionRadius || d < 1500f -> a.info?.projectileSpeed ?: 10000f
        d > 3000f -> max(50f, a.lim.maxSpeed * (1f - 0.5f * min(1f, (d - 3000f) / 3000f)))
        else -> Float.MAX_VALUE
    }
    val heading = leadBearing(a, t, proj)
    // the maneuvers read Ship.getMaxSpeed(): the top speed now, a mobility system's and the travel drive's included
    // ([Agent.lim]; maneuvers/super.java:116, 233, 258, StrafeTargetManeuverV2.java:254, 1232, RC7). The sim read the
    // top speed without them: a jets ship (+50) stopped thrusting along its heading short of its jets speed
    a.backingOff = time < a.backingOffUntil
    a.pursuing = true
    a.pursuingUntil = time + 0.5f
    mobility(a, time, d > a.pursueHold0 + 500f)
    val cmd = strafeCmd
    cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false
    // the heading the flocking AI holds for the jets AI (BasicShipAI.java:373, maneuvers/super.String(), RC7): the lead
    // bearing, reversed while its retreat flag is up or it is overloaded / venting
    cmd.jetHeading = if (a.pursueRetreat || a.down()) normalizeAngle(heading + 180f) else heading
    val muchBigger = t.ord() - a.ord() >= 2 && !a.reckless && enemyThreat(a, t, d, time) > 0f
    if (a.pursueRetreat || a.down()) cmd.back = true
    else if (a.pursueFrac != 1f && a.body.speed / max(1f, a.lim.maxSpeed) > a.pursueFrac) cmd.decel = true
    else {
        val hold = min(max(0.75f * r.gun + rr, a.pursueHold0), 1000f + rr)
        if (d < hold) {
            val hl = hullLevelOf(t)
            val blast = a.ship.collisionRadius + t.ship.explosionRadius + 100f * (1f - hl / 0.35f)
            if (d < blast || muchBigger || closing(t, a) > 30f) cmd.back = true
        } else if ((d > 1.5f * a.pursueHold0 && !muchBigger) || (d > r.gun + rr && d > a.pursueHold0)) {
            val hr = Math.toRadians(heading.toDouble())
            if (cos(hr).toFloat() * a.body.vx + sin(hr).toFloat() * a.body.vy < 1.05f * a.lim.maxSpeed) cmd.fwd = true
        }
    }
    if (a.pursueSide != 0) { if (a.pursueSide > 0) cmd.right = true else cmd.left = true }
    else if (inRange) {
        val rvx = t.body.vx - a.body.vx; val rvy = t.body.vy - a.body.vy; val rl = length(rvx, rvy)
        val ux = (t.body.x - a.body.x) / max(1f, d); val uy = (t.body.y - a.body.y) / max(1f, d)
        val along = if (rl > 0f) (ux * rvx + uy * rvy) / rl else 0f
        if ((1f - abs(along)) * t.body.speed > 5f) {
            // the side its relative velocity points to: right of our facing -> strafe right
            val rel = angleOf(rvx, rvy)
            if (abs(shortestRotation(rel, a.body.facing + 90f)) > abs(shortestRotation(rel, a.body.facing - 90f))) cmd.right = true
            else cmd.left = true
        }
    }
    applyAndTurn(a, cmd, aitOverrideFacing(a, t, heading), dt, time, bearingRate(a, t))
}

/** The pursuit's slow update (maneuvers/super.java:131-197, RC7): hold0, the strafe bias and the retreat flag. */
private fun VanillaSim.pursueSlow(a: Agent, t: Tgt, d: Float) {
    val r = a.ranges!!
    a.pursueHold0 = pursueHold0(a, t)
    a.pursueSide = if (rearCount(a, 300f, max(1500f, d + 500f)) > 0) centroidSide(a, t) else 0
    var retreat = d < max(1500f, 2f * r.gun + a.ship.collisionRadius + t.ship.collisionRadius) &&
        enemyWeightIn(a, t.body.x, t.body.y, angleOf(a.body.x - t.body.x, a.body.y - t.body.y), 190f, max(1500f, d + 500f), t.agent) > 0f
    if (a.hard() > backOffThreshold(a, t)) retreat = true
    if (a.info?.automated == true && !a.down()) retreat = false
    if (a.reckless) retreat = false
    a.pursueRetreat = retreat
}

/**
 * The strafe's hard-flux back-off threshold (StrafeTargetManeuverV2.java:779-841, RC7): by personality, lowered per
 * size the target is bigger down to a floor, +0.1 for a phase ship (at most 0.8), plus the CR offset.
 */
internal fun VanillaSim.backOffThreshold(a: Agent, t: Tgt): Float {
    val (base, step, floor) = a.backOffTraits
    var thr = base
    val sizeDiff = t.ord() - a.ord()
    if (sizeDiff > 0) thr = max(floor, base - step * sizeDiff)
    thr = phaseBackOffThreshold(thr, a.ship.isPhaseShip, a.vs?.goodSpot == true, a.vs?.attackRun == true)
    return thr + (a.ship.backOff?.crOffset ?: 0f)
}

/**
 * The back-off threshold's phase raises (StrafeTargetManeuverV2.java:828-838): +0.1 for a phase ship, +0.25 in the
 * phase AI's good spot and +0.25 on its attack run, each capped at 0.8.
 */
internal fun phaseBackOffThreshold(thr0: Float, phaseShip: Boolean, goodSpot: Boolean, attackRun: Boolean): Float {
    var thr = thr0
    if (phaseShip) thr = min(thr + 0.1f, 0.8f)
    if (goodSpot) thr = min(thr + 0.25f, 0.8f)
    if (attackRun) thr = min(thr + 0.25f, 0.8f)
    return thr
}

/** The strafe's hard-flux lead counts on a phase attack run only above half hard flux (StrafeTargetManeuverV2.java:927-932). */
internal fun hardLeadCounts(attackRun: Boolean, hard: Float): Boolean = !attackRun || hard > 0.5f

/**
 * The sign of the turn from the bearing to [t] to the bearing to the enemy centroid (OO0O.java:1966-2027, RC7): the
 * enemies size >= own - 2 (destroyers always) within 2200, weighted by size; 0 with under two of them.
 */
internal fun VanillaSim.centroidSide(a: Agent, t: Tgt): Int {
    var sx = 0f; var sy = 0f; var sw = 0f; var n = 0
    for (e in agents) {
        if (!clusterCand(a, e)) continue
        val w = sizeNum(e); sx += e.body.x * w; sy += e.body.y * w; sw += w; n++
    }
    if (n < 2) return 0
    val turn = shortestRotation(angleOf(t.body.x - a.body.x, t.body.y - a.body.y), angleOf(sx / sw - a.body.x, sy / sw - a.body.y))
    return if (turn > 0f) 1 else if (turn < 0f) -1 else 0
}

/** Enemies (size >= own - 2, destroyers always) in the [arc] deg behind [a] within [within] (OO0O.java:2695, RC7). */
internal fun VanillaSim.rearCount(a: Agent, arc: Float, within: Float): Int {
    val back = a.body.facing + 180f
    var n = 0
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        if (e.ord() < a.ord() - 2 && e.ship.hullClass != HullClass.DESTROYER) continue
        if (dist(a, e) > within) continue
        if (abs(shortestRotation(back, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= arc / 2f) n++
    }
    return n
}

/** Size weight of enemy ships (not [exclude]) within [within] of (cx, cy) in the [arc] deg around [angle] (OO0O.java:2929, RC7). */
internal fun VanillaSim.enemyWeightIn(a: Agent, cx: Float, cy: Float, angle: Float, arc: Float, within: Float, exclude: Agent?): Float {
    var w = 0f
    for (e in agents) {
        if (e === exclude || e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        val dx = e.body.x - cx; val dy = e.body.y - cy
        if (length(dx, dy) > within) continue
        if (arc < 360f && abs(shortestRotation(angle, angleOf(dx, dy))) > arc / 2f) continue
        w += e.weight()
    }
    return w
}

/** Friendly ships (size >= own - 2) within [within] of [a] in the [arc] deg around [angle] (OO0O.java:2725, RC7). */
internal fun VanillaSim.alliesInArc(a: Agent, angle: Float, arc: Float, within: Float): Int {
    var n = 0
    for (e in agents) {
        if (e === a || e.owner != a.owner || !alive(e) || e.ord() < a.ord() - 2) continue
        if (dist(a, e) > within) continue
        if (abs(shortestRotation(angle, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= arc / 2f) n++
    }
    return n
}

/**
 * Which side holds more allied weight within [within] (179-deg half-arcs left and right of [bearing], OO0O.java:3027,
 * RC7): +1 left (pickManeuver's strafe side, so the strafe goes right), -1 right, 0 equal.
 */
internal fun VanillaSim.allySideWeight(a: Agent, bearing: Float, within: Float): Int {
    var l = 0f; var r = 0f
    for (e in agents) {
        if (e === a || e.owner != a.owner || !alive(e) || dist(a, e) > within) continue
        val b = angleOf(e.body.x - a.body.x, e.body.y - a.body.y)
        if (abs(shortestRotation(bearing + 90f, b)) <= 89.5f) l += e.weight()
        if (abs(shortestRotation(bearing - 90f, b)) <= 89.5f) r += e.weight()
    }
    return if (l > r) 1 else if (r > l) -1 else 0
}

/** Friendly ships within 30 deg of the bearing to [t], beyond it (by both radii) and within 3000 (OO0O.java:2070, RC7). */
internal fun VanillaSim.friendsBeyond(a: Agent, t: Tgt, d: Float): Int {
    val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    var n = 0
    for (e in agents) {
        if (e === a || e === t.agent || e.owner != a.owner || !alive(e)) continue
        val de = dist(a, e)
        if (de <= d + t.ship.collisionRadius + e.ship.collisionRadius || de >= 3000f) continue
        if (abs(shortestRotation(bearing, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) < 30f) n++
    }
    return n
}

/** The nearest enemy ship (frigate or bigger) within [within], or -1 (OO0O.java:786, RC7). */
internal fun VanillaSim.nearestEnemyWithin(a: Agent, within: Float): Int {
    val e = nearestEnemy(a, 2)
    return if (e >= 0 && dist(a, agents[e]) <= within) e else -1
}

/** Distance now minus distance in 1 s at the current velocities (OO0O.java:1054, RC7): negative while opening. */
internal fun VanillaSim.closingRate(a: Agent, t: Tgt): Float {
    val now = dist(a, t)
    val later = length(t.body.x + t.body.vx - a.body.x - a.body.vx, t.body.y + t.body.vy - a.body.y - a.body.vy)
    return now - later
}

/** The bearing to [t]'s change over the next second, signed (Utils.java:623, RC7): the turn helper's target rate. */
internal fun VanillaSim.bearingRate(a: Agent, t: Tgt): Float =
    shortestRotation(angleOf(t.body.x - a.body.x, t.body.y - a.body.y),
        angleOf(t.body.x + t.body.vx - a.body.x - a.body.vx, t.body.y + t.body.vy - a.body.y - a.body.vy))

/// ---------------------------------------------------------------------------------------------- threat evaluator

/**
 * The threat evaluator's level (_c57.java:86-470, RC7; ThreatEval.kt's port, [threatEval]), every 0.25-0.5 s: Σ entry
 * weight over the size / local-strength norm.
 */
internal fun VanillaSim.updateThreat(a: Agent, time: Float) {
    threatEval(a, time)
    a.threat = vsOf(a).threatLevel()
}

/** A ship's deployed member strength (CombatFleetManager.java:2005-2012, RC7): member strength x (0.5 + 0.5 hull level). */
internal fun VanillaSim.deployedStrength(e: Agent): Float {
    val s = e.info?.strength ?: -1f
    return if (s >= 0f) s * (0.5f + 0.5f * hullLevelOf(e)) else e.weight()
}

/**
 * One enemy's threat to [a]: its entry weight in [a]'s threat evaluator (_c57.java:497-848, RC7; ThreatEval.kt's
 * [threatEntry]: its weapons by their live barrel angle and fire state, its system, its blast).
 */
@Suppress("UNUSED_PARAMETER")
internal fun VanillaSim.enemyThreat(a: Agent, e: Agent, d: Float, time: Float): Float {
    threatEval(a, time)
    return vsOf(a).w[e.index]
}

/**
 * The strafe's slow update (StrafeTargetManeuverV2.java:376-466, RC7), every 0.5-1 s and at construction: enemies
 * behind (150 deg), the strafe side (the sign of the turn from the target's bearing to the enemy centroid's; with no
 * centroid, the side with more allies within 2 x radius + 1250 in 179-deg half-arcs around the lead bearing), the
 * shield's cover and the in-danger flag; and the behaviour module's ahead-of-friends back-off.
 */
internal fun VanillaSim.slowGeometry(a: Agent, time: Float) {
    val t = tgtOf(a)!!
    val d = dist(a, t)
    a.enemiesBehind = rearEnemy(a, d, 150f)
    val centroid = centroidSide(a, t)
    var side = centroid
    val crowd = crowded(a, t)
    if (side == 0) {
        val lead = leadBearing(a, t)
        val within = 2f * a.ship.collisionRadius + 1250f
        var l = 0; var r = 0
        for (e in agents) {
            if (e === a || e.owner != a.owner || !alive(e) || dist(a, e) > within) continue
            val b = angleOf(e.body.x - a.body.x, e.body.y - a.body.y)
            if (abs(shortestRotation(lead + 90f, b)) <= 89.5f) l++
            if (abs(shortestRotation(lead - 90f, b)) <= 89.5f) r++
        }
        side = if (l > r) 1 else if (r > l) -1 else 0
    }
    a.sideCentroid = side
    // crowded only with a centroid side: with none it is cleared before the ally count picks the side (:451-452)
    a.crowded = crowd && centroid != 0
    a.covers = shieldCovers(a, t, time)
    a.broadside = broadsideOffset(a, time)
    a.inDanger = inDanger(a, time)
}

/**
 * The strafe's orbit update (StrafeTargetManeuverV2.java:415-447, RC7), every 0.2-0.4 s: the side out of allies' line
 * of fire ([allySide], not on a bad target); the orbit side: where the target's relative velocity points (+1: to our
 * right) when it is over 100 (or over 10 with no side yet), else one flip, then a coin each update; the 25 % roll.
 */
internal fun VanillaSim.orbitUpdate(a: Agent, time: Float) {
    if (time < a.orbitNext) return
    a.orbitNext = time + 0.2f + 0.2f * roll(a, time, 6)
    orbitPick(a, time)
}

/**
 * [orbitUpdate]'s body (StrafeTargetManeuverV2's `if()`, :311-370, RC7): also run by each slow update with a target
 * (:383, :399-401), outside the orbit tracker, so the flip latch and the coins advance there too.
 */
internal fun VanillaSim.orbitPick(a: Agent, time: Float) {
    val t = tgtOf(a) ?: return
    a.allySide = if (a.badTarget) 0 else allySide(a, t)
    val rvx = t.body.vx - a.body.vx; val rvy = t.body.vy - a.body.vy
    val rl = length(rvx, rvy)
    if (rl > 100f || (rl > 10f && a.orbitSide == 0)) {
        val rel = angleOf(rvx, rvy)
        a.orbitSide = if (abs(shortestRotation(rel, a.body.facing + 90f)) > abs(shortestRotation(rel, a.body.facing - 90f))) 1 else -1
    } else if (!a.orbitFlipped && a.orbitSide != 0) {
        a.orbitFlipped = true
        a.orbitSide = -a.orbitSide
    } else a.orbitSide = if (roll(a, time, 7) < 0.5f) -1 else 1
    a.strafeRoll = roll(a, time, 8) > 0.75f
}

/**
 * The strafe's side out of an ally's line of fire (StrafeTargetManeuverV2.java:164-293, RC7; none while the target is
 * overloaded / venting over 3 s more): for each ally at least our size within 4000 with a target, its fire line (from
 * just behind it, 10000 along its bearing to its target, from our position: vanilla's endpoint); where our lateral
 * line (facing +-90, 10000 each way) crosses it within both radii + min(150, a third of our top speed) of us and
 * inside its longest range + radii of it, the biggest such ally (then the nearest crossing to it) sets the side:
 * +1 when it crosses on our left.
 */
internal fun VanillaSim.allySide(a: Agent, t: Tgt): Int {
    if (t.overloadLeft() > 3f || (t.venting() && t.ventLeft() > 3f)) return 0
    var best = 0f; var side = 0
    val ax = a.body.x; val ay = a.body.y
    val fr = Math.toRadians((a.body.facing + 90f).toDouble())
    val lx = cos(fr).toFloat() * 10000f; val ly = sin(fr).toFloat() * 10000f
    for (e in agents) {
        if (e === a || e.owner != a.owner || !alive(e) || e.ord() < a.ord()) continue
        if (abs(e.body.x - ax) > 4000f || abs(e.body.y - ay) > 4000f) continue
        // (its maneuver target, a fighter too: StrafeTargetManeuverV2.java:195-200, RC7)
        val et = targetOf(e)
        val tt = if (et >= 0) agents[et].body else if (!e.cat && e.ftgt >= 0) fighterList[e.ftgt].body else continue
        val ar = Math.toRadians(angleOf(tt.x - e.body.x, tt.y - e.body.y).toDouble())
        val ux = cos(ar).toFloat(); val uy = sin(ar).toFloat()
        val back = a.ship.collisionRadius + e.ship.collisionRadius + 50f
        val px = e.body.x - ux * back; val py = e.body.y - uy * back
        val qx = ax + ux * 10000f - px; val qy = ay + uy * 10000f - py
        var left = true
        var s = segHit(ax, ay, lx, ly, px, py, qx, qy)
        if (s < 0f) { left = false; s = segHit(ax, ay, -lx, -ly, px, py, qx, qy) }
        if (s < 0f) continue
        val dMe = s * 10000f
        if (dMe > e.ship.collisionRadius + a.ship.collisionRadius + min(150f, a.lim.maxSpeed * 0.33f)) continue
        val ix = ax + (if (left) lx else -lx) * s; val iy = ay + (if (left) ly else -ly) * s
        val dAlly = length(ix - e.body.x, iy - e.body.y)
        if (dAlly > (e.shooter?.maxRange ?: e.ship.weaponReach) + a.ship.collisionRadius + e.ship.collisionRadius) continue
        val score = 10000f * e.ord() - dAlly
        if (score > best) { best = score; side = if (left) 1 else -1 }
    }
    return side
}

/** Where segment (p, p + r) meets segment (q, q + s): the fraction along the first, or -1 when they don't meet. */
internal fun segHit(px: Float, py: Float, rx: Float, ry: Float, qx: Float, qy: Float, sx: Float, sy: Float): Float {
    val den = rx * sy - ry * sx
    if (abs(den) < 1e-6f) return -1f
    val wx = qx - px; val wy = qy - py
    val t = (wx * sy - wy * sx) / den
    val u = (wx * ry - wy * rx) / den
    return if (t in 0f..1f && u in 0f..1f) t else -1f
}

/**
 * The strafe's in-danger flag (`ØÓ0000`, StrafeTargetManeuverV2.java:495-545, RC7), every frame: overloaded or venting
 * for over 2 s more; low hull (under 150 x size) with flux >= 0.8 or the shield down; a shield that is down (not in a
 * safe vent hold) with a biggest threat; or no shield at over 0.95 flux. Then only with the eval's incoming damage
 * (HAS_INCOMING_DAMAGE) or a threat level over 0.05 not all passive, and a biggest threat (the threat evaluator's highest
 * weight) whose reach covers us by both radii (:528-536: distance + radii over its reach clears it); a front shield
 * needs armor over 50 x size, a phase ship flux >= 0.85, a ship with neither shield nor cloak the orbit update's coin
 * ([Agent.strafeRoll], `ÔÔ0000`, :369). It blocks the close-in branch and backs the ship off.
 * The sim took any enemy's reach + radii: at the capture10 snapshots it was set for 898 strafes, vanilla for 168.
 */
internal fun VanillaSim.inDanger(a: Agent, time: Float): Boolean {
    val st = a.stepper ?: return false
    val def = a.def ?: return false
    val shield = def.shield != ShieldKind.NONE
    val flux = a.flux()
    val lowHull = st.hull < 150f * a.ord()
    val over = a.overloadLeft() > 2f || (a.venting() && a.ventLeft() > 2f)
    val vs = vsOf(a)
    threatEval(a, time)
    // the heaviest entry, a fighter's too (_c57.Ò00000)
    val p = vs.primaryCode
    var d = over || (lowHull && (flux >= 0.8f || !st.shieldUp)) ||
        (shield && !st.shieldUp && time >= a.safeVentUntil && p != -1) || (!shield && flux > 0.95f)
    if (!d || p == -1) return false
    if (!vs.hasIncoming && !(vs.threatLevel() > 0.05f && !vs.allPassiveA)) return false
    if (def.shield == ShieldKind.FRONT && (def.armor?.rating ?: 0f) <= 50f * a.ord()) return false
    if (a.phased) return false
    // (isReallyPhaseShip: a damper "phase" ship such as the Vanguard is not one; older snapshots: isPhaseShip)
    if ((a.ship.reallyPhaseShip ?: a.ship.isPhaseShip) && flux < 0.85f) return false
    if (!shield && !a.ship.isPhaseShip && !a.strafeRoll) return false
    if (p < -1) {
        val f = fighterList[-2 - p]
        return length(f.body.x - a.body.x, f.body.y - a.body.y) + a.ship.collisionRadius + f.ship.collisionRadius <= vs.fReach[-2 - p]
    }
    val e = agents[p]
    return dist(a, e) + a.ship.collisionRadius + e.ship.collisionRadius <= vs.reach[p]
}

/** The strafe maneuver each step: hold, press, back-off, then the movement branch (movement.md §4.3-4.6). */
internal fun VanillaSim.strafe(a: Agent, time: Float) {
    val t = tgtOf(a)!!
    a.inDanger = inDanger(a, time)
    val d = dist(a, t)
    val radii = radii(a, t)
    val holdBase = a.range + radii
    val helplessT = t.disabled(3f, 4f)
    val cr = a.ship.backOff?.crOffset ?: 0f
    val thr = backOffThreshold(a, t)
    missileCover(a, t, time)
    // (the corner stand-off comes through BACK_OFF and BACK_OFF_MIN_RANGE from the behaviour module: [cornerBackOff])
    var backOff = time < a.backOffFlagUntil
    if ((a.flux() > 0.9f + 0.2f * cr || a.hard() > thr) && !helplessT) backOff = true
    if (a.badTarget) backOff = true
    var fluxDisadv = false
    if (!helplessT) {
        if (a.flux() > t.flux() + 0.1f + cr && a.flux() > 0.5f + cr) fluxDisadv = true
        val tSmaller = t.ord() < a.ord()
        // (b) the hard-flux lead: on a phase attack run only above half hard flux (StrafeTargetManeuverV2.java:927-932)
        if (a.hard() > t.hard() + 0.25f + cr && !tSmaller && a.flux() > t.flux() + 0.1f &&
            hardLeadCounts(a.vs?.attackRun == true, a.hard())) fluxDisadv = true
        // (c) the sticky retreat (StrafeTargetManeuverV2:931-940): backing off over half of the last 5 s and the
        // nearest enemy's distance opening over 10 s or 2 s
        if (a.backingHist.mean(5f) > 0.5f &&
            (a.nearestHist.slope(10f) > 0f || a.nearestHist.slope(2f) > 0f) && !tSmaller && a.flux() > 0.015f &&
            (a.hard() > t.hard() || a.hard() < 0.2f)) fluxDisadv = true
    }
    // the missile part's verdict replaces the ships' when it applies (StrafeTargetManeuverV2.java:645-660: the missile
    // in place of the biggest other threat decides it; the facing turned onto the missile clears it, covered)
    val covers = (if (a.mslShift.isNaN() && a.mslBase.isNaN()) a.covers else a.mslCovers) || a.reckless
    if (a.enemiesBehind && !a.reckless && (fluxDisadv || !covers)) backOff = true
    if (a.info?.automated == true && !a.down()) backOff = false
    if (a.down() && !a.doNotBackOff(time)) backOff = true
    if (a.doNotBackOff(time)) { backOff = false; fluxDisadv = false }
    // the safe-vent hold: steady and bolder ships about to vent park just outside the target's reach (§4.5)
    var ventHold = false
    // (StrafeTargetManeuverV2.java:976-1023, RC7: reckless / aggressive / steady or moving in to harass, allowed by
    // pickManeuver, SAFE_VENT, no bad target, not avoiding the border, covered; the target's missiles and any hostile
    // missile arrive after the vent + 1 s)
    if ((a.aggressive || a.personality == "steady" || time < a.harassMoveInUntil) && a.ventStandoff &&
        time < a.safeVentUntil && a.flux() > 0.1f && !a.badTarget && covers && time >= a.borderUntil &&
        ventStandoffSafe(a, t, d)) {
        ventHold = true
        backOff = false; fluxDisadv = false
    }
    // the hold distance, pressing in when the target's flux is above ours (×0.25 for defensive personalities)
    var hold = holdBase
    if (ventHold) {
        hold = t.threatRange() + radii
        if (hold > holdBase && t.down()) hold = holdBase
    } else if (!backOff) {
        val sizeDiff = t.ord() - a.ord()
        val k = when { sizeDiff <= 0 -> 4f; sizeDiff == 1 -> 2f; else -> 1f }
        var press = 200f * min(1f, max(0f, t.flux() - a.flux()) * k)
        if (a.defensive) press *= 0.25f
        hold = max(200f + radii, holdBase - press)
    }
    // a phase ship (not a capital, not down) beyond half its hold engages (StrafeTargetManeuverV2.java:1023)
    // (isPhaseShip there is the hull spec's flag, StrafeTargetManeuverV2.java:1031: not a damper in the phase slot)
    if ((a.ship.reallyPhaseShip ?: a.ship.isPhaseShip) && !a.down() && a.ship.hullClass != HullClass.CAPITAL && d > 0.5f * hold) ventHold = true
    // out of a nearly dead target's blast (StrafeTargetManeuverV2.java:1064-1087): its explosion + 200 (400 when it
    // closes over 20 on us unshielded) x (1 - hull / 0.35), x (0.5 + 0.5 flux) behind a raised shield
    var blast = 0f
    val hl = hullLevelOf(t)
    if (hl < 0.35f) {
        val shieldOn = a.def?.shield != ShieldKind.NONE && a.stepper?.shieldUp == true
        val x = if (closing(t, a) > 20f && (!shieldOn || a.flux() > 0.95f)) 400f else 200f
        blast = a.ship.collisionRadius + (t.ship.explosionRadius + x * (1f - hl / 0.35f)) * (if (shieldOn) 0.5f + 0.5f * a.flux() else 1f)
        hold = max(hold, blast)
    }
    // the phase AI's attack run (StrafeTargetManeuverV2.java:1093-1128): cloaked, not backing off or at a flux
    // disadvantage, it closes to (its bearing's turn to the point behind the target) / 170 x radii + 10; in a good spot
    // it holds at max(200 + radii, min(R, max(R / 2, its turn radius at half speed)))
    val vs = a.vs
    if (vs != null && vs.attackRun) {
        if (a.phased && !backOff && !fluxDisadv) {
            val back = Math.toRadians((t.body.facing + 180f).toDouble())
            val bx = t.body.x + cos(back).toFloat() * 5000f; val by = t.body.y + sin(back).toFloat() * 5000f
            val turn = abs(shortestRotation(angleOf(bx - a.body.x, by - a.body.y), angleOf(t.body.x - a.body.x, t.body.y - a.body.y)))
            hold = turn / 170f * radii + 10f
        }
    } else if (vs != null && vs.goodSpot) {
        val spd = max(10f, a.lim.maxSpeed * 0.5f)
        val turnR = max(holdBase * 0.5f, (spd / Math.toRadians(t.ship.maxTurnRate.toDouble())).toFloat())
        hold = max(200f + radii, min(holdBase, turnR))
    }
    // BACK_OFF_MIN_RANGE clamps the hold (movement.md:265): the corner stand-off, a lidar array's ([lidarFlags])
    // (plus the target's longest wing range over 1,500: N.java:315-323)
    if (time < a.backOffMinUntil) hold = max(hold, a.backOffMinRange)
    val big = a.ship.hullClass == HullClass.CRUISER || a.ship.hullClass == HullClass.CAPITAL
    val engage = ventHold || (!backOff && !a.down()) || (d >= hold && big)
    if (backingOffFlag(backOff, fluxDisadv, ventHold)) a.backingOffUntil = time + 0.5f
    a.backingOff = time < a.backingOffUntil
    SimDebug.ship?.let { pre -> if (a.id.startsWith(pre) && ((time / DT).toInt() % 10 == 0)) SimDebug.out(
        "  strafe t+%.1f %s -> %s d %.0f hold %.0f backOff %s (flag %s, flux %.2f hard %.2f thr %.2f, badTarget %s, enemiesBehind %s covers %s fluxDisadv %s inDanger %s) engage %s ventHold %s".format(
        time, a.id.take(8), t.id.take(8), d, hold, backOff, time < a.backOffFlagUntil, a.flux(), a.hard(), thr, a.badTarget,
        a.enemiesBehind, covers, fluxDisadv, a.inDanger, engage, ventHold)) }
    mobility(a, time, if (engage) d > hold + 500f else inEnemyReach(a))
    strafeMove(a, t, time, d, hold, blast, engage, backOff, helplessT, covers, fluxDisadv)
}

/**
 * The heading the strafe reports to the ship system AI (StrafeTargetManeuverV2.Ó00000(true), :684-737, RC7; read by
 * BasicShipAI.java:369-372 into the flocking AI, whose speed is the effective top speed): its escape heading while
 * backing away ([Agent.backDir]) or crowded, or (not in [assaultMode], not down) while the incoming-ordnance assessor
 * sees danger ([evalDanger]); sideways (facing -+ 90) while it strafes out of an ally's line of fire; the escape heading
 * phased inside the hold; else its aim heading at the target. Not its thrust: the jets AI (W.java:136-152) compares
 * this wish with the velocity. Only for a ship with a mobility system (the only reader).
 */
internal fun VanillaSim.strafeJetHeading(a: Agent, t: Tgt, time: Float, d: Float, backOff: Boolean, lead: Float): Float {
    if (a.mob == null) return Float.NaN
    fun escape() = escapeHeading(a, t, fleeWant(a, t, lead), backOff, time)
    if (a.backDir || a.crowded) return escape()
    if (!assaultMode(a) && !a.down() && evalDanger(a, time)) return escape()
    if (a.allySide > 0) return a.body.facing - 90f
    if (a.allySide < 0) return a.body.facing + 90f
    if (a.phased && d < a.range + radii(a, t)) return escape()
    return lead
}

/**
 * The incoming-ordnance assessor's danger flag (C.java:179-190, 400-410, RC7: BasicShipAI's eval, every 0.05-0.1 s):
 * what is coming within 2,500 ([dangerNear]) over half the armor rating or a quarter of the hull.
 */
internal fun VanillaSim.evalDanger(a: Agent, time: Float): Boolean {
    if (time >= a.evalNext) {
        a.evalNext = time + 0.075f
        a.evalDanger = dangerNear(a, time, incomingOf(a), 2500f)
    }
    return a.evalDanger
}

/**
 * The strafe's BACKING_OFF flag (set with DO_NOT_PURSUE): a back-off or a flux disadvantage, unless the ship engages
 * anyway in the safe-vent hold or as a phase ship beyond half its hold (StrafeTargetManeuverV2.java:1032-1041, RC7).
 * Not "not engaged": a flux disadvantage alone sets it, and a phase ship closing in never has it (trace shares per hull
 * now match: Pegasus 0.09 -> 0.22, real 0.24; Harbinger 0.41 -> 0.03, real 0.04).
 */
internal fun backingOffFlag(backOff: Boolean, fluxDisadv: Boolean, ventHold: Boolean) = (backOff || fluxDisadv) && !ventHold

/**
 * The strafe's movement (StrafeTargetManeuverV2.java:1197-1427, RC7): engaged, the helpless rush, the close-in band
 * (forward beyond hold + 20, strafing toward the bearing when off by 60, the ally side first), or backing away
 * (inside hold - 100, a bad target, no cover, flux disadvantage, or in danger from a target that threatens us): away
 * from the bearing (through the escape gap with enemies behind) unless nose-on, then backwards; then the strafe side.
 * Not engaged: the escape heading, or away from the target skewed 15 deg (ally side, centroid side, orbit side).
 */
private fun VanillaSim.strafeMove(a: Agent, t: Tgt, time: Float, d: Float, hold: Float, blast: Float, engage: Boolean,
                                  backOff: Boolean, helplessT: Boolean, covers: Boolean, fluxDisadv: Boolean) {
    val dt = DT * a.tm()
    val radii = radii(a, t)
    val holdBase = a.range + radii
    // facing: the lead point, offset toward the broadside, capped (§4.8)
    val lead = leadBearing(a, t)
    val cap = if (d > holdBase) max(30f, 80f - 30f * (d - holdBase) / max(1f, a.ship.collisionRadius)) else 80f
    // a front shield shifts toward the biggest other threat (StrafeTargetManeuverV2.java:647-660); a crowded ship
    // whose broadside side matches faces away from its escape heading (:744-776)
    val base = if (!a.mslBase.isNaN()) a.mslBase else lead + (if (a.mslShift.isNaN()) a.coverShift else a.mslShift)
    var desiredFacing = base + a.broadside.coerceIn(-cap, cap)
    if (a.crowded && !a.escapeCentre.isNaN()) {
        val s = shortestRotation(a.escapeCentre + 180f, angleOf(t.body.x - a.body.x, t.body.y - a.body.y))
        if ((a.broadside < -5f && s > 0f) || (a.broadside > 5f && s < 0f)) desiredFacing = a.escapeCentre + 180f
    }
    desiredFacing = aitOverrideFacing(a, t, desiredFacing)
    val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    val rate = bearingRate(a, t)
    // one command per sim, cleared each use (nothing keeps it past applyAndTurn; perf: one allocation per strafe step)
    val cmd = strafeCmd
    cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false; cmd.jetHeading = Float.NaN
    cmd.jetHeading = strafeJetHeading(a, t, time, d, backOff, lead)
    if (engage) {
        var strafedToTurn = false
        var approaching = false
        val off = abs(shortestRotation(a.body.facing, bearing))
        val turnLeft = if (a.allySide != 0) a.allySide >= 0 else shortestRotation(a.body.facing, bearing) > 0f
        val vs = a.vs
        if (!backOff && vs != null && vs.attackRun && !vs.goodSpot && d < 2f * radii) {
            // the attack run's last leg: toward the point 5,000 behind the target (StrafeTargetManeuverV2.java:1186-1198);
            // no strafe side after it (that part is the other branch's, :1199-1384): sideways thrust kept the Shade
            // hovering 60-80 su in front of its Shrike, capture10 seed 8 at 1199.7 (vanilla flew through to d 12)
            val back = Math.toRadians((t.body.facing + 180f).toDouble())
            moveInDirection(a, angleOf(t.body.x + cos(back).toFloat() * 5000f - a.body.x,
                t.body.y + sin(back).toFloat() * 5000f - a.body.y), cmd)
            applyAndTurn(a, cmd, desiredFacing, dt, time, rate)
            return
        } else if (helplessT && d > blast && d > 200f + radii && !a.badTarget && covers && !fluxDisadv) {
            cmd.fwd = true
            approaching = true
            if (off > 60f) { if (turnLeft) cmd.left = true else cmd.right = true; strafedToTurn = true }
        } else if (d >= hold - 100f && !a.badTarget && covers && !fluxDisadv && !a.inDanger) {
            if (d > hold + 20f && time < a.borderUntil) {
                // AVOIDING_BORDER: toward the map centre (StrafeTargetManeuverV2.java:1218-1224)
                moveInDirection(a, angleOf(-a.body.x, -a.body.y), cmd)
                applyAndTurn(a, cmd, desiredFacing, dt, time, rate)
                return
            } else if (d > hold + 20f) {
                approaching = true
                val hr = Math.toRadians(lead.toDouble())
                if (cos(hr).toFloat() * a.body.vx + sin(hr).toFloat() * a.body.vy < 1.05f * a.lim.maxSpeed) {
                    if (off > 60f) { if (turnLeft) cmd.left = true else cmd.right = true; strafedToTurn = true }
                    if (off < 85f) cmd.fwd = true
                }
            }
        } else if (!a.doNotBackOff(time) && (d < hold - 100f || a.badTarget || !covers || fluxDisadv ||
                (a.inDanger && enemyThreat(a, t, d, time) > 0f))) {
            if (abs(shortestRotation(bearing, a.body.facing)) >= 30f || a.enemiesBehind) {
                val away = if (a.enemiesBehind) escapeHeading(a, t, fleeWant(a, t, lead), backOff, time) else bearing + 180f
                moveInDirection(a, away, cmd)
                applyAndTurn(a, cmd, desiredFacing, dt, time, rate)
                return
            }
            cmd.back = true
        }
        if (abs(shortestRotation(desiredFacing, a.body.facing)) <= 45f && !strafedToTurn) {
            val side = strafeSide(a, t, helplessT, approaching, d, dt, time)
            if (side >= 0) cmd.right = true else cmd.left = true
        }
    } else if (a.enemiesBehind || a.badTarget || !covers) {
        moveInDirection(a, escapeHeading(a, t, fleeWant(a, t, lead), backOff, time), cmd)
    } else {
        val side = if (a.allySide != 0) -a.allySide else if (a.sideCentroid != 0) -a.sideCentroid else a.orbitSide
        moveInDirection(a, lead + 180f + side * (if (time < a.borderUntil) 45f else 15f), cmd)
    }
    applyAndTurn(a, cmd, desiredFacing, dt, time, rate)
}

/** The escape heading's wish (§4.7, before the gap search): sideways-away, 110 deg off the target (150 deg while down). */
private fun VanillaSim.fleeWant(a: Agent, t: Tgt, lead: Float): Float {
    var side = a.sideCentroid
    if (side == 0) side = if (shortestRotation(lead, angleOf(a.body.vx - t.body.vx, a.body.vy - t.body.vy)) >= 0f) -1 else 1
    val off = if (a.down()) 60f else if (a.sideCentroid == 0) 45f else 20f
    return lead - side * (90f + off)
}

/**
 * The escape heading's gap search (movement.md §4.7), every 0.5-1 s or when the back-off changes: arcs blocked by
 * allies within 300 + radii (their angular size) and by enemies within 1800 + radii (radius + 200 + min(1000, threat
 * range + distance), no pad within radii + 100, capped at 210 deg), for ships at most two sizes smaller; [want] is
 * clamped into the widest free gap's centre +- a quarter of its width (half for a frigate target). No gap: retried
 * without the padding; still none: [want]. AVOIDING_BORDER: the map centre instead of [want], within 0.75 of the gap.
 */
internal fun VanillaSim.escapeHeading(a: Agent, t: Tgt, want: Float, backOff: Boolean, time: Float): Float {
    if (time >= a.escapeNext || backOff != a.escapeFor) {
        a.escapeNext = time + 0.5f + 0.5f * a.phase
        a.escapeFor = backOff
        val g = widestGap(a, true) ?: widestGap(a, false)
        a.escapeCentre = g?.first ?: Float.NaN
        a.escapeWidth = g?.second ?: 0f
    }
    // AVOIDING_BORDER: the wish is the map centre's bearing, kept within 0.75 of the gap (no gap: the centre itself)
    // (StrafeTargetManeuverV2.java:1548-1564, RC7); without it a ship backing off at the edge left the map (vv2 seed 1)
    val border = time < a.borderUntil
    val wish = if (border) angleOf(-a.body.x, -a.body.y) else want
    val centre = a.escapeCentre
    if (centre.isNaN()) return wish
    val width = a.escapeWidth
    val k = if (border) 0.75f else if (t.ship.hullClass == HullClass.FRIGATE) 0.5f else 0.25f
    val lim = k * width / 2f
    val diff = shortestRotation(centre, wish)
    return centre + diff.coerceIn(-lim, lim)
}

/** The widest free gap around [a] (1-degree bins): its centre and width in degrees, or null when none. */
internal fun VanillaSim.widestGap(a: Agent, padded: Boolean): Pair<Float, Float>? {
    val blocked = BooleanArray(360)
    val rs = a.ship.collisionRadius
    for (e in agents) {
        if (e === a || !alive(e) || e.ord() < a.ord() - 2) continue
        val r = e.ship.collisionRadius
        val d = dist(a, e)
        val ally = e.owner == a.owner
        if (ally && d > 300f + rs + r) continue
        if (!ally && (e.owner !in 0..1 || d > 1800f + rs + r)) continue
        val pad = if (ally || !padded || d < rs + r + 100f) 0f else 200f + min(1000f, e.threatRange() + d)
        val width = min(210f, 2f * (r + pad) / (2f * Math.PI.toFloat() * max(1f, d)) * 360f)
        val c = angleOf(e.body.x - a.body.x, e.body.y - a.body.y)
        val from = Math.floorMod((c - width / 2f).toInt(), 360)
        val n = ceil(width).toInt().coerceAtLeast(1)
        for (j in 0 until n) blocked[(from + j) % 360] = true
    }
    if (blocked.all { it }) return null
    if (blocked.none { it }) return null
    // the longest circular run of free bins
    val start = blocked.indexOfFirst { it }
    var best = 0; var bestFrom = 0; var run = 0; var runFrom = 0
    for (j in 1..360) {
        val b = (start + j) % 360
        if (!blocked[b]) { if (run == 0) runFrom = b; run++; if (run > best) { best = run; bestFrom = runFrom } } else run = 0
    }
    return normalizeAngle(bestFrom + best / 2f) to best.toFloat()
}

/**
 * The shield's cover of the biggest other threat (StrafeTargetManeuverV2.java:557-661, RC7), on the slow update: of
 * the threat evaluator's entries other than the target (ships, and fighters within 3,000: _c57.java:467) whose reach +
 * radii + 500 is at least the target's distance (vanilla compares with the target's), the biggest active (not passive)
 * one whose biggest hit (the entry's Ó00000: [VsState.hit], [fighterHit]) is at least 0.2 x our armor toward it (90
 * deg; any, at low hull); it is covered when within 0.6 x (shield arc - 20) of the lead bearing (no shield, full arc:
 * always; reckless mode: always). A front shield turns toward it by min(off - cover / 2, cover / 2)
 * ([Agent.coverShift]). Not modelled: the missile-avoidance heading's part (the flocking AI's dodge).
 */
internal fun VanillaSim.shieldCovers(a: Agent, t: Tgt, time: Float): Boolean {
    a.coverShift = 0f
    val def = a.def ?: return true
    if (def.shield == ShieldKind.NONE || def.shieldArc >= 360f) return true
    val cover = max(0f, 0.6f * (def.shieldArc - 20f))
    val lead = leadBearing(a, t)
    val dT = dist(a, t)
    val lowHull = (a.stepper?.hull ?: Float.MAX_VALUE) < 150f * a.ord()
    threatEval(a, time)
    val vs = vsOf(a)
    var best = 0f; var bestB = 0f
    for (e in agents) {
        if (e === t.agent || e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        if (e.threatRange() + a.ship.collisionRadius + e.ship.collisionRadius + 500f < dT) continue
        val k = e.index
        if (!vs.listed[k] || vs.passive[k] || vs.w[k] <= best) continue
        val b = angleOf(e.body.x - a.body.x, e.body.y - a.body.y)
        if (!lowHull && vs.hit[k] < 0.2f * armorToward(a, b, 90f)) continue
        best = vs.w[k]; bestB = b
    }
    val fs = fighterList
    for (fk in fs.indices) {
        val f = fs[fk]
        if (f.dead || f === t.fighter || f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
        val dx = f.body.x - a.body.x; val dy = f.body.y - a.body.y
        if (length(dx, dy) > 3000f) continue
        if (fighterReach(a, fk) + a.ship.collisionRadius + f.ship.collisionRadius + 500f < dT) continue
        val w = fighterEntry(a, fk, time)
        // a fighter's entry is active when negative ([fighterEntry]); a passive one is skipped
        if (w >= 0f || -w <= best) continue
        val b = angleOf(dx, dy)
        if (!lowHull && fighterHit(a, fk) < 0.2f * armorToward(a, b, 90f)) continue
        best = -w; bestB = b
    }
    if (best <= 0f) return true
    val off = abs(shortestRotation(lead, bestB))
    if (def.shield == ShieldKind.FRONT) a.coverShift = max(0f, min(off - cover / 2f, cover * 0.5f)) * Math.signum(shortestRotation(lead, bestB))
    if (off > cover) {
        if (a.reckless) { a.coverShift = 0f; return true }
        return false
    }
    return true
}

/**
 * The cover's missile part (StrafeTargetManeuverV2.java:619-660, RC7), every step: with a shield, the collision
 * module's missile direction ([missileDir], through the flocking AI) when the eval sees danger or it lies within the
 * cover arc (0.6 x (active arc - 20): none with the shield down) of the lead bearing. It replaces the biggest other
 * threat (a front shield shifts toward it by min(off - cover / 2, cover / 2), covered when within the cover) when the
 * target is not passive and (the target is a listed active threat, or the missile is within the cover, or no danger);
 * otherwise a front shield's facing base turns to the missile itself (covered). Outside the cover in danger: BACK_OFF
 * for 0.1 s. Before this the sim's cover only looked at ships (a Pegasus under its target's Hydras turned 35 deg off;
 * the sim held the bearing).
 */
internal fun VanillaSim.missileCover(a: Agent, t: Tgt, time: Float) {
    a.mslShift = Float.NaN; a.mslBase = Float.NaN; a.mslCovers = true
    val def = a.def ?: return
    if (def.shield == ShieldKind.NONE) return
    val md = missileDir(a)
    if (md.isNaN()) return
    val arc = a.stepper?.activeArc ?: def.shieldArc
    val cover = if (arc >= 360f) 360f else max(0f, 0.6f * (arc - 20f))
    val lead = leadBearing(a, t)
    val off = abs(shortestRotation(lead, md))
    val danger = evalDanger(a, time)
    val vs = vsOf(a)
    val k = t.agent?.index ?: -1
    val case = missileCoverCase(off, cover, danger, k >= 0 && vs.listed[k] && !vs.passive[k], k >= 0 && vs.passive[k])
    if (case == MSL_NONE) return
    // outside the cover in danger: BACK_OFF for 0.1 s, unless already flagged (:637-639)
    if (off > cover && danger && time >= a.backOffFlagUntil) a.backOffFlagUntil = time + 0.1f
    if (case == MSL_REPLACE) {
        a.mslCovers = off <= cover || a.reckless
        // uncovered in reckless mode: covered, no shift (:655-658)
        a.mslShift = if (def.shield == ShieldKind.FRONT && (off <= cover || !a.reckless))
            max(0f, min(off - cover / 2f, cover * 0.5f)) * Math.signum(shortestRotation(lead, md)) else 0f
    } else if (def.shield == ShieldKind.FRONT) a.mslBase = md
    else a.mslShift = 0f
}

internal const val MSL_NONE = 0
internal const val MSL_REPLACE = 1
internal const val MSL_FACE = 2

/**
 * Which way the strafe's missile cover goes (StrafeTargetManeuverV2.java:625-640): none when the eval sees no danger
 * and the missile lies outside the cover; else it replaces the biggest other threat ([MSL_REPLACE]) when the target
 * isn't passive and (it is a listed active threat, or the missile is within the cover, or no danger); else the facing
 * base turns onto the missile ([MSL_FACE], covered).
 */
internal fun missileCoverCase(off: Float, cover: Float, danger: Boolean, activeT: Boolean, passiveT: Boolean): Int = when {
    !danger && off >= cover -> MSL_NONE
    (activeT || off <= cover || !danger) && !passiveT -> MSL_REPLACE
    else -> MSL_FACE
}

/**
 * The strafe's crowd check (StrafeTargetManeuverV2.java:418-452, RC7), on the slow update: enemies (size >= own - 2)
 * in the front and back halves (around the lead bearing) within the hold + 250 x (size + 1), less allies within
 * min(hold, 1000), over 1 net; or two such enemies; or overloaded / venting. Crowded, it also sets the back-off
 * direction flags ([Agent.backDir], [Agent.pressDir], kept until the next crowded update): one enemy ahead and two
 * behind: neither; inside 0.8 x the hold or two ahead: back away; beyond the hold: press on; else neither. A ship in
 * [assaultMode] (not down) presses on and is not crowded. (The caller drops it without a strafe side.)
 */
internal fun VanillaSim.crowded(a: Agent, t: Tgt): Boolean {
    val lead = leadBearing(a, t)
    val hold = a.range + radii(a, t)
    val far = hold + 250f * (a.ord() + 1)
    val near = min(hold, 1000f)
    var ef = 0; var eb = 0; var af = 0; var ab = 0
    for (e in agents) {
        if (e === a || !alive(e) || e.owner !in 0..1 || e.ord() < a.ord() - 2) continue
        val d = dist(a, e)
        val front = abs(shortestRotation(lead, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= 90f
        if (e.owner != a.owner) { if (d <= far) { if (front) ef++ else eb++ } }
        else if (d <= near) { if (front) af++ else ab++ }
    }
    if (!(ef - af + eb - ab > 1 || ef + eb >= 2 || a.down())) return false
    val d = dist(a, t)
    a.backDir = !(ef == 1 && eb >= 2) && (d < 0.8f * hold || ef >= 2)
    a.pressDir = !(ef == 1 && eb >= 2) && !a.backDir && d > hold
    if (assaultMode(a) && !a.down()) { a.backDir = false; a.pressDir = true; return false }
    return true
}

/**
 * OO0O.private (OO0O.java:3560-3568, RC7): full assault, an intercept or (not a carrier) strike order, or reckless; not
 * a non-combat ship.
 */
internal fun assaultMode(a: Agent): Boolean {
    val inf = a.info ?: return a.reckless
    return (inf.fullAssault || inf.assignment == "INTERCEPT" || (inf.assignment == "STRIKE" && !inf.carrier) || a.reckless ||
        a.personality == "reckless") && !inf.nonCombatOrders
}

/**
 * The safe-vent stand-off's missile tests (StrafeTargetManeuverV2.java:992-997, RC7): the target's guided missiles
 * (DO_NOT_AIM / GUIDED_POOR, with ammo) would arrive after the vent + 1 s, and no hostile missile arrives within it.
 */
internal fun VanillaSim.ventStandoffSafe(a: Agent, t: Tgt, d: Float): Boolean {
    val st = a.stepper ?: return true
    val ventT = st.flux / max(1f, a.def?.ventRate ?: 1f)
    var eta = Float.MAX_VALUE
    val close = closing(t, a)
    for (w in t.shooter?.weapons ?: emptyList()) {
        if (w.missile == null || w.aimHint != 1 || w.ammo == 0) continue
        eta = min(eta, max(0f, (d - t.ship.collisionRadius) / max(1f, w.speed + close)))
    }
    return eta > ventT + 1f && missileThreats(a, ventT + 1f) <= 0
}

/**
 * decisions.md §4.2 (N.java:236-306, RC7): too far ahead of friends fighting the same target (steady, cautious, timid
 * vs bigger ships), unless the target is disabled or phased at over 0.8 flux, it is faster than us + 30 (its cruise
 * speed, x2 for a phase ship under 0.2 hard flux), or we are winning (dealt over 3 x taken and 33 x its size per
 * second over 5 s, hull not low).
 */
internal fun VanillaSim.aheadOfFriends(a: Agent, t: Agent): Boolean {
    val lowHull = (a.stepper?.hull ?: Float.MAX_VALUE) < 150f * a.ord()
    if (a.aggressive && !lowHull) return false
    if (a.ship.isPhaseShip || t.ord() <= a.ord() || t.disabled(3f, 4f) || (t.phased && t.flux() > 0.8f)) return false
    var tSpeed = cruiseWithBoost(t) * (if (t.ship.isPhaseShip && t.hard() < 0.2f) 2f else 1f)
    // OO0O.ÕO0000 (OO0O.java:3571-3582): plus its system's AI hint averageSpeedIncrease (an Aurora's plasma jets +80)
    tSpeed += avgSpeedIncrease(t.ship.system?.id)
    // vs our effective max speed now (getEffectiveMaxSpeed: boost and system effects included, N.java:258)
    if (tSpeed >= a.lim.maxSpeed + 30f) return false
    val dealt = a.dealtHist.mean(5f)
    if (dealt > 3f * a.takenHist.mean(5f) && dealt > 33f * t.ord() && !lowHull) return false
    val behindT = run {
        val dx = a.body.x - t.body.x; val dy = a.body.y - t.body.y; val d = max(1e-3f, length(dx, dy))
        val fx = cos(Math.toRadians(t.body.facing.toDouble())).toFloat(); val fy = sin(Math.toRadians(t.body.facing.toDouble())).toFloat()
        (dx * fx + dy * fy) / d < -0.67f
    }
    if (behindT) return false
    var sw = 0f; var sd = 0f
    for (f in agents) {
        if (f === a || f.owner != a.owner || !alive(f)) continue
        // its target as vanilla reads it (N.java:760-767, RC7: the ship target, the maneuver target, else its nearest
        // enemy ship, OO0O.java:624-653); a friend fighting a fighter fights another target. Before its first pick
        // in the run: the captured ship target or live target (an unpicked -1 counted every friend: a Wolf (H) backed
        // off at t+0 with 19 weight of "friends" behind it, vv8 seed 1)
        if (friendTarget(f) != t.index) continue
        // not non-combat ships, nor its own escorts (directly or through one escort: OO0O.java:2224-2240)
        if (f.info?.nonCombatOrders == true || escortsOf(f, a)) continue
        val df = dist(f, t)
        if (df > 4000f) continue
        val w = f.weight()
        sw += w; sd += w * (df - (f.ranges?.maxGun ?: f.ship.weaponReach))
    }
    if (sw <= 0f) return false
    val avg = sd / sw
    val mine = dist(a, t) - (a.ranges?.maxGun ?: a.ship.weaponReach)
    var thr = when (a.personality) { "cautious" -> 100f; "timid" -> 10f; else -> 300f }
    if (a.def?.shield == ShieldKind.NONE && !a.ship.isPhaseShip) thr *= 0.5f
    return avg - mine > thr && avg > thr
}

/**
 * [f]'s target as the behaviour module reads it (N.o00000, N.java:760-767, RC7), for itself and each friend: its ship
 * target first ([shipTargetCode]), then its maneuver target (before its first pick in the run: the captured live
 * target), else its nearest enemy ship (OO0O.java:624-653). An agent index, -1 none, < -1 a fighter. The maneuver
 * target alone missed the attack plan's target: a Sunder firing at a frigate while its maneuver target was a bigger
 * ship ran the check vs the wrong ship (vv9).
 */
internal fun VanillaSim.friendTarget(f: Agent): Int {
    var c = shipTargetCode(f)
    if (c == -1) c = tgtCode(f)
    if (c == -1 && !f.picked) c = liveCode(f)
    if (c == -1) c = nearestEnemy(f, 0)
    return c
}

/**
 * [a]'s ship target as a code ([tgtCode]): the attack module's plan target (set on a plan's start, cleared on its end:
 * AttackAIModule.java:287-308, RC7; [AttackState.shipTarget]); before the module's first step the snapshot's. Gone
 * (BasicShipAI.java:272-274): -1.
 */
internal fun VanillaSim.shipTargetCode(a: Agent): Int {
    val g = gunFor(a)
    val st = g?.atk?.shipTarget ?: -2
    val id = when {
        st == -2 || g == null -> a.ship.shipTargetId ?: return -1
        st < 0 -> return -1
        else -> g.targets.getOrNull(st)?.target?.shipId ?: return -1
    }
    for (e in agents) if (e.id == id) return if (e.owner != a.owner && alive(e)) e.index else -1
    for (fk in fighterList.indices) if (fighterList[fk].id == id) return if (!fighterList[fk].dead) -2 - fk else -1
    return -1
}

/** [code] ([tgtCode]) as a target seen from [a], or null. */
internal fun VanillaSim.tgtOfCode(a: Agent, code: Int): Tgt? = when {
    code >= 0 -> Tgt(agents[code], null, a, this)
    code <= -2 -> Tgt(null, fighterList[-2 - code], a, this)
    else -> null
}

/**
 * Vanilla's cruise speed (OO0O.ÕO0000's getCruiseSpeed, ship/H.java:573-580, RC7): the max speed with the zero-flux
 * boost whether it is on or not, and with whatever system effect is on now.
 */
internal fun cruiseWithBoost(t: Agent): Float = t.lim.maxSpeed + if (t.baseLim === t.boostedLim) 0f else t.boostSpeed

/** [f] escorts [a], directly or by escorting one of its escorts (OO0O.super(Ship, Ship, depth < 2), RC7). */
internal fun VanillaSim.escortsOf(f: Agent, a: Agent): Boolean {
    if (f.mv != MV_ESCORT || f.escortee < 0) return false
    if (f.escortee == a.index) return true
    val g = agents[f.escortee]
    return g.mv == MV_ESCORT && g.escortee == a.index
}

/**
 * Which way to strafe (+1 right; StrafeTargetManeuverV2.java:1286-1381, RC7): out of an ally's line of fire, else away
 * from the enemy centroid's side, else (in front of the target, not much bigger) the orbit side when "offensive"
 * (smaller target; same size at flux <= 0.65; bigger at <= 0.35 vs >= 0.75; more flux left; shielded or behind it
 * each), not at low hull, not when it closes faster than 0.67 x the relative speed or that speed is under 20; forced
 * offensive outside its reach on the strafe's 50 % coin (or always when it isn't a threat), for aggressive ships not under heavy
 * threat, or for a second after approaching while it opens; the other way otherwise. Behind it or vs a much bigger
 * ship: toward its rear.
 */
internal fun VanillaSim.strafeSide(a: Agent, t: Tgt, helplessT: Boolean, approaching: Boolean, d: Float, dt: Float, time: Float): Int {
    // the phase attack run (cloaked) or its good spot replaces the pick (StrafeTargetManeuverV2.java:1358-1371, RC7):
    // within radii + 100 (or uncloaked in the good spot) toward the target's rear, else the raw orbit side
    val vs = a.vs
    if (vs != null && ((vs.attackRun && a.phased) || vs.goodSpot)) {
        if (d <= radii(a, t) + 100f || (!a.phased && vs.goodSpot)) {
            val rel = shortestRotation(t.body.facing, angleOf(a.body.x - t.body.x, a.body.y - t.body.y))
            return if (rel > 0f) 1 else -1
        }
        return if (a.orbitSide >= 0) 1 else -1
    }
    if (a.allySide != 0) return a.allySide
    if (a.sideCentroid != 0) return a.sideCentroid
    val fromNose = abs(shortestRotation(angleOf(a.body.x - t.body.x, a.body.y - t.body.y), t.body.facing))
    val sizeDiff = t.ord() - a.ord()
    var muchBigger = sizeDiff >= 2
    if (a.ship.isPhaseShip) muchBigger = muchBigger || sizeDiff >= 1 || (!t.ship.isPhaseShip && sizeDiff >= 0)
    if (fromNose > 120f || muchBigger) {
        // behind it, or it is much bigger: strafe toward its rear
        val rel = shortestRotation(t.body.facing, angleOf(a.body.x - t.body.x, a.body.y - t.body.y))
        return if (rel > 0f) 1 else -1
    }
    val tf = Math.toRadians(t.body.facing.toDouble())
    val behindT = (cos(tf).toFloat() * (a.body.x - t.body.x) + sin(tf).toFloat() * (a.body.y - t.body.y)) / max(1f, d) < -0.5f
    val cover = a.def?.shield != ShieldKind.NONE || a.ship.isPhaseShip || behindT
    var off = sizeDiff < 0 || (sizeDiff == 0 && a.flux() <= 0.65f && cover) ||
        (sizeDiff > 0 && a.flux() <= 0.35f && t.flux() >= 0.75f && cover) ||
        (a.fluxAvailable() > t.fluxAvailable() && cover)
    if ((a.stepper?.hull ?: Float.MAX_VALUE) < 150f * a.ord()) off = false
    val relSpeed = length(a.body.vx - t.body.vx, a.body.vy - t.body.vy)
    val tClosing = closing(t, a)
    if (tClosing >= 0.67f * relSpeed || relSpeed <= 20f) off = false
    val tThreat = enemyThreat(a, t, d, time)
    // outside its reach (or no threat entry) on the strafe's offensive coin (`ÔÒ0000`, :1318-1324), not the orbit
    // update's 25 % armor coin (`ÔÔ0000`, :369, re-rolled every 0.2-0.4 s: only the turn to armor reads it, :526)
    if (a.offenseCoin && (tThreat <= 0f || d > t.threatRange() + radii(a, t) + 100f)) off = true
    val heavy = a.threat > THREAT_HEAVY
    if (a.aggressive && !heavy && (sizeDiff <= 0 || behindT || helplessT)) off = true
    a.approachT = if (approaching) 1f else max(0f, a.approachT - dt)
    if (a.approachT > 0f && tClosing < 0f && !heavy) off = true
    return if (off) (if (a.orbitFlipped) -a.orbitSide else a.orbitSide) else -a.orbitSide
}

/** movement.md §3.1: greedy thruster choice toward [heading] at full speed. */
internal fun VanillaSim.moveInDirection(a: Agent, heading: Float, cmd: Cmd) {
    val b = a.body; val l = a.lim
    val hr = heading * DEG_TO_RAD
    val hx = cos(hr); val hy = sin(hr)
    val cur = b.vx * hx + b.vy * hy
    val maxS = l.maxSpeed
    val fr = b.facing * DEG_TO_RAD
    val cf = cos(fr); val sf = sin(fr)
    fun gain(dx: Float, dy: Float, acc: Float): Float {
        val k = acc / 60f
        var vx = b.vx + dx * k
        var vy = b.vy + dy * k
        val s2 = vx * vx + vy * vy
        if (s2 >= maxS * maxS && s2 > 0f) { val inv = maxS / sqrt(s2); vx *= inv; vy *= inv }
        return vx * hx + vy * hy - cur
    }
    val gF = gain(cf, sf, l.acceleration)
    val gB = gain(-cf, -sf, l.deceleration)
    val strafeAcc = l.acceleration * l.strafeFactor
    val gL = gain(-sf, cf, strafeAcc)
    val gR = gain(sf, -cf, strafeAcc)
    val best = max(0f, max(max(gF, gB), max(gL, gR)))
    val sum = max(0f, gF) + max(0f, gB) + max(0f, gL) + max(0f, gR)
    fun ok(g: Float) = g > 0f && (g > 0.75f * best || g > 0.33f * sum)
    var n = 0
    if (ok(gF) && gF > gB) { cmd.fwd = true; n++ }
    if (ok(gB) && gB > gF) { cmd.back = true; n++ }
    if (ok(gL) && gL > gR) { cmd.left = true; n++ }
    if (ok(gR) && gR > gL) { cmd.right = true; n++ }
    val speed = b.speed
    if (n < 2 && speed > 1f && (b.vx * hx + b.vy * hy) / speed < 0f) cmd.decel = true
}

/**
 * movement.md §2 (engine physics) and §3.2 (turning to a facing); [rate] is the facing's own turn rate (the target's
 * bearing rate: vanilla's turn helper brakes on the turn rate relative to it, OO0O.java:1275-1306, RC7).
 */
internal fun VanillaSim.applyAndTurn(a: Agent, cmd: Cmd, wantFacing: Float, dt: Float, time: Float, rate: Float = 0f) {
    if (shipOverride != null) overrideMove(a, cmd, time, wantFacing)
    val b = a.body
    var desiredFacing = wantFacing
    if (time < a.avoidUntil) {
        // the system AIs read the flocking AI's heading, which stays the maneuver's while it avoids (BasicShipAI.java:380-386,
        // RC7: flockingAI.Ò00000(sequence.Object()); the avoidance heading goes to the engine AI only, movement/super.java:95-130)
        var jh = cmd.jetHeading
        if (jh.isNaN()) {
            var fx = 0f; var sx = 0f
            if (cmd.fwd) fx += 1f; if (cmd.back) fx -= 1f; if (cmd.left) sx += 1f; if (cmd.right) sx -= 1f
            if (fx != 0f || sx != 0f) jh = b.facing + angleOf(fx, sx)
        }
        avoidSteer(a, cmd)
        cmd.jetHeading = jh
    }
    a.disp?.let { ds ->
        var fx = 0f; var sx = 0f
        if (cmd.fwd) fx += 1f; if (cmd.back) fx -= 1f; if (cmd.left) sx += 1f; if (cmd.right) sx -= 1f
        displacerAI(a, ds, time, if (fx != 0f || sx != 0f) b.facing + angleOf(fx, sx) else Float.NaN, false, a.target)
    }
    a.mob?.let { run ->
        // the maneuver's wished velocity, from its thrust commands, for the jets AI
        var fx = 0f; var sx = 0f
        if (cmd.fwd) fx += 1f; if (cmd.back) fx -= 1f; if (cmd.left) sx += 1f; if (cmd.right) sx -= 1f
        var dvx = Float.NaN; var dvy = Float.NaN
        if (!cmd.jetHeading.isNaN()) {
            val h = cmd.jetHeading * DEG_TO_RAD
            dvx = cos(h) * a.baseLim.maxSpeed; dvy = sin(h) * a.baseLim.maxSpeed
        } else if (fx != 0f || sx != 0f) {
            val f = b.facing * DEG_TO_RAD
            val cf = cos(f); val sf = sin(f)
            val x = fx * cf - sx * sf; val y = fx * sf + sx * cf
            val n = sqrt(x * x + y * y)
            dvx = x / n * a.baseLim.maxSpeed; dvy = y / n * a.baseLim.maxSpeed
        }
        val backOff = a.backingOff || time < a.backOffFlagUntil
        mobilityAI(a, time, a.target, wantFacing, dvx, dvy, !a.backingOff, backOff)
        // the spec's restrictions (burn drive / microburn: thrusters locked, forced forward, no strafing; burn drive:
        // no turning)
        if (run.noAccel) { cmd.fwd = false; cmd.back = false; cmd.decel = false }
        if (run.forward) { cmd.fwd = true; cmd.back = false; cmd.decel = false }
        if (run.noStrafe) { cmd.left = false; cmd.right = false }
        if (run.noTurn) desiredFacing = b.facing
    }
    val mask = (if (cmd.left) 4 else 0) or (if (cmd.right) 8 else 0) or (if (cmd.fwd) 16 else 0) or (if (cmd.back) 32 else 0) or (if (cmd.decel) 64 else 0)
    a.cmdMask = mask
    a.decideFacing = desiredFacing
    a.decideRate = rate
    a.decideReady = true
    applyPhysicsAndTurn(a, mask, desiredFacing, dt, time, rate)
}

/** Pure physics & turn integration for [applyAndTurn] and the 10 Hz [decide] cached step. */
internal fun VanillaSim.applyPhysicsAndTurn(a: Agent, mask: Int, desiredFacing: Float, dt: Float, time: Float, rate: Float) {
    val b = a.body
    val sys = a.ship.system
    val active = a.mob == null && sys != null && time < a.sysActiveUntil
    val base = if (active && sys!!.activeSpeedIncrease > 0f) EngineLimits(a.lim.maxSpeed + sys.activeSpeedIncrease,
        a.lim.acceleration * 2f, a.lim.deceleration * 2f, a.lim.strafeFactor, a.lim.turnAcceleration, a.lim.maxTurnRate)
        else a.lim
    // phased: the ship's own clock runs at x3 (dt above), and PhaseCloakStats cuts its top speed with hard flux
    // (x 0.33 + 0.67 (1 - min(1, hard / 0.5))); a snapshot taken phased has that cut in its captured top speed.
    val l = if (!a.phased || a.info?.phase == null) base
        else EngineLimits(base.maxSpeed * phaseSpeedMult(a.info?.phase, a.hard()) / a.capturedPhaseSpeedMult, base.acceleration,
            base.deceleration, base.strafeFactor, base.turnAcceleration, base.maxTurnRate)
    val maxS = l.maxSpeed
    val maxS2 = maxS * maxS
    fun push(dx: Float, dy: Float, acc: Float, bleed: Float) {
        val k = acc * dt
        b.vx += dx * k
        b.vy += dy * k
        val s2 = b.vx * b.vx + b.vy * b.vy
        if (s2 > maxS2) {
            val s = sqrt(s2)
            val ns = max(maxS, s - bleed * dt)
            val ratio = ns / s
            b.vx *= ratio; b.vy *= ratio
        }
    }
    if ((mask and (4 or 8 or 16 or 32)) != 0) {
        val fr = b.facing * DEG_TO_RAD
        val cf = cos(fr); val sf = sin(fr)
        val bleedFB = 2f * max(l.acceleration, l.deceleration)
        if ((mask and 16) != 0) push(cf, sf, l.acceleration, bleedFB)
        if ((mask and 32) != 0) push(-cf, -sf, l.deceleration, bleedFB)
        if ((mask and 4) != 0) push(-sf, cf, l.acceleration * l.strafeFactor, 2f * l.acceleration)
        if ((mask and 8) != 0) push(sf, -cf, l.acceleration * l.strafeFactor, 2f * l.acceleration)
    }
    if ((mask and 64) != 0) {
        val s = b.speed
        if (s <= 1f || s <= l.deceleration * dt) { b.vx = 0f; b.vy = 0f } else { val ns = s - l.deceleration * dt; val r = ns / s; b.vx *= r; b.vy *= r }
        // over the top speed, braking also bleeds 2 x acceleration (H.java:810-818, RC7)
        val s2 = b.speed
        if (s2 > maxS) { val ns = max(maxS, s2 - 2f * l.acceleration * dt); val r = ns / s2; b.vx *= r; b.vy *= r }
    }
    if (mask == 0) {
        val s2 = b.vx * b.vx + b.vy * b.vy
        if (s2 > maxS2) { val s = sqrt(s2); val ns = max(maxS, s - 2f * l.acceleration * dt); val r = ns / s; b.vx *= r; b.vy *= r }
    }
    // turning: thrust toward the desired facing unless coasting lands within 1°, brake when it would overshoot
    val turnDecel = 0.5f * l.turnAcceleration
    val w = b.angularVelocity
    val wr = w - rate
    val stop = wr * wr / (2f * turnDecel)
    val predicted = b.facing + Math.signum(wr) * stop
    if (abs(shortestRotation(predicted, desiredFacing)) > 1f) {
        var dir = Math.signum(shortestRotation(b.facing, desiredFacing))
        if (Math.signum(wr) == dir && stop > abs(shortestRotation(b.facing, desiredFacing))) dir = -dir
        var nw = w + dir * l.turnAcceleration * dt
        if (abs(nw) > l.maxTurnRate) nw = Math.signum(nw) * max(l.maxTurnRate, abs(w) - 2f * l.turnAcceleration * dt)
        b.angularVelocity = nw
    } else {
        val dec = turnDecel * dt
        b.angularVelocity = if (abs(w) <= dec) 0f else w - Math.signum(w) * dec
    }
    b.facing = normalizeAngle(b.facing + b.angularVelocity * dt)
    b.x += b.vx * dt; b.y += b.vy * dt
    // a burst system (burn drive and the like) jumps along the way it is going, spread over its active time
    if (active && sys!!.burstPotential > 0f) {
        val s = b.speed
        if (s > 1f) { val jump = sys.burstPotential / max(sys.activeTime, DT) * dt; b.x += b.vx / s * jump; b.y += b.vy / s * jump }
    }
}

/**
 * The agent [e] is fighting: its own target, or a CAT ship's steering target (its agent index directly: this used
 * to go index -> id -> indexOfFirst, a string scan per call, and omniAim calls it per shield x enemy x step).
 */
internal fun VanillaSim.targetOf(e: Agent): Int = if (!e.cat) e.target
    else steering?.takeIf { it.steers(e) }?.targetIndex(e) ?: -1

/**
 * What vanilla's maneuver would wish for a CAT ship (its shadow BasicShipAI, under CAT's engines): the core move rule
 * on vanilla's own hold range (the base engagement range + radii): close beyond hold + 20, open inside hold - 100,
 * else orbit, at full speed. [vx, vy, facing] or null (no target).
 *
 * The facing is the one the frame AI leaves to vanilla (2026-11-20; it was the bearing + the captured best facing
 * offset): vanilla's strafe faces the lead point plus the broadside offset ([broadsideOffset]), capped at 80 deg and,
 * beyond the hold, down to 30 deg as the distance grows (strafeMove). Vanilla picks its pursuit only while CAT
 * pursues ([catPursuing]: the frame AI sets DO_NOT_PURSUE otherwise); a nose-on ship (|broadside| within 5 deg for a
 * frigate, 11 others; maneuvers.V, else vanilla's strafe stands in) then faces the pursuit's lead point, at the
 * pursuit's projectile speed ([pursue]). Left out: the front shield's cover shift and the crowded ship's escape facing
 * (both from vanilla's slow geometry, not run for CAT ships).
 */
internal fun VanillaSim.shadowStrafe(a: Agent, target: Int, time: Float): FloatArray? {
    if (target < 0) return null
    val t = agents[target]
    if (!alive(t)) return null
    val d = dist(a, t)
    val radii = radii(a, t)
    val hold = (a.ranges?.base ?: a.ship.weaponReach) + radii
    val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    val dir = when {
        d > hold + 20f -> bearing
        d < hold - 100f -> bearing + 180f
        else -> bearing + 90f * a.orbitSide
    }
    val r = Math.toRadians(dir.toDouble())
    shadowOut[0] = cos(r).toFloat() * a.baseLim.maxSpeed
    shadowOut[1] = sin(r).toFloat() * a.baseLim.maxSpeed
    val broadside = broadsideOffset(a, time)
    val aligned = abs(broadside) <= if (a.ship.hullClass == HullClass.FRIGATE) 5f else 11f
    shadowOut[2] = if (aligned && catPursuing(a, t, time)) {
        val gun = a.ranges?.maxGun ?: a.ship.gunReach
        val proj = when {
            d <= gun + t.ship.collisionRadius || d < 1500f -> a.info?.projectileSpeed ?: 10000f
            d > 3000f -> max(50f, a.baseLim.maxSpeed * (1f - 0.5f * min(1f, (d - 3000f) / 3000f)))
            else -> Float.MAX_VALUE
        }
        leadBearing(a, t, proj)
    } else {
        val cap = if (d > hold) max(30f, 80f - 30f * (d - hold) / max(1f, a.ship.collisionRadius)) else 80f
        leadBearing(a, t) + broadside.coerceIn(-cap, cap)
    }
    return shadowOut
}

/** The target's STRIKE weapons with ammo, weighted S1 M3 L7 (N.oO0000; DANGEROUS hints are not captured). */
internal fun VanillaSim.strikeWeight(t: Agent): Float {
    val w = inputs.shooterById[t.id]?.weapons ?: return 0f
    var sum = 0f
    for (x in w) if (x.strike && x.ammo != 0) sum += when (x.size) { 3 -> 7f; 2 -> 3f; else -> 1f }
    return sum
}

/** The end point 3 x the burning speed ahead is farther from the enemy centroid than the ship by 0.6 x that (A.java var41). */
internal fun VanillaSim.movingAwayFromEnemies(a: Agent, look: Float): Boolean {
    val b = a.body
    val f = Math.toRadians(b.facing.toDouble())
    val ex = b.x + cos(f).toFloat() * look; val ey = b.y + sin(f).toFloat() * look
    var cx = 0f; var cy = 0f; var w = 0f
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
        if (e.ord() < a.ord() - 2 && e.ship.hullClass != HullClass.DESTROYER) continue
        if (length(e.body.x - ex, e.body.y - ey) > 2200f) continue
        val s = sizeNum(e); cx += e.body.x * s; cy += e.body.y * s; w += s
    }
    if (w <= 0f) return false
    cx /= w; cy /= w
    return length(b.x - cx, b.y - cy) < length(ex - cx, ey - cy) - 0.6f * look
}

/**
 * Vanilla's friendly-fire danger of a dash (N.java:404-506): the worst 1 - d / R over allies (not fighters, not the
 * target) within the look-ahead + their radius + their speed x var10 of the ship and within 100 deg of the dash
 * (not beyond the target within 20 deg), d their distance to the dash segment, R = 1.1 r (x0.8 with their shield
 * off) + var10 x 0.75 v + dur x v, v = max(max speed, |vel| + 20), var10 = min(3, dash length / (closing on the
 * target + speed)). The sim's ally test was a 150 su corridor: n49 seed 1, CAT burns 0.30 vs 0.04 real per 10 s.
 */
internal fun VanillaSim.ffDanger(a: Agent, target: Int, ex: Float, ey: Float, speed: Float, dur: Float, look: Float): Float {
    val b = a.body
    val t = if (target >= 0) agents[target] else null
    val len = length(ex - b.x, ey - b.y)
    var v7 = speed; var beyond = len
    if (t != null) { v7 = closing(a, t) + speed; beyond = dist(a, t) + t.ship.collisionRadius }
    val v10 = if (v7 > 0f) min(3f, len / v7) else 3f
    val dir = angleOf(ex - b.x, ey - b.y)
    val l2 = (ex - b.x) * (ex - b.x) + (ey - b.y) * (ey - b.y)
    var best = 0f
    for (e in agents) {
        if (e === a || e.owner != a.owner || !alive(e) || e.ship.hullClass == HullClass.FIGHTER || (t != null && e === t)) continue
        val d = dist(a, e)
        val v = max(e.baseLim.maxSpeed, e.body.speed + 20f)
        if (d > look + e.ship.collisionRadius + v * v10) continue
        val ang = abs(shortestRotation(dir, angleOf(e.body.x - b.x, e.body.y - b.y)))
        if (ang > 100f) continue
        if (d > beyond + e.ship.collisionRadius && ang < 20f) continue
        var r = e.ship.collisionRadius * 1.1f
        if (e.stepper?.shieldUp != true) r *= 0.8f
        r += v10 * v * 0.75f + dur * v
        val u = if (l2 > 0f) (((e.body.x - b.x) * (ex - b.x) + (e.body.y - b.y) * (ey - b.y)) / l2).coerceIn(0f, 1f) else 0f
        val sd = length(e.body.x - (b.x + u * (ex - b.x)), e.body.y - (b.y + u * (ey - b.y)))
        if (sd < r) best = max(best, 1f - sd / r)
    }
    return best
}

/**
 * The ship statistics vanilla's strafe and behaviour module read (combat/entities/I.java, RC7): sampled every ~1 s.
 * The first call resumes the captured sample buffers ([VanillaInfo.stats], [resumeStats]); without them (older
 * snapshots) it prefills guesses.
 */
internal fun VanillaSim.sampleStats(a: Agent, time: Float) {
    if (time < a.nextStat) return
    val first = !a.statsSeeded
    a.statsSeeded = true
    a.info?.stats?.takeIf { first }?.let { s ->
        resumeStats(a, s, time)
        if (time < a.nextStat) return
    }
    a.nextStat = time + 1f
    var near: Agent? = null; var nd = Float.MAX_VALUE
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
        val d = dist(a, e)
        if (d < nd && d <= 3000f) { nd = d; near = e }
    }
    val edge = near?.let { max(0f, nd - 0.75f * (a.ship.collisionRadius + it.ship.collisionRadius)) } ?: 3000f
    val bo = if (a.backingOff) 1f else 0f
    if (first && a.info?.stats == null) {
        // unknown history: the captured state held for the last 10 s, the distance on its current trend
        val rate = near?.let { e -> ((a.body.x - e.body.x) * (a.body.vx - e.body.vx) + (a.body.y - e.body.y) * (a.body.vy - e.body.vy)) / max(1f, nd) } ?: 0f
        for (k in 10 downTo 1) { a.backingHist.add(bo, 1f); a.nearestHist.add(max(0f, edge - rate * k), 1f) }
        // hard flux held flat, no damage taken (both unknown before the snapshot)
        for (k in 10 downTo 1) { a.hardHist.add(a.hard(), 1f); a.takenHist.add(0f, 1f); a.dealtHist.add(0f, 1f) }
        a.takenAtSample = a.takenSum
        a.dealtAtSample = a.dealtAllSum
    }
    a.backingHist.add(bo, 1f)
    a.nearestHist.add(edge, 1f)
    a.hardHist.add(a.hard(), 1f)
    a.takenHist.add(a.takenSum - a.takenAtSample, 1f)
    a.takenAtSample = a.takenSum
    a.dealtHist.add(a.dealtAllSum - a.dealtAtSample, 1f)
    a.dealtAtSample = a.dealtAllSum
}

/**
 * The captured statistics ([s]) into [a]'s histories, each sample with its real duration (I.java:33-83, RC7); the next
 * sample when vanilla's tracker would take it, with the damage taken and dealt since the last one already pending.
 * Empty buffers: a ship whose statistics hadn't sampled yet starts empty.
 */
internal fun VanillaSim.resumeStats(a: Agent, s: StatHistoryState, time: Float) {
    fun at(v: FloatArray, k: Int) = if (k < v.size) v[k] else 0f
    for (k in 0 until s.size) {
        val d = s.dur[k]
        a.backingHist.add(at(s.backing, k), d)
        a.nearestHist.add(at(s.nearest, k), d)
        a.hardHist.add(at(s.hard, k), d)
        a.takenHist.add(at(s.taken, k), d)
        a.dealtHist.add(at(s.dealt, k), d)
    }
    a.nextStat = time + (if (s.nextIn >= 0f) s.nextIn else 1f)
    a.takenAtSample = a.takenSum - s.takenPending
    a.dealtAtSample = a.dealtAllSum - s.dealtPending
}

/**
 * Vanilla's behaviour module, stalled outside range (N.java:227-235, RC7; every 0.25-0.75 s): a ship that hasn't backed
 * off for 5 s (BACKING_OFF mean < 0.01) with its nearest enemy's range neither closing nor opening (slope in (-2, 5) per
 * s), and its target beyond its reach (its longest weapon's range, missiles included, + the target's radius + 0.75 x its own + 100)
 * but within 3000, backs off for 1-6 s (BACK_OFF).
 */
internal fun VanillaSim.stalledBackOff(a: Agent, time: Float) {
    if (time < a.nextStall) return
    val h = ((a.index * 40503) xor ((time * 1000f).toInt() * 2654435)) and 0xFFFF
    a.nextStall = time + 0.25f + 0.5f * h / 65535f
    battleLost(a, time)
    cornerBackOff(a, time)
    // neither check runs while the enemy fleet escapes or is in full retreat (var81, N.java:220-224, 226, 267, RC7)
    if (a.info?.enemyEscaping == true) return
    // both checks run vs the target as vanilla reads it (var77: the ship target first, N.java:213, 760-767, RC7)
    val vt = friendTarget(a)
    stalled(a, time, h, tgtOfCode(a, vt))
    // then the ahead-of-friends check on the same tick (N.java:236-306): never vs a fighter (N.java:262)
    if (vt >= 0 && aheadOfFriends(a, agents[vt])) a.backOffFlagUntil = max(a.backOffFlagUntil, time + 1f)
}

/**
 * The behaviour module's corner stand-off (N.java:311-327, RC7), on its tick, whatever the enemy fleet does: its target
 * as the module reads it ([friendTarget]; a fighter's carrier) among the engine's corner-cheese targets ([cornerCheese])
 * sets BACK_OFF and BACK_OFF_MIN_RANGE 3,700 (+ its longest wing range over 1,500) for 1 s. The sim had it inside the
 * strafe only, against the maneuver target, for owner 1: no flag, so pickManeuver never saw it (capture12: the
 * Auroras, Condors and Shrikes standing off a ship by the map edge had BACK_OFF in reality, none in the sim).
 */
private fun VanillaSim.cornerBackOff(a: Agent, time: Float) {
    val vt = friendTarget(a)
    val t = when {
        vt >= 0 -> agents[vt]
        vt <= -2 -> fighterList[-2 - vt].wing?.carrier
        else -> null
    } ?: return
    if (!cornerCheese(t, time)) return
    a.backOffFlagUntil = max(a.backOffFlagUntil, time + 1f)
    a.backOffMinRange = CORNER_STANDOFF + max(0f, t.ship.wingRange - 1500f)
    a.backOffMinUntil = time + 1f
}

/** [stalledBackOff]'s stall check vs [t]. */
private fun VanillaSim.stalled(a: Agent, time: Float, h: Int, t: Tgt?) {
    if (t == null) return
    // its statistics' range history full: 20 samples on a 0.75-1.25 s tick from deployment (N.java:100, ship/I.java,
    // entities/A.java, RC7); after that the sim's prefill stands for the battle before the snapshot. Hammerheads at
    // deployment backed off for 1-6 s while vanilla's charged in (vv6 seed 6)
    if (a.info?.stats != null) { if (a.nearestHist.size < STAT_HISTORY_SAMPLES) return }
    else if ((a.info?.deployedFor ?: Float.MAX_VALUE) + time < STAT_HISTORY_FULL) return
    if (a.backingHist.mean(5f) >= 0.01f) return
    // until its 5 s windows hold the sim's own samples (the prefill holds the captured BACKING_OFF and the range on
    // its current trend), only renew a BACK_OFF the real ship had at the snapshot: vanilla checks every 0.25-0.75 s, so
    // a stall without the flag had failed its last check (capture13: of 117 stalls at t+0-0.5 without a captured
    // BACK_OFF, 104 had no BACK_OFF in reality within 1 s)
    if (time < STALL_WARMUP && a.info?.stats == null && a.info?.flags?.contains("BACK_OFF") != true) return
    val slope = a.nearestHist.slope(5f)
    if (slope <= -2f || slope >= 5f) return
    // the attack module's longest range of any weapon with ammo, missiles included (AttackAIModule.java:1767-1812,
    // 2038, RC7), not the longest gun: an Enforcer with 2,400 missiles never stalls at 1,300 (vv2 seed 1)
    val range = (a.ranges?.maxRange ?: 0f) + t.ship.collisionRadius + 0.75f * a.ship.collisionRadius + 100f
    val d = dist(a, t)
    if (d > range && d < 3000f) a.backOffFlagUntil = max(a.backOffFlagUntil, time + 1f + 5f * (h * 7919 and 0xFFFF) / 65535f)
}

/** A ship statistics series' cap (A.java:8, I.java:17-25, RC7): the stall check waits for a full nearest-enemy series. */
private const val STAT_HISTORY_SAMPLES = 20

/** Seconds from deployment until a ship's statistics hold their 20 samples (one per ~1 s; snapshots without them). */
private const val STAT_HISTORY_FULL = 20f

/** The behaviour module's statistics window: before it passes, the stall check reads the prefill ([stalled]). */
private const val STALL_WARMUP = 5f

/** Misc.getSizeNum (Misc.java:1333-1349): capital 5, cruiser 3, destroyer 2, else 1. */
internal fun VanillaSim.sizeNum(e: Agent) = when (e.ship.hullClass) {
    HullClass.CAPITAL -> 5f; HullClass.CRUISER -> 3f; HullClass.DESTROYER -> 2f; else -> 1f
}

/** Closing speed of [e] on [a] (positive: approaching). */
internal fun VanillaSim.closing(e: Agent, a: Agent): Float {
    val dx = a.body.x - e.body.x; val dy = a.body.y - e.body.y; val d = max(1e-3f, length(dx, dy))
    return ((e.body.vx - a.body.vx) * dx + (e.body.vy - a.body.vy) * dy) / d
}

/** Size weight of ships (no fighters) of one side within [arc]° toward [t] and [within] of [a]. */
internal fun VanillaSim.arcWeight(a: Agent, t: Tgt, enemies: Boolean, arc: Float, within: Float): Float {
    val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    var w = 0f
    for (e in agents) {
        if (e === a || !alive(e) || e.owner !in 0..1) continue
        if (enemies == (e.owner == a.owner)) continue
        val d = dist(a, e)
        if (d > within) continue
        if (abs(shortestRotation(bearing, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= arc / 2f) w += e.weight()
    }
    return w
}

/** An enemy (size >= own - 2 or a destroyer) in the [arc]° arc behind [a] within max(1500, d + 500). */
internal fun VanillaSim.rearEnemy(a: Agent, d: Float, arc: Float): Boolean {
    val back = a.body.facing + 180f
    val within = max(1500f, d + 500f)
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        if (e.ord() < a.ord() - 2 && e.ship.hullClass != HullClass.DESTROYER) continue
        if (dist(a, e) > within) continue
        if (abs(shortestRotation(back, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= arc / 2f) return true
    }
    return false
}

/** Bearing to the weapon lead point (movement.md §3.4) at projectile speed [proj] (Float.MAX_VALUE: straight at it). */
internal fun VanillaSim.leadBearing(a: Agent, t: Tgt, proj: Float = a.info?.projectileSpeed ?: 10000f): Float {
    val d = dist(a, t)
    val dp = max(0f, d - 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius))
    val rvx = t.body.vx - a.body.vx; val rvy = t.body.vy - a.body.vy
    val ux = (a.body.x - t.body.x) / max(1e-3f, d); val uy = (a.body.y - t.body.y) / max(1e-3f, d)
    val close = ux * rvx + uy * rvy
    var spd = close + proj
    if (spd <= 10f) spd = 20f
    val lt = ((dp - close * (dp / spd)) / spd).coerceIn(0f, 10f)
    return angleOf(t.body.x + rvx * lt - a.body.x, t.body.y + rvy * lt - a.body.y)
}

/**
 * [SimDebug.mvLog]: the maneuver every 0.5 s as one letter; 'b' when it backed off at any step of the last 0.5 s (the
 * trace's BACKING_OFF flag lasts ShipwideAIFlags.FLAG_DURATION, 0.5 s, after its last set).
 */
private fun VanillaSim.mvLogStep(log: HashMap<String, CharArray>, a: Agent, time: Float) {
    val i = (time / DT).roundToInt()
    val row = log.getOrPut(a.id) { CharArray(steps / 10 + 1) { ' ' } }
    val k = (i + 9) / 10
    if (k >= row.size) return
    if (a.backingOff && a.mv != MV_RETREAT && a.mv != MV_ESCORT && a.mv != MV_MOVE) row[k] = 'b'
    if (i % 10 != 0 || row[k] == 'b') return
    row[k] = when (a.mv) {
        MV_RETREAT -> 'r'; MV_ESCORT -> 'e'; MV_MOVE -> 'm'
        else -> if (a.target < 0 && a.ftgt < 0) '-' else if (a.inPursuit) 'P' else 's'
    }
}

/** The debug ship's maneuver every 0.5 s (SimDebug.ship; the runner's REPLAY_DEBUG_SHIP): kind, target, range, motion. */
private fun VanillaSim.debugManeuver(a: Agent, time: Float) {
    val t = tgtOf(a)
    SimDebug.out("  mv t+%.1f %s mv %d %s left %.1f range %.0f -> %s d %.0f | pos %.0f %.0f v %.0f max %.0f facing %.0f | flux %.2f backOffFlag %s backingOff %s broadside %.0f scan %s".format(
        time, a.id.take(8), a.mv, if (a.mv == MV_ESCORT) "escort " + agents[a.escortee].id.take(8) else if (a.inPursuit) "pursuit" else "strafe", a.maneuverLeft, a.range, t?.id?.take(8) ?: "-",
        t?.let { dist(a, it) } ?: 0f, a.body.x, a.body.y, length(a.body.vx, a.body.vy), a.lim.maxSpeed, a.body.facing,
        a.flux(), time < a.backOffFlagUntil, a.backingOff, a.broadside, a.broadsideScan?.joinToString(",") { "%.0f".format(it) }))
}

/**
 * The explore maneuver (ExploreManeuver.java, RC7) as a move: full speed along a heading fixed at its start, facing it.
 * The heading: the nearest enemy within 3000 or in sight; else toward (x / 2, map centre), from over 1,000 away (3,000
 * moving away from it), else the way it moves (or faces, under 10); in its first 180 s deployed, a ship short of the
 * map's middle heads for the enemy side (owner 0 up, owner 1 down). Not modelled: the gap search among friendlies
 * within 5,000 (0.4 of the gap). The move's point lies [EXPLORE_REACH] ahead: inside the mobility system's 1,500.
 */
internal fun VanillaSim.setExplore(a: Agent, time: Float) {
    var best: Agent? = null; var bd = Float.MAX_VALUE
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        val d = dist(a, e)
        if ((d <= 3000f || !e.hidden) && d < bd) { bd = d; best = e }
    }
    var h = if (best != null) angleOf(best.body.x - a.body.x, best.body.y - a.body.y) else {
        val px = a.body.x * 0.5f; val py = 0f
        val dx = px - a.body.x; val dy = py - a.body.y
        val away = a.body.vx * dx + a.body.vy * dy < 0f
        if (length(dx, dy) > (if (away) 3000f else 1000f)) angleOf(dx, dy)
        else if (a.body.speed < 10f) a.body.facing else angleOf(a.body.vx, a.body.vy)
    }
    if ((a.info?.deployedFor ?: 999f) + time < 180f) {
        if (a.owner == 0 && a.body.y < 0f) h = 90f else if (a.owner == 1 && a.body.y > 0f) h = 270f
    }
    val r = Math.toRadians(h.toDouble())
    setMoveTo(a, a.body.x + cos(r).toFloat() * EXPLORE_REACH, a.body.y + sin(r).toFloat() * EXPLORE_REACH,
        3f + 2f * roll(a, time, 12) - 1f)
}

/** How far ahead the explore move's point lies (under the mobility system's 1,500 far test, over 4 s at top speed). */
private const val EXPLORE_REACH = 1400f

/** How far outside a combat target's reach a non-combat ship holds (BasicShipAI.java:1186, RC7). */
private const val NON_COMBAT_STANDOFF = 1200f

/**
 * OO0O.õ00000 (OO0O.java:163-185, RC7): 0.9 x the shortest range of its wings that aren't support wings (100,000 for a
 * ship without bays or at 0 CR).
 */
private fun wingStandoff(a: Agent): Float {
    val bays = a.info?.bays ?: return 100000f
    if (a.ship.cr == 0f) return 100000f   // (cr -1: unknown, older snapshots)
    var r = 100000f
    for (b in bays) if (b.role != "SUPPORT" && b.range > 0f) r = min(r, 0.9f * b.range)
    return r
}

// ---------------------------------------------------------------------------------------------- corner cheese

/**
 * The engine's "very recent corner cheese" targets (CombatEngine.checkCornerCheese, CombatEngine.java:3036-3113, RC7):
 * every 0.5-0.9 s, unless the enemy side (owner 1) outnumbers the player side by too little (its count <= 3, or not
 * above the player's), each player-side ship that is no frigate, carrier or non-combat ship, not an AVOID target,
 * not retreating, in a map corner ([inCorner]), not surrounded ([surrounded]) and outnumbered within 7,500 (or near a
 * bigger enemy combat ship: [couldSurround]) is marked for 1-2 s. Seeded from the captured flag: a vanilla ship
 * standing off its target marks that target for 1-2 s. Not modelled: the enemy side's full retreat.
 */
internal fun VanillaSim.cornerCheese(t: Agent, time: Float): Boolean {
    val until = cornerUntil ?: FloatArray(agents.size) { -1f }.also { u ->
        cornerUntil = u
        // (not when a ship of the same side targets it without STANDING_OFF: the behaviour module flags every ship
        // whose target is marked on its 0.25-0.75 s tick for 1 s, so the mark has lapsed; capture13: 53 of 58 such
        // ships backed off at t+0-0.5 in the sim and had no BACK_OFF in reality within 1 s)
        for (a in agents) a.cornerTarget?.let { id ->
            agents.firstOrNull { it.id == id }?.let { t ->
                if (cornerMarkHeld(a.owner, t)) u[t.index] = 1f + roll(a, 0f, 41)
            }
        }
        cornerNext = 0.5f + 0.4f * cornerRoll(time)
    }
    if (time >= cornerNext) {
        cornerNext = time + 0.5f + 0.4f * cornerRoll(time)
        var n1 = 0; var n0 = 0
        for (e in agents) if (alive(e) && !e.retreatOrder && !e.ship.isFighter) { if (e.owner == 1) n1++ else if (e.owner == 0) n0++ }
        if (n1 > 3 && n0 < n1) {
            val avoid = avoided(1)
            for (s in agents) {
                if (s.owner != 0 || !alive(s) || s.retreatOrder || s.ship.isFighter || s.ship.hullClass == HullClass.FRIGATE) continue
                if (s.info?.nonCombat == true || s.info?.carrier == true || avoid?.get(s.index) == true) continue
                val margin = when (s.ship.hullClass) { HullClass.CAPITAL -> 2500f; HullClass.CRUISER -> 2000f; else -> 1750f }
                if (inCorner(s.body.x, s.body.y, margin) && !surrounded(s) && couldSurround(s)) until[s.index] = time + 1f + cornerRoll(time + s.index)
            }
        }
    }
    return time < until[t.index]
}

/** No live ship of [owner]'s side whose target as the behaviour module reads it ([friendTarget]) is [t] lacks the captured STANDING_OFF flag. */
private fun VanillaSim.cornerMarkHeld(owner: Int, t: Agent): Boolean = agents.none { f ->
    f.owner == owner && alive(f) && !f.ship.isFighter && f.info?.aiRunning != false && friendTarget(f) == t.index &&
        f.info?.flags?.contains("STANDING_OFF_VS_SHIP_ON_MAP_BORDER") != true
}

/** A deterministic 0..1 roll for the engine's corner timers. */
private fun VanillaSim.cornerRoll(time: Float): Float = ((hash("corner" + (time * 1000f).toInt()) % 1000 + 1000) % 1000) / 1000f

/** CombatEngine.isInCorner (CombatEngine.java, RC7): within 2 x [margin] of a corner (summed edge distances), or 1,000 of an edge. */
internal fun VanillaSim.inCorner(x: Float, y: Float, margin: Float): Boolean {
    val hw = snap.mapHalfW; val hh = snap.mapHalfH
    if (hw <= 0f || hh <= 0f) return false
    val dx0 = x + hw; val dx1 = hw - x; val dy0 = y + hh; val dy1 = hh - y
    val m2 = 2f * margin
    if (dx0 + dy0 < m2 || dx1 + dy0 < m2 || dx0 + dy1 < m2 || dx1 + dy1 < m2) return true
    return dx0 < 1000f || dx1 < 1000f || dy0 < 1000f || dy1 < 1000f
}

/** CombatEngine.isSurrounded: the enemy combat ships within 2,500 spread over more than 140 deg (as seen from [s]). */
private fun VanillaSim.surrounded(s: Agent): Boolean {
    var spread = 0f
    for (e in agents) {
        if (e.owner == s.owner || e.owner !in 0..1 || !alive(e) || e.retreatOrder || e.ship.isFighter || e.info?.nonCombatOrders == true || dist(s, e) > 2500f) continue
        val b1 = angleOf(e.body.x - s.body.x, e.body.y - s.body.y)
        for (f in agents) {
            if (f.owner != e.owner || !alive(f) || f.retreatOrder || f.ship.isFighter || f.info?.nonCombatOrders == true || dist(s, f) > 2500f) continue
            spread = max(spread, abs(shortestRotation(b1, angleOf(f.body.x - s.body.x, f.body.y - s.body.y))))
        }
    }
    return spread > 140f
}

/** CombatEngine.couldPotentiallySurround: within 7,500 a bigger enemy combat ship, or enemies >= its friends + 3. */
private fun VanillaSim.couldSurround(s: Agent): Boolean {
    var foes = 0; var friends = 0
    for (e in agents) {
        if (!alive(e) || e.retreatOrder || e.ship.isFighter || e.info?.nonCombatOrders == true || e.owner !in 0..1 || dist(s, e) >= 7500f) continue
        if (e.owner != s.owner) {
            foes++
            if (e.info?.nonCombat != true && e.ord() > s.ord()) return true
        } else if (e !== s) friends++
    }
    return foes >= friends + 3
}

/**
 * A system's AI hint averageSpeedIncrease (ShipSystemSpecAPI AI hints), from the vanilla specs in data/shipsystems/<id>.system
 * (0 there when absent). Not captured: a modded system reads 0 until the snapshot records it.
 */
internal fun avgSpeedIncrease(systemId: String?): Float = AVG_SPEED_INCREASE[systemId ?: ""] ?: 0f

private val AVG_SPEED_INCREASE = mapOf("burndrive" to 100f, "combat_burn" to 100f, "displacer" to 30f, "displacer_degraded" to 20f, "dynamic_stabilizer" to 25f, "maneuveringjets" to 25f, "microburn" to 50f, "microburn_omega" to 50f, "nova_burst" to 50f, "orion_device" to 100f, "phaseteleporter" to 350f, "plasmajets" to 80f, "skimmer_drone" to 15f, "traveldrive" to 600f)
