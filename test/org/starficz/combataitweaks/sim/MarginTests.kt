package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.config.JudgeTuning
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.Margin
import org.starficz.combataitweaks.sim.damage.DefenseOutcome
import org.starficz.combataitweaks.sim.model.*

private fun marginDef(
    id: String,
    owner: Int,
    radius: Float = 50f,
    maxFlux: Float = 7000f,
    flux: Float = 0f,
    fluxPerDamage: Float = 0.8f,
    shield: ShieldKind = ShieldKind.FRONT,
    isVenting: Boolean = false,
    overloadLeft: Float = 0f,
) = SimDefense(
    shipId = id, hullClass = if (radius >= 150f) HullClass.CRUISER else HullClass.FRIGATE,
    isDrone = false, collisionRadius = radius, hitRadius = radius, timeMult = 1f,
    shield = shield, shieldArc = 180f, shieldOffset = 0f, shieldOn = !isVenting && overloadLeft <= 0f,
    shieldActiveArc = if (!isVenting && overloadLeft <= 0f) 180f else 0f,
    unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = fluxPerDamage, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = flux, maxFlux = maxFlux, dissipation = 200f, hardFluxDissipationFraction = 0f,
    ventRate = 400f, isVenting = isVenting, overloadLeft = overloadLeft, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(0), hull = 6000f, maxHull = 6000f,
    modules = emptyList(), owner = owner, system = null,
)

private fun marginMissile(
    maxSpeed: Float = 400f,
    dem: DemInfo? = null,
) = MissileInfo(
    maxSpeed = maxSpeed, acceleration = maxSpeed, maxTurnRate = 90f, turnAcceleration = 90f,
    launchSpeed = 0f, maxFlightTime = 10f, flameoutTime = 1f, fadeTime = 0f, armingTime = 0f,
    noCollisionWhileFading = true, reduceDamageWhileFading = true, dem = dem,
)

private fun marginDem(triggerDist: Float = 725f, targetingTime: Float = 3.0f) = DemInfo(
    minDelay = 0.2f, triggerDistance = triggerDist, preferredMin = 400f, preferredMax = 600f,
    turnRateBoost = 1f, targetingArc = 30f, targetingTime = targetingTime, firingTime = 1.0f,
    allowedDriftFraction = 0.2f, payloadIsBeam = true, payloadDamage = 4000f, payloadEmp = 0f,
    payloadKind = DamageKind.ENERGY, payloadSoftFlux = false,
)

private fun marginWeapon(
    range: Float,
    damage: Float,
    kind: DamageKind = DamageKind.ENERGY,
    sustainedDps: Float = damage,
    burstSize: Int = 1,
    ammo: Int = -1,
    missile: MissileInfo? = null,
    group: Int = 0,
    slotAngle: Float = 0f,
    arc: Float = 120f,
    noAim: Boolean = missile != null,
    fluxCost: Float = 0f,
) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = slotAngle, arc = arc, turnRate = 90f, angle = 0f,
    range = range, mode = if (missile != null) FireMode.GUIDED_MISSILE else FireMode.PROJECTILE,
    damage = damage, emp = 0f, kind = kind, softFlux = false, chargeUp = 0f,
    burstSize = burstSize, burstDelay = 0.1f, burstDuration = 0f, cooldown = 1f, fluxCost = fluxCost,
    phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
    ammo = ammo, maxAmmo = ammo, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 0f,
    conservative = false, noAim = noAim, missile = missile, sustainedDps = sustainedDps, group = group,
)

private fun constResult(
    owner: Int,
    def: SimDefense,
    x: Float,
    facing: Float = 0f,
    fluxLevel: Float = 0f,
    targetId: String? = null,
    steps: Int = 120,
    overloadStart: Float = -1f,
    overloadDuration: Float = 0f,
    ventStart: Float = -1f,
    ventEnd: Float = -1f,
): VanillaSim.Result {
    val tl = Timeline(steps)
    val o = DefenseOutcome(steps)
    o.overloadStart = overloadStart
    o.overloadDuration = overloadDuration
    o.ventStart = ventStart
    o.ventEnd = ventEnd
    for (i in 0 until steps) {
        tl.x[i] = x
        tl.y[i] = 0f
        tl.facing[i] = facing
        o.flux[i] = def.maxFlux * fluxLevel
    }
    val tgts = if (targetId != null) Array<String?>(steps) { targetId } else null
    return VanillaSim.Result(owner, tl, o, def.maxFlux, emptyList(), targets = tgts, defense = def)
}

internal fun marginTests() {
    try {
        Tuning.reset()
        testMarginLongRangeDemNoZeroFluxFreeze()
        testMarginCloseReaperProtectsNearCap()
        testMarginSingleLargestMissileGroup()
        testMarginEnemyDownSkipped()
        testMarginArcFiltersAimableNotGuided()
        testMarginMaxFracCap()
    } finally {
        Tuning.reset()
    }
}

