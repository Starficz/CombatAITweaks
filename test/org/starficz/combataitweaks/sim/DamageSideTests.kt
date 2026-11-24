package org.starficz.combataitweaks.sim

// Unit tests for the damage-side audit and shield rules of the vanilla sim (2026-11-23, vv-damage):
// - SourceMods.traceRaw: the replay's landed / raw counted as the trace's hit records count them (DamageAPI.getDamage()
//   before applyDamageInner: the damage-dealt listeners on, the damage-vs-hull-size bonus not yet; Ship.java:4302-4313);
// - fleeEligible: DO_NOT_USE_FLUX only where the threat evaluator could pick the flee maneuver (_c57.java:140-178).

import org.starficz.combataitweaks.sim.damage.SourceMods
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.criticalLapseRule
import org.starficz.combataitweaks.sim.vanilla.fleeEligible
import org.starficz.combataitweaks.sim.vanilla.phaseCruiseSpeed
import org.starficz.combataitweaks.sim.vanilla.widestGapMiddle

internal fun damageSideTests() {
    traceRawTests()
    fleeTests()
    criticalLapseTests()
    phaseCruiseTests()
}

private fun phaseCruiseTests() {
    // null.java:560-568 on H.java:573-579: a ship with its zero-flux boost on counts the boosted speed, one without its base
    near(phaseCruiseSpeed(110f, 50f, true), 160f, 1e-3f, "phase cruise: boost on counts it")
    near(phaseCruiseSpeed(110f, 50f, false), 110f, 1e-3f, "phase cruise: boost off, the base cruise")
    // a zero-flux 110 Harbinger chasing a 100 Fury under fire: 160 - 100 >= 20, no approach cloak
    check(phaseCruiseSpeed(110f, 50f, true) - phaseCruiseSpeed(100f, 50f, false) >= 20f, "phase cruise: a boosted chaser is faster")
}

private fun criticalLapseTests() {
    // null.java:318-357: 3 s cloaked by its target, the critical danger lapses only with no ally near the target or one
    // fighting it in reach; otherwise a phase ship under fire stays cloaked
    check(criticalLapseRule(false, false, 0f, 0f, 0f), "critical: lapses with no ally near the target")
    check(criticalLapseRule(true, true, 500f, 900f, 800f), "critical: lapses with an ally fighting the target in both reaches")
    check(!criticalLapseRule(true, false, 500f, 900f, 800f), "critical: holds with an ally near but not engaged")
    check(!criticalLapseRule(true, true, 850f, 900f, 800f), "critical: holds with the ally beyond the target's reach")
    check(!criticalLapseRule(true, true, 950f, 900f, 1000f), "critical: holds with the target beyond the ally's reach")
}

private fun traceRawTests() {
    fun hit(damage: Float, fromX: Float) = Hit(0f, damage, damage, 0f, DamageKind.KINETIC, Delivery.PROJECTILE, false, false,
        fromX, 0f, "S")
    // +20 % vs destroyers: the sim's hit carries 120, the trace counts the shot's own 100
    val vs = FloatArray(6) { 1f }.also { it[HullClass.DESTROYER.ordinal] = 1.2f }
    val plain = SimShooter("S", 1, 0f, 0f, 1000f, 100f, 1f, 0f, vs, emptyList())
    near(SourceMods.traceRaw(hit(120f, 500f), plain, HullClass.DESTROYER, SourceMods.of(plain), 0f, 0f, 50f), 100f, 1e-3f,
        "traceRaw: the damage-vs-size bonus comes off")
    near(SourceMods.traceRaw(hit(120f, 500f), plain, HullClass.FRIGATE, SourceMods.of(plain), 0f, 0f, 50f), 120f, 1e-3f,
        "traceRaw: no bonus vs that class, nothing comes off")
    near(SourceMods.traceRaw(hit(120f, 500f), null, HullClass.DESTROYER, null, 0f, 0f, 50f), 120f, 1e-3f,
        "traceRaw: an unknown shooter counts as hit")
    // Ranged Specialization (a damage-dealt listener, on before the trace reads it): +30 % from 1600 past the radius
    val ranged = SimShooter("S", 1, 0f, 0f, 1000f, 100f, 1f, 0f, FloatArray(6) { 1f }, emptyList(), rangedSpec = true)
    near(SourceMods.traceRaw(hit(100f, 1700f), ranged, HullClass.DESTROYER, SourceMods.of(ranged), 0f, 0f, 50f), 130f, 1e-3f,
        "traceRaw: the dealt listeners go on (Ranged Specialization at full range)")
    near(SourceMods.traceRaw(hit(100f, 700f), ranged, HullClass.DESTROYER, SourceMods.of(ranged), 0f, 0f, 50f), 100f, 1e-3f,
        "traceRaw: Ranged Specialization inside 800 adds nothing")
}

private fun fleeTests() {
    // a fast ship (top speed > 40 and turn > 20) never flees: the strafe's back-off alone doesn't set DO_NOT_USE_FLUX
    check(!fleeEligible(90f, 30f, ShieldKind.FRONT, HullClass.DESTROYER, HullClass.DESTROYER, false), "flee: a fast ship never")
    check(fleeEligible(35f, 30f, ShieldKind.FRONT, HullClass.CRUISER, HullClass.DESTROYER, false), "flee: slow (top speed <= 40)")
    check(fleeEligible(60f, 15f, ShieldKind.FRONT, HullClass.CRUISER, HullClass.CRUISER, false), "flee: slow to turn (<= 20)")
    check(!fleeEligible(30f, 10f, ShieldKind.OMNI, HullClass.CAPITAL, HullClass.CRUISER, false), "flee: never with an omni shield")
    check(!fleeEligible(30f, 10f, ShieldKind.FRONT, HullClass.CAPITAL, HullClass.CAPITAL, false), "flee: never from a capital")
    check(!fleeEligible(30f, 10f, ShieldKind.FRONT, HullClass.CAPITAL, HullClass.FRIGATE, false), "flee: a capital not from a frigate")
    check(fleeEligible(30f, 10f, ShieldKind.FRONT, HullClass.CRUISER, HullClass.FRIGATE, false), "flee: a cruiser from a frigate")
    check(!fleeEligible(30f, 10f, ShieldKind.FRONT, HullClass.CRUISER, HullClass.DESTROYER, true), "flee: not with its engines out")
    check(fleeEligible(30f, 10f, ShieldKind.NONE, HullClass.CRUISER, HullClass.DESTROYER, false), "flee: an unshielded slow ship can")
    // the flee's escape bearing (Utils.o00000(List), _c57.java:130): the middle of the widest gap between threat bearings
    near(widestGapMiddle(floatArrayOf(90f), 1), 270f, 1e-3f, "flee: one threat, its opposite")
    near(widestGapMiddle(floatArrayOf(80f, 100f), 2), 270f, 1e-3f, "flee: two threats ahead, behind")
    near(widestGapMiddle(floatArrayOf(350f, 10f, 180f), 3), 95f, 1e-3f, "flee: the gap from 10 to 180")
    near(widestGapMiddle(floatArrayOf(), 0), 0f, 1e-3f, "flee: none, 0")
}
