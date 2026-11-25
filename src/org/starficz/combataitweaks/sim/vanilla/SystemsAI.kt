package org.starficz.combataitweaks.sim.vanilla

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.plan.CatMobility
import org.starficz.combataitweaks.plan.CatMobilityAction
import org.starficz.combataitweaks.plan.CatMobilityInput
import org.starficz.combataitweaks.plan.CatMobilityKind
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.RETARGET_STEPS
import org.starficz.combataitweaks.plan.STEER_STEPS
import org.starficz.combataitweaks.plan.Steer
import org.starficz.combataitweaks.plan.SteerMode
import org.starficz.combataitweaks.plan.SteerView
import org.starficz.combataitweaks.plan.SysAction
import org.starficz.combataitweaks.plan.SysOrder
import org.starficz.combataitweaks.plan.TargetRule
import org.starficz.combataitweaks.plan.TargetScene
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.VanillaSim.Companion.BOOST_DELAY
import org.starficz.combataitweaks.sim.VanillaSim.Fighter
import org.starficz.combataitweaks.sim.VanillaSim.Gun
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.weapons.*

// Ship systems: mobility systems and their AIs (burn drive, microburn, displacer), drone strike, EMP emitter, quantum disruptor, damper field (docs/vanilla-ai/systems.md).
// Part of the vanilla-mimic sim ([VanillaSim]): extension functions on it, moved out of VanillaSim.kt in v3.5
// (pure code motion; the per-ship state is [VanillaSim.Agent]). Translation of obfuscated code: see the specs.

/**
 * The mobility system (the pursuer's rule, plan section 5.4; vanilla's system AIs are per system and not
 * decoded): fired when ready and [want] (a long approach, or a flee inside an enemy's reach), not while it can't act.
 */
internal fun VanillaSim.mobility(a: Agent, time: Float, want: Boolean) {
    val sys = a.ship.system ?: return
    if (a.mob != null || a.disp != null || a.temporal != null) return
    if (!want || time < a.sysActiveUntil || time < a.sysReadyAt || a.down() || travelBlocksSystem(a, time)) return
    if (sys.burstPotential <= 0f && sys.activeSpeedIncrease <= 0f) return
    a.sysActiveUntil = time + sys.activeTime
    a.sysReadyAt = time + sys.activeTime + sys.cooldown
    a.sysStarts += time
}

/**
 * One step of [a]'s mobility system ([MobilityRun]): its clock, its flux per second (forced off when it can't be
 * paid), this step's engine limits, and the averages its AI reads.
 */
/**
 * Vanilla's zero-flux boost (FluxTracker.isEngineBoostActive, engine controller): + its speed and 10 deg/s of turn
 * rate while the flux level is at or below the ship's zero-flux level, after 1 s there; off when venting or
 * overloaded. The sim used to keep a ship captured at zero flux boosted all horizon, firing or not (n46-n47: sim
 * frigates and destroyers ended 160-330 closer to their enemies than real at +10 s).
 */
internal fun VanillaSim.boostTick(a: Agent, time: Float) {
    val st = a.stepper
    val maxF = max(1f, st?.maxFlux ?: 1f)
    // a ship with launch bays whose fighters aren't pulled back is held at a flux floor (Ship.java:2574-2597, RC4):
    // Helmsmanship's 1 % + a frame's dissipation + min(100, 1 % of max flux), raised as soft flux. So it never gets
    // the zero-flux boost, and its systems' AIs never see it at zero flux (the burn drive's "flux at 0" want).
    // Carriers ran 1.2-1.4x real speed without it (condor 75 vs 53.5); real ones idle at ~2 % flux
    val pulledBack = carriers.getOrNull(a.index)?.pullBack ?: a.info?.pullBackFighters
    val floor = pulledBack == false
    if (floor && st != null && !a.down()) {
        val at = CARRIER_FLUX_FLOOR * maxF + DT * (a.def?.dissipation ?: 0f) + min(CARRIER_FLUX_FLOOR_CAP, CARRIER_FLUX_FLOOR * maxF)
        if (st.flux < at) st.addFlux(at - st.flux)
    }
    if (a.boostSpeed <= 0f) return
    val level = a.ship.zeroFluxLevel
    // vanilla (String.java:250-283, 405-425): the timer runs while the flux level is at or below the minimum; any
    // increase that takes flux above it (shield upkeep, firing, hits) resets it; venting / overloaded reset it
    val rose = st != null && st.risePeak >= 0f && st.risePeak / maxF > level
    val zero = !floor && st != null && !a.down() && st.flux / maxF <= level + 1e-4f
    // the deployment travel drive's flux per second (traveldrive: 1) while IN / ACTIVE raises flux every frame, which
    // resets the timer at a zero minimum level (D.java:408-413, RC7): the boost comes 1 s into its charge-down
    // (capture5 seed 6 Eagle 05c86fb7: +50 about 1 s after ACTIVE ends; the sim had it at once)
    val driving = level <= 0f && a.ship.travel?.let { time < travelOnLeft(it) } == true
    a.zeroFor = if (zero && !rose && !driving) a.zeroFor + DT else 0f
    a.baseLim = if (zero && a.zeroFor >= BOOST_DELAY) a.boostedLim else a.cruiseLim
}

/** The carrier flux floor's fraction of max flux (Helmsmanship.ZERO_FLUX_LEVEL 1 %, and the 1 % term) and its cap. */
private const val CARRIER_FLUX_FLOOR = 0.01f
private const val CARRIER_FLUX_FLOOR_CAP = 100f

/**
 * A 0..1 roll for the system AIs' vanilla randoms (IntervalTracker intervals, Math.random picks): [VanillaSim.hash]
 * of [s] (salted by the run's roll salt) with its bits mixed (murmur3's fmix64). The raw String hash % 1000 of
 * `id + (time * k).toInt()` moved by 0.001 per step of the int, so a ship's "random" 0.25-0.5 s interval was the
 * same every evaluation (capture3: a Monitor's fortress checks exactly 0.30 s apart) and the burn AIs' 5 % rolls came
 * as 1.25 s runs every 25 s.
 */
internal fun VanillaSim.rnd(s: String): Float {
    var h = hash(s)
    h = h xor (h ushr 33); h *= -0x00ae502812aa7333L
    h = h xor (h ushr 33); h *= -0x3b314601e57a13adL
    h = h xor (h ushr 33)
    return ((h ushr 40) and 0xFFFFFFL).toFloat() / 16777216f
}

internal fun VanillaSim.tickMobility(a: Agent, run: MobilityRun) {
    // the system's clock runs on the ship's time (a time-mult ship's charge-up, active time and cooldown are shorter)
    run.advance(DT * a.tm())
    val st = a.stepper
    // venting or overloaded: the system goes to charge-down (n49: 99 of 115 short real jets phases coincide with a
    // vent or overload; the sim ran them the full 5 s)
    if (run.on && a.down()) run.stop()
    // a run on at the capture: the defence's captured copy of it (a burn drive toggle: no end, no shield) ends with it
    // (capture6 seed 1, 141.23: a Legion's burn drive the sim stopped kept its shield down all 10 s; reality's ended
    // within ~1 s)
    if (run.capturedOn && !run.on && !run.capturedEnded) { run.capturedEnded = true; st?.endCapturedSystem() }
    if (run.on && run.info.fluxPerSecond > 0f && st != null) {
        val f = run.info.fluxPerSecond * DT
        if (st.flux + f > st.maxFlux || a.down()) run.stop() else st.addFlux(f)
    }
    a.lim = run.limits(a.baseLim)
    if (abs(a.body.angularVelocity) < max(5f, a.baseLim.turnAcceleration * 0.5f)) a.settledFor += DT * a.tm() else a.settledFor = 0f
}

/**
 * The ship system AI's target (BasicShipAI.java:402-433, RC7: TARGET_FOR_SHIP_SYSTEM) as a target code ([tgtCode]):
 * the ship's target [target], or none (-1) when its side neither sees it nor has it on the seen-enemies list
 * (OO0O.java:3483-3505). With no ship target, a vanilla ship's fighter or drone maneuver target ([Agent.ftgt]): vanilla's
 * target is BasicShipAI.target either way (a Ship; a fighter's fog isn't tracked, it is taken as seen).
 */
internal fun VanillaSim.systemTarget(a: Agent, target: Int, time: Float): Int {
    if (target < 0) return if (!a.cat && a.target < 0 && a.ftgt >= 0 && !fighterList[a.ftgt].dead) -2 - a.ftgt else target
    if (!field.fogOn) return target
    val t = agents[target]
    return if (t.hidden && !field.seenAgent(t, agents, time)) -1 else target
}

/** The live target a target [code] names ([tgtCode]) seen from [a]: a ship with hull left, a fighter in space; or null. */
internal fun VanillaSim.sysTgt(a: Agent, code: Int): Tgt? = when {
    code >= 0 -> agents[code].takeIf { alive(it) }?.let { tgt(a, it) }
    code <= -2 -> fighterList[-2 - code].takeIf { !it.dead }?.let { Tgt(null, it, a, this) }
    else -> null
}

/**
 * The target a system AI reads ([targetOf]: vanilla's BasicShipAI.target, passed to every ShipSystemAIScript), a ship
 * or a fighter / drone ([Agent.ftgt]); a CAT ship's is its steering target (ships only). Null: none or dead.
 */
internal fun VanillaSim.sysTgtOf(a: Agent): Tgt? = sysTgt(a, if (a.cat) targetOf(a) else tgtCode(a))

/** The target's STRIKE weapon weight ([strikeWeight], OO0O.do): a fighter's own weapons. */
internal fun VanillaSim.strikeWeightOf(t: Tgt): Float {
    t.agent?.let { return strikeWeight(it) }
    var sum = 0f
    for (x in t.shooter?.weapons ?: return 0f) if (x.strike && x.ammo != 0) sum += when (x.size) { 3 -> 7f; 2 -> 3f; else -> 1f }
    return sum
}

/** The target's top speed: a ship's base limits, a fighter's own. */
internal fun tgtMaxSpeed(t: Tgt): Float = t.agent?.baseLim?.maxSpeed ?: t.fighter!!.lim.maxSpeed

/**
 * The deployment travel drive blocks the ship system (Ship.java:1891-1939, RC7: USE_SYSTEM is blocked every frame the
 * drive is active, IN, ACTIVE or OUT, and while its timer runs with an engine-flame system): from the capture to the end
 * of its charge-down ([TravelDriveInfo]: the state's time left, then ACTIVE's timer and the 2-s OUT). The phase slot's
 * command (the Vanguard's damper) isn't blocked. The sim fired a fly-in Eagle's jets with the drive still on
 * (capture5 seed 6, 215.0: the drive's 1 s ACTIVE + 2 s OUT left; reality's jets at +3.6 s).
 */
internal fun travelBlocksSystem(a: Agent, time: Float): Boolean {
    val tr = a.ship.travel ?: return false
    return time < travelLeft(tr)
}

/** Seconds from the capture to the end of the travel drive's ACTIVE (its flux per second stops in OUT). */
internal fun travelOnLeft(tr: TravelDriveInfo): Float = when (tr.state) {
    1 -> tr.stateLeft + tr.activeDur
    2 -> tr.stateLeft
    else -> 0f
}

/** Seconds from the capture to the end of the travel drive's charge-down. */
internal fun travelLeft(tr: TravelDriveInfo): Float = when (tr.state) {
    1 -> tr.stateLeft + tr.activeDur + tr.outTime
    2 -> tr.stateLeft + tr.outTime
    3 -> tr.stateLeft
    else -> 0f
}

/**
 * Vanilla's AI for [a]'s mobility system ([MobilityRun.wantsUse], [MobilityRun.wantsStop]) at its evaluation
 * times, on the maneuver's wished facing and velocity (NaN: none) and its target agent ([target], -1: none).
 * Activation needs the system ready, the ship not venting or overloaded, and the flux to pay for it.
 */
internal fun VanillaSim.mobilityAI(a: Agent, time: Float, shipTarget: Int, desiredFacing: Float, dvx: Float, dvy: Float,
                       engaged: Boolean, backOff: Boolean) {
    val run = a.mob ?: return
    if (shipOverride != null && overrideMobility(a, run, time)) return
    // the burn drive keeps a ship target only: with vanilla's fighter target (A.java:376-560) its R3 long dash fired at far
    // fighters ~3x as often as reality's (vv-systems4: enforcer / enforcer_xiv / vanguard uses up, real flat); open
    val target = systemTarget(a, shipTarget, time).let { if (run.kind == MobilityKind.BURN && it <= -2) -1 else it }
    val due = run.due(time, rnd(a.id + "mob" + (time * 8f).toInt()))
    // the microburn's forced evaluation, past 1 s at the first settled ready step (ifsuper.java:101-108, RC7)
    val forced = run.kind == MobilityKind.MICROBURN && !run.on && run.ready() && run.forcedDue(DT * a.tm(), a.settledFor > 0f)
    if (!due && !forced) return
    if (!run.on && (!run.ready() || a.down() || travelBlocksSystem(a, time))) return
    val st = a.stepper
    if (!run.on && st != null && st.flux + run.info.fluxPerUse > st.maxFlux) return
    val v = mobView
    val b = a.body
    v.speed = b.speed; v.vx = b.vx; v.vy = b.vy; v.facing = b.facing; v.angularVelocity = b.angularVelocity
    v.maxSpeed = a.baseLim.maxSpeed; v.acceleration = a.baseLim.acceleration; v.deceleration = a.baseLim.deceleration
    v.maxTurnRate = a.baseLim.maxTurnRate; v.turnAcceleration = a.baseLim.turnAcceleration
    v.collisionRadius = a.ship.collisionRadius
    v.desiredFacing = desiredFacing; v.desiredVx = dvx; v.desiredVy = dvy
    v.flux = a.flux(); v.hardFlux = a.hard()
    // BasicShipAI.isEngaged is the order response module's (_c66.java:132-344, RC7): set only while an assignment is
    // sidetracked; no orders in the sim, so never. The sim passed "not backing off", which kept the jets' quiet rule
    // (W.java:98-112) off: a deploying Falcon cruising to the fight used its jets at +3.1-3.7 s in reality, never in the sim
    v.engaged = false; v.backOff = backOff
    // the quiet rule's threat test (W.java:101-105): some threat and not every entry passive (_c57 Ö00000)
    v.threatened = threatLevel(a) > 0f && !vsOf(a).allPassiveA
    v.useLevel = if (st != null) run.info.fluxPerUse / max(1f, st.maxFlux) else 0f
    // the jets' stuck rule reads the ship statistics' 5 s windows (W.java:161-171, RC7; series entities/I.java:36-62):
    // BACKING_OFF's mean, the hard flux level's slope, the nearest enemy's edge distance's slope (over 20 su/s: the
    // enemy draws away). The sim kept ~5 s running averages and the nearest enemy's speed at the moment
    v.backingOffAvg = a.backingHist.mean(5f); v.hardSlope = a.hardHist.slope(5f)
    v.enemyReceding = a.nearestHist.slope(5f) > 20f
    val t = sysTgt(a, target)
    if (t == null) v.targetDist = Float.NaN else {
        val dd = max(1f, dist(a, t))
        v.targetDist = dd
        v.targetOff = shortestRotation(b.facing, angleOf(t.body.x - b.x, t.body.y - b.y))
        v.closingSpeed = -((t.body.x - b.x) * (t.body.vx - b.vx) + (t.body.y - b.y) * (t.body.vy - b.vy)) / dd
        v.targetFlux = t.flux()
        v.targetBigger = t.ord() > a.ord(); v.targetSmaller = t.ord() < a.ord()
        v.behindTarget = abs(shortestRotation(t.body.facing, angleOf(b.x - t.body.x, b.y - t.body.y))) > 90f
    }
    if (run.on) {
        // the burn drive's early stop has its own path test (A.java:663-760), checked only past its 3 s
        if (run.kind == MobilityKind.BURN && run.activeFor > 3f) {
            v.pathSafe = dashPathSafe(a, run) && burnStopClear(a, run, t)
            if (run.wantsStop(v)) run.stop()
        }
        return
    }
    v.pathSafe = dashPathSafe(a, run) && burnPathClear(a, run, target, time)
    val want = if (run.kind == MobilityKind.BURN) burnToggleWant(a, run, t, time, backOff)
        else if (run.kind == MobilityKind.MICROBURN) microburnWant(a, run, t, time, backOff)
        else run.wantsUse(v)
    if (want) {
        if (run.info.fluxPerUse > 0f) st?.addFlux(run.info.fluxPerUse)
        run.use(); a.sysStarts += time
        DecisionLog.out?.let {
            fun r(x: Float) = Math.round(x * 10f) / 10f
            decisionEvent(a, time, "sys-" + run.why + "|off=" + r(v.targetOff) + "|d=" + r(v.targetDist) + "|st=" + r(a.settledFor) +
                "|sp=" + r(b.speed) + "|av=" + r(b.angularVelocity) + "|cl=" + r(v.closingSpeed) + "|tol=" + r(dashFacingTol(a)) +
                "|tg=" + (t?.agent?.id?.take(8) ?: if (t != null) "ftr" else "-") + "|tfx=" + r(v.targetFlux))
            run.why = "" }
        run.offAtUse = if (t != null) abs(v.targetOff) else 0f
        if (run.kind == MobilityKind.BURN) run.blockedAtUse = burnBlockedAtUse(a, run, target, time)
    }
}

