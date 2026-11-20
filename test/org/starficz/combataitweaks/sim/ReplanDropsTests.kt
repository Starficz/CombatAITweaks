package org.starficz.combataitweaks.sim

// Unit tests for the forecast's later re-plans (plan/ReplanDrops.kt, Tuning.replanDrops; the user's design,
// 2026-11-20): the pure vent and bleed decisions on a forecast window, and the sim's CAT ship acting on them.

import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.CatShield
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.ReplanDrops
import org.starficz.combataitweaks.sim.model.*

private fun rpDefense(id: String, owner: Int, flux: Float = 0f) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = ShieldKind.OMNI, shieldArc = 360f, shieldOffset = 0f, shieldOn = true, shieldActiveArc = 360f,
    unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = flux, maxFlux = 1000f, dissipation = 100f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
    modules = emptyList(), owner = owner, system = null,
)

/** CAT frigate P (30 % hard flux, gun reach 500) and an unarmed enemy frigate E [dist] away. */
private fun rpSnap(dist: Float = 3000f): Snapshot {
    val p = ship("P", owner = 0, x = 0f, reach = 500f)
    val e = ship("E", owner = 1, x = dist, facing = 180f, maxSpeed = 0f)
    val inputs = DamageInputs(emptyList(), emptyList(), emptyList(), mapOf("P" to rpDefense("P", 0, 300f), "E" to rpDefense("E", 1)))
    return Snapshot(0f, listOf(p, e), SimParams(200), emptyMap(), emptyMap(), inputs, setOf("P"))
}

/** A cumulative per-step raw forecast (as Result.rawAll) with [perStep] raw landing every step. */
private fun steady(perStep: Float) = FloatArray(200) { perStep * (it + 1) }

internal fun replanDropsTests() {
    pureVentTests()
    pureBleedTests()
    simReplanTests()
}

/** The vent decision on a forecast window (a later plan's vent test, Search.ventTest's candidate test). */
private fun pureVentTests() {
    check(ReplanDrops.every() == Math.round(Tuning.replanEvery / DT).coerceAtLeast(1), "replan: every = the knob in steps")
    check(!ReplanDrops.isReplan(0, 2) && ReplanDrops.isReplan(2, 2) && !ReplanDrops.isReplan(3, 2) && ReplanDrops.isReplan(4, 2),
        "replan: re-plan points every n steps after t = 0 (t = 0 is the plan itself)")
    // the forecast window: the same steps Judge.ventGap counts
    val raw = FloatArray(200); var sum = 0f
    for (i in raw.indices) { if (i in 60..69) sum += 20f; raw[i] = sum }
    val fc = CatShield.Forecast(raw, 0f)
    check(fc.rawIn(1f, 1f) == Judge.windowRaw(raw, 20, 1f), "replan: the forecast window is ventGap's") { "${fc.rawIn(1f, 1f)}" }
    check(fc.rawIn(0f, 1f) == 0f && fc.rawIn(2.5f, 1f) == 200f, "replan: quiet before the burst, the burst in its window")
    check(fc.rawIn(2.2f, 0.5f) == 0f && CatShield.Forecast(raw, 0.5f).rawIn(2.2f, 0.5f) == 120f,
        "replan: an earlier run's forecast moved by its offset") { "${CatShield.Forecast(raw, 0.5f).rawIn(2.2f, 0.5f)}" }
    check(fc.rawIn(10.5f, 1f) == null, "replan: no forecast past the earlier run's end")
    val out = { false }; val inR = { true }
    // a quiet window: vent; a busy one (the burst): no vent
    check(ReplanDrops.vent(300f, 1000f, true, true, 0.6f, fc.rawIn(0f, 1.1f), out), "replan vent: a quiet forecast window vents")
    check(!ReplanDrops.vent(300f, 1000f, true, true, 0.6f, fc.rawIn(2.5f, 1.1f), out), "replan vent: a busy one doesn't")
    check(ReplanDrops.vent(300f, 1000f, true, true, 0.6f, Tuning.quietRaw, out) &&
        !ReplanDrops.vent(300f, 1000f, true, true, 0.6f, Tuning.quietRaw + 1f, out), "replan vent: stray hits up to quietRaw")
    // the vent test's gates: flux worth venting, free, a vent rate, a forecast, a short vent not in range
    check(!ReplanDrops.vent(Tuning.noFlux * 1000f - 1f, 1000f, true, true, 0.1f, 0f, out), "replan vent: not under noFlux")
    check(!ReplanDrops.vent(300f, 1000f, false, true, 0.6f, 0f, out), "replan vent: not while venting or overloaded")
    check(!ReplanDrops.vent(300f, 1000f, true, false, 0.6f, 0f, out), "replan vent: not without a vent rate")
    check(!ReplanDrops.vent(300f, 1000f, true, true, 0.6f, null, out), "replan vent: not without a forecast")
    check(!ReplanDrops.vent(300f, 1000f, true, true, Tuning.minVentInRange, 0f, inR) &&
        ReplanDrops.vent(300f, 1000f, true, true, Tuning.minVentInRange + 0.1f, 0f, inR),
        "replan vent: in range only a vent longer than minVentInRange")
    var asked = false
    ReplanDrops.vent(300f, 1000f, true, true, Tuning.minVentInRange + 1f, 0f) { asked = true; true }
    check(!asked, "replan vent: the range is asked only for a short vent")
}

