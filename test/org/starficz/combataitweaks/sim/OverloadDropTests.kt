package org.starficz.combataitweaks.sim

// Unit tests for the 2026-11-19 overload changes (docs/v3-design.md §14 "Overloads in the net score, the final
// unsaveable check"): plan/Judge.kt (overloadCost in ownCost), plan/Search.kt (verify's final unsaveable check). The
// drop rule's tests went with the drop branch (2026-11-20; the bleed branches' tests: CatShieldTests.kt).

import org.starficz.combataitweaks.plan.Branch
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.Search
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*

private fun ovlDefense(id: String, owner: Int, hull: Float = 1000f, flux: Float = 0f, overload: Float = 0f) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = ShieldKind.FRONT, shieldArc = 90f, shieldOffset = 0f, shieldOn = true, shieldActiveArc = 90f,
    unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = flux, maxFlux = 1000f, dissipation = 100f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = overload, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hull, maxHull = 1000f,
    modules = emptyList(), owner = owner, system = null,
)

/**
 * A 10 s result for [id]: [rawRate] raw a second landing on it all along, overloading at [ovl] for [dur] s (-1: never),
 * losing [hull] by the end; [rawBy] landed on it by shooter.
 */
private fun ovlResult(id: String, owner: Int, ovl: Float = -1f, dur: Float = 0f, rawRate: Float = 0f, hull: Float = 0f,
                      armor: Float = 0f, rawBy: Map<String, Float> = emptyMap()): VanillaSim.Result {
    val steps = 200
    val o = DefenseOutcome(steps)
    for (i in 0 until steps) { o.armorLost[i] = armor * (i + 1) / steps; o.hullLost[i] = hull * (i + 1) / steps }
    o.overloadStart = ovl; o.overloadDuration = dur
    val raw = FloatArray(steps) { rawRate * (it + 1) * DT }
    return VanillaSim.Result(owner, Timeline(steps), o, 1000f, emptyList(), rawBy = rawBy, defense = ovlDefense(id, owner),
        rawAll = raw, dealtAll = FloatArray(steps))
}

internal fun overloadDropTests() {
    overloadCostTests()
    finalCheckTests()
}

