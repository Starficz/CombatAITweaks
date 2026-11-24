package org.starficz.combataitweaks.sim

// Unit tests for the vanilla sim's motion-side rules fixed from the vanilla-vs-vanilla captures (vv2, 2026-11-23):
// pickManeuver's fallback target, the behaviour module's stalled back-off range.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.fallbackTarget
import org.starficz.combataitweaks.sim.vanilla.sampleStats
import org.starficz.combataitweaks.sim.vanilla.stalledBackOff

internal fun vanillaMotionTests() {
    fallbackAnySizeTests()
    stalledReachTests()
}

private fun motionDef(id: String, own: Int, hc: HullClass, r: Float) = SimDefense(
    shipId = id, hullClass = hc, isDrone = false, collisionRadius = r, hitRadius = r, timeMult = 1f,
    shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
    unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 6000f, maxHull = 6000f,
    modules = emptyList(), owner = own, system = null,
)

private fun gun(range: Float, kind: WeaponKind = WeaponKind.BALLISTIC, usable: Boolean = true) =
    WeaponInfo(0, WeaponSize.MEDIUM, kind, false, 0f, 120f, range, 50f, usable, false, false, false, 100f)

/** A destroyer (owner 1, vanilla) at the origin, an enemy frigate 1,300 east and an enemy cruiser 3,400 west. */
private fun destroyerVsFrigate(weapons: List<WeaponInfo>): VanillaSim {
    val d = ship("D", owner = 1, hull = HullClass.DESTROYER, radius = 50f, maxSpeed = 60f)
    val f = ship("F", owner = 0, x = 1300f, hull = HullClass.FRIGATE, radius = 50f)
    val c = ship("C", owner = 0, x = -3400f, hull = HullClass.CRUISER, radius = 150f)
    val vi = VanillaInfo(personality = "steady", recklessMode = false, weapons = weapons, threatRange = 900f,
        projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f)
    val snap = Snapshot(
        time = 100f, ships = listOf(d, f, c), params = SimParams(20),
        targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            mapOf("D" to motionDef("D", 1, HullClass.DESTROYER, 50f), "F" to motionDef("F", 0, HullClass.FRIGATE, 50f),
                "C" to motionDef("C", 0, HullClass.CRUISER, 150f)), DamageRules()),
        cat = emptySet(), vanilla = mapOf("D" to vi),
    )
    return VanillaSim(snap)
}

private fun fallbackAnySizeTests() {
    val sim = destroyerVsFrigate(listOf(gun(700f)))
    val d = sim.agents.first { it.id == "D" }
    val t = with(sim) { fallbackTarget(d) }
    // OO0O.String(ship, true) (OO0O.java:624-653, RC7): the nearest non-fighter enemy of any size
    check(t >= 0 && sim.agents[t].id == "F", "fallback target: a destroyer takes the nearest enemy of any size (the frigate)") {
        "got ${if (t >= 0) sim.agents[t].id else "none"}"
    }
}

private fun stalledReachTests() {
    // the attack module's range is its longest weapon with ammo, missiles included (AttackAIModule.java:1767-1812):
    // a frigate 1,300 away is inside a 2,400 missile's reach, so a ship stalled there doesn't back off
    for ((name, missileUsable, expectBackOff) in listOf(Triple("a usable 2400 missile", true, false), Triple("no missile ammo", false, true))) {
        val sim = destroyerVsFrigate(listOf(gun(700f), gun(2400f, WeaponKind.MISSILE, missileUsable)))
        val d = sim.agents.first { it.id == "D" }
        d.target = sim.agents.indexOfFirst { it.id == "F" }
        with(sim) { sampleStats(d, 0f); stalledBackOff(d, 0f) }
        check((d.backOffFlagUntil > 0f) == expectBackOff, "stalled back-off at 1300 with a 700 gun and $name: " +
            if (expectBackOff) "backs off" else "holds") { "backOffFlagUntil ${d.backOffFlagUntil}" }
    }
}