/**
 * The dash's safe-path test against allies: the burn drive's is vanilla's allied-crossing veto ([burnAllyCrossing]:
 * its use and its stop); the microburn's, simplified, no live allied ship of [a]'s size or bigger ahead (within its
 * radius plus [a]'s of the line along its facing) over the dash's look-ahead.
 */
internal fun VanillaSim.dashPathSafe(a: Agent, run: MobilityRun): Boolean {
    if (run.kind == MobilityKind.BURN) return !burnAllyCrossing(a, run)
    if (run.kind != MobilityKind.MICROBURN) return true
    val look = if (run.kind == MobilityKind.MICROBURN) 400f + a.ship.collisionRadius + 500f
        else 3f * (a.baseLim.maxSpeed + 200f)
    val f = Math.toRadians(a.body.facing.toDouble())
    val ux = cos(f).toFloat(); val uy = sin(f).toFloat()
    for (e in agents) {
        if (e === a || e.owner != a.owner || !alive(e) || e.ord() < a.ord()) continue
        val dx = e.body.x - a.body.x; val dy = e.body.y - a.body.y
        val along = dx * ux + dy * uy
        if (along <= 0f || along > look) continue
        if (abs(dx * uy - dy * ux) < e.ship.collisionRadius + a.ship.collisionRadius) return false
    }
    return true
}

/**
 * The burn drive's allied-crossing veto (A.java:745-785, RC7): an allied ship of [a]'s size or bigger (no modules,
 * drones or fighters) within 1,000 of it edge to edge, the two facings' offsets to each other summing to at most
 * 180 - 20 x (gap / 1,000), whose facing arc (60, 45, 30 deg) holds [a]'s position now, 1 s and 2 s along its facing at
 * the dash speed.
 */
internal fun VanillaSim.burnAllyCrossing(a: Agent, run: MobilityRun): Boolean {
    val b = a.body
    val step = run.dashSpeed(a.baseLim.maxSpeed)
    val f = Math.toRadians(b.facing.toDouble())
    val sx = cos(f).toFloat() * step; val sy = sin(f).toFloat() * step
    for (e in agents) {
        if (e === a || e.owner != a.owner || !alive(e) || e.ord() < a.ord() || e.ship.isModule || e.ship.hullClass == HullClass.FIGHTER ||
            e.def?.isDrone == true) continue
        val dx = e.body.x - b.x; val dy = e.body.y - b.y
        val gap = length(dx, dy) - e.ship.collisionRadius - a.ship.collisionRadius
        if (gap > 1000f) continue
        val mine = abs(shortestRotation(b.facing, angleOf(dx, dy)))
        val theirs = abs(shortestRotation(e.body.facing, angleOf(-dx, -dy)))
        if (mine + theirs > 180f - gap / 1000f * 20f) continue
        for (k in 0 until 3) {
            val px = b.x + sx * k; val py = b.y + sy * k
            if (abs(shortestRotation(e.body.facing, angleOf(px - e.body.x, py - e.body.y))) <= (60f - 15f * k) / 2f) return true
        }
    }
    return false
}

/**
 * The burn drive's other path vetoes (systems.md §9.2, A.java:84-612): look-ahead L = 3 x the burning speed; an
 * enemy ship in a 30-degree cone to L, a hostile missile in a 210-degree arc to L + r, or `surrounded` (enemies of
 * size >= own - 2 within 2200 of the end point, one other than the target more than 60 deg off the line from
 * their centroid to the ship; not when reckless, nor when the end point isn't closer to that centroid by 0.1 L).
 */
internal fun VanillaSim.burnPathClear(a: Agent, run: MobilityRun, target: Int, time: Float): Boolean {
    if (run.kind != MobilityKind.BURN) return true
    val speed = run.dashSpeed(a.baseLim.maxSpeed)
    val look = 3f * speed
    val f = Math.toRadians(a.body.facing.toDouble())
    val ux = cos(f).toFloat(); val uy = sin(f).toFloat()
    val ex = a.body.x + ux * look; val ey = a.body.y + uy * look
    // friendly-fire danger along the dash (A.java:238: speed, 2.5 s, the look-ahead)
    if (ffDanger(a, target, ex, ey, speed, 2.5f, look) > 0.1f) return false
    // a capital with its armor ahead fine and its hull up rams through: no enemy or hulk cone (A.java:258-263)
    if (!burnRams(a) && capturedHulksAhead(a.body.x, a.body.y, a.body.facing, look, a.ord() - 1 - burnSizeDrop(a)) > 0) return false
    if (!burnRams(a)) for (e in agents) {
        // ships of size >= smaller(mine), one size smaller again for weak armor and again for low hull; the target
        // counts; hulks (the sim's dead ships, either side) too (A.java:279-291)
        val live = alive(e)
        if ((live && (e.owner == a.owner || e.owner !in 0..1)) || e.ship.hullClass == HullClass.FIGHTER ||
            e.ord() < a.ord() - 1 - burnSizeDrop(a)) continue
        val dx = e.body.x - a.body.x; val dy = e.body.y - a.body.y
        val d = length(dx, dy)
        if (d > look + (if (live) a.ship.collisionRadius + e.ship.collisionRadius else 0f) || d < 1f) continue
        if (abs(shortestRotation(a.body.facing, angleOf(dx, dy))) <= 15f) return false
    }
    if (bombersAhead(a, look)) return false
    val xy = missileXY(a.owner)
    var k = 0
    while (k < xy.size) {
        val dx = xy[k] - a.body.x; val dy = xy[k + 1] - a.body.y
        if (length(dx, dy) <= look + a.ship.collisionRadius && abs(shortestRotation(a.body.facing, angleOf(dx, dy))) <= 105f) return false
        k += 2
    }
    if (a.reckless) return true
    // chasingFar (A.java:939-984): not backing off, the maneuver's target beyond MANEUVER_RANGE_FROM_TARGET + 100
    // (+ r when closing >= 10)
    if (chasingFar(a, target, time)) return true
    return !burnSurrounded(a, target, ex, ey, ex, ey, look)
}

/** The surround test's exemption (A.java:939-984): not backing off, the target beyond MANEUVER_RANGE_FROM_TARGET + 100 (+ r when closing >= 10). */
internal fun VanillaSim.chasingFar(a: Agent, target: Int, time: Float): Boolean {
    val mr = a.ship.maneuverRange ?: return false
    if (a.backingOff || time < a.backOffFlagUntil) return false
    val t = sysTgt(a, target) ?: return false
    val extra = if (closing(t, a) >= 10f) a.ship.collisionRadius + 100f else 100f
    return dist(a, t) > mr + extra
}

/**
 * The burn drive's "not clear" at its use (A.java:341-342: ÒO0000 = surrounded at the 3 x speed end point, and not
 * reckless; the test's own chasing-far exemption, :894, but not the moving-away one: that is the activation's
 * var40 / var41): a burn started surrounded but moving away never takes the surround stop.
 */
internal fun VanillaSim.burnBlockedAtUse(a: Agent, run: MobilityRun, target: Int, time: Float): Boolean {
    if (a.reckless || chasingFar(a, target, time)) return false
    val look = 3f * run.dashSpeed(a.baseLim.maxSpeed)
    val f = Math.toRadians(a.body.facing.toDouble())
    val ex = a.body.x + cos(f).toFloat() * look; val ey = a.body.y + sin(f).toFloat() * look
    return burnSurrounded(a, target, ex, ey, ex, ey, look, awayExempt = false)
}

/**
 * The target's lead point for a dash at [speed] (OO0O.java:3103-3182, RC7: the aimed point the burn AIs face),
 * with [a]'s aim accuracy (Ship.getAimAccuracy; 1.5 without one): the gap less 0.75 x both radii, over
 * (the target's closing speed + [speed]) x accuracy, refined once by the closing term, at most 10 s, of the
 * target's velocity relative to [a].
 */
internal fun VanillaSim.dashLead(a: Agent, t: Tgt, speed: Float): FloatArray {
    val acc = max(1f, a.shooter?.aimAccuracy?.takeIf { it > 0f } ?: 1.5f)
    val b = a.body; val tb = t.body
    val dx = b.x - tb.x; val dy = b.y - tb.y
    val dist = length(dx, dy)
    val gap = max(0f, dist - 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius))
    val rvx = tb.vx - b.vx; val rvy = tb.vy - b.vy
    val closing = if (dist > 1e-3f) (dx * rvx + dy * rvy) / dist else 0f
    var v = (closing + speed) * acc
    if (v <= 10f) v = 20f
    var tt = gap / v
    tt = ((gap - closing * acc * tt) / v).coerceIn(0f, 10f)
    return floatArrayOf(tb.x + rvx * tt, tb.y + rvy * tt)
}

/** A capital whose armor ahead is fine and hull isn't low (A.java:258-263; no flameout-on-impact drive): it rams. */
internal fun VanillaSim.burnRams(a: Agent) = a.ship.hullClass == HullClass.CAPITAL && armorFine(a) && !lowHull(a)

/**
 * Strike-armed enemy fighters (vanilla: bomber wings or STRIKE / DANGEROUS weapons, refitted) within [look] + my
 * radius + 500 in a 120-deg cone ahead, facing me within 105 deg (OO0O.java:2591-2620, RC7).
 */
internal fun VanillaSim.bombersAhead(a: Agent, look: Float): Boolean {
    val b = a.body
    val reach = look + a.ship.collisionRadius + 500f
    for (f in fighterList) {
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
        val dx = f.body.x - b.x; val dy = f.body.y - b.y
        if (length(dx, dy) > reach + f.ship.collisionRadius || abs(shortestRotation(b.facing, angleOf(dx, dy))) > 60f) continue
        if (abs(shortestRotation(f.body.facing, angleOf(-dx, -dy))) > 105f || !strikeFighter(f)) continue
        return true
    }
    return false
}

/**
 * The burn drives' dodge (A.java:590-605, _c78.java:536-550): a dangerous volume within 1,000 and a missileDir the
 * ship can't take on its shield (no shield, down, over 0.95 flux, or the missile outside its arc).
 */
internal fun VanillaSim.burnDodge(a: Agent, time: Float): Boolean {
    val dir = missileDir(a)
    if (dir.isNaN()) return false
    val shielded = a.def?.shield != null && a.def.shield != ShieldKind.NONE
    if (shielded && a.flux() <= 0.95f && shieldCovers(a, dir)) return false
    return dangerNear(a, time, incomingOf(a), 1000f)
}

/**
 * The burn drives' surround test (A.java:800-899, RC7), at the point (px, py): enemies (no fighters) of size >= own
 * - 2, or destroyers, within 2,200 of it; their size-weighted centroid; surrounded when one of them other than the
 * target sits more than 60 deg off the line from the centroid to the ship. Not when the dash's end (ex, ey) isn't
 * closer to that centroid than the ship by 0.1 x [look] (moving away). (Not modelled: vanilla's fighters near frigates
 * and destroyers.) Two passes over the ships, no allocation.
 */
internal fun VanillaSim.burnSurrounded(a: Agent, target: Int, px: Float, py: Float, ex: Float, ey: Float, look: Float,
                                       awayExempt: Boolean = true): Boolean {
    var cx = 0f; var cy = 0f; var w = 0f
    for (e in agents) {
        if (!burnSurroundCounts(a, e, px, py)) continue
        val s = sizeNum(e); cx += e.body.x * s; cy += e.body.y * s; w += s
    }
    if (w <= 0f) return false
    cx /= w; cy /= w
    // moving away from the centroid: not surrounded
    if (awayExempt && length(ex - cx, ey - cy) > length(a.body.x - cx, a.body.y - cy) - 0.1f * look) return false
    // vanilla (A.java:886-899): the angle between centroid->enemy and enemy->ship, for each enemy but the target
    for (e in agents) {
        if (e.index == target || !burnSurroundCounts(a, e, px, py)) continue
        val ang = abs(shortestRotation(angleOf(e.body.x - cx, e.body.y - cy), angleOf(a.body.x - e.body.x, a.body.y - e.body.y)))
        if (ang > 60f) return true
    }
    return false
}

private fun VanillaSim.burnSurroundCounts(a: Agent, e: Agent, px: Float, py: Float) =
    e.owner != a.owner && e.owner in 0..1 && alive(e) && e.ship.hullClass != HullClass.FIGHTER &&
        (e.ord() >= a.ord() - 2 || e.ship.hullClass == HullClass.DESTROYER) && length(e.body.x - px, e.body.y - py) <= 2200f

/**
 * The burn drive's path test while it burns (A.java:663-760, RC7): look-ahead L = 2 x the burning speed; friendly-fire
 * danger along it (1.5 s); an enemy ship (size filter as [burnPathClear]) in a 30-deg cone to L / 2; a hostile missile
 * in a 210-deg arc to L + r; the target about to explode ahead ([aboutToExplode]); or surrounded at the point r + 300
 * ahead when it wasn't at the use ([MobilityRun.blockedAtUse]: captured, or set at the sim's use), unless moving
 * away (L). Not modelled: bombers, hulks, asteroids.
 */
internal fun VanillaSim.burnStopClear(a: Agent, run: MobilityRun, t: Tgt?): Boolean {
    val speed = run.dashSpeed(a.baseLim.maxSpeed)
    val look = 2f * speed
    val f = Math.toRadians(a.body.facing.toDouble())
    val ux = cos(f).toFloat(); val uy = sin(f).toFloat()
    val ex = a.body.x + ux * look; val ey = a.body.y + uy * look
    if (ffDanger(a, t?.index ?: -1, ex, ey, speed, 1.5f, look) > 0.1f) return false
    if (capturedHulksAhead(a.body.x, a.body.y, a.body.facing, 0.75f * look, a.ord() - 1 - burnSizeDrop(a)) > 0) return false
    for (e in agents) {
        // enemies to L / 2, hulks (the sim's dead ships) to 0.75 L (A.java:704-713)
        val live = alive(e)
        if ((live && (e.owner == a.owner || e.owner !in 0..1)) || e.ship.hullClass == HullClass.FIGHTER ||
            e.ord() < a.ord() - 1 - burnSizeDrop(a)) continue
        val dx = e.body.x - a.body.x; val dy = e.body.y - a.body.y
        val d = length(dx, dy)
        if (d > (if (live) 0.5f * look + a.ship.collisionRadius + e.ship.collisionRadius else 0.75f * look) || d < 1f) continue
        if (abs(shortestRotation(a.body.facing, angleOf(dx, dy))) <= 15f) return false
    }
    if (bombersAhead(a, look)) return false
    val xy = missileXY(a.owner)
    var k = 0
    while (k < xy.size) {
        val dx = xy[k] - a.body.x; val dy = xy[k + 1] - a.body.y
        if (length(dx, dy) <= look + a.ship.collisionRadius && abs(shortestRotation(a.body.facing, angleOf(dx, dy))) <= 105f) return false
        k += 2
    }
    val ta = t?.agent
    if (ta != null && aboutToExplode(a, ta, run.info.cooldownDur)) return false
    // the surround stop holds only for a burn that started clear (A.java:689-692: !ÒO0000)
    if (a.reckless || run.blockedAtUse) return true
    val r = a.ship.collisionRadius + 300f
    return !burnSurrounded(a, t?.index ?: -1, a.body.x + ux * r, a.body.y + uy * r, ex, ey, look)
}

/**
 * The burn drives' "target about to explode" (A.java:898-920, RC7): the target under a third of its hull, within my
 * radius + its explosion radius (r + min(200, r)) + (200, or 400 with my shield off or flux over 0.95; + 100 per size
 * over a frigate with a cooldown <= 1 s) x (1 - its hull level / 0.33), within 60 deg ahead.
 */
internal fun VanillaSim.aboutToExplode(a: Agent, t: Agent, cooldown: Float): Boolean {
    val maxHull = t.def?.maxHull ?: return false
    val level = (t.stepper?.hull ?: maxHull) / max(1f, maxHull)
    if (level >= 0.33f) return false
    var extra = if (a.def?.shield == ShieldKind.NONE || a.flux() > 0.95f || a.stepper?.shieldUp != true) 400f else 200f
    if (cooldown <= 1f) extra += 100f * (a.ord() - 2)
    val reach = a.ship.collisionRadius + t.ship.collisionRadius + min(200f, t.ship.collisionRadius) + extra * (1f - level / 0.33f)
    val dx = t.body.x - a.body.x; val dy = t.body.y - a.body.y
    return length(dx, dy) < reach && abs(shortestRotation(a.body.facing, angleOf(dx, dy))) <= 30f
}

/**
 * Vanilla's DRONE_STRIKE AI (ai/system/dosuper.java) at its 0.125-0.25 s interval: with a drone and the flux for a
 * use (flux + use < 0.95), the best enemy ship in reach (its distance, and its distance after the missile's flight,
 * within range + r - 50) by score 1, +2 no shield (not phase), +2 PD under a third of its weapons, +4 overloaded or
 * venting past the flight, +3 high flux (>= 0.9 or under 1,200 free) with 20 % of its hull in raw damage over the
 * last 10 s, x2 for the ship's own target. Fires at it when the score is >= 5 and reaches the threshold 4 +
 * slow-replacement + flux terms + nearby missiles and fighter wings + 3 per missing drone; with every drone, low
 * flux and nothing around it also fires (score >= 5) unless the target isn't down and a roll above
 * (its flux - 0.75) fails (then a 1 s pause). Returns the target's agent index, or -1.
 */
