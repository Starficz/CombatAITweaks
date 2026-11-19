package org.starficz.combataitweaks.sim

// Unit tests for the behaviour module's hard-flux bleed decision (sim/vanilla/VentShields.kt bleedDecision;
// N.java:154-162, RC7).

import org.starficz.combataitweaks.sim.vanilla.bleedDecision

internal fun shieldBleedTests() {
    check(bleedDecision(true, true, 1f, 0f) == 1, "bleed: backing off, hard flux up, safe -> shield down")
    check(bleedDecision(true, true, 0f, 8f) == 1, "bleed: opening the range over 5 per s -> shield down")
    check(bleedDecision(true, true, 0.5f, 3f) == 0, "bleed: neither backing off nor opening -> leave it")
    check(bleedDecision(true, false, 1f, 0f) == 0, "bleed: hard flux falling (shield up) -> leave it")
    check(bleedDecision(false, true, 1f, 8f) == -1, "bleed: not safe -> shield allowed again")
}
