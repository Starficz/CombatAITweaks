package org.starficz.combataitweaks.sim

// Unit tests for the behaviour module's hard-flux bleed decision (sim/vanilla/VentShields.kt bleedDecision;
// N.java:154-162, RC7) and the vent module's danger filter (ventDangerous; new.java:240-290).

import org.starficz.combataitweaks.sim.vanilla.bleedDecision
import org.starficz.combataitweaks.sim.vanilla.dangerMissile
import org.starficz.combataitweaks.sim.vanilla.missileDirScore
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

/** The collision module's missile filter (VentShields.kt missileDirScore; CollisionAnalysisModule.java, RC7). */
internal fun missileDirTests() {
    val o = FloatArray(2)
    // a Hydra warhead waiting to fire (ETA modifier -2.2, speed 200, 500 damage) 1,000 out, closing at 200, on a
    // cruiser (radius 85, omni): its edge distance 915 less 2.2 x 200 x 1.5 is within its damage; ETA 915/200 - 5.2 < 2
    missileDirScore(1000f, 0f, 200f, 0f, 85f, 10f, 500f, 200f, -2.2f, false, 1.5f, o)
    check(o[1] > 0f, "missileDir: a waiting DEM counts from 1,000 out") { "eta ${o[0]} score ${o[1]}" }
    // an ordinary 250-damage missile at the same range: 915 > 250, not considered
    missileDirScore(1000f, 0f, 300f, 0f, 85f, 10f, 250f, 300f, 0f, false, 1.5f, o)
    check(o[0] < 0f && o[1] == 0f, "missileDir: an ordinary missile is seen only within its damage of the edge")
    // close in, closing 400: ETA (300 - 95) / 400 < 2
    missileDirScore(300f, 0f, 400f, 0f, 85f, 10f, 500f, 400f, 0f, false, 1.5f, o)
    check(o[1] > 0f && kotlin.math.abs(o[0] - 205f / 400f) < 1e-3f, "missileDir: a close missile closing fast is imminent") { "eta ${o[0]}" }
    // the same missile flying away
    missileDirScore(300f, 0f, -50f, 0f, 85f, 10f, 500f, 400f, 0f, false, 1.5f, o)
    check(o[1] == 0f && o[0] < 0f, "missileDir: a missile flying away doesn't count")
    // a front shield sees an ordinary missile 1,200 out (inside the radii + 1,250): edge x 0.25 within its damage, contact x 10
    missileDirScore(1200f, 0f, 300f, 0f, 85f, 10f, 500f, 300f, 0f, true, 5f, o)
    check(o[1] > 0f, "missileDir: a front shield sees missiles from 10x its radius") { "eta ${o[0]}" }
    missileDirScore(1200f, 0f, 300f, 0f, 85f, 10f, 500f, 300f, 0f, false, 5f, o)
    check(o[1] == 0f, "missileDir: an omni shield doesn't at that range")
}

/** The eval's danger scan for one missile (SupportSystemsAI.kt dangerMissile; C.java:557-640, RC7). */
internal fun dangerScanTests() {
    // 500 HE (armor x2) 1,000 out closing 500 straight at a radius-100 ship with 0 armor: eta 2 s -> weight 0.6
    val hit = dangerMissile(1000f, 0f, 500f, 0f, 100f, 2500f, 500f, 2f, 0f, 0f)
    check(kotlin.math.abs(hit - 600f) < 1f, "danger: a closing missile counts weighted by its ETA") { "$hit" }
    check(dangerMissile(1000f, 0f, -100f, 0f, 100f, 2500f, 500f, 2f, 0f, 0f) < 0f, "danger: a missile flying away doesn't count")
    // passing 400 to the side (miss distance 400 > 1.25 x 100)
    check(dangerMissile(1000f, 400f, 500f, 0f, 100f, 2500f, 500f, 2f, 0f, 0f) < 0f, "danger: a missile that will miss doesn't count")
    check(dangerMissile(3000f, 0f, 500f, 0f, 100f, 2500f, 500f, 2f, 0f, 0f) < 0f, "danger: beyond the range doesn't count")
    // 3,000 out at 500: eta 6 s -> weight 0
    check(dangerMissile(2400f, 0f, 400f, 0f, 100f, 2500f, 500f, 2f, 0f, 0f) == 0f, "danger: 5 s or more away weighs nothing")
}