private fun testMarginLongRangeDemNoZeroFluxFreeze() {
    val pShip = ship("P", owner = 0, x = 0f, radius = 182f, hull = HullClass.CRUISER, maxSpeed = 90f)
    val eShip = ship("E", owner = 1, x = 2000f, facing = 180f, radius = 230f, hull = HullClass.CAPITAL, maxSpeed = 40f, maxTurn = 15f)
    val df = marginMissile(maxSpeed = 150f, dem = marginDem(triggerDist = 725f, targetingTime = 3.0f))
    val hydra = marginMissile(maxSpeed = 300f)
    val eWeapons = listOf(
        marginWeapon(range = 1950f, damage = 4000f, sustainedDps = 267f, ammo = 8, missile = df, group = 1),
        marginWeapon(range = 1950f, damage = 4000f, sustainedDps = 267f, ammo = 8, missile = df, group = 1),
        marginWeapon(range = 2438f, damage = 1500f, sustainedDps = 150f, ammo = 34, missile = hydra, group = 0),
        marginWeapon(range = 2438f, damage = 1500f, sustainedDps = 150f, ammo = 34, missile = hydra, group = 0),
    )
    val pDef = marginDef("P", 0, radius = 182f, maxFlux = 7000f, fluxPerDamage = 0.8f)
    val eDef = marginDef("E", 1, radius = 230f, maxFlux = 15800f, fluxPerDamage = 0.8f)
    val shooters = listOf(
        SimShooter("P", 0, 0f, 0f, 7000f, 200f, 1f, 0f, FloatArray(6) { 1f }, emptyList()),
        SimShooter("E", 1, 0f, 0f, 15800f, 400f, 1f, 0f, FloatArray(6) { 1f }, eWeapons),
    )
    val snap = Snapshot(0f, listOf(pShip, eShip), SimParams(120), emptyMap(), emptyMap(),
        DamageInputs(shooters, emptyList(), emptyList(), mapOf("P" to pDef, "E" to eDef)), setOf("P"))
    val m = Margin(snap)

    val r0 = mapOf("P" to constResult(0, pDef, 0f, 0f, fluxLevel = 0f),
        "E" to constResult(1, eDef, 2000f, 180f, targetId = "P"))
    val mv = m.margin("P", r0, 0)
    check(mv < 7000f * 0.25f, "margin: long-range DEM Pegasus does not inflate margin on 0-flux Falcon") { "margin=$mv" }
    near(m.troubleTime("P", r0, 6f), -1f, 1e-4f, "margin: 0% flux vs long-range DEM does not declare trouble")

    val rMid = mapOf("P" to constResult(0, pDef, 0f, 0f, fluxLevel = 0.50f), "E" to r0["E"]!!)
    near(m.troubleTime("P", rMid, 6f), -1f, 1e-4f, "margin: 50% flux vs long-range DEM stays out of trouble")

    val rHigh = mapOf("P" to constResult(0, pDef, 0f, 0f, fluxLevel = 0.92f), "E" to r0["E"]!!)
    check(m.troubleTime("P", rHigh, 6f) > 0f, "margin: 92% flux near cap still triggers trouble")
}

private fun testMarginCloseReaperProtectsNearCap() {
    val pShip = ship("P", owner = 0, x = 0f, radius = 100f)
    val eShip = ship("E", owner = 1, x = 450f, facing = 180f, radius = 100f, maxSpeed = 40f, maxTurn = 20f)
    val reaper = marginMissile(maxSpeed = 400f)
    val eWeapons = listOf(marginWeapon(range = 1128f, damage = 4000f, kind = DamageKind.HIGH_EXPLOSIVE,
        sustainedDps = 267f, ammo = 6, missile = reaper, group = 0))
    // HE deals 0.5 * 0.8 = 0.4 flux/raw -> 1600 shield flux per Reaper, hitting the 0.5 * 3000 = 1500 cap
    val pDef = marginDef("P", 0, radius = 100f, maxFlux = 3000f, fluxPerDamage = 0.8f)
    val eDef = marginDef("E", 1, radius = 100f, maxFlux = 3000f, fluxPerDamage = 0.8f)
    val shooters = listOf(
        SimShooter("P", 0, 0f, 0f, 3000f, 200f, 1f, 0f, FloatArray(6) { 1f }, emptyList()),
        SimShooter("E", 1, 0f, 0f, 3000f, 200f, 1f, 0f, FloatArray(6) { 1f }, eWeapons),
    )
    val snap = Snapshot(0f, listOf(pShip, eShip), SimParams(40), emptyMap(), emptyMap(),
        DamageInputs(shooters, emptyList(), emptyList(), mapOf("P" to pDef, "E" to eDef)), setOf("P"))
    val m = Margin(snap)

    val rZero = mapOf("P" to constResult(0, pDef, 0f, 0f, fluxLevel = 0f, steps = 40),
        "E" to constResult(1, eDef, 450f, 180f, targetId = "P", steps = 40))
    near(m.troubleTime("P", rZero, 2f), -1f, 1e-4f, "margin: 0% flux vs close Reaper never declares trouble")
    near(m.margin("P", rZero, 0), 3000f * JudgeTuning.marginMaxFrac, 1f,
        "margin: close Reaper hits marginMaxFrac cap (edgeGap=250, tti=0.625s <= 1s)")

    val rNearCap = mapOf("P" to constResult(0, pDef, 0f, 0f, fluxLevel = 0.60f, steps = 40), "E" to rZero["E"]!!)
    check(m.troubleTime("P", rNearCap, 2f) > 0f, "margin: 60% flux near cap vs close Reaper triggers trouble")
}