internal fun VanillaSim.droneStrikeAI(g: Gun, a: Agent, time: Float, i: Int, fighters: Array<Fighter>, threat: SystemThreat): Int {
    if (time < g.dsNextEval) return -1
    fun roll(salt: Int) = rnd(a.id + (i * 7 + salt))
    g.dsNextEval = time + 0.125f + 0.125f * roll(1)
    if (a.down()) return -1
    val maxD = g.dsMax
    val dr = g.dsDrones.toInt()
    if (dr <= 0) return -1
    val st = a.stepper ?: return -1
    val use = threat.fluxPerUse / max(1f, st.maxFlux)
    val flux = a.flux()
    if (flux + use >= 0.95f) return -1
    val speed = max(1f, threat.speed)
    val win = (10f / DT).toInt()
    val ownTarget = targetOf(a)
    var best = -1; var bestScore = 0f
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
        val d = dist(a, e)
        val lim = threat.range + e.ship.collisionRadius - 50f
        if (d > lim) continue
        val flight = d / speed
        // closing speed of the target alone (Misc.getClosingSpeed with the shooter still)
        val ux = (e.body.x - a.body.x) / max(1f, d); val uy = (e.body.y - a.body.y) / max(1f, d)
        val closingV = -(e.body.vx * ux + e.body.vy * uy)
        if (d - flight * closingV > lim) continue
        var pd = 0f; var tot = 1e-4f
        for (w in inputs.shooterById[e.id]?.weapons ?: emptyList()) {
            if (!w.pd) continue
            val wt = when (w.size) { 3 -> 4f; 2 -> 2f; else -> 1f }
            pd += wt; tot += wt
        }
        var s = 1f
        // unshielded and not a phase hull (_c70.java:206, RC7: Ship.isPhaseShip, the hull spec's phase flag: not the
        // Vanguard's damper slot)
        if ((e.def?.shield ?: ShieldKind.NONE) == ShieldKind.NONE && !specPhase(e.ship.isPhaseShip, e.ship.reallyPhaseShip)) s += 2f
        if (pd / tot < 0.34f) s += 2f
        if (e.down() && max(e.overloadLeft(), e.ventLeft()) > flight) s += 4f
        val hiFlux = e.flux() >= 0.9f || e.fluxAvailable() < 1200f
        // damage over the last 10 s: the sim's own (raw, all deliveries) plus the captured history before the
        // snapshot, aging out as the window slides past it (it started at zero: n49 seed 5, first strikes missed)
        val before = (e.def?.recentDamage ?: -1f).coerceAtLeast(0f) * max(0f, 1f - time / 10f)
        val recent = before + if (i > 0) e.rawAll[i - 1] - (if (i - 1 - win >= 0) e.rawAll[i - 1 - win] else 0f) else 0f
        if (hiFlux && recent >= 0.2f * max(1f, e.def?.maxHull ?: 1f)) s += 3f
        // x2 for the ship's own target (vanilla: BasicShipAI's target; a CAT ship's is its steering target)
        if (e.index == ownTarget || e.index == g.planAgent) s *= 2f
        if (s > bestScore) { bestScore = s; best = e.index }
    }
    // the missile term: vanilla's threat count within 10 s plus its heavy-missile count within 1,500
    // (dosuper.java:227-234; N.Õ00000(ship, 10) + N.Ô00000(ship, 0, 360, 1500)). Before n58 every hostile missile
    // within 1,500 counted: a cloud of slow fragmentation missiles raised the threshold 5 -> 11 and the drone
    // strike never fired (n54b seed 5, agents/systems54); enemy fighter wings within 2,000 (4,000 when they go
    // for this ship)
    val missiles = missileThreats(a, 10f) + missileHeavy(a, 1500f)
    val wings = HashSet<String>()
    for (f in fighters) {
        if (f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
        val reach = if (f.target == a.index) 4000f else 2000f
        if (length(f.body.x - a.body.x, f.body.y - a.body.y) < reach) wings += f.ship.carrierId ?: f.ship.id
    }
    val rate = threat.replacementRate
    val lowFlux = flux < 0.2f
    val fluxOk = flux + use < 0.8f
    var strike = missiles <= 0 && wings.isEmpty() && rate >= 1f && lowFlux && dr >= maxD
    if (best >= 0) {
        val t = agents[best]
        val down = t.down() && max(t.overloadLeft(), t.ventLeft()) > dist(a, t) / speed
        if (!down) {
            val chance = (t.flux() - 0.75f) * 4f * 0.25f
            if (roll(2) > chance) { strike = false; g.dsNextEval = time + 1f }
            if (dr < maxD && maxD > 1) strike = false
        }
    }
    val thr = 4f + Math.round((1f - rate) * 10f) + (if (lowFlux) -1f else 0f) + (if (fluxOk) 2f else 0f) +
        missiles + wings.size + (maxD - dr) * 3f
    if (bestScore >= thr) strike = true
    return if (strike && best >= 0 && bestScore >= 5f) best else -1
}

/**
 * Vanilla's DamperFieldAI (P.java:70-218, RC7; systems.md §3.2) every 0.2 s with a charge left, not overloaded or
 * venting: the use test is [damperWants] (a big hit due within 1 s the shield won't take, the shield's overload-avoidance
 * drop, the armor damage per second aimed at it over its budget, a dying target about to explode on it). The
 * restrictions (no shield, vent, firing) hold for IN + ACTIVE, the damage cut to the end of OUT. Not modelled: the
 * omega's disabled-weapons rule (the sim disables no weapons), the EMP damage cut.
 */
internal fun VanillaSim.damperAI(a: Agent, dm: Damper, time: Float, incoming: PriorityQueue<Hit>?) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    dm.regen(DT * a.tm())
    if (dm.onUntil >= 0f) {
        // the charge-down (OUT): the damage cut stays, the restrictions lift
        if (dm.outAt >= 0f && time >= dm.outAt) {
            dm.outAt = -1f
            st.useSystem(DefenseSystem(dm.outTime, 0f, def.shieldDamageTakenMult, (def.armor?.armorDamageTakenMult ?: 1f) * dm.armorMult(a.ord()),
                (def.armor?.hullDamageTakenMult ?: 1f) * dm.hullMult(a.ord()), def.upkeep), dm.outTime)
        }
        if (time < dm.onUntil) { if (!a.cat && dm.outAt >= 0f && dm.noShield) st.shieldDown = true; return }
        dm.onUntil = -1f
    }
    if (time < dm.nextEval || dm.charges < 1f || a.down()) return
    dm.nextEval = time + 0.2f
    // the omega's rule (P.java:200-226): the shield's overload-avoidance drop with disabled weapons / engines weighing over 0.33
    if (!damperWants(a, time, incoming, slot = dm.slot) && !(dm.omega && disabledWeight(a) > 0.33f && evalDrop(a, time, incoming))) return
    dm.charges -= 1f
    val armorMult = (def.armor?.armorDamageTakenMult ?: 1f) * dm.armorMult(a.ord())
    val hullMult = (def.armor?.hullDamageTakenMult ?: 1f) * dm.hullMult(a.ord())
    // full effect from IN to the end of OUT; the spec's restrictions (damper: no shield, vent or firing) for IN + ACTIVE
    // (then [Damper.outAt])
    val restricted = max(0f, dm.duration - dm.outTime)
    st.useSystem(DefenseSystem(restricted, 0f, def.shieldDamageTakenMult, armorMult, hullMult, def.upkeep,
        noShield = dm.noShield, noVent = dm.noVent, noFiring = dm.noFiring), restricted)
    dm.onUntil = time + dm.duration / max(0.01f, a.tm())
    dm.outAt = time + restricted / max(0.01f, a.tm())
    // a phase-slot damper's uses aren't its ship system's (the replay counts those against SimShip.system)
    if (!dm.slot) a.sysStarts += time
    if (!a.cat && dm.noShield) st.shieldDown = true
}

/**
 * The damper field AI's use test (P.java:70-181, RC7), and the temporal shell AI's defensive half ([temporal]: G.java:
 * 150-245, the same but for its pressure, which keeps the shield arc's share, and its big-shot test, which ignores low
 * hull). Its incoming-damage eval (a C with the flux component and the public mode: P.java:45-48, C.java:175-224) scans
 * 360 deg: the hits inbound ([projScan]: a big volume makes the big shot when a missile is coming, missileDir) and the
 * enemy weapons firing and aimed at it within 2,500 ([weaponScan]), their armor damage per second the pressure; a shield
 * takes off its arc's share (the shield eval's, C.java:234-390; the whole when that eval stops short). The budget: the
 * armor over 90 deg toward the threat evaluator's primary threat + 10 % of the hull. A dying target about to explode on
 * it counts unless the shield covers it. The sim used to count only big shots from outside a 90-deg arc toward its
 * target, without the weapon scan: the Vanguard's damper fired 2 times in ~12k evaluations (capture5 seed 5).
 */
internal fun VanillaSim.damperWants(a: Agent, time: Float, incoming: PriorityQueue<Hit>?, temporal: Boolean = false,
                                    slot: Boolean = false): Boolean {
    val st = a.stepper ?: return false
    val def = a.def ?: return false
    val shielded = def.shield != ShieldKind.NONE
    val drop = shielded && evalDrop(a, time, incoming)
    threatEval(a, time)
    val vs = vsOf(a)
    val md = shieldMissileDir(a, time)
    // the target: a ship, or a fighter / drone (P.java:70, RC7: the system AI's target, BasicShipAI.target)
    val tg = sysTgtOf(a)
    val t = tg?.agent
    // the shield's cover of the missile and the target (P.java:84-112): within max(90, the active arc) of a raised
    // shield; an omni shield down covers all, a front one down its 90 deg ahead; no shield: none
    val omni = def.shield == ShieldKind.OMNI
    val shF = normalizeAngle(a.body.facing + (if (omni && !vs.rel.isNaN()) vs.rel else def.shieldOffset))
    val covArc = max(90f, st.activeArc)
    fun covers(ang: Float) = when {
        !shielded -> false
        st.shieldUp -> abs(shortestRotation(shF, ang)) <= covArc / 2f
        omni -> true
        else -> abs(shortestRotation(a.body.facing, ang)) <= 45f
    }
    val mCov = !md.isNaN() && covers(md)
    val tCov = tg != null && covers(angleOf(tg.body.x - a.body.x, tg.body.y - a.body.y))
    // the 360-deg eval (C.ö00000); the scans' shared buffers are restored after (the vent and shield modules read theirs)
    val keep = vs.dps.copyOf(); val eta0 = vs.scanEta; val burst0 = vs.oneBurst; val any0 = vs.scanAny
    vs.clearScan()
    val big = projScan(a, vs, incoming, time, 0f, 360f, 1e6f, SCAN_DAMPER)
    weaponScan(a, vs, time, 0f, 360f, 2500f, 1f, assumeFiring = false, burst = false, missiles = false)
    val eta = vs.scanEta
    var pressure = armorDpsOf(a, vs)
    if (shielded && !temporal) pressure -= damperArcShare(a, vs, time, incoming, shF, md, pressure)
    keep.copyInto(vs.dps); vs.scanEta = eta0; vs.oneBurst = burst0; vs.scanAny = any0
    val rating = def.armor?.rating ?: 0f
    val bigShot = !md.isNaN() && (big > 0.5f * rating || big > 0.25f * st.hull)
    val p = vs.primary
    val budget = (if (p >= 0) armorToward(a, angleOf(agents[p].body.x - a.body.x, agents[p].body.y - a.body.y), 90f)
        else rating) + 0.1f * st.hull
    // a dying target (hull < 150 x size) about to explode on it: within my radius + its explosion radius
    // (r + min(200, r), DamagingExplosionSpec.getShipExplosionRadius) + 50 (P.java:149-155)
    val dyingNear = t != null && t.ship.hullClass != HullClass.FIGHTER && (t.stepper?.hull ?: Float.MAX_VALUE) < 150f * t.ord() &&
        dist(a, t) < a.ship.collisionRadius + t.ship.collisionRadius + min(200f, t.ship.collisionRadius) + 50f
    // another phase slot (a phase cloak beside the system): only above 0.9 flux (P.java:130, :173; G.java:191, :237)
    val otherPhase = !shielded && a.ship.isPhaseShip && (temporal || !slot)
    return damperDecision(shielded, otherPhase, temporal, bigShot, eta, lowHull(a), drop, mCov, tCov, pressure, budget,
        dyingNear, vs.allPassiveB, a.flux() > 0.9f)
}

/**
 * The shield arc's share of the damper eval's pressure (P.java:119-122: the shield eval's armor damage per second in
 * its arc, C.java:234-390 in the public mode): the arc is the raised shield's active arc (at least 20 deg), else the
 * omni's toward missileDir [md] or the primary threat, the front's ahead. When that eval stops short (no direction, or
 * a dangerous volume in the arc) its figure stays the 360-deg one: all of [total].
 */
private fun VanillaSim.damperArcShare(a: Agent, vs: VsState, time: Float, incoming: PriorityQueue<Hit>?, shF: Float,
                                      md: Float, total: Float): Float {
    val st = a.stepper ?: return total
    val def = a.def ?: return total
    val p = vs.primary
    val facing = when {
        st.shieldUp -> shF
        def.shield == ShieldKind.OMNI -> if (!md.isNaN()) md else if (p >= 0) angleOf(agents[p].body.x - a.body.x,
            agents[p].body.y - a.body.y) else return total
        else -> if (!md.isNaN() || p >= 0) a.body.facing else return total
    }
    val arc = max(20f, st.activeArc)
    val rating = def.armor?.rating ?: 0f
    vs.clearScan()
    val big = projScan(a, vs, incoming, time, facing, arc, 1e5f, SCAN_DAMPER)
    if ((big > rating * 0.5f && big > st.hull * 0.25f) || big > rating * 4f) return total
    weaponScan(a, vs, time, facing, arc, 2500f, 1f, assumeFiring = false, burst = false, missiles = false)
    // the arc's figure leaves out the armor damage taken mult (C.java:332-338)
    val taken = max(1e-3f, def.armor?.armorDamageTakenMult ?: 1f)
    return (armorDpsOf(a, vs) - vs.dps[5]) / taken + vs.dps[5]
}

/**
 * The damper / temporal shell AI's decision on its eval (P.java:124-181, G.java:183-245): [bigShot] due within 1 s
 * ([eta]) the shield won't take ([drop] or the missile outside its cover [mCov]; the damper: not on [lowHull]); no
 * shield: at once, beside another phase slot ([otherPhase]) only at [highFlux]. Then [pressure] over [budget] (or, low
 * on hull, a quarter of it), or a dying target close by ([dyingNear]) unless the shield covers the target ([tCov]):
 * shielded, also on the overload-avoidance [drop] unless the target is about to blow; unshielded, when some threat isn't
 * passive ([allPassive]: the threat evaluator's every-entry-passive).
 */
internal fun damperDecision(shielded: Boolean, otherPhase: Boolean, temporal: Boolean, bigShot: Boolean, eta: Float,
                            lowHull: Boolean, drop: Boolean, mCov: Boolean, tCov: Boolean, pressure: Float, budget: Float,
                            dyingNear: Boolean, allPassive: Boolean, highFlux: Boolean): Boolean {
    val soon = bigShot && eta < 1f
    if (shielded) { if (soon && (temporal || !lowHull) && (drop || !mCov)) return true }
    else if (otherPhase) { if (soon && (drop || !mCov) && highFlux) return true }
    else if (soon) return true
    var over = pressure > budget
    var nearTgt = false
    if (!shielded || !tCov) {
        if (dyingNear) { over = true; nearTgt = true }
        if (lowHull && pressure > 0.25f * budget) over = true
    }
    return when {
        shielded -> (drop && !nearTgt) || (over && (!nearTgt || !tCov))
        otherPhase -> over && !allPassive && highFlux
        else -> over && !allPassive
    }
}

/**
 * The shield flux per second [a]'s shield takes now at shield damage taken [taken]: vanilla's incoming-damage estimate
 * that the fortress shield AI reads (combat/ai/C.java, RC7: a plain `new C(ship)`, ö00000() -> o00000(1e6),
 * :175-224), from ThreatEval's ports of its two scans: everything queued or flying at it (heavy projectiles,
 * missiles: damage over max(eta, 1 s kinetic, 3 s other), [projScan]) and the enemy weapons firing now and aimed at
 * it within 2,500 (their sustained DPS, missiles left out, [weaponScan]), as shield flux. The sim read the last
 * second's landed hits or the next second's queued ones: between volleys a Monitor under fire read nothing and
 * dropped its shield (capture3: 0.96 vs 0.43 uses per 10 s after the toggle fix). The scans' shared buffers are
 * restored after (the vent and shield modules read theirs).
 */
