package org.starficz.combataitweaks.sim

// Unit tests for the damage-side audit and shield rules of the vanilla sim (2026-11-23, vv-damage):
// - SourceMods.traceRaw: the replay's landed / raw counted as the trace's hit records count them (DamageAPI.getDamage()
//   before applyDamageInner: the damage-dealt listeners on, the damage-vs-hull-size bonus not yet; Ship.java:4302-4313);
// - fleeEligible: DO_NOT_USE_FLUX only where the threat evaluator could pick the flee maneuver (_c57.java:140-178).

import org.starficz.combataitweaks.sim.damage.SourceMods
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.criticalLapseRule
import org.starficz.combataitweaks.sim.vanilla.dashFacingTolOf
import org.starficz.combataitweaks.sim.vanilla.dashOrderFacing
import org.starficz.combataitweaks.sim.vanilla.heavyMissileCounts
import org.starficz.combataitweaks.sim.vanilla.derivedBurstDamage
import org.starficz.combataitweaks.sim.vanilla.scanBurstDps
import org.starficz.combataitweaks.sim.vanilla.volleyDamage
import org.starficz.combataitweaks.sim.vanilla.fleeEligible
import org.starficz.combataitweaks.sim.vanilla.phaseCruiseSpeed
import org.starficz.combataitweaks.sim.vanilla.widestGapMiddle

internal fun damageSideTests() {
    traceRawTests()
    fleeTests()
    criticalLapseTests()
    phaseCruiseTests()
    phaseBurstTests()
    dashFacingTests()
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

private fun burstGun(mode: FireMode, damage: Float, burstSize: Int = 1, burstDelay: Float = 0f, cooldown: Float = 1f,
                     chargeUp: Float = 0f, burstDuration: Float = 0f, sustained: Float = damage) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 30f, turnRate = 90f, angle = 0f, range = 800f, mode = mode,
    damage = damage, emp = 0f, kind = DamageKind.ENERGY, softFlux = false, chargeUp = chargeUp, burstSize = burstSize,
    burstDelay = burstDelay, burstDuration = burstDuration, cooldown = cooldown, fluxCost = 0f, phase = WeaponPhase.READY,
    phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = -1, maxAmmo = 0, ammoPerSecond = 0f, reloadSize = 0f,
    speed = 1000f, spread = 0f, conservative = false, noAim = false, missile = null, sustainedDps = sustained,
)

private fun phaseBurstTests() {
    // C.java:867-889 on the spec's derived stats (WeaponSpreadsheetLoader.java:337-415): a continuous beam keeps its DPS
    val laser = burstGun(FireMode.BEAM, 75f)
    near(scanBurstDps(laser, 3f), 75f, 1e-3f, "phase scan: a continuous beam reads its sustained DPS, not DPS / 0.05 s")
    check(derivedBurstDamage(laser) < 0f, "phase scan: a continuous beam has no burst damage")
    // a single shot: its damage over min(charge + refire, look)
    near(scanBurstDps(burstGun(FireMode.PROJECTILE, 200f, cooldown = 0.5f, chargeUp = 0.5f, sustained = 200f), 3f), 200f, 1e-3f,
        "phase scan: a shot over its charge + refire")
    near(scanBurstDps(burstGun(FireMode.PROJECTILE, 200f, cooldown = 0.01f), 3f), 4000f, 1e-2f, "phase scan: a shot over at least 0.05 s")
    // a projectile burst (delay under the refire): its shots over the charge + the delays
    val burst = burstGun(FireMode.PROJECTILE, 100f, burstSize = 3, burstDelay = 0.1f, cooldown = 2f)
    near(derivedBurstDamage(burst), 300f, 1e-3f, "phase scan: a 3-shot burst's damage")
    near(scanBurstDps(burst, 3f), 1500f, 1e-2f, "phase scan: a 3-shot burst over its 0.2 s of delays")
    // a burst delay at or over the refire isn't a burst: one shot over the averaged cycle
    val chain = burstGun(FireMode.PROJECTILE, 100f, burstSize = 2, burstDelay = 0.5f, cooldown = 0.5f)
    check(derivedBurstDamage(chain) < 0f, "phase scan: a delay >= refire has no burst damage")
    near(scanBurstDps(chain, 3f), 200f, 1e-2f, "phase scan: such a weapon reads a shot per (delay + refire) / 2")
    // null.java:485-511: a beam's volley is its DPS, a burst beam's its burst
    near(volleyDamage(laser), 75f, 1e-3f, "volley: a beam its DPS")
    near(volleyDamage(burstGun(FireMode.BURST_BEAM, 400f, burstDuration = 1.5f)), 600f, 1e-3f, "volley: a burst beam its burst")
}

private fun dashFacingTests() {
    // A.java:375-384, 462 / ifsuper.java:337-344, 419: (30 + tol) / 2, tol 5 when the best weapon facing is near the nose
    near(dashFacingTolOf(0f, false), 17.5f, 1e-4f, "dash facing: forward guns, 17.5 deg")
    near(dashFacingTolOf(10f, false), 17.5f, 1e-4f, "dash facing: a non-frigate within 11 deg is forward")
    near(dashFacingTolOf(10f, true), 30f, 1e-4f, "dash facing: a frigate past 5 deg is broadside, 30 deg")
    // the burn drives' missile veto (OO0O.String): ship minus missile (dx, dy), facing 0 (+x); the missile 500 ahead
    check(heavyMissileCounts(-500f, 0f, -300f, 0f, 750f, false, false, 0f, 900f), "missile veto: a closing 750-damage missile ahead")
    check(!heavyMissileCounts(-500f, 0f, -300f, 0f, 150f, false, false, 0f, 900f), "missile veto: under 200 damage is ignored")
    check(!heavyMissileCounts(-500f, 0f, -300f, 0f, 500f, true, false, 0f, 900f), "missile veto: fragmentation counts a third")
    check(!heavyMissileCounts(-500f, 0f, 300f, 0f, 750f, false, false, 0f, 900f), "missile veto: one flying away is ignored")
    check(heavyMissileCounts(-500f, 0f, 0f, 0f, 750f, false, true, 0f, 900f), "missile veto: a mine counts")
    check(!heavyMissileCounts(500f, 0f, 300f, 0f, 750f, false, false, 0f, 900f), "missile veto: behind, outside the 210-deg arc")
    check(!heavyMissileCounts(-1000f, 0f, -300f, 0f, 750f, false, false, 0f, 900f), "missile veto: beyond the range")
    near(dashFacingTolOf(-90f, false), 30f, 1e-4f, "dash facing: broadside guns, 30 deg")
    // A.java:229-232: the order location within 5 deg; an AVOID task never faces
    check(dashOrderFacing("CAPTURE", 4f), "dash order: within 5 deg faces it")
    check(!dashOrderFacing("CAPTURE", -6f), "dash order: 6 deg off doesn't")
    check(!dashOrderFacing("AVOID", 0f), "dash order: an AVOID task never faces")
}