private fun overloadCostTests() {
    fun cost(r: VanillaSim.Result, fire: Float = 0f) = Judge.overloadCost("P", mapOf("P" to r), armorCost = 1f, hullCost = 4f,
        hullRamp = 0f, exposure = 0.12f, hullShare = 0.6f, fire = fire)
    near(cost(ovlResult("P", 0, rawRate = 500f)), 0f, 1e-3f, "overload cost: none without an overload")
    near(cost(ovlResult("P", 0, ovl = 2f, dur = 6f, rawRate = 500f)), 0f, 1e-3f, "overload cost: none when the overload ends inside the horizon")
    // overloads at 8 s for 7 s: 5 s past the 10 s horizon; 500 raw/s before it -> 5 x 0.12 x 500 = 300 lost, 180 hull
    // (x 4) + 120 armor (x 1)
    val tail = ovlResult("P", 0, ovl = 8f, dur = 7f, rawRate = 500f)
    near(Judge.overloadTail("P", mapOf("P" to tail)), 5f, 1e-3f, "overload cost: the tail is the overload past the horizon")
    near(cost(tail), 180f * 4f + 120f, 0.5f, "overload cost: tail x exposure x incoming before, hull and armor priced")
    check(cost(ovlResult("P", 0, ovl = 8f, dur = 12f, rawRate = 500f)) > cost(tail), "overload cost: a longer tail costs more")
    // lost fire: P dealt 400 (E lost 400 armor + hull, all P's raw) over 8 s not overloaded -> 50/s x 5 s = 250
    val e = ovlResult("E", 1, hull = 300f, armor = 100f, rawBy = mapOf("P" to 1000f))
    val fire = Judge.overloadCost("P", mapOf("P" to tail, "E" to e), 1f, 4f, 0f, 0.12f, 0.6f, 1f) -
        Judge.overloadCost("P", mapOf("P" to tail, "E" to e), 1f, 4f, 0f, 0.12f, 0.6f, 0f)
    near(fire, 250f, 0.5f, "overload cost: the lost fire is its dealt rate over the tail")
    // in the net score: ownCost carries it (switch on), and not when off; a dead ship pays its death cost only
    val r = mapOf("P" to tail)
    val on = Judge.ownCost("P", r, 1f, 4f, 0f, 3f, overload = true)
    val off = Judge.ownCost("P", r, 1f, 4f, 0f, 3f, overload = false)
    near(on - off, Judge.overloadCost("P", r, 1f, 4f, 0f), 0.5f, "overload cost: ownCost adds the tail's cost (switch on)")
    check(on > off, "overload cost: holding into an overload now costs more than not overloading") { "$on vs $off" }
    val dead = mapOf("P" to ovlResult("P", 0, ovl = 8f, dur = 7f, rawRate = 500f, hull = 1000f))
    near(Judge.ownCost("P", dead, 1f, 4f, 0f, 3f, overload = true), Judge.ownCost("P", dead, 1f, 4f, 0f, 3f, overload = false),
        1e-2f, "overload cost: a ship dead within the horizon pays no tail")
    // the hull part can't exceed the hull left at the horizon's end
    val low = ovlResult("P", 0, ovl = 8f, dur = 15f, rawRate = 5000f, hull = 950f)
    check(cost(low) <= 4f * 50f + 0.4f * 13f * 0.12f * 5000f + 1f, "overload cost: hull capped at what's left") { "${cost(low)}" }

    // early spike overload whose tail sees 0 DPS at the horizon pays 0 tail cost (Seed 2 Gryphon t=168 HOLD vs VENT)
    val spikeSteps = 200
    val spikeO = DefenseOutcome(spikeSteps).apply { overloadStart = 0.5f; overloadDuration = 15f }
    val spikeRaw = FloatArray(spikeSteps) { if (it < 10) 250f * (it + 1) else 2500f }
    val safeTail = VanillaSim.Result(0, Timeline(spikeSteps), spikeO, 1000f, emptyList(),
        defense = ovlDefense("P", 0), rawAll = spikeRaw, dealtAll = FloatArray(spikeSteps))
    near(cost(safeTail), 0f, 1e-3f, "overload cost: early spike with 0 DPS entering the tail pays 0 exposure")
}

/** A lone CAT frigate P (flux [flux], overloaded for [overload] s) 3,000 from an unarmed enemy frigate E. */
private fun quietSnap(flux: Float = 0f, overload: Float = 0f): Snapshot {
    val p = ship("P", owner = 0, x = 0f)
    val e = ship("E", owner = 1, x = 3000f, facing = 180f)
    val inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
        mapOf("P" to ovlDefense("P", 0, flux = flux, overload = overload), "E" to ovlDefense("E", 1)))
    return Snapshot(0f, listOf(p, e), SimParams(200), emptyMap(), emptyMap(), inputs, setOf("P"))
}

private fun finalCheckTests() {
    run {
        // a clean plan: P marked unsaveable by a (counterfactual) search sim, but the plan's own sim finds it safe
        val snap = quietSnap()
        val s = Search()
        s.run(snap, 4)
        s.bracket("P", s.chosenOf("P"))!!.update(0f, 0.5f)
        check(s.unsaveable("P"), "final check: setup, P marked unsaveable")
        s.verify(snap, 5)
        check(!s.unsaveable("P") && s.finalCleared == 1, "final check: cleared when the published plan's sim shows no trouble") {
            "unsaveable ${s.unsaveable("P")} cleared ${s.finalCleared}" }
        check((s.published()["P"] ?: -1f) < 0.25f, "final check: a cleared ship keeps its validated retreat now") { "${s.published()["P"]}" }
        // in trouble on the plan too: overloaded at the snapshot, every sim (the plan's) has it in trouble now
        val ovl = quietSnap(flux = 1000f, overload = 3f)
        val k = Search()
        k.run(ovl, 4)
        k.bracket("P", Branch.HOLD)!!.update(0f, 0f)
        check(k.unsaveable("P"), "final check: setup, an overloaded ship is unsaveable")
        k.verify(ovl, 5)
        check(k.unsaveable("P") && k.finalChecked == 1 && k.finalCleared == 0,
            "final check: kept when the published plan's sim has it in trouble") { "checked ${k.finalChecked} cleared ${k.finalCleared}" }
    }
}