internal fun VanillaSim.shieldFluxRate(a: Agent, time: Float, incoming: PriorityQueue<Hit>?, taken: Float): Float {
    val d = a.def ?: return 0f
    val vs = vsOf(a)
    val keep = vs.dps.copyOf()
    val eta = vs.scanEta; val burst = vs.oneBurst; val any = vs.scanAny
    vs.clearScan()
    projScan(a, vs, incoming, time, 0f, 360f, 1e6f, SCAN_FORTRESS)
    val r = inputs.rules
    if (DecisionLog.out != null) { var p = 0f; for (k in 0..4) p += vs.dps[k] * r.shieldMult[k]; vs.dbgProj = p * d.fluxPerDamage * taken }
    weaponScan(a, vs, time, 0f, 360f, 2500f, 1f, assumeFiring = false, burst = false, missiles = false)
    var s = 0f
    for (k in 0..4) s += vs.dps[k] * r.shieldMult[k]
    keep.copyInto(vs.dps); vs.scanEta = eta; vs.oneBurst = burst; vs.scanAny = any
    return s * d.fluxPerDamage * taken
}

/**
 * Vanilla's fortress shield AI (RC7 combat/ai/system/intsuper.java:62-118, systems.md §2) and its effect
 * ([Fortress]). Every 0.25-0.5 s, not in the first second after switching on (unless flux >= 0.99), with the
 * shield up: off when all flux is hard; KEEP_SHIELDS_ON while on below 0.95 flux; with `inc` the shield flux per
 * second now ([shieldFluxRate]) and `full` its x0.1 multiplier: on, cost = system flux/s + inc against
 * inc / full without it, off when 1.5 x without < cost; off (idle or OUT: isOn), cost = system flux/s + inc x full
 * against inc, on when cost < without (from OUT back to IN, not a new use). The system drops to OUT when its flux per second can't be paid (A.java:187-208).
 */
internal fun VanillaSim.fortressAI(a: Agent, fs: Fortress, time: Float, incoming: PriorityQueue<Hit>?) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    val fps = if (fs.info.fluxPerSecond > 0f) fs.info.fluxPerSecond else 0.025f * st.maxFlux
    val stages = fs.stages ?: fs.buildStages(def, fps).also { fs.stages = it; st.endCapturedSystem() }
    val dt = DT * a.tm()
    fs.advance(dt)
    if (fs.on && st.flux + fps * dt > st.maxFlux) fs.turnOff()
    fs.onTime = if (fs.on) fs.onTime + dt else 0f
    applyFortressStage(fs, st, stages)
    // the 0.25-0.5 s interval runs on in the first second; one elapsing then is lost (IntervalTracker: elapsed for
    // one frame), not held to the second's end (intsuper.java:65-74)
    if (time >= fs.nextEval) {
        fs.nextEval = time + 0.25f + 0.25f * (rnd(a.id + (time * 8f).toInt()))
        if (fs.onTime > 0f && fs.onTime < 1f && a.flux() < 0.99f) return
        if (!st.shieldUp || a.down()) return
        val level = a.flux()
        val allHard = abs(level - a.hard()) <= 0.01f
        if (allHard && fs.on) { fs.turnOff(); applyFortressStage(fs, st, stages); return }
        if (fs.on && level < 0.95f) a.keepShieldsUntil = time + 0.5f
        // ÕÕO000: the factor at full effect on fresh stats (intsuper.java:47-53), not x the ship's own mult; the
        // estimate is at the shield damage taken now (C.java:220-223: the stage's while on)
        val full = max(1e-3f, fs.shieldFull)
        val k = fs.stage
        val inc = shieldFluxRate(a, time, incoming, if (k in 0..3) stages[k].shieldDamageTakenMult else def.shieldDamageTakenMult)
        DecisionLog.out?.let { decisionEvent(a, time, "fort|inc=" + inc + "|st=" + fs.state + "|p=" + vsOf(a).dbgProj) }
        val cost = fps + if (fs.on) inc else inc * full
        val without = if (fs.on) inc / full else inc
        if (fs.on && without * 1.5f < cost) fs.turnOff()
        else if (!fs.on && cost < without && !travelBlocksSystem(a, time) && fs.turnOn()) a.sysStarts += time
        applyFortressStage(fs, st, stages)
    }
}

/** Puts [fs]'s current stage on the ship's defence ([DefenseResolver.Stepper.useSystem]; idle: a window of 0). */
private fun applyFortressStage(fs: Fortress, st: DefenseResolver.Stepper, stages: Array<DefenseSystem>) {
    val k = fs.stage()
    if (k == fs.stage) return
    fs.stage = k
    if (k < 0) st.useSystem(stages[3], 0f) else st.useSystem(stages[k], Float.MAX_VALUE)
}

/**
 * Vanilla's EMP AI trigger (L.java:15-59, _c91.getPotentialTargets(false)): with flux <= 0.9 (before the use's
 * cost) and not down, an enemy missile within 500, an enemy fighter within 500, or an enemy ship (not
 * phased) within the radii + 500 whose engines (its rear) lie within 500 and aren't behind its raised
 * shield (unless its flux > 0.95). Each part (a missile, a ship's or fighter's engines) within the range of the emitter
 * (systems/D.java:182-230: the emitter slot, ~35 su from the centre on a Shade or Omen; the sim took the range + my
 * radius: Shades used it 0.52 per 10 s vs 0.25 real, on missiles 500-560 out). The sim fired it whenever ready with
 * its target within 600 (n50: CAT Omens 0.98 vs 0.67 real per 10 s; a real Omen facing a shielded Kite held it 13 s). Returns the ship trigger's agent index,
 * -1 for a missile / fighter trigger, -2 for none.
 */
internal fun VanillaSim.empTrigger(a: Agent, fighters: Array<Fighter>, range: Float, threat: SystemThreat? = null): Int {
    if (a.down() || a.flux() > 0.9f) return -2
    val b = a.body
    // the emitter: the first SYSTEM slot (the centre without the captured slots)
    val em = empSlot(threat, 0, b.x, b.y, b.facing)
    val ex = em[0]; val ey = em[1]
    var ship = -2
    var bestD = Float.MAX_VALUE
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.phased) continue
        val d = dist(a, e)
        if (length(e.body.x - ex, e.body.y - ey) > a.ship.collisionRadius + e.ship.collisionRadius + range) continue
        val f = Math.toRadians(e.body.facing.toDouble())
        val rx = e.body.x - cos(f).toFloat() * e.ship.collisionRadius * 0.8f
        val ry = e.body.y - sin(f).toFloat() * e.ship.collisionRadius * 0.8f
        if (length(rx - ex, ry - ey) > range) continue
        val est = e.stepper
        val edef = e.def
        if (est != null && edef != null && est.shieldUp && e.flux() <= 0.95f) {
            val toMe = angleOf(b.x - e.body.x, b.y - e.body.y)
            val covers = edef.shield == ShieldKind.OMNI || abs(shortestRotation(e.body.facing + edef.shieldOffset, toMe)) <= edef.shieldArc / 2f
            if (covers) continue
        }
        if (d < bestD) { bestD = d; ship = e.index }
    }
    if (ship >= 0) return ship
    for (f in fighters) {
        if (f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
        if (length(f.body.x - ex, f.body.y - ey) <= range) return -1
    }
    // a missile within range of any SYSTEM slot (D.java:199-205)
    val xy = missileXY(a.owner)
    val n = max(1, threat?.slotForward?.size ?: 0)
    var k = 0
    while (k < xy.size) {
        for (s in 0 until n) {
            val p = if (s == 0) em else empSlot(threat, s, b.x, b.y, b.facing)
            if (length(xy[k] - p[0], xy[k + 1] - p[1]) <= range) return -1
        }
        k += 2
    }
    return -2
}

/**
 * The world position of [threat]'s SYSTEM slot [s] (Y.computePosition: the slot's ship-local forward and port offsets
 * turned by the facing) for a ship at [x], [y] facing [facing]; the centre when the snapshot has no slots (older
 * captures, or none on the hull: D.java:61-64's fake slot at the centre). The EMP emitter measures its reach from the
 * first one (systems/D.java:188-189, 207-230), missiles from any (:199-205).
 */
internal fun empSlot(threat: SystemThreat?, s: Int, x: Float, y: Float, facing: Float): FloatArray {
    val fw = threat?.slotForward
    val sd = threat?.slotSide
    if (fw == null || sd == null || s >= fw.size || s >= sd.size) return floatArrayOf(x, y)
    val f = Math.toRadians(facing.toDouble())
    val c = cos(f).toFloat(); val n = sin(f).toFloat()
    return floatArrayOf(x + fw[s] * c - sd[s] * n, y + fw[s] * n + sd[s] * c)
}

/**
 * [a]'s EMP emitter (emp.system: IN 0.5, ACTIVE 4, OUT 0.5, cooldown 3, range 500, 20 % of the base capacity per use, no
 * firing during IN and ACTIVE; the captured system's own clock, range and restrictions first, emp.system's for older
 * snapshots): vanilla's AI (RC7 ai/system/for.java:41-70; DO_NOT_VENT while active) at its 0.25-0.5 s
 * interval on [empTrigger], the use failing when its flux can't be paid (systems/return.java raiseFlux), and the arcs
 * ([empArc]) while ACTIVE (systems/D.java:43-50: one each time the flicker timer wraps, every 0.25 x (0.25 + 0.75 r)
 * / 0.8 s, about 20 per use). The sim landed one hit per use.
 */
internal fun VanillaSim.empSystem(g: Gun, a: Agent, idx: IntArray, i: Int, time: Float, fighters: Array<Fighter>, threat: SystemThreat) {
    if (time >= g.empArcFrom && time < g.empArcUntil && time >= g.empNextArc && alive(a)) {
        g.empNextArc = time + 0.25f * (0.25f + 0.75f * (rnd(a.id + "arc" + i))) / 0.8f / max(0.01f, a.tm())
        empArc(g, a, idx, i, fighters, rnd(a.id + "pick" + i))
    }
    if (a.phased) { empPhaseCut(g, a, time, threat); return }
    if (a.down() || time + DT < g.sysNext || time < g.empNextEval || travelBlocksSystem(a, time)) return
    g.empNextEval = time + 0.25f + 0.25f * (rnd(a.id + i))
    if (empTrigger(a, fighters, empRange(threat), threat) == -2) return
    val st = a.stepper
    if (st != null && st.flux + threat.fluxPerUse > st.maxFlux) return
    if (threat.fluxPerUse > 0f) st?.addFlux(threat.fluxPerUse)
    val tm = max(0.01f, a.tm())
    val inT = if (threat.inTime >= 0f) threat.inTime else 0.5f
    val on = inT + if (threat.activeDur >= 0f) threat.activeDur else 4f
    val all = on + if (threat.outTime >= 0f) threat.outTime else 0.5f
    g.empArcFrom = time + inT / tm; g.empArcUntil = time + on / tm; g.empNextArc = g.empArcFrom
    // DO_NOT_VENT while active (IN + ACTIVE + OUT), the last 0.5 s flag outliving it by ~0.3 s
    a.doNotVentUntil = max(a.doNotVentUntil, time + all / tm + 0.3f)
    // the spec's restrictions (emp: no firing) for IN + ACTIVE: they lift in OUT
    val d = a.def
    val noFire = SysFlags.has(threat.restrict, SysFlags.NO_FIRING, true)
    val noShield = SysFlags.has(threat.restrict, SysFlags.NO_SHIELD, false)
    val noVent = SysFlags.has(threat.restrict, SysFlags.NO_VENT, false)
    if (st != null && d != null && !st.systemOn && (noFire || noShield || noVent)) st.useSystem(DefenseSystem(on, 0f, d.shieldDamageTakenMult,
        d.armor?.armorDamageTakenMult ?: 1f, d.armor?.hullDamageTakenMult ?: 1f, d.upkeep, noShield = noShield, noVent = noVent,
        noFiring = noFire), on)
    g.sysNext = time + DT + threat.cycle
    a.sysStarts += time
}

/**
 * A phased ship's EMP emitter (a Shade's): the cloak blocks the system command while it is on (the cloak spec has no
 * firing, systems/return.java:431-439: blockCommandForOneFrame(USE_SYSTEM) for the ship's phase cloak), and cuts a running
 * emitter straight to its cooldown (systems/P.java:82-90: an active system with threat amount > 0, the emp's 4, that
 * can't be used while the right-click system is on: chargeTracker to COOLDOWN, the full cooldown ahead). The sim kept
 * arcing and re-used it phased (Shade 0.35 uses per 10 s vs 0.15 real on capture9; real uses cut 0.3-0.9 s in).
 */
private fun VanillaSim.empPhaseCut(g: Gun, a: Agent, time: Float, threat: SystemThreat) {
    if (time >= g.empArcUntil) return
    g.empArcUntil = time
    val tm = max(0.01f, a.tm())
    g.sysNext = time + DT + (if (threat.cooldownDur >= 0f) threat.cooldownDur else 3f) / tm
    a.doNotVentUntil = min(a.doNotVentUntil, time + 0.3f)
    val st = a.stepper ?: return
    val d = a.def ?: return
    if (st.systemOn) st.useSystem(DefenseSystem(0f, 0f, d.shieldDamageTakenMult, d.armor?.armorDamageTakenMult ?: 1f,
        d.armor?.hullDamageTakenMult ?: 1f, d.upkeep), 0f)
}

/**
 * One EMP arc (systems/D.java:43-80, getPotentialTargets(true) :187-277): a pick among the enemy ships' engines and
 * weapons within reach of the emitter (a raised shield in the way takes it), enemy fighters and hostile missiles in
 * reach; a ship's arc is 100 ENERGY + 500 EMP from the emitter ([FireControl.systemHit]), a missile's flames it out
 * and disarms it ([MissileSim.zapNearest]). Simplified: the emitter at the ship's centre, reach 500 + half its radius;
 * a ship's parts estimated (weapons + 2 engines per size step from a frigate's 2) and the share of its hull within
 * reach; picks uniform per part (vanilla weights them by distance), deterministic from [u].
 */
private fun VanillaSim.empArc(g: Gun, a: Agent, idx: IntArray, i: Int, fighters: Array<Fighter>, u: Float) {
    val b = a.body
    val threat = g.shooter.systemThreat
    val range = empRange(threat)
    // from the emitter slot when captured: the range itself; else from the centre, range + half the radius
    val slotted = (threat?.slotForward?.size ?: 0) > 0
    val em = empSlot(threat, 0, b.x, b.y, b.facing)
    val ex = em[0]; val ey = em[1]
    val reach = if (slotted) range else range + 0.5f * a.ship.collisionRadius
    val xy = missileXY(a.owner)
    var nm = 0
    var k = 0
    while (k < xy.size) { if (length(xy[k] - ex, xy[k + 1] - ey) <= reach) nm++; k += 2 }
    var total = nm.toFloat()
    for (pass in 0..1) {
        var acc = nm.toFloat()
        val pick = u * total
        if (pass == 1 && pick < nm) { missileZap(a.owner, ex, ey, reach); return }
        for (e in agents) {
            val w = empParts(a, e, reach, range, ex, ey)
            if (w <= 0f) continue
            acc += w
            if (pass == 1 && pick < acc) { val ti = idx[e.index]; if (ti >= 0) g.targets[ti].systemHit(g.shooter, g.tl, i); return }
        }
        for (f in fighters) {
            if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
            if (length(f.body.x - ex, f.body.y - ey) > reach + f.ship.collisionRadius) continue
            acc += 1f
            if (pass == 1 && pick < acc) { g.index[f.ship.id]?.let { g.targets[it].systemHit(g.shooter, g.tl, i) }; return }
        }
        if (pass == 0) { total = acc; if (total <= 0f) return }
    }
}

/** An enemy ship's engines and weapons within [reach] of [a]'s emitter, as EMP arc candidates (0: none; phased ships none). */
private fun VanillaSim.empParts(a: Agent, e: Agent, reach: Float, range: Float, ex: Float, ey: Float): Float {
    if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.phased) return 0f
    val r = max(1f, e.ship.collisionRadius)
    val d = length(e.body.x - ex, e.body.y - ey)
    if (d > r + a.ship.collisionRadius + range) return 0f
    val share = ((reach - (d - r)) / (2f * r)).coerceIn(0f, 1f)
    val parts = (e.shooter?.weapons?.size ?: 0) + 2 * max(1, e.ord() - 1)
    return parts * share
}

/** The EMP emitter's range: the spec's (getRange), else emp.system's 500 (older snapshots). */
private fun empRange(t: SystemThreat?): Float = if (t != null && t.sysRange > 0f) t.sysRange else 500f

/**
 * Vanilla's acausal disruptor AI (ai/system/While.java, RC7 _c67.java, every 0.0625-0.125 s) and its effect: on
 * the ship's target (not down, not a fighter), with flux + the use's cost <= 0.85, wanted when the target is phased
 * now or has a displacer-class system, or is shielded and its shield covers this ship (within min(arc + 20, active
 * arc + 40)) or allies are within a 120-deg cone toward it out to 2,000; used when it is within the reach + 0.56 x
 * the radii; DO_NOT_VENT while active. (The sim used to want any phase-cloak hull, and unshielded targets through
 * the ally clause.) At full effect (after
 * the charge-up) the target, if still not down, overloads for DISRUPTION_DUR ([Disruptor.overload], 1 s base). Not modelled before n52: a Harbinger
 * overloaded a Fury at 0.15 flux and a Medusa at 0.06 (n51 seed 8, ~20 % of CAT's hull lost there).
 */
