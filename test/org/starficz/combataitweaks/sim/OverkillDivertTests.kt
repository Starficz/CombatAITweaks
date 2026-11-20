package org.starficz.combataitweaks.sim

// The overkill diversion (docs/v3-design.md §14 "Overkill diversion", 2026-11-20): which ships flying at a doomed
// target are trailers to divert (divertCandidates), and the sim's target pick skipping a diverted ship's doomed enemy
// (CatPolicy.avoid).

import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.DivertShip
import org.starficz.combataitweaks.plan.TargetRule
import org.starficz.combataitweaks.plan.divertCandidates
import org.starficz.combataitweaks.sim.model.*

internal fun overkillDivertTests() {
    // target T at the origin (radius 50); reach 600 for everyone. A is in range (500 east); B (1,200 east) and C (1,800
    // east, a little north) trail A on the same approach; F (1,200 north) closes from another side, nobody ahead of it;
    // G (2,000 west) is on the far side, alone; H (900 east) is out of range (900 - 50 > 600) with A ahead of it.
    val ships = listOf(
        DivertShip("A", 500f, 0f, 600f, true),
        DivertShip("B", 1200f, 0f, 600f, true),
        DivertShip("C", 1800f, 150f, 600f, true),
        DivertShip("F", 0f, 1200f, 600f, true),
        DivertShip("G", -2000f, 0f, 600f, true),
        DivertShip("H", 900f, 50f, 600f, true))
    val c = divertCandidates(0f, 0f, 50f, ships)
    check("A" !in c, "overkill divert: a ship already in range keeps its target") { "$c" }
    check("F" !in c && "G" !in c, "overkill divert: a ship with no ally ahead (a flanker) keeps its target") { "$c" }
    check(c == listOf("C", "B", "H"), "overkill divert: the trailers behind an ally, furthest first") { "$c" }
    // the ally ahead must be inside the cone: A in range 37 deg off B's line (seen from the target)
    val off = listOf(DivertShip("A", 400f, 300f, 600f, true), DivertShip("B", 800f, 0f, 600f, true))
    check(divertCandidates(0f, 0f, 50f, off).isEmpty(), "overkill divert: an ally outside the cone isn't ahead")
    // an ally ahead that is in range of the target counts even when it flies at something else
    val other = listOf(DivertShip("A", 500f, 0f, 600f, false), DivertShip("B", 1200f, 0f, 600f, true))
    check(divertCandidates(0f, 0f, 50f, other) == listOf("B"), "overkill divert: an ally in range counts as ahead though it flies elsewhere")
    val notAhead = listOf(DivertShip("A", 1500f, 0f, 600f, false), DivertShip("B", 1200f, 0f, 600f, true))
    check(divertCandidates(0f, 0f, 50f, notAhead).isEmpty(), "overkill divert: an ally neither on it nor in range doesn't count")
    // a wider cone takes in the moved B
    Tuning.set("divertCone", 60f)
    check(divertCandidates(0f, 0f, 50f, off) == listOf("B"), "overkill divert: the cone is a knob")
    Tuning.set("divertCone", 30f)

    // the sim: P's closest enemy is N; diverted off N it flies at L (closest rule and safe rule alike)
    fun t0(rule: TargetRule, avoid: Map<String, String>): String? {
        val ss = listOf(ship("P", 0, x = 0f, y = 0f), ship("N", 1, x = 400f, y = 0f, facing = 180f),
            ship("L", 1, x = 900f, y = 0f, facing = 180f))
        val defs = mapOf("P" to divDefense("P", 0), "N" to divDefense("N", 1), "L" to divDefense("L", 1))
        val snap = Snapshot(0f, ss, SimParams(40), emptyMap(), emptyMap(),
            DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("P"))
        return VanillaSim(snap, VanillaSimParams(), catPolicy = CatPolicy(rule = mapOf("P" to rule), avoid = avoid)).run()["P"]
            ?.targets?.getOrNull(0)
    }
    check(t0(TargetRule.CLOSEST, emptyMap()) == "N", "overkill divert sim: closest flies at the nearest")
    check(t0(TargetRule.CLOSEST, mapOf("P" to "N")) == "L", "overkill divert sim: diverted, closest skips the doomed enemy")
    check(t0(TargetRule.SAFE, mapOf("P" to "N")) == "L", "overkill divert sim: diverted, the safe rule skips it too")
}

private fun divDefense(id: String, owner: Int) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = ShieldKind.FRONT, shieldArc = 90f, shieldOffset = 0f, shieldOn = true, shieldActiveArc = 90f,
    unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 1000f, dissipation = 100f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
    modules = emptyList(), owner = owner, system = null,
)
