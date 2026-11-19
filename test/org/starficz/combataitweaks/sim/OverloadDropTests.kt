package org.starficz.combataitweaks.sim

// Unit tests for the 2026-11-19 overload changes (docs/v3-design.md §14 "Overloads in the net score, the drop rule
// shared, the final unsaveable check"): sim/v3/Judge.kt (overloadCost in ownCost), sim/v3/DropRule.kt (the frame AI's
// drop rule, its latch and the sim's forecast), sim/v3/Search.kt (verify's final unsaveable check).

import org.starficz.combataitweaks.sim.v3.Branch
import org.starficz.combataitweaks.sim.v3.DropRule
import org.starficz.combataitweaks.sim.v3.Judge
import org.starficz.combataitweaks.sim.v3.Search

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
    dropRuleTests()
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
}

private fun dropRuleTests() {
    // a frigate (limit 1 s, ord 2) at 0.8 flux (all hard), 1,000 max, 1,000 hull, armor gone (0)
    fun wants(flux: Float = 800f, past: Float = 400f, next: Float = 400f, ahead: Float = 1200f, armor: Float = 1f,
              hull: Float = 1000f, front: Boolean = false) =
        DropRule.wants(flux, flux, 1000f, past, next, ahead, armor, hull, 2, front, 1f)
    check(wants(), "drop rule: 200 free flux at 400/s (0.5 s of tanking) drops on a frigate")
    check(!wants(flux = 150f), "drop rule: no drop under 0.2 flux")
    check(!wants(ahead = 150f), "drop rule: no drop unless the next 3 s's forecast really overloads the shield")
    check(!wants(past = 0f, next = 0f), "drop rule: no drop with no incoming")
    check(!wants(past = 100f, next = 100f), "drop rule: 2 s of tanking is over the frigate's 1 s limit")
    check(!wants(armor = 0f, hull = 200f), "drop rule: kept up on low hull with the armor gone")
    // the latch: a drop holds 0.5 s at least, then no new one for 3 s
    val l = DropRule.Latch()
    check(l.down(0f) { true }, "drop latch: a drop takes the shield down")
    check(l.down(0.3f) { false }, "drop latch: and holds it down 0.5 s")
    check(!l.down(0.6f) { false }, "drop latch: then up when the rule no longer holds")
    var ran = false
    check(!l.down(2f) { ran = true; true } && !ran, "drop latch: no new drop (nor test) within the 3 s re-arm")
    check(l.down(3.6f) { true }, "drop latch: re-armed after 3 s")
    val c = DropRule.Latch()
    c.down(0f) { true }; c.down(0.4f) { true }
    check(c.down(0.8f) { false }, "drop latch: a drop goes on while the rule holds (each pass re-arms it)")
    // the sim's forecast: raw 100/s cumulative, from a run 1 s older
    val f = DropRule.Forecast(FloatArray(200) { 100f * (it + 1) * DT }, 1f)
    near(f.sum(0f, 3f)!!, 300f, 1f, "drop forecast: 3 s of the earlier run's raw, moved over by its age")
    near(f.sum(7.5f, 3f)!!, 300f, 1f, "drop forecast: scaled up from the part the earlier run still covers")
    check(f.sum(8.5f, 3f) == null, "drop forecast: none when under 1 s is covered")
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
    val was = Tuning.v3FinalUCheck
    try {
        Tuning.set("v3FinalUCheck", 1f)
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
        // switched off: the mark stands
        Tuning.set("v3FinalUCheck", 0f)
        val off = Search()
        off.run(snap, 4)
        off.bracket("P", Branch.HOLD)!!.update(0f, 0.5f)
        off.verify(snap, 5)
        check(off.unsaveable("P") && off.finalChecked == 0, "final check: off, the mark stands")
        Tuning.set("v3FinalUCheck", 1f)
        // in trouble on the plan too: overloaded at the snapshot, every sim (the plan's) has it in trouble now
        val ovl = quietSnap(flux = 1000f, overload = 3f)
        val k = Search()
        k.run(ovl, 4)
        k.bracket("P", Branch.HOLD)!!.update(0f, 0f)
        check(k.unsaveable("P"), "final check: setup, an overloaded ship is unsaveable")
        k.verify(ovl, 5)
        check(k.unsaveable("P") && k.finalChecked == 1 && k.finalCleared == 0,
            "final check: kept when the published plan's sim has it in trouble") { "checked ${k.finalChecked} cleared ${k.finalCleared}" }
    } finally {
        Tuning.set("v3FinalUCheck", was)
    }
}