internal fun VanillaSim.disruptorAI(a: Agent, dz: Disruptor, time: Float) {
    if (dz.hitAt >= 0f && time >= dz.hitAt) {
        val t = agents[dz.target]
        if (alive(t) && !t.down()) t.stepper?.forceOverload(dz.overload)
        dz.hitAt = -1f
    }
    if (time < dz.nextEval || dz.hitAt >= 0f || time < dz.readyAt) return
    dz.nextEval = time + 0.0625f + 0.0625f * (rnd(a.id + (time * 16f).toInt()))
    // a phased ship can't use its system (Harbingers are phased much of the time: n52 sim 1.2-1.3 uses per 10 s vs 0.1-0.3)
    if (a.down() || a.phased || travelBlocksSystem(a, time)) return
    val ti = targetOf(a)
    if (ti < 0) return
    val t = agents[ti]
    if (!alive(t) || t.down() || t.ship.hullClass == HullClass.FIGHTER) return
    val st = a.stepper ?: return
    if (a.flux() + dz.info.fluxPerUse / max(1f, st.maxFlux) > 0.85f) return
    val d = dist(a, t)
    val reach = dz.range + 0.75f * 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
    if (d > reach) return
    // wanted (RC7 _c67.java:112-131): the target phased now, or with a displacer-class system (systems.I), or its shield
    // (on or off: an off shield's active arc is 0) covering this ship within min(arc + 20, active arc + 40); only for a
    // shielded target, allies (fighters too) within 2,000 in a 120-deg cone toward it. Not modelled: the
    // IN_CRITICAL_DPS_DANGER clause (the threat evaluator's primary threat) and DELAY_STRIKE_FIRE.
    val tdef = t.def
    var want = t.phased || t.ship.system?.let { isDisplacer(it) || isTeleporter(it) } == true
    if (!want && tdef != null && tdef.shield != ShieldKind.NONE) {
        val toMe = angleOf(a.body.x - t.body.x, a.body.y - t.body.y)
        val facing = if (tdef.shield == ShieldKind.OMNI && !t.omniNow.isNaN()) t.omniNow else t.body.facing + tdef.shieldOffset
        val active = if (t.stepper?.shieldUp == true) tdef.shieldArc else 0f
        want = abs(shortestRotation(facing, toMe)) <= min(tdef.shieldArc + 20f, active + 40f) / 2f
        if (!want) want = alliesInCone(a, angleOf(t.body.x - a.body.x, t.body.y - a.body.y), 60f, 2000f)
    }
    // or IN_CRITICAL_DPS_DANGER with the target its primary threat (_c67.java:133-135; the threat evaluator's hook)
    if (!want && criticalThreat(a) != ti) return
    if (dz.info.fluxPerUse > 0f) st.addFlux(dz.info.fluxPerUse)
    // DELAY_STRIKE_FIRE for half the charge-up on a shielded or phased target (_c67.java:140-142)
    if (t.stepper?.shieldUp == true || t.phased) a.delayStrikeFireUntil = time + 0.5f * dz.inTime / max(0.01f, a.tm())
    // DO_NOT_VENT while active (IN + ACTIVE + OUT), the last 0.5 s flag outliving it by ~0.3 s
    a.doNotVentUntil = max(a.doNotVentUntil, time + (dz.info.inTime + dz.info.activeDur + dz.info.outTime) / max(0.01f, a.tm()) + 0.3f)
    dz.target = ti
    dz.hitAt = time + dz.inTime / max(0.01f, a.tm())
    dz.readyAt = time + dz.cycle / max(0.01f, a.tm())
    a.sysStarts += time
}

/**
 * Vanilla's entropy amplifier AI (RC7 combat/ai/system/O0OO.java:50-127, every 0.25-0.5 s) and its effect
 * ([Entropy]): on the ship's target (not phased, not a fighter, not already amplified) within the reach - 0.75 x the
 * radii, with flux + the use's cost <= 0.75 (unless the cost alone is 0.75 or more) and the flux to pay it; wanted
 * when its gun range reaches the target (+ 0.75 x the radii) or an ally of its is within 1,500 + the target's radius
 * of it. Not modelled: IN_CRITICAL_DPS_DANGER, the phase attack-run flags, DELAY_STRIKE_FIRE, a missile reach for
 * short-ranged ships.
 */
internal fun VanillaSim.entropyAI(a: Agent, en: Entropy, time: Float) {
    if (en.target >= 0) {
        val ts = agents[en.target].stepper
        val on = time >= en.from && time < en.until && alive(a)
        ts?.takenMult = if (on) en.mult else 1f
        if (time >= en.until || !alive(a)) { ts?.takenMult = 1f; en.target = -1 }
    }
    if (time < en.nextEval) return
    en.nextEval = time + 0.25f + 0.25f * (rnd(a.id + "ea" + (time * 4f).toInt()))
    if (time < en.readyAt || a.down() || a.phased || travelBlocksSystem(a, time)) return
    val ti = targetOf(a)
    if (ti < 0) return
    val t = agents[ti]
    val st = a.stepper ?: return
    if (!alive(t) || t.phased || t.ship.hullClass == HullClass.FIGHTER || (t.stepper?.takenMult ?: 1f) > 1f) return
    val d = dist(a, t)
    val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
    if (d + rr > en.range) return
    val use = en.info.fluxPerUse / max(1f, st.maxFlux)
    if ((a.flux() + use > 0.75f && use < 0.75f) || st.flux + en.info.fluxPerUse > st.maxFlux) return
    val reach = a.ranges?.maxGun ?: a.ship.weaponReach
    // in reach, unless IN_CRITICAL_DPS_DANGER with the target its primary threat (O0OO.java:97, 110; the hook)
    var want = reach >= d + rr && criticalThreat(a) != ti
    if (!want) for (f in agents) {
        if (f === a || f.owner != a.owner || !alive(f) || f.ship.hullClass == HullClass.FIGHTER) continue
        if (dist(f, t) < 1500f + t.ship.collisionRadius) { want = true; break }
    }
    if (!want) return
    if (en.info.fluxPerUse > 0f) st.addFlux(en.info.fluxPerUse)
    // DELAY_STRIKE_FIRE for half the charge-up on a shielded or phased target (O0OO.java:112-114)
    if (t.stepper?.shieldUp == true || t.phased) a.delayStrikeFireUntil = time + 0.5f * en.inTime / max(0.01f, a.tm())
    val k = 1f / max(0.01f, a.tm())
    en.target = ti
    en.from = time + 0.5f * en.inTime * k
    en.until = time + (en.inTime + en.activeDur + 0.5f * en.outTime) * k
    en.readyAt = time + (en.inTime + en.activeDur + en.outTime + en.cooldown) * k
    a.sysStarts += time
}

/**
 * Vanilla's temporal shell AI (RC7 combat/ai/system/G.java:52-247, every 0.25-0.5 s; DO_NOT_VENT while active) and
 * its time mult ([TemporalShell]). With a target: nothing above 0.7 flux; used when the gun range reaches it (- 0.75 x
 * the radii), or would with 3 s at its top speed, while closing on it at over 5 su/s, or half the gun range reaches
 * it. Without enemies within 5,000, at zero flux and no target: used to travel. Then the damper's rules
 * ([damperWants]: a big hit the shield won't take, the overload-avoidance drop, pressure, a dying target close by).
 * Not modelled: orders and escorts, the heading-alignment test of the travel rule.
 */
internal fun VanillaSim.temporalShellAI(a: Agent, ts: TemporalShell, time: Float, incoming: PriorityQueue<Hit>?) {
    a.sysTm = (if (time >= ts.from && time < ts.until) ts.maxTm else 1f) / ts.capturedFactor
    if (time < ts.end) a.doNotVentUntil = max(a.doNotVentUntil, ts.end + 0.3f)
    if (time < ts.nextEval) return
    ts.nextEval = time + 0.25f + 0.25f * (rnd(a.id + "ts" + (time * 4f).toInt()))
    if (time < ts.end || time < ts.readyAt || a.down() || !alive(a) || travelBlocksSystem(a, time)) return
    val st = a.stepper ?: return
    if (st.flux + ts.info.fluxPerUse > st.maxFlux) return
    // a ship or a fighter / drone (G.java:52, RC7: BasicShipAI.target)
    val t = sysTgtOf(a)
    var use = false
    if (t != null) {
        if (a.flux() > 0.7f) return
        val edge = dist(a, t) - 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
        val gun = a.ranges?.maxGun ?: a.ship.weaponReach
        use = ((gun >= edge || gun + 3f * a.ship.cruiseSpeed >= edge) && closing(t, a) > 5f) || 0.5f * gun >= edge
    } else if (st.flux <= 0f) {
        use = agents.none { e -> e.owner != a.owner && e.owner in 0..1 && alive(e) && dist(a, e) < 5000f }
    }
    if (!use) use = damperWants(a, time, incoming, temporal = true)
    if (!use) return
    if (ts.info.fluxPerUse > 0f) st.addFlux(ts.info.fluxPerUse)
    // the time mult without the shell (it is off now)
    ts.use(time, a.tm())
    a.sysStarts += time
}

/**
 * Any ally of [a] (a ship, or a fighter of its side) within [range] of it and [half] degrees of bearing [dir]
 * (OO0O.super(ship, loc, angle, arc, range, false, false), RC7 OO0O.java:3027-3049: allied weight > 0).
 */
internal fun VanillaSim.alliesInCone(a: Agent, dir: Float, half: Float, range: Float): Boolean {
    val b = a.body
    for (f in agents) {
        if (f === a || f.owner != a.owner || !alive(f)) continue
        val dx = f.body.x - b.x; val dy = f.body.y - b.y
        if (dx * dx + dy * dy <= range * range && abs(shortestRotation(dir, angleOf(dx, dy))) <= half) return true
    }
    for (f in fighterList) {
        if (f.dead || f.ship.owner != a.owner) continue
        val dx = f.body.x - b.x; val dy = f.body.y - b.y
        if (dx * dx + dy * dy <= range * range && abs(shortestRotation(dir, angleOf(dx, dy))) <= half) return true
    }
    return false
}

/**
 * The dash AIs' armor test (A.java:239-241, 694-696, ifsuper.java:227-229, RC7): the armor evaluator's mean over the
 * 90 deg ahead ([armorToward]) over 75 % of the rating; weak armor and low hull (< 150 x size) each take a size down.
 * The sim read the grid's worst cell loss (one cell stripped anywhere: weak armor).
 */
internal fun VanillaSim.armorFine(a: Agent): Boolean {
    val rating = a.def?.armor?.rating ?: return true
    if (rating <= 0f) return true
    return armorToward(a, a.body.facing, 90f) / rating > 0.75f
}

internal fun VanillaSim.lowHull(a: Agent) = (a.stepper?.hull ?: Float.MAX_VALUE) < 150f * a.ord()

internal fun VanillaSim.burnSizeDrop(a: Agent) = (if (armorFine(a)) 0 else 1) + (if (lowHull(a)) 1 else 0)

/**
 * The order the dash AIs read (A.java:181-232, ifsuper.java:172-223, RC7): the fleet member's assignment's target
 * location (a ship target's live position; none when it is gone) as [DashOrder.x]/[DashOrder.y], NaN none; the
 * facing test (within 5 deg, never for an AVOID task), CAPTURE (switch index 6 = CombatTaskType ordinal 5: no attack
 * dash without high threat) and the order's distance. Null: no order.
 */
internal class DashOrder(val x: Float, val y: Float, val d: Float, val facing: Boolean, val capture: Boolean)

internal fun VanillaSim.dashOrder(a: Agent): DashOrder? {
    val inf = a.info ?: return null
    val kind = taskKind(a)
    if (kind.isEmpty()) return null
    var x = inf.assignmentX; var y = inf.assignmentY
    inf.assignmentTargetId?.let { id ->
        val e = agents.firstOrNull { it.id == id } ?: return@let
        if (!alive(e)) return null
        x = e.body.x; y = e.body.y
    }
    if (x.isNaN() || y.isNaN()) return null
    val b = a.body
    val facing = dashOrderFacing(kind, shortestRotation(b.facing, angleOf(x - b.x, y - b.y)))
    return DashOrder(x, y, length(x - b.x, y - b.y), facing, kind == "CAPTURE")
}

/** [dashOrder]'s facing test: the order location within 5 deg of the facing; an AVOID task never counts (var15 / var14). */
internal fun dashOrderFacing(kind: String, off: Float): Boolean = kind != "AVOID" && abs(off) <= 5f

/** An AVOID task's ship within 4,000 and 5 deg of the facing blocks the dash (A.java:362-371, ifsuper.java:321-330). */
internal fun VanillaSim.avoidAhead(a: Agent): Boolean {
    val set = avoided(a.owner) ?: return false
    val b = a.body
    for (e in agents) {
        if (!set[e.index] || e.owner == a.owner || !alive(e)) continue
        val dx = e.body.x - b.x; val dy = e.body.y - b.y
        if (dx * dx + dy * dy <= 4000f * 4000f && abs(shortestRotation(b.facing, angleOf(dx, dy))) <= 5f) return true
    }
    return false
}

/**
 * The maneuver heading gate (A.java:453-466, ifsuper.java:390-401, RC7): moving to a location, escorting or
 * retreating, a dash at a target waits while the maneuver's heading is over 20 deg off the facing.
 */
internal fun VanillaSim.dashHeadingOff(a: Agent): Boolean {
    if (a.mv != MV_MOVE && a.mv != MV_ESCORT && a.mv != MV_RETREAT) return false
    val want = mobView.desiredFacing
    return !want.isNaN() && abs(shortestRotation(a.body.facing, want)) > 20f
}

/**
 * Vanilla's burn drive toggle activation (A.java:375-605, systems.md §9.2), for a ship with no orders, not
 * retreating: the coast-out rule with no target, then the attack dashes R1-R6 and the dodge (left out: its
 * dangerous-volume scan). Path safety and the surround test are [MobilityView.pathSafe] ([dashPathSafe],
 * [burnPathClear]). The shared dash rule ([MobilityRun.wantsUse]) fired at any faced target beyond reach: n48
 * seed 1, burn drives used 0.28-0.37 times per ship per 10 s in the sim, 0.05-0.10 really.
 */