private fun testMarginSingleLargestMissileGroup() {
    val pShip = ship("P", owner = 0, x = 0f, radius = 100f)
    val eShip = ship("E", owner = 1, x = 400f, facing = 180f, radius = 100f, maxSpeed = 0f)
    val fast = marginMissile(maxSpeed = 1000f)
    // Group 0: 2000 dmg burst, sustained 100; Group 1: 1500 dmg burst, sustained 100 (kinetic = 2.0 shieldMult * 0.5 fluxPerDmg = 1.0 flux/raw)
    val eWeapons = listOf(
        marginWeapon(range = 1000f, damage = 2000f, kind = DamageKind.KINETIC, sustainedDps = 100f, ammo = 4, missile = fast, group = 0),
        marginWeapon(range = 1000f, damage = 1500f, kind = DamageKind.KINETIC, sustainedDps = 100f, ammo = 4, missile = fast, group = 1),
    )
    val pDef = marginDef("P", 0, radius = 100f, maxFlux = 10000f, fluxPerDamage = 0.5f)
    val eDef = marginDef("E", 1, radius = 100f, maxFlux = 10000f, fluxPerDamage = 0.5f)
    val shooters = listOf(
        SimShooter("P", 0, 0f, 0f, 10000f, 200f, 1f, 0f, FloatArray(6) { 1f }, emptyList()),
        SimShooter("E", 1, 0f, 0f, 10000f, 200f, 1f, 0f, FloatArray(6) { 1f }, eWeapons),
    )
    val snap = Snapshot(0f, listOf(pShip, eShip), SimParams(20), emptyMap(), emptyMap(),
        DamageInputs(shooters, emptyList(), emptyList(), mapOf("P" to pDef, "E" to eDef)), setOf("P"))
    val r = mapOf("P" to constResult(0, pDef, 0f, 0f, steps = 20), "E" to constResult(1, eDef, 400f, 180f, targetId = "P", steps = 20))
    // steady = 100 + 100 = 200; maxBurst = max(2000 - 100, 1500 - 100) = 1900 -> total 2100 (NOT 3500)
    near(Margin(snap).margin("P", r, 0), 2100f, 1f, "margin: counts steady of all missiles + burst excess of single largest group only")
}

private fun testMarginEnemyDownSkipped() {
    val pShip = ship("P", owner = 0, x = 0f, radius = 100f)
    val eShip = ship("E", owner = 1, x = 500f, facing = 180f, radius = 100f, maxSpeed = 0f)
    val eWeapons = listOf(marginWeapon(range = 900f, damage = 500f, kind = DamageKind.KINETIC, sustainedDps = 500f))
    val pDef = marginDef("P", 0, radius = 100f, maxFlux = 10000f, fluxPerDamage = 0.5f)
    val eDef = marginDef("E", 1, radius = 100f, maxFlux = 10000f, fluxPerDamage = 0.5f)
    val shooters = listOf(
        SimShooter("P", 0, 0f, 0f, 10000f, 200f, 1f, 0f, FloatArray(6) { 1f }, emptyList()),
        SimShooter("E", 1, 0f, 0f, 10000f, 200f, 1f, 0f, FloatArray(6) { 1f }, eWeapons),
    )
    val snap = Snapshot(0f, listOf(pShip, eShip), SimParams(100), emptyMap(), emptyMap(),
        DamageInputs(shooters, emptyList(), emptyList(), mapOf("P" to pDef, "E" to eDef)), setOf("P"))
    val rOvl = mapOf("P" to constResult(0, pDef, 0f, 0f, steps = 100),
        "E" to constResult(1, eDef, 500f, 180f, targetId = "P", steps = 100, overloadStart = 0f, overloadDuration = 3f))
    val rVent = mapOf("P" to rOvl["P"]!!,
        "E" to constResult(1, eDef, 500f, 180f, targetId = "P", steps = 100, ventStart = 0f, ventEnd = 3f))
    val m = Margin(snap)
    // step 20 -> t=1.05s (during down); step 80 -> t=4.05s (after down)
    near(m.margin("P", rOvl, 20), 0f, 1e-2f, "margin: overloaded enemy contributes 0 while down")
    near(m.margin("P", rOvl, 80), 500f, 1f, "margin: overloaded enemy contributes again after overload ends")
    near(m.margin("P", rVent, 20), 0f, 1e-2f, "margin: venting enemy contributes 0 while down")
    near(m.margin("P", rVent, 80), 500f, 1f, "margin: venting enemy contributes again after vent ends")
}

