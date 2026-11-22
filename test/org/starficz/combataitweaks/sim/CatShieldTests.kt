package org.starficz.combataitweaks.sim

// Unit tests for the 2026-11-20 changes (the user's decisions 1-4): plan/CatShield.kt (CAT's shield rule, shared by the
// frame AI and the sim), the sim's CAT shield and bleed (VanillaSim.catShield), the bleed branches in the search,
// CAT's pursuit flag (Steer.pursuing, VanillaSim.catPursuing) and the switch margin's A/B knob (keepsHold).

import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.Branch
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.CatShield
import org.starficz.combataitweaks.plan.Search
import org.starficz.combataitweaks.plan.Steer
import org.starficz.combataitweaks.plan.keepsHold
import org.starficz.combataitweaks.plan.netMargin
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.catPursuing

private fun shieldDefense(id: String, owner: Int, flux: Float = 0f, shield: ShieldKind = ShieldKind.OMNI,
                          ventRate: Float = 500f) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = shield, shieldArc = 360f, shieldOffset = 0f, shieldOn = true, shieldActiveArc = 360f,
    unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = flux, maxFlux = 1000f, dissipation = 100f, hardFluxDissipationFraction = 0f,
    ventRate = ventRate, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
    modules = emptyList(), owner = owner, system = null,
)

/** CAT frigate P (30 % hard flux, shield up) and an unarmed enemy frigate E [dist] away; [shots] in flight. */
private fun shieldSnap(dist: Float = 3000f, shots: List<InFlightShot> = emptyList(), gunReach: Float = 500f,
                       flux: Float = 300f, ventRate: Float = 500f, cat: Boolean = true): Snapshot {
    val p = ship("P", owner = 0, x = 0f, reach = gunReach)
    val e = ship("E", owner = 1, x = dist, facing = 180f, maxSpeed = 0f)
    val inputs = DamageInputs(emptyList(), shots, emptyList(),
        mapOf("P" to shieldDefense("P", 0, flux, ventRate = ventRate), "E" to shieldDefense("E", 1)))
    return Snapshot(0f, listOf(p, e), SimParams(200), emptyMap(), emptyMap(), inputs, if (cat) setOf("P") else emptySet())
}

/** P's shield up at [t] s and its hard flux there, in a run of [snap] under [policy]. */
private class ShieldRun(snap: Snapshot, policy: CatPolicy) {
    val r = VanillaSim(snap, VanillaSimParams(), catPolicy = policy).run()["P"]!!
    fun up(t: Float): Boolean = r.outcome!!.shieldUp[(t / DT).toInt()]
    fun hard(t: Float): Float = r.outcome!!.hardFlux[(t / DT).toInt()]
}

internal fun catShieldTests() {
    sharedRuleTests()
    simShieldTests()
    bleedSearchTests()
    pursuitTests()
    switchMarginTests()
    cantVentTests()
    mapEdgeTests()
}

/**
 * The map's edges in the sim's CAT steering: the same [Steer.velocity] the frame AI calls, on the same map size
 * (FrameView: engine.mapWidth / 2; the sim: [Snapshot.mapHalfW]) and hull weight ([Steer.edgePit]). A CAT destroyer
 * retreating from an enemy between it and the map's centre: without the map it flees straight into the corner; with
 * it, it keeps out of the corner-cheese pit.
 */
private fun mapEdgeTests() {
    fun endCorner(half: Float): Float {
        val p = ship("P", owner = 0, x = 3000f, y = 3000f, hull = HullClass.DESTROYER, maxSpeed = 150f)
        val e = ship("E", owner = 1, x = 1800f, y = 1800f, facing = 45f, maxSpeed = 0f)
        val inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            mapOf("P" to shieldDefense("P", 0), "E" to shieldDefense("E", 1)))
        val snap = Snapshot(0f, listOf(p, e), SimParams(200), emptyMap(), emptyMap(), inputs, setOf("P"),
            mapHalfW = half, mapHalfH = half)
        val tl = VanillaSim(snap, VanillaSimParams(), catPolicy = CatPolicy(retreatAt = mapOf("P" to 0f))).run()["P"]!!.timeline
        val k = tl.steps - 1
        // the distances to the two nearest edges, summed (the corner-cheese test, CombatEngine.isInCorner)
        return (4000f - kotlin.math.abs(tl.x[k])) + (4000f - kotlin.math.abs(tl.y[k]))
    }
    try {
        Tuning.set("retreatFlank", 0f)
        val free = endCorner(0f)
        val edged = endCorner(4000f)
        check(free <= 2000f + 1f, "map edge: setup, without the map nothing takes it out of the corner") { "$free" }
        check(edged > free + 500f && edged >= 2f * 1750f - Tuning.edgeMargin, "map edge: with it the sim's CAT ship keeps out of the corner pit") {
            "$edged vs $free" }
    } finally {
        Tuning.reset()
    }
    val edgedFlank = endCorner(4000f)
    check(edgedFlank >= 2f * 1750f - Tuning.edgeMargin, "map edge: with retreatFlank on, the sim's CAT ship still keeps out of the corner pit") {
        "$edgedFlank" }
}