internal fun VanillaSim.burnToggleWant(a: Agent, run: MobilityRun, t: Tgt?, time: Float, backOff: Boolean): Boolean {
    val b = a.body
    if (!mobView.pathSafe) return false
    val speed = run.dashSpeed(a.baseLim.maxSpeed)
    val range = run.info.inTime * speed * 0.5f + run.info.activeDur * speed + a.ship.collisionRadius
    val look = 3f * speed
    val dur = run.info.inTime + run.info.activeDur
    // settled (A.java:321-325): 3 s without turning and at 95 % of top speed; a drive that may turn (combat_burn): 75 %
    val settledFull = if (run.turnAllowed) b.speed >= 0.75f * a.baseLim.maxSpeed else a.settledFor > 3f && b.speed >= 0.95f * a.baseLim.maxSpeed
    val settledAny = run.turnAllowed || a.settledFor > 0f
    // the target about to explode ahead blocks it (A.java:330-332)
    val ta = t?.agent
    if (ta != null && aboutToExplode(a, ta, run.info.cooldownDur)) return false
    // BACK_OFF: only facing away (>= 100 deg) from the target
    if (backOff) { if (t == null) return false; if (abs(shortestRotation(angleOf(t.body.x - b.x, t.body.y - b.y), b.facing)) < 100f) return false }
    // an order location not within 5 deg of the facing: no dash (A.java:349-356; RUN_QUICKLY not modelled); facing a
    // far one (beyond the reach + 500), settled at full speed: dash to it (A.java:373-376)
    val ord = dashOrder(a)
    if (ord != null && !ord.facing) return false
    if (avoidAhead(a)) return false
    val ordFar = ord != null && ord.d > range + 500f
    if (ordFar && settledFull) { run.why = "B1"; return true }
    if (t == null) {
        if (ord != null && !ordFar) return false
        // coast out: no threat, the maneuver's heading within 5 deg of the facing (none wished counts: A.java:385-389),
        // settled at full speed, not engaged
        val v = mobView
        val aligned = v.desiredVx.isNaN() || (v.desiredVx * v.desiredVx + v.desiredVy * v.desiredVy < 1e-6f) ||
            abs(shortestRotation(angleOf(v.desiredVx, v.desiredVy), b.facing)) < 5f
        // (then the dodge: A.java:590-605)
        run.why = "Bcoast"
        return (threatLevel(a) <= 0f && settledFull && aligned) || burnDodge(a, time)
    }
    // a CAPTURE order dashes at a target only under high threat (A.java:400, var14); the maneuver's heading gate
    if (ord != null && ord.capture && !vsOf(a).underThreat()) return false
    if (dashHeadingOff(a)) return false
    val flux = a.flux(); val tf = t.flux()
    // moving well away from the enemy centroid lifts the flux guard (A.java:345, var41)
    if (!movingAwayFromEnemies(a, look) && flux > 0.75f) return false
    val armorOk = armorFine(a); val low = lowHull(a)
    if (low && !armorOk) return false
    if (!settledAny) return false
    val selfLowFlux = flux <= 0.35f
    val tgtHighFlux = tf >= 0.75f
    val selfLower = (flux < 0.65f && flux < tf - 0.2f) || flux <= 0f
    val tgtBigger = t.ord() > a.ord()
    val tgtSmaller = t.ord() < a.ord()
    val sameSize = t.ord() == a.ord()
    val d = dist(a, t)
    val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
    // the aimed tests take the target's position: A.java:460 computes the lead point for the dash speed
    // (OO0O.java:3103-3182) and :461 overwrites it with the target's location (RC7). On top of the allied-crossing
    // veto (vv-capture8 dumps, salt 0): enforcer uses 0.29 -> 0.26 (real 0.24), vanguard 0.26 -> 0.24 (0.15), legion
    // 0.18 -> 0.20 (0.23); totals unchanged.
    val lp = floatArrayOf(t.body.x, t.body.y)
    val off = abs(shortestRotation(b.facing, angleOf(lp[0] - b.x, lp[1] - b.y)))
    // facing the target: within (30 + tol) / 2 ([dashFacingTol], A.java:375-384, 462)
    val facingTgt = off <= dashFacingTol(a)
    val band = d > 0.25f * range && d <= 0.7f * range
    // lead: the target's miss distance from the dash segment, 1.3 rr .. 0.75 gun range + rr, within +-80 deg
    val gun = a.ranges?.maxGun ?: a.ship.weaponReach
    val f = Math.toRadians(b.facing.toDouble()); val ux = cos(f).toFloat(); val uy = sin(f).toFloat()
    val along = ((lp[0] - b.x) * ux + (lp[1] - b.y) * uy).coerceIn(0f, look)
    val miss = length(b.x + ux * along - lp[0], b.y + uy * along - lp[1])
    val lead = miss > 1.3f * rr && miss < 0.75f * gun + rr && off <= 80f
    // behind: dot(unit(me - target), target's facing) < -0.35; aggressive / reckless: < 0.3 (not a frigate at a capital)
    val dxm = b.x - t.body.x; val dym = b.y - t.body.y; val dm = max(1f, length(dxm, dym))
    val tfr = Math.toRadians(t.body.facing.toDouble())
    val dot = (dxm * cos(tfr).toFloat() + dym * sin(tfr).toFloat()) / dm
    var behind = dot < -0.35f
    if ((a.reckless || a.aggressive) && dot < 0.3f && !(t.ship.hullClass == HullClass.CAPITAL && a.ship.hullClass == HullClass.FRIGATE)) behind = true
    // the target's danger: STRIKE weapon weight (S1 M3 L7) at or over my size's threshold, or a capital; cleared
    // when it faces > 30 deg off me and I'm its size or bigger (> 120 deg and one size smaller), by size rules, and
    // while it is overloaded or venting longer than the dash
    var danger = strikeWeightOf(t) >= when (a.ship.hullClass) {
        HullClass.CAPITAL -> 7f; HullClass.CRUISER -> 6f; HullClass.DESTROYER -> 2f; else -> 1f
    } || t.ship.hullClass == HullClass.CAPITAL
    if (danger) {
        val tOff = abs(shortestRotation(t.body.facing, angleOf(b.x - t.body.x, b.y - t.body.y)))
        if (tOff > 30f && a.ord() >= t.ord()) danger = false
        else if (tOff > 120f && a.ord() >= t.ord() - 1) danger = false
    }
    val tc = t.ship.hullClass
    if (a.ship.hullClass == HullClass.CAPITAL && !low && (tc == HullClass.FRIGATE || tc == HullClass.FIGHTER)) danger = false
    if (a.ship.hullClass == HullClass.CAPITAL && armorOk && tc == HullClass.DESTROYER) danger = false
    if (a.ship.hullClass == HullClass.CRUISER && armorOk && tc == HullClass.FRIGATE) danger = false
    if (a.ship.hullClass == HullClass.CRUISER && tc == HullClass.FIGHTER) danger = false
    if (a.reckless && !low && a.ord() - 1 >= t.ord()) danger = false
    if (t.down() && max(t.overloadLeft(), t.ventLeft()) > dur) danger = false
    val tReach = t.threatRange()
    val carrierOrLong = tReach > gun * 1.1f
    val shortReach = tReach < gun * 0.9f
    val far = d - rr > gun * 1.2f
    val faster = tgtMaxSpeed(t) > a.baseLim.maxSpeed + 5f
    val opening = closing(t, a) < 0f
    var want = !low && selfLower && (tgtSmaller || ((a.def?.armor?.rating ?: 0f) > 1.2f * (t.agent?.def?.armor?.rating ?: 0f) && sameSize) || behind)
    if (!far && shortReach) want = false
    val far1 = d > look + rr
    val far2 = d > 0.5f * look + rr
    val far3 = d > range + rr + 0.5f * gun
    // R1: a flyby strike at a bigger target (or 5% of the time)
    if ((tgtBigger || rnd(a.id + (time * 4f).toInt()) >= 0.95f) && band && lead) { run.why = "B2"; return true }
    // R2
    if (danger && !behind && !far3) return false
    // R3: a long dash at a faced target (DO_NOT_BACK_OFF 5 s)
    if ((want || (far3 && selfLowFlux)) && far1 && facingTgt) { a.doNotBackOffUntil = time + 5f; run.why = "BL"; return true }
    // R4
    if (want && ((sameSize && selfLowFlux && tgtHighFlux) || tgtSmaller) && (far1 || (far2 && tgtSmaller && armorOk && !low)) && facingTgt) { run.why = "B3"; return true }
    // R5
    if (sameSize && selfLowFlux && tgtHighFlux && band && lead) { run.why = "B4"; return true }
    // R6: chasing a longer-reach or carrier target that runs or is faster
    if (want && far && carrierOrLong && (faster || opening) && !tgtBigger && facingTgt && far2) { run.why = "B5"; return true }
    // the dodge: a dangerous volume within 1,000 the shield can't take (A.java:590-605)
    return burnDodge(a, time).also { if (it) run.why = "Bdodge" }
}

/**
 * The dash AIs' aimed-test tolerance (A.java:375-384, 462; ifsuper.java:337-344, 419, RC7): the target within
 * (30 + tol) / 2 of the facing, tol 5 when maneuvers/V.java's best weapon facing for a point at the ship's radius
 * (V.super(ship, target, radius + 100): [broadsideSweep] at r0 = radius) is within 5 deg (frigates) or 11 deg (others)
 * of the nose, else 30: 17.5 deg for a ship whose guns bear forward, 30 for a broadside one. The sim took 30 for all.
 */
internal fun VanillaSim.dashFacingTol(a: Agent): Float {
    if (!a.dashFacingTol.isNaN()) return a.dashFacingTol
    val ws = a.shooter?.weapons
    val off = if (ws == null) 0f else {
        val sc = broadsideSweep(a, ws, a.ship.collisionRadius)
        val nose = sc[0]; val bestL = sc[1]; val dirL = sc[2]; val bestR = sc[3]; val dirR = sc[4]
        when {
            nose >= bestL - 0.5f && nose >= bestR - 0.5f -> 0f
            bestL <= 0f && bestR <= 0f -> 0f
            bestL > bestR -> dirL
            bestR > bestL -> dirR - 360f
            else -> min(dirL, 360f - dirR)
        }
    }
    a.dashFacingTol = dashFacingTolOf(off, a.ship.hullClass == HullClass.FRIGATE)
    return a.dashFacingTol
}

/** [dashFacingTol]'s rule: best facing [off] from the nose within 5 (frigate) / 11 deg -> 17.5, else 30. */
internal fun dashFacingTolOf(off: Float, frigate: Boolean): Float =
    (30f + if (abs(off) <= (if (frigate) 5f else 11f)) 5f else 30f) / 2f

/**
 * Vanilla's microburn AI (systems.md §8.2-8.3, system.a / _c78.java), for a ship with no orders, not retreating:
 * the burst reach (400) and its end point 450 ahead; path checks (enemies of size >= smaller(mine) in a 30-deg cone
 * to the reach + radii, the target counted, or not for pathOK2; hostile missiles in a 60-deg cone; allies:
 * [dashPathSafe]); `ahead` (allied weight in a 210-deg arc ahead of the end within 1,250 + mine >= 2 x the enemy
 * weight within 1,750 of the end, the target excluded, + the target's) and `ahead2` (allied >= 2 x enemy), reckless
 * passes both; then the coast-out rule with no target and the attack dashes R1-R6 (left out: hulks, asteroids,
 * friendly-fire danger, the dodge). The shared dash rule fired at any faced target beyond 400: n49, 1.1-1.4 uses
 * per ship per 10 s vs 0.35-0.47 real, ~98 % of them that rule.
 */
internal fun VanillaSim.microburnWant(a: Agent, run: MobilityRun, t: Tgt?, time: Float, backOff: Boolean): Boolean {
    val b = a.body
    if (!dashPathSafe(a, run)) return false
    // a burst (microburn): its hinted distance in 1 s; otherwise (vanilla's non-burst case, _c78.java:147-159) the
    // active top speed over the charge-up and active time, at least 3 s
    val burst = run.info.burstPotential > 0f || (run.info.aiType.isEmpty() && run.info.id.startsWith("microburn"))
    val dashSpeed = run.dashSpeed(a.baseLim.maxSpeed)
    val range = if (burst) run.info.burstPotential.takeIf { it > 0f } ?: 400f
        else run.info.inTime * dashSpeed * 0.5f + run.info.activeDur * dashSpeed + a.ship.collisionRadius
    val dur = if (burst) 1f else max(run.info.inTime + run.info.activeDur, 3f)
    val f = Math.toRadians(b.facing.toDouble()); val ux = cos(f).toFloat(); val uy = sin(f).toFloat()
    val reachEnd = range + dur * 50f
    val ex = b.x + ux * reachEnd; val ey = b.y + uy * reachEnd
    val settledFull = a.settledFor > 3f && b.speed >= 0.95f * a.baseLim.maxSpeed
    val settledAny = a.settledFor > 0f
    if (backOff) { if (t == null) return false; if (abs(shortestRotation(angleOf(t.body.x - b.x, t.body.y - b.y), b.facing)) < 100f) return false }
    // path: enemies in the 30-deg cone to the reach + radii (pathOK counts the target, pathOK2 doesn't), missiles in 60 deg
    val sizeMin = a.ord() - 1 - burnSizeDrop(a)
    var enemyAhead = 0; var enemyAhead2 = 0
    for (e in agents) {
        // enemies, and hulks (the sim's dead ships, either side: _c78.java's hulk cone)
        val live = alive(e)
        if ((live && (e.owner == a.owner || e.owner !in 0..1)) || e.ship.hullClass == HullClass.FIGHTER || e.ord() < sizeMin) continue
        val dx = e.body.x - b.x; val dy = e.body.y - b.y
        val d = length(dx, dy)
        if (d > range + (if (live) a.ship.collisionRadius + e.ship.collisionRadius else 0f) || d < 1f) continue
        if (abs(shortestRotation(b.facing, angleOf(dx, dy))) > 15f) continue
        enemyAhead++
        if (t == null || e.index != t.index) enemyAhead2++
    }
    // the hulks already on the field at the capture
    val hulks = capturedHulksAhead(b.x, b.y, b.facing, range, sizeMin)
    enemyAhead += hulks; enemyAhead2 += hulks
    var missile = false
    val xy = missileXY(a.owner)
    var k = 0
    while (k < xy.size) {
        val dx = xy[k] - b.x; val dy = xy[k + 1] - b.y
        if (length(dx, dy) <= range + a.ship.collisionRadius && abs(shortestRotation(b.facing, angleOf(dx, dy))) <= 30f) { missile = true; break }
        k += 2
    }
    // friendly-fire danger along the burst (_c78.java:228: speed = the burst, 1 s, the reach)
    val ff = ffDanger(a, t?.index ?: -1, ex, ey, if (burst) range else dashSpeed, dur, range) > 0.1f
    // strike-armed enemy fighters in a 120-deg cone to the reach + 2,000 (_c78.java var24's second term, RC7
    // ifsuper.java:249, OO0O.java:2591-2626): pathOK only (pathOK2's count leaves it out, :255); the sim had none
    val bombers = bombersAhead(a, range + 1500f - a.ship.collisionRadius)
    val pathOK = enemyAhead <= 0 && !missile && !ff && !bombers
    // ahead / ahead2: the weights at the end point (N.o00000 7-arg, _c78.java:282-304)
    var allied = 0f; var enemy = 0f
    for (e in agents) {
        if (e === a || e.owner !in 0..1 || !alive(e)) continue
        val dx = e.body.x - ex; val dy = e.body.y - ey
        val d = length(dx, dy)
        if (e.owner == a.owner) {
            if (d <= 1250f && abs(shortestRotation(b.facing, angleOf(dx, dy))) <= 105f) allied += e.weight()
        } else if (d <= 1750f && (t == null || e.index != t.index)) enemy += e.weight()
    }
    // fighter wing leaders weigh 1 on both sides (OO0O.java:2929-2954, 3027-3051, RC7: only a wing's other fighters
    // are skipped; a FIGHTER weighs 1 in OO0O.Ò00000(Ship, boolean), :2988-3021); the sim counted ships only
    for (f in fighterList) {
        if (f.dead || f.ship.owner !in 0..1 || f.wing?.leader !== f || (t != null && t.fighter === f)) continue
        val dx = f.body.x - ex; val dy = f.body.y - ey
        val d = length(dx, dy)
        if (f.ship.owner == a.owner) {
            if (d <= 1250f && abs(shortestRotation(b.facing, angleOf(dx, dy))) <= 105f) allied += 1f
        } else if (d <= 1750f) enemy += 1f
    }
    val ahead = a.reckless || allied + a.weight() >= 2f * enemy + (if (t == null) 0f else t.agent?.weight() ?: 1f)
    val ahead2 = a.reckless || allied >= 2f * enemy
    // the order block (ifsuper.java:310-320, 332-335, RC7): an order location not within 5 deg of the facing, no use;
    // facing one beyond the reach + 750, settled at full speed with the path clear: burst to it
    val ord = dashOrder(a)
    if (ord != null && !ord.facing) return false
    if (avoidAhead(a)) return false
    val ordFar = ord != null && ord.d > range + 750f
    if (ordFar && settledFull && pathOK && ahead) { run.why = "M1"; return true }
    if (t == null) {
        if (ord != null && !ordFar) return false
        // (1) coast out: no threat, settled at full speed, not engaged
        run.why = "Mcoast"
        return (threatLevel(a) <= 0f && pathOK && ahead && settledFull && !a.backingOff) || (pathOK && ahead && burnDodge(a, time))
    }
    // a CAPTURE order bursts at a target only under high threat (ifsuper.java:376, var13); the heading gate
    if (ord != null && ord.capture && !vsOf(a).underThreat()) return false
    if (dashHeadingOff(a)) return false
    val flux = a.flux(); val tf = t.flux()
    if (flux > 0.75f) return false
    val armorOk = armorFine(a); val low = lowHull(a)
    if (low && !armorOk) return false
    if (!settledAny) return false
    val selfLowFlux = flux <= 0.35f
    val tgtHighFlux = tf >= 0.75f
    val selfLower = (flux < 0.65f && flux < tf - 0.2f) || flux <= 0f
    val tgtBigger = t.ord() > a.ord(); val tgtSmaller = t.ord() < a.ord(); val sameSize = t.ord() == a.ord()
    val d = dist(a, t)
    val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
    // the aimed tests take the target's lead point for the burst "speed" (its burst potential: ifsuper.java:418,
    // RC7); the path test's 20-deg cone below takes the target itself (:482)
    val lp = dashLead(a, t, if (burst) range else dashSpeed)
    val off = abs(shortestRotation(b.facing, angleOf(lp[0] - b.x, lp[1] - b.y)))
    val offT = abs(shortestRotation(b.facing, angleOf(t.body.x - b.x, t.body.y - b.y)))
    // within (30 + tol) / 2 ([dashFacingTol], ifsuper.java:337-344, 419, RC7)
    val facingTgt = off <= dashFacingTol(a)
    val band = d > 0.25f * range && d <= 0.7f * range
    // the attack module's weapon range (AttackAIModule.õ00000: the best non-missile group's shortest range, ranges.gun)
    // for the lead, far, far3 and longer-reach tests (ifsuper.java:426, 484-496, RC7); the sim read the longest gun
    val gun = a.ranges?.gun ?: a.ship.weaponReach
    val along = ((lp[0] - b.x) * ux + (lp[1] - b.y) * uy).coerceIn(0f, reachEnd)
    val miss = length(b.x + ux * along - lp[0], b.y + uy * along - lp[1])
    val lead = miss > 1.3f * rr && miss < 0.75f * gun + rr && off <= 80f
    val dxm = b.x - t.body.x; val dym = b.y - t.body.y; val dm = max(1f, length(dxm, dym))
    val tfr = Math.toRadians(t.body.facing.toDouble())
    val behind = (dxm * cos(tfr).toFloat() + dym * sin(tfr).toFloat()) / dm < -0.35f
    // the target's danger (N.oO0000), cleared by size rules and while it is down longer than the burst
    var danger = strikeWeightOf(t) >= when (a.ship.hullClass) {
        HullClass.CAPITAL -> 7f; HullClass.CRUISER -> 6f; HullClass.DESTROYER -> 2f; else -> 1f
    } || t.ship.hullClass == HullClass.CAPITAL
    val tc = t.ship.hullClass
    if (a.ship.hullClass == HullClass.CAPITAL && !low && (tc == HullClass.FRIGATE || tc == HullClass.FIGHTER)) danger = false
    if (a.ship.hullClass == HullClass.CAPITAL && armorOk && tc == HullClass.DESTROYER) danger = false
    if (a.ship.hullClass == HullClass.CRUISER && armorOk && tc == HullClass.FRIGATE) danger = false
    if (a.ship.hullClass == HullClass.CRUISER && tc == HullClass.FIGHTER) danger = false
    if (t.down() && max(t.overloadLeft(), t.ventLeft()) > dur) danger = false
    val far = d - rr > gun * 1.2f
    val faster = tgtMaxSpeed(t) > a.baseLim.maxSpeed + 5f
    val opening = closing(t, a) < -10f
    val carrierOrLong = t.threatRange() > gun * 1.1f
    val far1 = d > range + rr; val far2 = d > 0.5f * range + rr; val far3 = d > range + rr + 0.5f * gun
    val edge = d - a.ship.collisionRadius - t.ship.collisionRadius
    val pathOK2 = enemyAhead2 <= 0 && !missile && !ff && !(offT <= 10f && edge < range)
    val want = !low && selfLower && (tgtSmaller || ((a.def?.armor?.rating ?: 0f) > 1.2f * (t.agent?.def?.armor?.rating ?: 0f) && sameSize) || behind)
    if ((tgtBigger || rnd(a.id + (time * 4f).toInt()) >= 0.95f) && band && lead && pathOK && ahead2) { run.why = "M2"; return true }
    if (danger && !behind && !far3) return false
    if ((want || (far3 && selfLowFlux)) && far1 && facingTgt && pathOK && ahead) { a.doNotBackOffUntil = time + 5f; run.why = "ML"; return true }
    if (want && ((sameSize && selfLowFlux && tgtHighFlux) || tgtSmaller) && (far1 || (far2 && tgtSmaller && armorOk && !low)) && facingTgt && pathOK2 && ahead) { run.why = "M3"; return true }
    if (sameSize && selfLowFlux && tgtHighFlux && band && lead && pathOK2 && ahead) { run.why = "M4"; return true }
    if (want && far && carrierOrLong && (faster || opening) && !tgtBigger && facingTgt && far2 && (pathOK || tgtSmaller) && pathOK2 && ahead2) { run.why = "M5"; return true }
    // the dodge (_c78.java:536-550)
    return (pathOK && ahead && burnDodge(a, time)).also { if (it) run.why = "Mdodge" }
}