/** The bleed renewal: hard flux to bleed, free, a shield, and the forecast no busier than over the branch's own drop. */
private fun pureBleedTests() {
    val gate = Tuning.bleedBranchFlux * 1000f
    check(ReplanDrops.bleed(1.5f, gate, 1000f, true, true, 0f, 0f), "replan bleed: renewed with hard flux and a quiet window")
    check(ReplanDrops.bleed(1.5f, gate, 1000f, true, true, 400f, 400f),
        "replan bleed: renewed under fire as heavy as the drop the search chose")
    check(!ReplanDrops.bleed(1.5f, gate, 1000f, true, true, 401f, 400f), "replan bleed: not into heavier fire")
    check(ReplanDrops.bleed(1.5f, gate, 1000f, true, true, Tuning.quietRaw, 0f) &&
        !ReplanDrops.bleed(1.5f, gate, 1000f, true, true, Tuning.quietRaw + 1f, 0f), "replan bleed: a quiet window always")
    check(!ReplanDrops.bleed(1.5f, gate - 1f, 1000f, true, true, 0f, 0f), "replan bleed: not once the hard flux is under the branch's gate")
    check(!ReplanDrops.bleed(0f, gate, 1000f, true, true, 0f, 0f), "replan bleed: not off a bleed branch")
    check(!ReplanDrops.bleed(1.5f, gate, 1000f, false, true, 0f, 0f) && !ReplanDrops.bleed(1.5f, gate, 1000f, true, false, 0f, 0f) &&
        !ReplanDrops.bleed(1.5f, gate, 1000f, true, true, null, 0f), "replan bleed: not venting, shieldless or without a forecast")
    val raw = FloatArray(200) { 2f * (it + 1) }
    check(CatShield.Forecast(raw, 0.7f).rawFromStart(1f) == Judge.windowRaw(raw, 0, 1f), "replan bleed: the accepted drop is the forecast's own start")
}

/** The sim's CAT ship acting on them (VanillaSim.catReplan). */
private fun simReplanTests() {
    fun run(policy: CatPolicy, dist: Float = 3000f) = VanillaSim(rpSnap(dist), VanillaSimParams(), catPolicy = policy).run()["P"]!!
    val quiet = mapOf("P" to CatShield.Forecast(steady(0f), 0f))
    val busy = mapOf("P" to CatShield.Forecast(steady(10f), 0f))
    // a quiet hold forecast: it vents at the first re-plan point; a busy one, or the switch off: it doesn't
    val v = run(CatPolicy(replan = true, holdForecast = quiet))
    check(v.vents.size == 1 && v.vents[0] <= Tuning.replanEvery + 0.01f, "replan sim: vents at the first re-plan point on a quiet forecast") {
        "${v.vents}" }
    check(run(CatPolicy(replan = true, holdForecast = busy)).vents.isEmpty(), "replan sim: no vent on a busy forecast")
    check(run(CatPolicy(replan = false, holdForecast = quiet)).vents.isEmpty(), "replan sim: no re-plan vents with it off")
    check(run(CatPolicy(replan = true)).vents.isEmpty(), "replan sim: no re-plan vents without a hold forecast")
    // in range of the enemy a 0.6 s vent isn't taken (the user's 2 s guard)
    check(run(CatPolicy(replan = true, holdForecast = quiet), dist = 400f).vents.isEmpty(), "replan sim: no short vent in range")
    // a 1.5 s bleed with a little fire forecast (the rule wants the shield up; under quietRaw over the drop): renewed while
    // the hard flux lasts (300 draining at 100/s to the gate), then the rule raises it; off: up after 1.5 s
    val trickle = mapOf("P" to CatShield.Forecast(steady(1f), 0f))
    fun bleedRun(on: Boolean, fc: Map<String, CatShield.Forecast>) =
        run(CatPolicy(bleed = mapOf("P" to 1.5f), incoming = fc, replan = on)).outcome!!
    val renewed = bleedRun(true, trickle)
    val single = bleedRun(false, trickle)
    fun up(o: org.starficz.combataitweaks.sim.damage.DefenseOutcome, t: Float) = o.shieldUp[(t / DT).toInt()]
    check(!up(single, 1f) && up(single, 2f), "replan sim: setup, one bleed from t = 0 and the rule raises it after")
    check(!up(renewed, 2f) && !up(renewed, 3f), "replan sim: the bleed is renewed while its hard flux lasts")
    check(up(renewed, 6f), "replan sim: and ends once the hard flux is under the branch's gate")
    check(renewed.hardFlux[(3.5f / DT).toInt()] < single.hardFlux[(3.5f / DT).toInt()] - 50f, "replan sim: draining more hard flux") {
        "${renewed.hardFlux[70]} vs ${single.hardFlux[70]}" }
    // the same steady fire as over its own drop: renewed; fire heavier than over its own drop: not
    check(!up(bleedRun(true, busy), 2f), "replan sim: renewed under fire as heavy as over its own drop")
    val rising = FloatArray(200); var sum = 0f
    for (i in rising.indices) { sum += if (i < 40) 1f else 10f; rising[i] = sum }
    check(up(bleedRun(true, mapOf("P" to CatShield.Forecast(rising, 0f))), 2f), "replan sim: no renewal into heavier fire")
}