/** Ships without a vent rate (Safety Overrides) never vent: no vent branch, no sim vent, the engine's no-op. */
private fun cantVentTests() {
    check(!shieldDefense("P", 0, ventRate = 0f).canVent && shieldDefense("P", 0).canVent, "can't vent: no vent rate")
    // 80 % flux: a ship that can vent gets the vent branch, one that can't doesn't (the bleeds stay)
    val ok = Search(useMargin = false); ok.run(shieldSnap(flux = 800f), 8)
    check(ok.bracket("P", Branch.VENT) != null, "can't vent: setup, a ship that can vent has the vent branch")
    val so = Search(useMargin = false); so.run(shieldSnap(flux = 800f, ventRate = 0f), 8)
    check(so.bracket("P", Branch.VENT) == null && so.bracket("P", Branch.BLEED_LONG) != null,
        "can't vent: no vent branch without a vent rate (the bleeds stay)")
    // a CAT ship told to vent at t = 0 doesn't; one that can, does
    val venter = VanillaSim(shieldSnap(flux = 800f), VanillaSimParams(), catPolicy = CatPolicy(ventAt = mapOf("P" to 0f))).run()["P"]!!
    val stuck = VanillaSim(shieldSnap(flux = 800f, ventRate = 0f), VanillaSimParams(),
        catPolicy = CatPolicy(ventAt = mapOf("P" to 0f))).run()["P"]!!
    check(venter.vents.isNotEmpty() && stuck.vents.isEmpty(), "can't vent: the sim never vents it (CAT ship)") {
        "${venter.vents} / ${stuck.vents}" }
    // vanilla's vent module asks the stepper to vent (st.vent(), VentShields.kt): the engine's no-op without a vent rate
    fun stepperVents(ventRate: Float): Boolean {
        val st = org.starficz.combataitweaks.sim.damage.DefenseResolver(shieldDefense("P", 0, 800f, ventRate = ventRate),
            DamageRules(), Timeline(20), FloatArray(20) { Float.NaN }, emptyMap())
            .Stepper(org.starficz.combataitweaks.sim.damage.ShieldPlan.NORMAL)
        st.vent()
        return st.venting
    }
    check(stepperVents(500f) && !stepperVents(0f), "can't vent: nor when vanilla's vent module asks (the stepper's vent)")
}