/**
 * One step of [a]'s displacer / teleporter ([Displacer]): charges, the jump at the end of the charge-up (the
 * teleporter halves the velocity and faces its target from there: systems/I.java:105-125, 213-218, RC7), and the
 * phased window (hits pass, no fire, no shield) for a ship without its own phase cloak.
 */
internal fun VanillaSim.displacerTick(a: Agent, ds: Displacer, time: Float) {
    ds.regen(DT * a.tm())
    val b = a.body
    if (ds.jumpAt >= 0f && time >= ds.jumpAt) {
        b.x = ds.destX; b.y = ds.destY; ds.jumpAt = -1f
        if (ds.teleporter) {
            b.vx *= 0.5f; b.vy *= 0.5f
            val ti = targetOf(a)
            if (ti >= 0 && alive(agents[ti]) && length(agents[ti].body.x - b.x, agents[ti].body.y - b.y) < 1500f)
                b.facing = angleOf(agents[ti].body.x - b.x, agents[ti].body.y - b.y)
        }
    }
    if (a.info?.phase == null) {
        val ph = time >= ds.phasedFrom && time < ds.phasedUntil
        if (ph != a.phased) { a.phased = ph; a.stepper?.phased = ph }
    }
}

/**
 * Vanilla's PhaseDisplacerAI (systems.md §10.2, RC7 _c71.java:54-238) at its 0.25-0.5 s interval, on the maneuver's
 * thrust as the heading; ready only once the last use's charge-down is over. Nothing without a clear destination
 * (its range along the movement direction, [displacerDestOk]). Modelled: the coast-out hop with every charge (no
 * target, no threat, heading within 20 deg of the movement), the retreat hop, the defensive hop ([hopDefensive]:
 * highThreat, collisions, hull loss, the dangerous-volume dodge, flux > 0.8 under some threat), highThreat's
 * DO_NOT_VENT, the chase hops, the destination check. The threat level is the threat evaluator's ([threatLevel]).
 * Not modelled: orders (not captured);
 * PURSUING as [Agent.pursuing] (a CAT ship: CAT's own pursuit, [catPursuing]). A teleporter runs [teleporterAI].
 */
internal fun VanillaSim.displacerAI(a: Agent, ds: Displacer, time: Float, heading: Float, retreating: Boolean, shipTarget: Int) {
    val target = systemTarget(a, shipTarget, time)
    if (ds.teleporter) { teleporterAI(a, ds, time, heading, retreating, target); return }
    if (time < ds.nextEval) return
    val interval = 0.25f + 0.25f * (rnd(a.id + (time * 4f).toInt()))
    ds.nextEval = time + interval
    val hull = a.stepper?.hull ?: return
    val maxHull = max(1f, a.def?.maxHull ?: 1f)
    val hullDrop = ds.lastHull >= 0f && (ds.lastHull - hull) / maxHull / interval > 0.01f
    ds.lastHull = hull
    if (!ds.ready(time) || !alive(a) || travelBlocksSystem(a, time)) return
    // DO_NOT_VENT every frame it is ready under a high threat below 0.99 flux (_c71.java:59-61): to the next
    // evaluation + the flag's 0.5 s
    if (a.flux() < 0.99f && threatLevel(a) > 0.5f) a.doNotVentUntil = max(a.doNotVentUntil, ds.nextEval + 0.5f)
    val b = a.body
    // the heading: the maneuver's (NaN: none); the movement direction: the velocity (the facing when slow)
    val s = b.speed
    val moveDir = if (s > 5f) angleOf(b.vx, b.vy) else b.facing
    val aligned20 = !heading.isNaN() && abs(shortestRotation(heading, moveDir)) < 20f
    val aligned60 = !heading.isNaN() && abs(shortestRotation(heading, moveDir)) < 60f
    val ux = cos(Math.toRadians(moveDir.toDouble())).toFloat(); val uy = sin(Math.toRadians(moveDir.toDouble())).toFloat()
    val dx = b.x + ux * ds.range; val dy = b.y + uy * ds.range
    // the system's destination must be clear before any rule (_c71.java:120-123)
    if (!displacerDestOk(a, dx, dy)) return
    fun use() { ds.use(time, a.tm(), dx, dy); a.sysStarts += time }
    val lvl = threatLevel(a)
    // coast out with every charge: no target, not engaged, nothing threatening (_c71.java:114-119)
    // (a fighter or drone target counts: _c71.java:133, var4 == null)
    if (ds.full && aligned20 && target == -1 && (lvl <= 0f || vsOf(a).allPassiveA)) { use(); return }
    if (retreating && aligned20) { use(); return }
    // the defensive hop (_c71.java:146-157; the threat level: [threatLevel])
    if (hopDefensive(a, time, lvl, hullDrop, 0.8f)) { use(); return }
    if (target == -1 || retreating) return
    // the chase hops on the target, a fighter or drone too (_c71.java:166-229: its hull size ordinal, flux, place)
    val t = sysTgt(a, target) ?: return
    val tgtVuln = t.disabled(5f, 5f)
    if (a.down() || a.flux() > 0.5f) return
    val d = dist(a, t)
    val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
    val gun = a.ranges?.maxGun ?: a.ship.weaponReach
    val far1 = d > gun + rr; val far2 = d > 0.5f * gun + rr; val far3 = d > gun + rr + 300f
    val tgtOpening = closing(t, a) < 0f
    val tgtBig = a.ord() < t.ord() && !tgtVuln
    val meBigger = a.ord() > t.ord()
    val off = abs(shortestRotation(angleOf(t.body.x - b.x, t.body.y - b.y), moveDir))
    val toward = off < 60f; val away = off > 130f
    if (away && tgtBig && a.flux() - 0.3f > t.flux() && a.flux() > 0.8f) { use(); return }
    // vanilla (Y.java:204): a vulnerable / non-combat target, or the ship pursuing (PURSUING: vanilla's pursuit
    // maneuver); the sim took a backing-off target instead (n50 seed 4: a vanilla Wolf hopped on every charge closing
    // in, sim 0.14 vs 1.14). CAT ships: CAT's own pursuit ([catPursuing]; the frame AI sets the flag by the same rule)
    val pursuing = if (a.cat) t.agent?.let { catPursuing(a, it, time) } == true else a.pursuing
    if (aligned20 && toward && (far3 || (far1 && tgtOpening && !tgtBig)) && (tgtVuln || pursuing)) { use(); return }
    if (aligned60 && toward && meBigger && far2) use()
}

/**
 * A CAT ship's PURSUING flag ([Steer.pursuing], the user, 2026-11-20): its steering advances on [t] (the target it
 * steers at, [CatSteering]) and [t] is beyond its gun reach + both radii. The frame AI sets the flag on the live ship
 * by the same rule (FrameAI.move), so vanilla's system AI, which runs under V3ShipAI, reads CAT's pursuit.
 */
internal fun VanillaSim.catPursuing(a: Agent, t: Agent, time: Float): Boolean =
    Steer.pursuing(steering?.mode(a, time) == SteerMode.ADVANCE, dist(a, t), a.ship.gunReach + a.ship.collisionRadius,
        t.ship.collisionRadius)

/**
 * The displacer's and teleporter's defensive rule (_c71.java:146-157, B.java:206-226, RC7): a high threat; a
 * collision coming (collisionDir, no asteroids in the sim); losing over 1 % hull per second with a threat, a collision
 * or a missile (missileDir); a dangerous volume within my radius + 200 with a missile outside my raised shield; or
 * some threat above [fluxLimit] flux. (The teleporter's back-off flux clause, its 2 s damage statistic, is left out.)
 */
internal fun VanillaSim.hopDefensive(a: Agent, time: Float, lvl: Float, hullDrop: Boolean, fluxLimit: Float): Boolean {
    if (lvl > 0.5f) return true
    val coll = !collisionDir(a).isNaN()
    if (coll) return true
    val dir = missileDir(a)
    if ((lvl > 0f || !dir.isNaN()) && hullDrop) return true
    if (!dir.isNaN() && a.stepper?.shieldUp == true && !shieldCovers(a, dir) &&
        dangerNear(a, time, incomingOf(a), a.ship.collisionRadius + 200f)) return true
    return lvl > 0.1f && a.flux() > fluxLimit
}

/**
 * The displacer's destination check (_c71.java:248-282, RC7): no ship (no fighters) within its radius + mine + 50, no
 * allied ship facing it (within 15 deg of its facing) within the radii + 500, no hostile missile within my radius +
 * 300 (vanilla: + the missile's radius, and only one closing on the point).
 */
