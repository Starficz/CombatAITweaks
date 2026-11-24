package org.starficz.combataitweaks.sim

// Unit tests for the fortress shield's toggle (sim/systems/FortressShield.kt): vanilla's charge tracker for a toggle
// keeps the effect level when toggled mid-ramp, and a toggle during OUT goes back to IN without a new use.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.*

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
}

// The Vanguard's damper sits in its phase slot (SimShip.slotSystem): its AI runs, its uses aren't the ship system's.
internal fun slotDamperTests() {
    val dmp = SystemInfo(0f, 0f, 0f, 0f, 0f, id = "damper", aiType = "DAMPER_FIELD", inTime = 0.5f, activeDur = 2.5f, outTime = 0.5f)
    check(isDamper(dmp) && Damper(dmp, slot = true).slot && !Damper(dmp).slot, "slot damper: found by its AI type, marked as the slot's")
}
