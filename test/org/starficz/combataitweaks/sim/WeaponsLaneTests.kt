package org.starficz.combataitweaks.sim

// Unit tests for the weapons lane's missile rules (2026-11-24, vv-capture8):
// - MissileTwoStageSecondUnguidedAI (Squall, Atropos): a captured one past its aiming flies a fixed heading;
// - SquallOnFireEffect: +150 base damage on the Squall's shield hits, carried by the Hit (reset when pooled) and counted in
//   the trace's raw when the shield is up.

import org.starficz.combataitweaks.sim.damage.SourceMods
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.HitShape
import org.starficz.combataitweaks.sim.weapons.MissileSim
import org.starficz.combataitweaks.sim.weapons.fliesStraight
import org.starficz.combataitweaks.sim.weapons.twoStageLocked

internal fun weaponsLaneTests() {
    fun info(ai: String, bonus: Float = 0f) = MissileInfo(maxSpeed = 500f, acceleration = 500f, maxTurnRate = 120f,
        turnAcceleration = 240f, launchSpeed = 50f, maxFlightTime = 5f, flameoutTime = 0f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, aiType = ai, shieldBonus = bonus)
    fun msl(ai: String, flight: Float, target: String?) = InFlightMissile(0f, 0f, 0f, 0f, 0f, 0f, 0, 100f, 0f,
        DamageKind.KINETIC, false, info(ai), flight, target)
    // MissileTwoStageSecondUnguidedAI.seekTarget holds the flight time at 0 while it aims: one that flew longer is locked
    check(msl("MISSILE_TWO_STAGE_SECOND_UNGUIDED", 1f, "T").twoStageLocked(), "two-stage: past its aiming -> locked")
    check(!msl("MISSILE_TWO_STAGE_SECOND_UNGUIDED", 0f, "T").twoStageLocked(), "two-stage: still aiming -> guided")
    check(!msl("MISSILE", 1f, "T").twoStageLocked(), "two-stage: a MissileAI missile never locks")
    check(msl("MISSILE_TWO_STAGE_SECOND_UNGUIDED", 1f, "T").fliesStraight(), "two-stage: locked flies straight")
    check(msl("ROCKET", 1f, null).fliesStraight(), "no target: flies straight")
    check(!msl("MISSILE", 1f, "T").fliesStraight(), "guided with a target: homes")

    // the Squall's shield bonus: in the trace's raw only on a shield hit, and a pooled hit starts without it
    val h = Hit(0f, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.MISSILE, false, false, 0f, 0f, "S")
    h.shieldBonus = 150f
    near(SourceMods.traceRaw(h, null, HullClass.DESTROYER, null, 0f, 0f, 50f, shieldUp = true), 250f, 1e-3f,
        "squall: shield hit counts base + 150")
    near(SourceMods.traceRaw(h, null, HullClass.DESTROYER, null, 0f, 0f, 50f, shieldUp = false), 100f, 1e-3f,
        "squall: hull hit counts the base")
    val s = Scratch()
    val p = s.hit(0f, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.MISSILE, false, false, 0f, 0f, "S")
    p.shieldBonus = 150f
    s.reset()
    val q = s.hit(0f, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.MISSILE, false, false, 0f, 0f, "S")
    near(q.shieldBonus, 0f, 1e-6f, "squall: a reused pooled hit has no bonus")

    // collision radius (2026-11-24, vv-capture8): a rocket crossing 40 su off a ship's centre hits its 60 su hit circle
    // but misses a 20 su hull (the shield down on that side); hits land within the radius without the AI's +10 pad
    fun rocketHits(shape: HitShape?): Int {
        val def = SimDefense(
            shipId = "E", hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 60f, timeMult = 1f,
            shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
            unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
            shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
            flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
            ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
            kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
            armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 5000f, maxHull = 5000f,
            modules = emptyList(), owner = 0, system = null,
        )
        val rocket = MissileInfo(maxSpeed = 400f, acceleration = 1000f, maxTurnRate = 0f, turnAcceleration = 0f,
            launchSpeed = 100f, maxFlightTime = 4f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f,
            noCollisionWhileFading = false, reduceDamageWhileFading = false, aiType = "ROCKET")
        val ms = MissileSim(def, 0, Timeline(60))
        ms.hitShape = shape
        ms.run(listOf(InFlightMissile(-300f, 40f, 400f, 0f, 0f, 0f, 1, 200f, 0f, DamageKind.HIGH_EXPLOSIVE, false, rocket,
            0.5f, "E", radius = 12f)))
        return ms.hits.size
    }
    check(rocketHits(null) == 1, "collision: no shape, the hit circle takes it")
    check(rocketHits(HitShape { _, _, _ -> 20f }) == 0, "collision: a 20 su hull misses a rocket 40 su off")
    check(rocketHits(HitShape { _, _, _ -> 35f }) == 1, "collision: a 35 su hull + the rocket's 12 takes it")
}
