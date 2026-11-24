package org.starficz.combataitweaks.sim

// Unit tests for the fortress shield's toggle (sim/systems/FortressShield.kt): vanilla's charge tracker for a toggle
// keeps the effect level when toggled mid-ramp, and a toggle during OUT goes back to IN without a new use.

import kotlin.math.abs
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.vanilla.collisionComing
import org.starficz.combataitweaks.sim.vanilla.collisionLook
import org.starficz.combataitweaks.sim.vanilla.collisionMatters
import org.starficz.combataitweaks.sim.vanilla.flareSlotSees
import org.starficz.combataitweaks.sim.vanilla.damperDecision
import org.starficz.combataitweaks.sim.vanilla.travelLeft
import org.starficz.combataitweaks.sim.vanilla.travelOnLeft

internal fun fortressTests() {
    val info = SystemInfo(0f, 0f, 0f, 0f, 0f, id = "fortressshield", aiType = "FORTRESS_SHIELD", inTime = 1.5f, outTime = 1.5f,
        toggle = true)
    val fs = Fortress(info, 0f)
    check(fs.turnOn() && fs.state == 1, "fortress: on from idle is a new use, into IN")
    fs.advance(0.5f)
    fs.turnOff()
    check(fs.state == 3, "fortress: off during IN goes to OUT") { "state ${fs.state}" }
    // a third of the way up: OUT starts at that level, so a third of OUT is left
    near(fs.left, 0.5f, 1e-3f, "fortress: off during IN keeps the effect level")
    fs.advance(0.2f)
    check(!fs.turnOn() && fs.state == 1, "fortress: on during OUT goes back to IN, not a new use") { "state ${fs.state}" }
    // OUT left 0.3 of 1.5 (level 0.2): IN resumes at 0.2, 1.2 s to go
    near(fs.left, 1.2f, 1e-3f, "fortress: on during OUT keeps the effect level")
    fs.advance(1.3f)
    check(fs.state == 2, "fortress: IN ends in ACTIVE")
    fs.turnOff()
    near(fs.left, 1.5f, 1e-3f, "fortress: off from ACTIVE runs the full OUT")
    fs.advance(1.6f)
    check(fs.state == 0 && fs.turnOn(), "fortress: after OUT it is idle, and on again is a new use")
}

// A burn drive on at the capture resumes from the burn AI's captured state (MobilityRun.resume).
internal fun burnResumeTests() {
    fun burnOn() = SystemInfo(0f, 5f, 11f, 0f, 200f, activeLeft = 4f, id = "burndrive", aiType = "BURN_DRIVE_TOGGLE",
        inTime = 2f, activeDur = 5f, outTime = 1f, cooldownDur = 10f, toggle = true, state = 2, stateLeft = 4f,
        restrict = SysFlags.NO_TURN or SysFlags.NO_SHIELD or SysFlags.ALWAYS_ACCEL or SysFlags.NO_STRAFE or SysFlags.NO_ACCEL,
        script = "com.fs.starfarer.api.impl.combat.BurnDriveStats")
    val old = MobilityRun(burnOn(), MobilityKind.BURN, 0f)
    old.resume(null)
    check(old.activeFor == 3f && old.offAtUse == 0f && !old.blockedAtUse, "burn resume: no captured state keeps 3 s on, off 0, clear")
    val r = MobilityRun(burnOn(), MobilityKind.BURN, 0f)
    r.resume(BurnAiState(sinceOn = 1.2f, angleAtOn = 20f, blockedAtOn = true, steady = 4f, checkClock = 0.5f, dashSpeed = 600f))
    check(r.activeFor == 1.2f && r.offAtUse == 20f && r.blockedAtUse, "burn resume: the active clock, off-angle and blocked flag from the capture")
    val v = MobilityView()
    v.targetDist = 1000f; v.targetOff = 70f; v.pathSafe = true
    check(!r.wantsStop(v), "burn resume: no early stop before 3 s on (captured 1.2 s)")
    r.advance(2f)
    check(r.wantsStop(v), "burn resume: past 3 s, the target 50 deg off the captured 20 stops it") { "activeFor ${r.activeFor}" }
    r.stop()
    check(r.capturedOn && !r.on && !MobilityRun(SystemInfo(0f, 5f, 11f, 0f, 200f, id = "burndrive", aiType = "BURN_DRIVE_TOGGLE", toggle = true),
            MobilityKind.BURN, 0f).capturedOn,
        "burn resume: a run on at the capture is marked so (its captured defence system ends when it stops)")
    check(collisionComing(150f, 200f, 5f) && !collisionComing(150f, 200f, 0f) && collisionComing(500f, 200f, 200f) &&
        !collisionComing(500f, 200f, 100f), "collisionDir: closing, inside the radii or reaching them within 2 s")
    // a Medusa (100 / 90 / 60: look 1.33 s) and a Fury bursting at 600 su/s: 1.5 s out is past its look-ahead;
    // beyond the radii + 750 nothing counts (CollisionAnalysisModule.java:333, 407, 414, 693, RC7)
    val look = collisionLook(100f, 90f, 60f)
    check(abs(look - 1.333f) < 0.01f && collisionLook(500f, 10f, 10f) == 5f, "collisionDir: look-ahead speed / mean accel, at most 5 s")
    check(collisionComing(800f, 200f, 600f, look) && !collisionComing(1100f, 200f, 600f, look) &&
        !collisionComing(960f, 200f, 2000f, look) && collisionComing(240f, 200f, 30f, look),
        "collisionDir: under the look-ahead (or within 50 of the radii) and inside the radii + 750")
}

