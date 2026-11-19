package org.starficz.combataitweaks.sim

// Unit tests for the behaviour module's hard-flux bleed decision (sim/vanilla/VentShields.kt bleedDecision;
// N.java:154-162, RC7) and the vent module's danger filter (ventDangerous; new.java:240-290).

import org.starficz.combataitweaks.sim.vanilla.bleedDecision
import org.starficz.combataitweaks.sim.vanilla.ventDangerous

internal fun shieldBleedTests() {
    check(bleedDecision(true, true, 1f, 0f) == 1, "bleed: backing off, hard flux up, safe -> shield down")
    check(bleedDecision(true, true, 0f, 8f) == 1, "bleed: opening the range over 5 per s -> shield down")
    check(bleedDecision(true, true, 0.5f, 3f) == 0, "bleed: neither backing off nor opening -> leave it")
    check(bleedDecision(true, false, 1f, 0f) == 0, "bleed: hard flux falling (shield up) -> leave it")
    check(bleedDecision(false, true, 1f, 8f) == -1, "bleed: not safe -> shield allowed again")
}

internal fun ventDangerTests() {
    // a cruiser (ord 4, 10 % frac) with 1000 armor: a 50-damage hit does 50 x (1 - min(1000/1050, 0.85)) = 7.5 < 100
    check(!ventDangerous(50f, 1000f, 4, 2, 0f, 3f, 8000f), "vent danger: a frigate's small guns don't stop a cruiser venting")
    // a 1000 hit: 1000 x 0.5 = 500 >= 100, and >= 20 % of the armor
    check(ventDangerous(1000f, 1000f, 4, 2, 0f, 3f, 8000f), "vent danger: a big hit counts whoever fires it")
    // 400: 400 x 0.286 = 114 >= 100 but < 200: only as big as the ship, or with heavy damage coming in
    check(!ventDangerous(400f, 1000f, 4, 3, 0f, 3f, 8000f), "vent danger: a smaller ship's medium hit doesn't")
    check(ventDangerous(400f, 1000f, 4, 4, 0f, 3f, 8000f), "vent danger: the same hit from a ship as big counts")
    check(ventDangerous(400f, 1000f, 4, 3, 1000f, 3f, 8000f), "vent danger: counts when the damage taken could kill it")
    // a destroyer (5 %): the 50-damage hit on 300 armor: 50 x 0.15 = 7.5 < 15
    check(!ventDangerous(50f, 300f, 3, 2, 0f, 2f, 3000f), "vent danger: destroyer frac 5 %, still too small")
    check(ventDangerous(50f, 0f, 3, 2, 0f, 2f, 3000f), "vent danger: no armor left, any hit counts")
}
