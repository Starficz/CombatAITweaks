package org.starficz.combataitweaks.sim

// Unit tests for the fortress shield's toggle (sim/systems/FortressShield.kt): vanilla's charge tracker for a toggle
// keeps the effect level when toggled mid-ramp, and a toggle during OUT goes back to IN without a new use.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.Fortress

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
