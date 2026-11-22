package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.vanilla.*

// Unit tests for the ship-statistics history (sim/StatHistory.kt) and the displacer's state (sim/DisplacerSystem.kt).

internal fun statHistoryTests() {
    val h = StatHistory(20)
    check(h.mean(5f) == 0f && h.slope(5f) == 0f, "stats: empty -> mean 0, slope 0")
    for (k in 0 until 10) h.add(if (k < 4) 0f else 1f, 1f)
    // the window takes samples back from the newest until the durations pass it (6 samples for 5 s)
    near(h.mean(5f), 1f, 1e-4f, "stats: backing off the last 6 s -> mean over 5 s is 1")
    near(h.mean(20f), 0.6f, 1e-4f, "stats: 6 of 10 samples -> mean 0.6")
    val g = StatHistory(20)
    for (k in 0 until 12) g.add(100f + 50f * k, 1f)
    near(g.slope(10f), 50f, 1e-2f, "stats: distance opening 50/s -> slope 50")
    near(g.slope(2f), 50f, 1e-2f, "stats: the 2 s slope too")
    val c = StatHistory(20)
    for (k in 0 until 12) c.add(1000f - 30f * k, 1f)
    check(c.slope(10f) < 0f, "stats: closing -> negative slope")
    // the ring keeps the newest [cap]
    val r = StatHistory(3)
    for (k in 0 until 5) r.add(k.toFloat(), 1f)
    near(r.mean(10f), 3f, 1e-4f, "stats: a full ring keeps the newest 3 (2, 3, 4)")

    val info = SystemInfo(0f, 0.25f, 0f, 300f, 0f, id = "displacer", charges = 2, maxCharges = 3, regen = 0.1f, regenProgress = 0.5f)
    check(isDisplacer("displacer") && !isDisplacer("burndrive"), "displacer: ids")
    val d = Displacer(info, 0f)
    near(d.charges, 2.5f, 1e-4f, "displacer: charges include the regen progress")
    d.use(1f, 1f, 300f, 0f)
    near(d.destX, 300f, 1e-4f, "displacer: the destination is the AI's point")
    near(d.jumpAt, 1.25f, 1e-4f, "displacer: the jump lands after IN (0.25 s)")
    check(!d.ready(1.1f), "displacer: not ready while a jump is pending")
    d.jumpAt = -1f
    // vanilla's AI waits for !isActive(): the charge-down (0.25 s) after the jump too (_c71.java:56)
    check(!d.ready(1.4f), "displacer: busy until its charge-down ends")
    check(d.ready(1.5f), "displacer: 1.5 charges left -> ready")
    check(d.phasedFrom == 1f && d.phasedUntil == 1.5f, "displacer: phased through its charge-up and charge-down")
    d.use(2f, 1f, 300f, 0f); d.jumpAt = -1f
    check(!d.ready(3f), "displacer: 0.5 charges -> not ready")
    d.regen(5f)
    check(d.ready(3f), "displacer: 5 s of regen at 0.1/s -> a charge back")
    val tp = Displacer(SystemInfo(0f, 0.5f, 15.5f, 1000f, 0f, id = "phaseteleporter", aiType = "PHASE_TELEPORTER_2",
        inTime = 0.5f, outTime = 0.5f, cooldownDur = 15f, range = 1500f), 0f)
    tp.use(0f, 1f, 1000f, 0f)
    check(tp.teleporter && tp.phasedFrom == 0.5f && tp.phasedUntil == 1f, "teleporter: vulnerable charge-up, phased charge-down")
    tp.jumpAt = -1f
    check(!tp.ready(15.9f) && tp.ready(16f), "teleporter: 15 s cooldown after its charge-down")

    // systems by vanilla AI type: a mod's system with a vanilla AI type gets that model
    fun sys(id: String, ai: String, mods: FloatArray? = null, state: Int = 0) =
        SystemInfo(0f, 1f, 1f, 0f, 0f, id = id, aiType = ai, engineMods = mods, state = state, inTime = 1f, activeDur = 5f, outTime = 1f)
    check(mobilityKind(sys("modded_burn", "BURN_DRIVE_TOGGLE")) == MobilityKind.BURN, "systems: BURN_DRIVE_TOGGLE -> burn drive model")
    check(mobilityKind(sys("modded_blink", "BURN_DRIVE")) == MobilityKind.MICROBURN, "systems: BURN_DRIVE -> microburn model")
    check(mobilityKind(sys("modded_jets", "MANEUVERING_JETS")) == MobilityKind.JETS, "systems: MANEUVERING_JETS -> jets model")
    check(mobilityKind(sys("modded_thing", "CUSTOM")) == null, "systems: own AI script -> no vanilla model")
    check(mobilityKind(sys("burndrive", "")) == MobilityKind.BURN, "systems: older snapshot -> by vanilla id")
    check(isDisplacer(sys("modded_hop", "PHASE_DISPLACER")) && !isDisplacer(sys("displacer", "CUSTOM")), "systems: displacer by AI type")
    val ds = SystemThreat(0f, 1f, 1, 900f, 0f, DamageKind.HIGH_EXPLOSIVE, 1000f, 360f, 0f, 300f, id = "modded_strike", aiType = "DRONE_STRIKE")
    check(ds.isDroneStrike(), "systems: drone strike by AI type, whatever its hints")
    // learned engine modifiers: applied at the effect level, and undone exactly
    val mods = FloatArray(15) { k -> if (k % 3 == 2) 1f else 0f }.also { it[0] = 300f; it[4] = 100f }   // +300 speed, +100% accel
    val run = MobilityRun(sys("modded_burn", "BURN_DRIVE_TOGGLE", mods, state = 2), MobilityKind.BURN, 0f)
    val baseLim = EngineLimits(100f, 50f, 50f, 1f, 20f, 30f)
    val on = run.limits(baseLim)
    near(on.maxSpeed, 400f, 1e-3f, "systems: learned +300 speed while fully on")
    near(on.acceleration, 100f, 1e-3f, "systems: learned +100% acceleration")
    near(run.unapply(on).maxSpeed, 100f, 1e-3f, "systems: a capture with it on is undone exactly")
    near(run.activeSpeed(100f), 400f, 1e-3f, "systems: the dash speed from the learned effect")

    // CAT fire reach: all usable non-PD weapons (guns + SRMs/torps, excluding MRMs/LRMs when guns/SRMs exist) at attack facing
    fun wi(group: Int, range: Float, fwd: Float, beam: Boolean, kind: WeaponKind = WeaponKind.ENERGY,
           slotAngle: Float = 0f, arc: Float = 10f, side: Float = 0f, pd: Boolean = false, pdOnly: Boolean = false,
           pdAlso: Boolean = false, usable: Boolean = true, dps: Float = 500f) = WeaponInfo(
        group, WeaponSize.LARGE, kind, true, slotAngle, arc, range, fwd, usable, false, pd, pdOnly, dps, beam, side, pdAlso)

    val fr = Engagement.fireRange(listOf(wi(0, 1733f, 61f, true), wi(0, 1733f, 97f, true), wi(1, 800f, 0f, false, WeaponKind.BALLISTIC)), 200f)
    near(fr[0], 800f, 1e-3f, "fire reach: shortest non-PD gun across all groups sets fireRange")
    check(fr[1] == 0f, "fire reach: shorter non-beam projectile gun clears beam flag")

    // pure PD excluded, PD_ALSO included
    val frPd = Engagement.fireRange(listOf(
        wi(0, 900f, 20f, false, WeaponKind.BALLISTIC),
        wi(1, 300f, 0f, false, WeaponKind.BALLISTIC, pd = true),
        wi(1, 500f, 0f, false, WeaponKind.BALLISTIC, pdOnly = true),
    ), 100f)
    near(frPd[0], 920f, 1e-3f, "fire reach: pure PD weapons do not pull hold range in")
    val frPdAlso = Engagement.fireRange(listOf(
        wi(0, 900f, 20f, false, WeaponKind.BALLISTIC),
        wi(1, 450f, 10f, false, WeaponKind.BALLISTIC, pd = true, pdAlso = true),
    ), 100f)
    near(frPdAlso[0], 460f, 1e-3f, "fire reach: PD_ALSO weapons count as main weapons")

    // SRMs/torps count while usable, MRMs/LRMs ignored unless only MRMs/LRMs exist
    val frSrm = Engagement.fireRange(listOf(
        wi(0, 1400f, 0f, false, WeaponKind.ENERGY),
        wi(1, 1200f, 10f, false, WeaponKind.MISSILE),
        wi(2, 2500f, 0f, false, WeaponKind.MISSILE),
    ), 100f)
    near(frSrm[0], 1210f, 1e-3f, "fire reach: usable SRM/torpedo pulls range in")
    val frEmptySrm = Engagement.fireRange(listOf(
        wi(0, 1400f, 0f, false, WeaponKind.ENERGY),
        wi(1, 1200f, 10f, false, WeaponKind.MISSILE, usable = false),
        wi(2, 2500f, 0f, false, WeaponKind.MISSILE),
    ), 100f)
    near(frEmptySrm[0], 1400f, 1e-3f, "fire reach: empty SRM and MRM/LRM are ignored in favor of guns")
    val frOnlyLrm = Engagement.fireRange(listOf(
        wi(0, 2500f, 20f, false, WeaponKind.MISSILE),
        wi(1, 4000f, 0f, false, WeaponKind.MISSILE),
    ), 100f)
    near(frOnlyLrm[0], 2520f, 1e-3f, "fire reach: falls back to MRMs/LRMs when ship has no guns or SRMs")

    // broadside projection & off-arc rear turret exclusion; beam flag kept when beam drives hold
    val frBroad = Engagement.fireRange(listOf(
        wi(0, 1000f, 0f, false, WeaponKind.BALLISTIC, slotAngle = -90f, arc = 180f, side = -100f, dps = 1000f),
        wi(1, 500f, -80f, false, WeaponKind.ENERGY, slotAngle = 90f, arc = 60f, side = 80f, dps = 100f),
    ), 150f)
    near(frBroad[0], 1100f, 1e-2f, "fire reach: broadside projects slotSide along attack facing and skips off-arc guns")
    val frBeam = Engagement.fireRange(listOf(wi(0, 1733f, 61f, true), wi(0, 1733f, 97f, true)), 200f)
    near(frBeam[0], 1794f, 1e-3f, "fire reach: beam-limited ship uses shortest beam reach")
    check(frBeam[1] == 1f, "fire reach: beam-limited ship sets beam flag")

    // Pursuit.approachDistance uses 0.6 / 0.4 target radius factors
    fun ss(eng: Float, frVal: Float, fb: Boolean) = SimShip(
        "s", 0, HullClass.CRUISER, 150f, 0f, 0f, 0f, 0f, 0f, 0f,
        100f, 50f, 50f, 20f, 30f, 1f, 100f, 0f, 0f, false, null,
        eng, eng, 0f, null, null, null, 0f, null, 0f, 0f, 0f,
        fireRange = frVal, fireBeam = fb,
    )
    near(Pursuit.approachDistance(ss(1200f, 800f, false), 100f), 810f, 1e-3f, "pursuit: projectile hold uses 0.6x target radius - margin")
    near(Pursuit.approachDistance(ss(1800f, 1000f, true), 100f), 990f, 1e-3f, "pursuit: beam hold uses 0.4x target radius - margin")
}