// The Vanguard's damper sits in its phase slot (SimShip.slotSystem): its AI runs, its uses aren't the ship system's.
internal fun slotDamperTests() {
    val dmp = SystemInfo(0f, 0f, 0f, 0f, 0f, id = "damper", aiType = "DAMPER_FIELD", inTime = 0.5f, activeDur = 2.5f, outTime = 0.5f)
    check(isDamper(dmp) && Damper(dmp, slot = true).slot && !Damper(dmp).slot, "slot damper: found by its AI type, marked as the slot's")
}

// The damper / temporal shell AI's decision (P.java:124-181, G.java:183-245): unshielded, the armor damage per second
// aimed at it over its budget uses it (the sim used to read only big shots from outside a 90-deg arc toward its target).
internal fun damperDecisionTests() {
    fun d(shielded: Boolean = false, otherPhase: Boolean = false, temporal: Boolean = false, bigShot: Boolean = false,
          eta: Float = 1000f, lowHull: Boolean = false, drop: Boolean = false, mCov: Boolean = false, tCov: Boolean = false,
          pressure: Float = 0f, budget: Float = 900f, dyingNear: Boolean = false, allPassive: Boolean = false,
          highFlux: Boolean = false) = damperDecision(shielded, otherPhase, temporal, bigShot, eta, lowHull, drop, mCov, tCov,
        pressure, budget, dyingNear, allPassive, highFlux)
    check(d(pressure = 1000f) && !d(pressure = 800f), "damper: no shield, pressure over the budget uses it")
    check(!d(pressure = 1000f, allPassive = true), "damper: not when every threat is passive")
    check(d(pressure = 300f, lowHull = true) && !d(pressure = 200f, lowHull = true), "damper: low hull, a quarter of the budget")
    check(d(bigShot = true, eta = 0.5f) && !d(bigShot = true, eta = 1.5f), "damper: a big shot due within 1 s")
    check(!d(otherPhase = true, pressure = 1000f) && d(otherPhase = true, pressure = 1000f, highFlux = true),
        "damper: beside a phase cloak only above 0.9 flux")
    check(d(shielded = true, drop = true) && !d(shielded = true), "damper: shielded, the overload-avoidance drop uses it")
    check(!d(shielded = true, bigShot = true, eta = 0.5f, mCov = true) && d(shielded = true, bigShot = true, eta = 0.5f),
        "damper: shielded, a big shot the shield covers doesn't")
    check(!d(shielded = true, bigShot = true, eta = 0.5f, lowHull = true) &&
        d(shielded = true, temporal = true, bigShot = true, eta = 0.5f, lowHull = true),
        "damper: low hull blocks the shielded big-shot rule, the temporal shell's doesn't")
    check(d(shielded = true, pressure = 1000f, tCov = true) && !d(shielded = true, pressure = 100f, dyingNear = true, tCov = true),
        "damper: shielded pressure; a dying target the shield covers doesn't count")
}

// The deployment travel drive blocks the ship system to the end of its charge-down (Ship.java:1891-1939), and its flux
// per second holds the zero-flux boost's timer at 0 until ACTIVE ends (capture5 seed 6 Eagle 05c86fb7).
internal fun travelDriveGateTests() {
    val active = TravelDriveInfo(2, 1f, 1f, 2f, 1f, 2f, 600f, 600f, 0f, 0f, 0f)
    check(travelLeft(active) == 3f && travelOnLeft(active) == 1f, "travel drive: ACTIVE 1 s left blocks the system 3 s, the boost timer 1 s")
    val charging = TravelDriveInfo(1, 0.5f, 1f, 2f, 4f, 2f, 300f, 300f, 0f, 0f, 0f)
    check(travelLeft(charging) == 7f && travelOnLeft(charging) == 5f, "travel drive: IN, the ACTIVE to come, then OUT")
    val out = TravelDriveInfo(3, 0.5f, 1f, 2f, 0f, 2f, 0f, 300f, 0f, 0f, 0f)
    check(travelLeft(out) == 1f && travelOnLeft(out) == 0f, "travel drive: OUT blocks the system, not the boost timer")
}

// The flare AI's launcher arcs (E.java:96-115) and the collision module's "matters" test (CollisionAnalysisModule:153-165).
internal fun flareAndCollisionTests() {
    val rear = floatArrayOf(180f)
    check(flareSlotSees(0f, rear, 180f, false) && flareSlotSees(0f, rear, 100f, false) && !flareSlotSees(0f, rear, 0f, false),
        "flares: a rear launcher sees missiles within 90 deg of its rear, not ahead")
    check(flareSlotSees(0f, rear, 0f, true) && flareSlotSees(0f, FloatArray(0), 0f, false),
        "flares: an active launcher, or unknown slots, see every direction")
    check(collisionMatters(100f, 1000f, 200f) && !collisionMatters(100f, 1000f, 120f) && collisionMatters(100f, 200f, 120f),
        "collisionDir: a ship matters when 1.33 x heavier, or when my hull is under 2 x its mass")
}