internal fun VanillaSim.displacerDestOk(a: Agent, x: Float, y: Float): Boolean {
    val r = a.ship.collisionRadius
    for (e in agents) {
        if (e === a || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
        val d = length(e.body.x - x, e.body.y - y)
        if (d < r + 50f + e.ship.collisionRadius) return false
        if (e.owner == a.owner && d < r + 500f + e.ship.collisionRadius &&
            abs(shortestRotation(e.body.facing, angleOf(x - e.body.x, y - e.body.y))) <= 15f) return false
    }
    val xy = missileXY(a.owner)
    var k = 0
    while (k < xy.size) { if (length(xy[k] - x, xy[k + 1] - y) < r + 300f) return false; k += 2 }
    return true
}

/**
 * Vanilla's phase teleporter AI (AI type PHASE_TELEPORTER_2: RC7 combat/ai/system/B.java, identified by its
 * teleporter-type system and its newer code; [I]) at its 0.25-0.5 s interval: the retreat jump (the full range along
 * the heading); the defensive jump ([hopDefensive], flux limit 1 - its use - 0.1) to the first clear point
 * ([teleportDestOk]) on a ring of my radius + the target's reach + 300 + its radius (no target: the range) around the
 * heading (backing off: behind), then +-30 deg steps; then [teleportAttack]. Not modelled: orders (not captured), the
 * back-off flux clause (its 2 s statistic, of unknown meaning).
 */
internal fun VanillaSim.teleporterAI(a: Agent, ds: Displacer, time: Float, heading: Float, retreating: Boolean, target: Int) {
    if (time < ds.nextEval) return
    val interval = 0.25f + 0.25f * (rnd(a.id + (time * 4f).toInt()))
    ds.nextEval = time + interval
    val st = a.stepper ?: return
    val maxHull = max(1f, a.def?.maxHull ?: 1f)
    val hullDrop = ds.lastHull >= 0f && (ds.lastHull - st.hull) / maxHull / interval > 0.01f
    ds.lastHull = st.hull
    if (!ds.ready(time) || !alive(a) || st.flux + ds.fluxPerUse > st.maxFlux) return
    val b = a.body
    val t = if (target >= 0 && alive(agents[target])) agents[target] else null
    if (retreating && !heading.isNaN()) {
        val h = Math.toRadians(heading.toDouble())
        teleport(a, ds, time, b.x + cos(h).toFloat() * ds.range, b.y + sin(h).toFloat() * ds.range); return
    }
    val useLevel = ds.fluxPerUse / max(1f, st.maxFlux)
    if (hopDefensive(a, time, threatLevel(a), hullDrop, 1f - useLevel - 0.1f)) {
        val dir0 = if (a.backingOff) b.facing + 180f else if (!heading.isNaN()) heading else 360f * (rnd(a.id + "tp" + (time * 4f).toInt()))
        // B.java:98-104: the spec's random range + its range, or + the target's threat range + 300 + its radius
        val ring = a.ship.collisionRadius + ds.randomRange + (if (t != null) t.threatRange() + 300f + t.ship.collisionRadius else ds.range)
        for (k in 0..11) {
            val off = if (k == 11) 180f else ((k + 1) / 2) * 30f * (if (k % 2 == 1) 1f else -1f)
            val h = Math.toRadians((dir0 + off).toDouble())
            val px = b.x + cos(h).toFloat() * ring; val py = b.y + sin(h).toFloat() * ring
            if (teleportDestOk(a, px, py, null)) { teleport(a, ds, time, px, py); return }
        }
    }
    if (t != null && !retreating && time - ds.lastAttack >= 3f) teleportAttack(a, ds, time, t)
}

private fun VanillaSim.teleport(a: Agent, ds: Displacer, time: Float, x: Float, y: Float) {
    if (ds.fluxPerUse > 0f) a.stepper?.addFlux(ds.fluxPerUse)
    ds.use(time, a.tm(), x, y)
    a.sysStarts += time
}

/**
 * The teleporter's attack (B.java:296-382, RC7), 3 s after its last one, not down, flux <= 0.5: a chase to the
 * midpoint when the target is beyond gun range + 0.75 radii + 300 (or beyond the gun range and opening) and is
 * vulnerable (overloaded or venting > 5 s) or pursued; or, with 1.5 x the target's free flux or under 0.1 flux, a
 * flank: of the points every 30 deg around the target at 0.75 x the gun range + half the radii, within the range and
 * clear, the one most behind it ([teleportFlank]); not when that is where it already is.
 */
private fun VanillaSim.teleportAttack(a: Agent, ds: Displacer, time: Float, t: Agent) {
    if (a.down() || a.flux() > 0.5f) return
    val b = a.body
    val d = dist(a, t)
    val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
    val gun = a.ranges?.maxGun ?: a.ship.weaponReach
    val pursuing = if (a.cat) catPursuing(a, t, time) else a.pursuing
    if ((d > gun + rr + 300f || (d > gun + rr && closing(t, a) < 0f)) && (t.disabled(5f, 5f) || pursuing)) {
        val mx = 0.5f * (b.x + t.body.x); val my = 0.5f * (b.y + t.body.y)
        if (teleportDestOk(a, mx, my, t)) { teleport(a, ds, time, mx, my); ds.lastAttack = time; return }
    }
    if (a.fluxAvailable() <= 1.5f * t.fluxAvailable() && a.flux() >= 0.1f) return
    val radius = 0.75f * gun + 0.5f * (a.ship.collisionRadius + t.ship.collisionRadius)
    var best = -1f; var bx = 0f; var by = 0f
    for (k in 0 until 12) {
        val h = Math.toRadians((t.body.facing + 30f * k).toDouble())
        val px = t.body.x + cos(h).toFloat() * radius; val py = t.body.y + sin(h).toFloat() * radius
        if (length(px - b.x, py - b.y) > ds.range || !teleportDestOk(a, px, py, t)) continue
        val score = teleportFlank(a, t, px, py)
        if (score > best && score > 0f) { best = score; bx = px; by = py }
    }
    if (best <= 0f) return
    // Misc.getPointAtRadius(p, 50): a point 50 from it (vanilla's random direction; the sim's seeded)
    val j = Math.toRadians(360.0 * (rnd(a.id + "tpj" + (time * 4f).toInt()).toDouble()))
    bx += cos(j).toFloat() * 50f; by += sin(j).toFloat() * 50f
    if (abs(shortestRotation(angleOf(b.x - t.body.x, b.y - t.body.y), angleOf(bx - t.body.x, by - t.body.y))) < 30f &&
        length(bx - b.x, by - b.y) < a.ship.collisionRadius + 100f) return
    teleport(a, ds, time, bx, by); ds.lastAttack = time
}

/**
 * A flank point's score (B.java:401-501): -1 when the enemies of size >= mine - 2 (or destroyers) within 2,200 of it,
 * with the target, have one other than the target over 60 deg off the line from their centroid to me; else how far
 * behind the target the point is (the angle between its facing and the bearing to the point).
 */
private fun VanillaSim.teleportFlank(a: Agent, t: Agent, px: Float, py: Float): Float {
    var cx = t.body.x * sizeNum(t); var cy = t.body.y * sizeNum(t); var w = sizeNum(t)
    for (e in agents) {
        if (e === t || !teleportFlankCounts(a, e, px, py)) continue
        val s = sizeNum(e); cx += e.body.x * s; cy += e.body.y * s; w += s
    }
    cx /= w; cy /= w
    for (e in agents) {
        if (e === t || !teleportFlankCounts(a, e, px, py)) continue
        if (abs(shortestRotation(angleOf(e.body.x - cx, e.body.y - cy), angleOf(a.body.x - e.body.x, a.body.y - e.body.y))) > 60f) return -1f
    }
    return abs(shortestRotation(t.body.facing, angleOf(px - t.body.x, py - t.body.y)))
}

private fun VanillaSim.teleportFlankCounts(a: Agent, e: Agent, px: Float, py: Float) =
    e.owner != a.owner && e.owner in 0..1 && alive(e) && e.ship.hullClass != HullClass.FIGHTER &&
        (e.ord() >= a.ord() - 2 || e.ship.hullClass == HullClass.DESTROYER) && length(e.body.x - px, e.body.y - py) < 2200f

/**
 * The teleporter's destination check (B.java:147-188, RC7): no ship but [exclude] (enemy fighters count; the sim:
 * ships only) within the radii, no allied ship facing it (15 deg) within the radii + 500, no enemy ship within the
 * radii + max(750, the spec's random range + 250), no hostile missile within my radius + that (vanilla: + its radius,
 * closing on the point).
 */
internal fun VanillaSim.teleportDestOk(a: Agent, x: Float, y: Float, exclude: Agent?): Boolean {
    val r = a.ship.collisionRadius
    val clear = max(750f, (a.disp?.randomRange ?: 0f) + 250f)
    for (e in agents) {
        if (e === a || e === exclude || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
        val d = length(e.body.x - x, e.body.y - y)
        val rs = e.ship.collisionRadius
        if (d < r + rs) return false
        if (e.owner == a.owner) {
            if (d < r + rs + 500f && abs(shortestRotation(e.body.facing, angleOf(x - e.body.x, y - e.body.y))) <= 15f) return false
        } else if (e.owner in 0..1 && d < r + rs + clear) return false
    }
    val xy = missileXY(a.owner)
    var k = 0
    while (k < xy.size) { if (length(xy[k] - x, xy[k + 1] - y) < r + clear) return false; k += 2 }
    return true
}
/** Inside some enemy ship's threat range (+ radii). */
internal fun VanillaSim.inEnemyReach(a: Agent): Boolean = agents.any { e ->
    e.owner != a.owner && e.owner in 0..1 && alive(e) &&
        dist(a, e) < e.threatRange() + e.ship.collisionRadius + a.ship.collisionRadius
}

/**
 * A weapon-boost system's flags (ai/system/R.java:49-51, X.java:55-82, RC7), each step after its gun fired: DO_NOT_VENT
 * while it is on (the flag's 0.5 s); the lidar array's BACK_OFF_MIN_RANGE every interval with a ship target, whether or
 * not it fires (X.java:155-180): the least over its hardpoint ballistic / energy weapons of the boosted range x 0.8
 * (3,000 at most) + 0.75 x both radii - 50, for 1 s; not for a reckless officer or under an intercept order.
 */
/** The lidar AI's interval in steps (X.java: 0.25-0.5 s; the gunnery's weapon-boost cadence, 7 x 0.05 s). */
private const val LIDAR_EVAL_STEPS = 7

internal fun VanillaSim.boostFlags(g: Gun, a: Agent, time: Float, i: Int) {
    if (g.volley.boostSystemOn) a.doNotVentUntil = max(a.doNotVentUntil, time + 0.5f)
    if (!g.volley.isLidar || (i + a.index) % LIDAR_EVAL_STEPS != 0) return
    // the target: a ship, or a fighter / drone (X.java:66: the system AI's target)
    val t = sysTgtOf(a)
    if (t == null || a.personality == "reckless" || a.info?.assignment == "INTERCEPT") return
    var minR = 3000f; var has = false
    for (w in g.shooter.weapons) {
        if (!w.hardpoint || (w.weaponClass != WeaponClass.BALLISTIC && w.weaponClass != WeaponClass.ENERGY)) continue
        minR = min(minR, w.range * (w.boost?.range ?: 1f) * 0.8f); has = true
    }
    if (!has) return
    a.backOffMinRange = minR + 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius) - 50f
    a.backOffMinUntil = time + 1f
}

private fun VanillaSim.mobThreatened(a: Agent, time: Float, policy: CatPolicy): Boolean {
    val w = SystemTuning.mobThreatWindow
    if (threatLevel(a) > 0f) return true
    if (time - a.beamAt <= FireControl.BEAM_TICK + DT) return true
    if (incomingOf(a)?.peek()?.let { it.time <= time + w } == true) return true
    return policy.incoming(a.id)?.fireIn(time, w) == true
}

private fun VanillaSim.fillMobInput(
    a: Agent, run: MobilityRun, time: Float, target: Int, retreating: Boolean, range: Float,
    dvx: Float, dvy: Float, policy: CatPolicy, input: CatMobilityInput, ready: Boolean,
) {
    val st = a.stepper
    val down = a.down()
    val maxF = max(1f, st?.maxFlux ?: 1f)
    val dashSpeed = run.dashSpeed(a.baseLim.maxSpeed)
    val activeWin = if (run.info.activeDur > 0f) min(run.info.activeDur, 2f) else 2f
    input.mode = if (retreating) SteerMode.RETREAT else SteerMode.ADVANCE
    input.range = range
    input.desVx = dvx; input.desVy = dvy
    input.facing = a.body.facing; input.angVel = a.body.angularVelocity
    input.curMaxSpeed = a.lim.maxSpeed; input.maxTurnRate = a.lim.maxTurnRate
    input.flux = a.flux(); input.maxFlux = maxF
    input.hasShield = a.def?.shield != null && a.def.shield != ShieldKind.NONE
    input.shieldUp = st?.shieldUp == true
    input.down = down
    input.targetDown = target >= 0 && alive(agents[target]) && agents[target].down()
    input.kind = when (run.kind) {
        MobilityKind.JETS -> CatMobilityKind.JETS
        MobilityKind.PLASMA_JETS -> CatMobilityKind.PLASMA_JETS
        MobilityKind.MICROBURN -> CatMobilityKind.MICROBURN
        MobilityKind.BURN -> CatMobilityKind.BURN
    }
    input.on = run.on
    input.ready = ready
    input.charges = if (run.info.maxCharges in 1..1000) run.charges else Int.MAX_VALUE
    input.maxCharges = if (run.info.maxCharges in 1..1000) run.info.maxCharges else Int.MAX_VALUE
    input.fluxPerUse = run.info.fluxPerUse
    input.fluxPerSecond = run.info.fluxPerSecond
    input.inTime = run.info.inTime
    input.activeDur = run.info.activeDur
    input.outTime = run.info.outTime
    input.dashSpeed = dashSpeed
    input.burstDist = when (run.kind) {
        MobilityKind.MICROBURN -> run.info.burstPotential.takeIf { it > 0f }
            ?: (0.5f * run.info.inTime * dashSpeed + max(0.5f, run.info.activeDur) * dashSpeed)
        MobilityKind.BURN -> 0.5f * run.info.inTime * dashSpeed + activeWin * dashSpeed
        else -> run.info.burstPotential
    }
    input.turnAllowed = run.turnAllowed
    input.noShield = run.info.flag(SysFlags.NO_SHIELD, run.kind == MobilityKind.BURN)
    input.threatened = if (run.kind == MobilityKind.BURN) mobThreatened(a, time, policy) else false
}

/**
 * CAT-owned directional mobility decision for [MobilityRun] (Jets, Plasma Jets, Microburn/Plasma Burn, Burn Drive)
 * shared 1:1 with `FrameAI` via [CatMobility] when `catMobility == 1`.
 */
internal fun VanillaSim.catMobility(
    a: Agent, run: MobilityRun, time: Float, view: SteerView, selfV: Int,
    target: Int, tgtV: Int, retreating: Boolean, range: Float,
    dvx: Float, dvy: Float, policy: CatPolicy, input: CatMobilityInput,
) {
    if (selfV < 0) return
    val st = a.stepper
    val down = a.down()
    val ready = run.ready() && !down && (run.info.fluxPerUse <= 0f || st == null || st.flux + run.info.fluxPerUse <= st.maxFlux)
    if (!run.on && !ready) return
    fillMobInput(a, run, time, target, retreating, range, dvx, dvy, policy, input, ready)
    if (CatMobility.decide(view, selfV, tgtV, input) == CatMobilityAction.USE) {
        if (run.on) {
            run.stop()
        } else {
            if (run.info.fluxPerUse > 0f) st?.addFlux(run.info.fluxPerUse)
            run.use()
            a.sysStarts += time
        }
    }
}

/**
 * Active-search (`catMobility >= 2`) execution for [MobilityRun]: executes `t = 0` [SysOrder] at most once per run,
 * turns toward [SysOrder.heading] during [SysAction.TURN_AND_BURN] (returning that heading, else `NaN`), and
 * retains `CatMobility.decideBurnStop` safety auto-stop while an active `BURN` runs.
 */
internal fun VanillaSim.catMobilityOrder(
    a: Agent, run: MobilityRun, time: Float, view: SteerView, selfV: Int,
    target: Int, tgtV: Int, retreating: Boolean, range: Float,
    dvx: Float, dvy: Float, policy: CatPolicy, input: CatMobilityInput,
    steerNow: Boolean, fired: BooleanArray,
): Float {
    val ord = policy.sysOrder(a.id)
    val st = a.stepper
    if (run.on) {
        if (run.kind == MobilityKind.BURN) {
            if (!fired[a.index] && ord?.action == SysAction.STOP) {
                run.stop()
                fired[a.index] = true
            } else if (steerNow && selfV >= 0) {
                fillMobInput(a, run, time, target, retreating, range, dvx, dvy, policy, input, ready = false)
                if (CatMobility.decideBurnStop(view, selfV, tgtV, input) == CatMobilityAction.USE) run.stop()
            }
        }
        return Float.NaN
    }
    if (fired[a.index] || ord == null || ord.action == SysAction.HOLD || ord.action == SysAction.STOP) return Float.NaN
    val ready = run.ready() && !a.down() && (run.info.fluxPerUse <= 0f || st == null || st.flux + run.info.fluxPerUse <= st.maxFlux)
    if (!ready) return Float.NaN
    if (ord.action == SysAction.USE) {
        if (run.info.fluxPerUse > 0f) st?.addFlux(run.info.fluxPerUse)
        run.use(); a.sysStarts += time; fired[a.index] = true
        return Float.NaN
    }
    if (ord.action == SysAction.TURN_AND_BURN && !ord.heading.isNaN()) {
        val kind = if (run.kind == MobilityKind.BURN) CatMobilityKind.BURN else CatMobilityKind.MICROBURN
        val alignLim = CatMobility.alignLimit(kind, run.turnAllowed, retreating)
        val dashSpeed = run.dashSpeed(a.baseLim.maxSpeed)
        val baseBurst = if (kind == CatMobilityKind.MICROBURN) {
            run.info.burstPotential.takeIf { it > 0f } ?: (0.5f * run.info.inTime * dashSpeed + max(0.5f, run.info.activeDur) * dashSpeed)
        } else {
            run.info.burstPotential
        }
        val look = CatMobility.burstLook(kind, run.info.inTime, run.info.activeDur, dashSpeed, baseBurst)
        val aligned = abs(shortestRotation(a.body.facing, ord.heading)) <= alignLim
        val turnSettled = run.turnAllowed || abs(a.body.angularVelocity) <= max(10f, a.lim.maxTurnRate * 0.5f)
        val fr = a.body.facing * DEG_TO_RAD
        val clear = selfV < 0 || CatMobility.dashClear(view, selfV, cos(fr), sin(fr), look)
        if (aligned && turnSettled && clear) {
            if (run.info.fluxPerUse > 0f) st?.addFlux(run.info.fluxPerUse)
            run.use(); a.sysStarts += time; fired[a.index] = true
            return Float.NaN
        }
        return ord.heading
    }
    return Float.NaN
}

/**
 * Active-search (`catMobility >= 2`) execution for [Displacer] (excluding teleporters): fires [SysAction.USE] at
 * most once per run when ready and destination is clear; otherwise holds (zero reactive hops).
 */
internal fun VanillaSim.catDisplacerOrder(
    a: Agent, ds: Displacer, time: Float, view: SteerView, selfV: Int,
    policy: CatPolicy, fired: BooleanArray,
) {
    if (ds.teleporter || fired[a.index]) return
    val ord = policy.sysOrder(a.id) ?: return
    if (ord.action != SysAction.USE) return
    val st = a.stepper
    val ready = ds.ready(time) && !a.down() && (ds.fluxPerUse <= 0f || st == null || st.flux + ds.fluxPerUse <= st.maxFlux)
    if (!ready) return
    val moveDir = if (a.body.speed > 5f) angleOf(a.body.vx, a.body.vy) else a.body.facing
    val mr = moveDir * DEG_TO_RAD
    val dx = a.body.x + cos(mr) * ds.range
    val dy = a.body.y + sin(mr) * ds.range
    if (selfV >= 0 && !CatMobility.displacerDestOk(view, selfV, dx, dy)) return
    if (ds.fluxPerUse > 0f) st?.addFlux(ds.fluxPerUse)
    ds.use(time, a.tm(), dx, dy)
    a.sysStarts += time
    fired[a.index] = true
}

/**
 * CAT-owned directional hop decision for [Displacer] (Phase Skimmer / Displacer, excluding Phase Teleporter) shared
 * 1:1 with `FrameAI` via [CatMobility].
 */
internal fun VanillaSim.catDisplacer(
    a: Agent, ds: Displacer, time: Float, view: SteerView, selfV: Int,
    target: Int, tgtV: Int, retreating: Boolean, range: Float,
    dvx: Float, dvy: Float, policy: CatPolicy, input: CatMobilityInput,
) {
    if (ds.teleporter || selfV < 0) return
    val st = a.stepper
    val down = a.down()
    val maxF = max(1f, st?.maxFlux ?: 1f)
    val ready = ds.ready(time) && !down && (ds.fluxPerUse <= 0f || st == null || st.flux + ds.fluxPerUse <= st.maxFlux)
    if (!ready) return
    input.mode = if (retreating) SteerMode.RETREAT else SteerMode.ADVANCE
    input.range = range
    input.desVx = dvx; input.desVy = dvy
    input.facing = a.body.facing; input.angVel = a.body.angularVelocity
    input.curMaxSpeed = a.lim.maxSpeed; input.maxTurnRate = a.lim.maxTurnRate
    input.flux = a.flux(); input.maxFlux = maxF
    input.hasShield = a.def?.shield != null && a.def.shield != ShieldKind.NONE
    input.shieldUp = st?.shieldUp == true
    input.down = down
    input.targetDown = target >= 0 && alive(agents[target]) && agents[target].down()
    input.threatened = mobThreatened(a, time, policy)
    input.kind = CatMobilityKind.DISPLACER
    input.on = false
    input.ready = true
    input.charges = if (ds.maxCharges in 1..1000) ds.charges.toInt() else Int.MAX_VALUE
    input.maxCharges = if (ds.maxCharges in 1..1000) ds.maxCharges else Int.MAX_VALUE
    input.fluxPerUse = ds.fluxPerUse
    input.fluxPerSecond = 0f
    input.inTime = ds.inTime
    input.activeDur = 0f
    input.outTime = ds.outTime
    input.dashSpeed = a.baseLim.maxSpeed
    input.burstDist = ds.range
    input.turnAllowed = true
    input.noShield = true
    if (CatMobility.decide(view, selfV, tgtV, input) == CatMobilityAction.USE) {
        val moveDir = if (a.body.speed > 5f) angleOf(a.body.vx, a.body.vy) else a.body.facing
        val mr = moveDir * DEG_TO_RAD
        val dx = a.body.x + cos(mr) * ds.range
        val dy = a.body.y + sin(mr) * ds.range
        if (ds.fluxPerUse > 0f) st?.addFlux(ds.fluxPerUse)
        ds.use(time, a.tm(), dx, dy)
        a.sysStarts += time
    }
}