private fun testMarginArcFiltersAimableNotGuided() {
    val pShip = ship("P", owner = 0, x = 500f, radius = 100f)
    // Enemy at x=0 facing 180 (away from P at x=500, bearing 0)
    val eShip = ship("E", owner = 1, x = 0f, facing = 180f, radius = 100f, maxSpeed = 0f, maxTurn = 10f)
    val fast = marginMissile(maxSpeed = 1000f)
    val eWeapons = listOf(
        // Hardpoint forward gun: arc 30 + turnMargin 10 = 40 half-arc, off by 180 deg -> skipped
        marginWeapon(range = 900f, damage = 800f, kind = DamageKind.KINETIC, sustainedDps = 800f, arc = 30f, noAim = false),
        // Guided noAim missile: should still count
        marginWeapon(range = 1000f, damage = 600f, kind = DamageKind.KINETIC, sustainedDps = 100f, ammo = 4, missile = fast, noAim = true),
    )
    val pDef = marginDef("P", 0, radius = 100f, maxFlux = 10000f, fluxPerDamage = 0.5f)
    val eDef = marginDef("E", 1, radius = 100f, maxFlux = 10000f, fluxPerDamage = 0.5f)
    val shooters = listOf(
        SimShooter("P", 0, 0f, 0f, 10000f, 200f, 1f, 0f, FloatArray(6) { 1f }, emptyList()),
        SimShooter("E", 1, 0f, 0f, 10000f, 200f, 1f, 0f, FloatArray(6) { 1f }, eWeapons),
    )
    val snap = Snapshot(0f, listOf(pShip, eShip), SimParams(20), emptyMap(), emptyMap(),
        DamageInputs(shooters, emptyList(), emptyList(), mapOf("P" to pDef, "E" to eDef)), setOf("P"))
    val r = mapOf("P" to constResult(0, pDef, 500f, 180f, steps = 20), "E" to constResult(1, eDef, 0f, 180f, targetId = "P", steps = 20))
    // Gun skipped, only missile (600) counts
    near(Margin(snap).margin("P", r, 0), 600f, 1f, "margin: out-of-arc fixed weapon skipped while noAim missile still counts")
}

private fun testMarginMaxFracCap() {
    val pShip = ship("P", owner = 0, x = 0f, radius = 100f)
    val eShip = ship("E", owner = 1, x = 400f, facing = 180f, radius = 100f, maxSpeed = 0f)
    val eWeapons = listOf(marginWeapon(range = 900f, damage = 20000f, kind = DamageKind.KINETIC, sustainedDps = 20000f))
    val pDef = marginDef("P", 0, radius = 100f, maxFlux = 4000f, fluxPerDamage = 0.5f)
    val eDef = marginDef("E", 1, radius = 100f, maxFlux = 4000f, fluxPerDamage = 0.5f)
    val shooters = listOf(
        SimShooter("P", 0, 0f, 0f, 4000f, 200f, 1f, 0f, FloatArray(6) { 1f }, emptyList()),
        SimShooter("E", 1, 0f, 0f, 4000f, 200f, 1f, 0f, FloatArray(6) { 1f }, eWeapons),
    )
    val snap = Snapshot(0f, listOf(pShip, eShip), SimParams(20), emptyMap(), emptyMap(),
        DamageInputs(shooters, emptyList(), emptyList(), mapOf("P" to pDef, "E" to eDef)), setOf("P"))
    val m = Margin(snap)
    val rLow = mapOf("P" to constResult(0, pDef, 0f, 0f, fluxLevel = 0.45f, steps = 20),
        "E" to constResult(1, eDef, 400f, 180f, targetId = "P", steps = 20))
    near(m.margin("P", rLow, 0), 4000f * JudgeTuning.marginMaxFrac, 1e-2f, "margin: capped at maxFlux * marginMaxFrac")
    near(m.troubleTime("P", rLow, 1f), -1f, 1e-4f, "margin: flux below 1 - marginMaxFrac never triggers margin trouble")
}