/** The rule's pieces both the frame AI and the sim call (FrameAI.shields / threatened / predictedFire). */
private fun sharedRuleTests() {
    check(near(CatShield.window(0.5f), 0.5f + Tuning.shieldMargin), "cat shield: the window is the raise time + the margin")
    check(CatShield.bleeding(0f, 1.5f) && CatShield.bleeding(1.49f, 1.5f), "cat shield: a 1.5 s bleed holds it down from the plan's start")
    check(!CatShield.bleeding(1.5f, 1.5f) && !CatShield.bleeding(0.2f, 0f), "cat shield: and not after it, nor without one")
    check(CatShield.held(true, 0.2f) && !CatShield.held(true, Tuning.minShieldUp + 0.01f) && !CatShield.held(false, 0f),
        "cat shield: a raised shield stays up minShieldUp")
    // a missile 400 off at 600 su/s within 0.8 s (reach 480 + 80): near; 700 off: not
    check(CatShield.missileNear(400f, 0f, 600f, 0.8f, 80f) && !CatShield.missileNear(700f, 0f, 600f, 0.8f, 80f),
        "cat shield: a missile that could reach it at its top speed")
    // a shot 500 off coming at 1,000 su/s straight at it within 0.8 s; going away; passing 200 wide
    check(CatShield.shotPasses(500f, 0f, -1000f, 0f, 0.8f, 80f), "cat shield: a shot on a path through it")
    check(!CatShield.shotPasses(500f, 0f, 1000f, 0f, 0.8f, 80f), "cat shield: not a shot going away")
    check(!CatShield.shotPasses(500f, 200f, -1000f, 0f, 0.8f, 80f), "cat shield: not a shot passing wide")
    check(!CatShield.shotPasses(1500f, 0f, -1000f, 0f, 0.8f, 80f), "cat shield: not a shot that arrives after the window")
    // the sim's forecast reads an earlier run's raw as the frame AI reads the orders' bins (Planner.publish's bins)
    val raw = FloatArray(200)
    var sum = 0f
    for (i in raw.indices) { if (i in 40..44 || i in 120..121) sum += 50f; raw[i] = sum }
    val per = (CatShield.INCOMING_BIN / DT).toInt()
    val bins = FloatArray(16) { k ->
        val end = minOf(raw.size - 1, (k + 1) * per - 1); val start = k * per - 1
        raw[end] - (if (start >= 0) raw[start] else 0f)
    }
    var agree = true
    for (a10 in 0 until 30) for (w in listOf(0.3f, 0.8f, 1.2f)) {
        val age = a10 * 0.1f
        val f = CatShield.Forecast(raw, 0.5f).fireIn(age - 0.5f, w)
        if (f != CatShield.binsAny(bins, age, w, CatShield.INCOMING_BIN)) agree = false
    }
    check(agree, "cat shield: the sim's forecast and the frame AI's orders bins agree")
    check(CatShield.Forecast(raw, 0f).fireIn(20f, 0.8f) == null, "cat shield: no forecast past the earlier run's end")
}

/** The sim's CAT shield (VanillaSim.catShield): the rule on the sim's state, and the bleed's timing. */
private fun simShieldTests() {
    val fire = FloatArray(200) { 100f * (it + 1) * DT }
    // hold, nothing reaching it, no forecast: the shield comes down and hard flux drains
    val quiet = ShieldRun(shieldSnap(), CatPolicy())
    check(!quiet.up(0.5f) && !quiet.up(5f), "cat shield sim: down with nothing reaching it")
    check(quiet.hard(3f) < 100f, "cat shield sim: hard flux drains with it down") { "${quiet.hard(3f)}" }
    // hold, the forecast has fire all along: up all along, hard flux kept
    val held = ShieldRun(shieldSnap(), CatPolicy(incoming = mapOf("P" to CatShield.Forecast(fire, 0f))))
    check((1 until 190).all { held.r.outcome!!.shieldUp[it] }, "cat shield sim: up while the forecast has fire on it")
    check(held.hard(5f) > 295f, "cat shield sim: hard flux kept with it up") { "${held.hard(5f)}" }
    // the forecast's fire from 5 s on: down, then raised before it lands
    val late = FloatArray(200) { if (it < 100) 0f else 100f * (it - 99) * DT }
    val l = ShieldRun(shieldSnap(), CatPolicy(incoming = mapOf("P" to CatShield.Forecast(late, 0f))))
    check(!l.up(2f) && l.up(5f) && l.up(8f), "cat shield sim: raised ahead of forecast fire, down before")
    // a shot already in flight, heading at it: up at once
    val shot = InFlightShot(400f, 0f, -1000f, 0f, 1, 10f, 10f, 0f, DamageKind.ENERGY, Delivery.PROJECTILE, false, 2f)
    val s = ShieldRun(shieldSnap(shots = listOf(shot)), CatPolicy())
    check(s.up(0.1f), "cat shield sim: up for a shot in flight on a path through it")
    check(!s.up(3f), "cat shield sim: down again once it has passed (after minShieldUp)")
    // bleed 1.5 s with fire forecast all along: down for 1.5 s from t = 0, then the rule raises it again
    val b = ShieldRun(shieldSnap(), CatPolicy(bleed = mapOf("P" to 1.5f), incoming = mapOf("P" to CatShield.Forecast(fire, 0f))))
    check((2 until 29).none { b.r.outcome!!.shieldUp[it] }, "cat shield sim: a 1.5 s bleed holds it down from t = 0")
    check((32 until 190).all { b.r.outcome!!.shieldUp[it] }, "cat shield sim: and the rule raises it after (fire forecast)")
    check(b.hard(1.45f) < 300f - 100f, "cat shield sim: the bleed drains hard flux") { "${b.hard(1.45f)}" }
    check(b.hard(5f) > b.hard(1.6f) - 10f, "cat shield sim: and holds what's left once back up") { "${b.hard(5f)}" }
    // bleed 3 s: down until 3 s
    val b3 = ShieldRun(shieldSnap(), CatPolicy(bleed = mapOf("P" to 3f), incoming = mapOf("P" to CatShield.Forecast(fire, 0f))))
    check(!b3.up(2.5f) && b3.up(3.2f), "cat shield sim: a 3 s bleed holds it down 3 s")
}

/** The bleed branches in the search: offered with hard flux to bleed, flown as the policy's bleed. */
private fun bleedSearchTests() {
    val s = Search(useMargin = false)
    s.run(shieldSnap(), 8)
    check(s.bracket("P", Branch.BLEED_SHORT) != null && s.bracket("P", Branch.BLEED_LONG) != null,
        "bleed search: a shielded ship with hard flux gets both bleed branches")
    check(near(Branch.BLEED_SHORT.bleed(), Tuning.bleedShort) && near(Branch.BLEED_LONG.bleed(), Tuning.bleedLong) &&
        Branch.HOLD.bleed() == 0f && Branch.VENT.bleed() == 0f, "bleed search: the branches' durations are the knobs")
    check(Branch.entries.map { it.code }.toSet() == setOf("h", "b", "B", "v"), "bleed search: trace codes h b B v")
    // no hard flux: no bleed branches (nothing to bleed)
    val cold = shieldSnap().let { sn ->
        Snapshot(0f, sn.ships, SimParams(200), emptyMap(), emptyMap(), DamageInputs(emptyList(), emptyList(), emptyList(),
            mapOf("P" to shieldDefense("P", 0, 0f), "E" to shieldDefense("E", 1))), setOf("P"))
    }
    val c = Search(useMargin = false)
    c.run(cold, 8)
    check(c.bracket("P", Branch.BLEED_SHORT) == null, "bleed search: no bleed branches without hard flux")
}

/** CAT's PURSUING flag: advancing on a target beyond its gun reach + both radii. */
private fun pursuitTests() {
    check(Steer.pursuing(true, 700f, 550f, 50f), "pursuit: advancing, target beyond reach + radii")
    check(!Steer.pursuing(true, 590f, 550f, 50f), "pursuit: not within reach + radii")
    check(!Steer.pursuing(false, 2000f, 550f, 50f), "pursuit: not while retreating")
    // the sim's CAT ship: its steering's mode and its gun reach (500) + radii (100)
    val adv = VanillaSim(shieldSnap(3000f), VanillaSimParams())
    adv.run()
    val p = adv.agents.first { it.id == "P" }; val e = adv.agents.first { it.id == "E" }
    check(adv.dist(p, e) > 600f && adv.catPursuing(p, e, 9.9f), "pursuit sim: advancing on a far target pursues") { "${adv.dist(p, e)}" }
    val ret = VanillaSim(shieldSnap(3000f), VanillaSimParams(), catPolicy = CatPolicy(retreatAt = mapOf("P" to 0f)))
    ret.run()
    check(!ret.catPursuing(ret.agents.first { it.id == "P" }, ret.agents.first { it.id == "E" }, 9.9f),
        "pursuit sim: retreating doesn't")
    val close = VanillaSim(shieldSnap(450f), VanillaSimParams())
    close.run()
    val pc = close.agents.first { it.id == "P" }; val ec = close.agents.first { it.id == "E" }
    check(close.dist(pc, ec) <= 600f && !close.catPursuing(pc, ec, 9.9f), "pursuit sim: a target in gun reach isn't pursued") {
        "${close.dist(pc, ec)}" }
}

/** switchMarginOnce: the margin at the ship's pick (0, today's) or only in verification's cluster sim (1). */
private fun switchMarginTests() {
    val margin = netMargin(1000f)
    try {
        Tuning.set("switchMarginOnce", 0f)
        check(keepsHold(1000f + margin * 0.5f, 1000f, 1000f), "switch margin: today's, a gain under the margin keeps hold")
        check(!keepsHold(1000f + margin * 1.5f, 1000f, 1000f), "switch margin: today's, a gain over it doesn't")
        Tuning.set("switchMarginOnce", 1f)
        check(!keepsHold(1000f + margin * 0.5f, 1000f, 1000f), "switch margin once: any gain makes it the best branch")
        check(keepsHold(999f, 1000f, 1000f), "switch margin once: a loss still keeps hold")
    } finally {
        Tuning.reset()
    }
}

private fun near(a: Float, b: Float) = kotlin.math.abs(a - b) < 1e-4f
