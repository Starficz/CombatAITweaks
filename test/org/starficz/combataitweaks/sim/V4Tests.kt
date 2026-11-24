package org.starficz.combataitweaks.sim

// v4's tactical layer (plan2, docs/v4-design.md §6): the paired acceptance rule and the risk score, intents flown in
// the sim (pinned target, contingency back-off), and the coordinate-ascent search on a small fight.

import kotlin.math.hypot
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan2.FluxUse
import org.starficz.combataitweaks.plan2.Intent
import org.starficz.combataitweaks.plan2.Options
import org.starficz.combataitweaks.plan2.Part
import org.starficz.combataitweaks.plan2.Score
import org.starficz.combataitweaks.plan2.Stance
import org.starficz.combataitweaks.plan2.Tactical
import org.starficz.combataitweaks.plan2.Verdict
import org.starficz.combataitweaks.sim.model.*

private fun v4Defense(id: String, owner: Int, shieldOn: Boolean, hull: Float, maxFlux: Float) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = if (shieldOn) ShieldKind.OMNI else ShieldKind.NONE, shieldArc = 360f, shieldOffset = 0f, shieldOn = shieldOn,
    shieldActiveArc = if (shieldOn) 360f else 0f, unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f,
    shieldDamageTakenMult = 1f, shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = maxFlux, dissipation = 0f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hull, maxHull = hull,
    modules = emptyList(), owner = owner, system = null,
)

private fun v4Gun(damage: Float, flux: Float) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 360f, angle = 0f, range = 700f,
    mode = FireMode.PROJECTILE, damage = damage, emp = 0f, kind = DamageKind.ENERGY, softFlux = true,
    chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f, fluxCost = flux,
    phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = -1, maxAmmo = 0,
    ammoPerSecond = 0f, reloadSize = 0f, speed = 1_000_000f, spread = 0f, conservative = false, noAim = false,
    missile = null, sustainedDps = damage, lessVsShields = false,
)

/**
 * Shieldless CAT frigate P (100 a shot) between a parked gunship E1 east (300 a shot, deadly to P's 1,000 hull) just
 * past its reach and a parked, unarmed, shieldless E2 west (1,000 hull): pressing its nearest (E1) costs P its hull.
 */
private fun v4Snap(e1Damage: Float = 300f): Snapshot {
    val ships = listOf(ship("P", 0, x = 0f, y = 0f, facing = 0f, gunReach = 700f),
        ship("E1", 1, x = 820f, y = 0f, facing = 180f, maxSpeed = 0f),
        ship("E2", 1, x = -900f, y = 0f, facing = 0f, maxSpeed = 0f))
    val defs = mapOf("P" to v4Defense("P", 0, false, 1000f, 100000f),
        "E1" to v4Defense("E1", 1, false, 100000f, 100000f), "E2" to v4Defense("E2", 1, false, 1000f, 3000f))
    val shooters = listOf(
        SimShooter("P", 0, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, listOf(v4Gun(100f, 10f))),
        SimShooter("E1", 1, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, listOf(v4Gun(e1Damage, 0f))))
    return Snapshot(0f, ships, SimParams(200), emptyMap(), emptyMap(), DamageInputs(shooters, emptyList(), emptyList(), defs), setOf("P"))
}

internal fun v4Tests() {
    try {
        Tuning.reset()
        v4ScoreTests()
        v4SimTests()
        v4SearchTests()
        v4RolloutTests()
        v4TerminalAdaptTests()
    } finally {
        Tuning.reset()
    }
}

private fun v4ScoreTests() {
    val d = doubleArrayOf(100.0, 200.0, 0.0)
    check(Score.score(d, 0f) == 100.0 && Score.score(d, 0.5f) == 50.0 && Score.score(d, 1f) == 0.0,
        "v4 score: mean - lambda x (mean - worst)")
    val inc = doubleArrayOf(0.0, 0.0, 0.0)
    check(Score.accept(inc, doubleArrayOf(300.0, 310.0, 290.0)) == Verdict.ACCEPT, "v4 accept: a clear gain in every draw")
    check(Score.accept(inc, doubleArrayOf(300.0, 310.0, -5.0)) == Verdict.ACCEPT, "v4 accept: K - 1 of K positive is enough")
    check(Score.accept(inc, doubleArrayOf(300.0, -1.0, -5.0)) == Verdict.FEW_POSITIVE, "v4 accept: two of three negative")
    check(Score.accept(inc, doubleArrayOf(0.0, 0.0, 0.0)) == Verdict.FEW_POSITIVE, "v4 accept: no change is never a gain")
    check(Score.accept(inc, doubleArrayOf(10.0, 12.0, 11.0)) == Verdict.SPREAD, "v4 accept: under the minimum gain")
    check(Score.accept(inc, doubleArrayOf(2000.0, 30.0, -100.0)) == Verdict.SPREAD, "v4 accept: mean within the paired spread") {
        "${Score.accept(inc, doubleArrayOf(2000.0, 30.0, -100.0))}" }
    // the paired gains cancel shared luck: the incumbent's draws vary a lot, the gain doesn't
    check(Score.accept(doubleArrayOf(-5000.0, 0.0, 5000.0), doubleArrayOf(-4900.0, 100.0, 5100.0)) == Verdict.ACCEPT,
        "v4 accept: paired, the draws' own spread doesn't matter")
    // a gain on the mean bought with a much worse worst draw: rejected on the risk-adjusted score at a high lambda
    val i2 = doubleArrayOf(100.0, 100.0, 100.0); val c2 = doubleArrayOf(400.0, 400.0, 50.0)
    check(Score.accept(i2, c2, lambda = 0.5f) == Verdict.ACCEPT && Score.accept(i2, c2, lambda = 2f) == Verdict.RISK,
        "v4 accept: risk-adjusted score decides a risky gain")
}

private fun v4SimTests() {
    // E1 at 100 a shot: pressing it costs P its hull over the horizon, one hit drops it under a 0.95 floor
    val snap = v4Snap(100f)
    val opts = Options.build(snap)
    val p = opts.ships["P"]!!
    check(p.nearest == "E1" && "E2" in p.targets, "v4 options: the nearest first, the others as candidates") { "${p.targets}" }
    check(opts.cluster.size == 1 && opts.members.size == 1, "v4 options: one ship, one cluster")
    fun run(i: Intent): Map<String, VanillaSim.Result> = VanillaSim(snap, VanillaSimParams(), catPolicy = opts.policy(mapOf("P" to i))).run()
    fun end(r: Map<String, VanillaSim.Result>, e: Float): Float {
        val t = r["P"]!!.timeline; val k = t.steps - 1
        return hypot(t.x[k] - e, t.y[k])
    }
    // the pinned target: P flies at E2, away from its nearest
    val toE2 = run(Intent(target = "E2"))
    check(end(toE2, -900f) < end(toE2, 820f) && end(toE2, -900f) < 800f, "v4 sim: a pinned target is flown at") {
        "to E2 ${end(toE2, -900f)}, to E1 ${end(toE2, 820f)}" }
    // the contingency: pressing E1, a floor at 0.95 backs P off after the first hit; with no floor it stays at its
    // approach range (the sim's retreat holds at the edge of E1's reach, so the hull lost can tie)
    Tuning.set("v4HullFloor", 0.95f); Tuning.set("v4HullDrop", 0.01f)
    val cont = run(Intent())
    Tuning.set("v4HullFloor", 0f); Tuning.set("v4HullDrop", 1f)
    val none = Options.build(snap).let { o -> VanillaSim(snap, VanillaSimParams(), catPolicy = o.policy(mapOf("P" to Intent()))).run() }
    Tuning.reset()
    val lostC = cont["P"]!!.outcome!!.hullLost.last(); val lostN = none["P"]!!.outcome!!.hullLost.last()
    check(lostC <= lostN && end(cont, 820f) > end(none, 820f) + 50f, "v4 sim: the contingency backs a pressing ship off (under the floor after the first hit)") {
        "hull lost $lostC vs $lostN, end distance ${end(cont, 820f)} vs ${end(none, 820f)}" }
    val back = run(Intent(stance = Stance.BACK))
    check(back["P"]!!.outcome!!.hullLost.last() <= lostC, "v4 sim: backing off from t = 0 loses no more than the contingency")
}

private fun v4SearchTests() {
    val snap = v4Snap()
    val tac = Tactical(null, sims = 60, k = 3, passCands = 12)
    val d = tac.run(snap)
    val i = d.intents["P"]!!
    check(d.start["P"] == Intent(), "v4 search: a cold start is the default intent (press the nearest)")
    check(i.stance == Stance.BACK || i.target == "E2", "v4 search: P leaves the deadly press") { "${i.code()} ${d.tried.map { it.cand.intent.code() + " " + it.verdict + " %.0f".format(it.gain) }}" }
    check(d.forecastGain() > 0.0 && d.sims <= 60, "v4 search: a forecast gain within the budget") { "gain ${d.forecastGain()} sims ${d.sims}" }
    check(d.tried.any { it.verdict.accepted } && d.tried.all { it.cand.part in Part.entries }, "v4 search: a candidate accepted")
    // warm start: the next snapshot starts from the published intent, and doesn't flip back
    val d2 = tac.run(snap)
    check(d2.start["P"] == i && (d2.intents["P"]!!.stance == Stance.BACK || d2.intents["P"]!!.target == "E2"),
        "v4 search: warm start from the published intent, kept") { "${d2.start["P"]?.code()} -> ${d2.intents["P"]?.code()}" }
    // ordering: a ship in trouble in the incumbent's draws has its candidates first
    val opts = d.options
    val order = tac.order(opts, mapOf("P" to Intent()), mapOf("P" to 3), emptySet())
    check(order.isNotEmpty() && order.all { it.id == "P" }, "v4 order: the trouble ship's candidates")
    // normalize: a dead / unknown target goes back to the nearest; a vent the ship can't take goes back to normal
    check(opts.normalize("P", Intent(target = "gone", flux = FluxUse.VENT)) == Intent(), "v4 options: normalize an invalid intent")
}

/** A stand-in that always picks stance [stance] and normal flux, no system, the first target candidate. */
private fun fixedModel(stance: Int): org.starficz.combataitweaks.plan2.RolloutModel {
    val nb = org.starficz.combataitweaks.plan2.RolloutFeatures.BASE.size
    val nc = org.starficz.combataitweaks.plan2.RolloutFeatures.CAND.size
    fun zeros(n: Int) = DoubleArray(n)
    return org.starficz.combataitweaks.plan2.RolloutModel(zeros(nb), DoubleArray(nb) { 1.0 },
        Array(3) { zeros(nb) }, DoubleArray(3) { if (it == stance) 1.0 else 0.0 },
        Array(3) { zeros(nb) }, doubleArrayOf(1.0, 0.0, 0.0), zeros(nb), -1.0, zeros(nc), DoubleArray(nc) { 1.0 }, zeros(nc))
}

private fun v4RolloutTests() {
    val snap = v4Snap(100f)
    fun run(stance: Int?, i: Intent, log: org.starficz.combataitweaks.plan2.RolloutLog? = null): Map<String, VanillaSim.Result> {
        val o = Options.build(snap)
        o.model = stance?.let { fixedModel(it) }
        return VanillaSim(snap, VanillaSimParams(), catPolicy = o.policy(mapOf("P" to i), log)).run()
    }
    fun endX(r: Map<String, VanillaSim.Result>) = r["P"]!!.timeline.x.last()
    // pressing E1 (east) then the stand-in says back off: P ends further west than pressing all horizon
    val press = run(null, Intent()); val backAfter = run(2, Intent())
    check(endX(backAfter) < endX(press) - 50f, "v4 rollout: the stand-in's back-off after the window is flown") { "${endX(backAfter)} vs ${endX(press)}" }
    // backing off, then the stand-in says press: P ends further east than backing off all horizon
    val back = run(null, Intent(stance = Stance.BACK)); val pressAfter = run(0, Intent(stance = Stance.BACK))
    check(endX(pressAfter) > endX(back) + 50f, "v4 rollout: the stand-in's return to press is flown") { "${endX(pressAfter)} vs ${endX(back)}" }
    // the log: the state at t = 0 and the stance at +2 / +4 s
    val log = org.starficz.combataitweaks.plan2.RolloutLog()
    run(2, Intent(), log)
    val s0 = log.first["P"]
    check(s0 != null && s0.stance == 0 && s0.hasTarget && s0.nCands == 2 && s0.cCur[0] && s0.cNear[0], "v4 rollout: the t = 0 state") {
        "${s0?.stance} ${s0?.nCands}" }
    check(log.stanceAt["P"]?.toList() == listOf(2, 2), "v4 rollout: the stance at +2 / +4 s") { "${log.stanceAt["P"]?.toList()}" }
}

private fun v4TerminalAdaptTests() {
    val snap = v4Snap()
    val names = org.starficz.combataitweaks.plan2.TerminalFeatures.NAMES
    val x0 = org.starficz.combataitweaks.plan2.TerminalFeatures.vector(org.starficz.combataitweaks.plan2.TerminalFeatures.ships(snap), 0)
    // P (worth 3,000 / 1,000 = 3: 1,000 hull x 3, no armor) at full hull; E1 and E2 enemies
    check(kotlin.math.abs(x0[names.indexOf("own_worth")] - 3.0) < 1e-6 && kotlin.math.abs(x0[names.indexOf("own_hull")] - 3.0) < 1e-6 &&
        x0[names.indexOf("en_worth")] > 3.0, "v4 terminal: the snapshot's side features") { x0.toList().toString() }
    val r = VanillaSim(snap, VanillaSimParams(), catPolicy = Options.build(snap).policy(mapOf("P" to Intent()))).run()
    val x1 = org.starficz.combataitweaks.plan2.TerminalFeatures.vector(org.starficz.combataitweaks.plan2.TerminalFeatures.ships(snap, r), 0)
    check(x1[names.indexOf("own_hull")] < x0[names.indexOf("own_hull")], "v4 terminal: the end state's own hull reflects the losses") {
        "${x1[names.indexOf("own_hull")]}" }
    val w = DoubleArray(names.size); w[names.indexOf("own_hull")] = 1.0
    val tm = org.starficz.combataitweaks.plan2.TerminalModel(DoubleArray(names.size), DoubleArray(names.size) { 1.0 }, w, 0.0, 1000.0)
    check(kotlin.math.abs(tm.value(x0) - 3000.0) < 1e-6, "v4 terminal: the model's value")
    // adaptive K: within the budget, and the search still leaves the deadly press
    Tuning.set("v4AdaptK", 2f)
    val tac = Tactical(null, sims = 60, k = 3, passCands = 12)
    val d = tac.run(snap)
    Tuning.reset()
    check(d.sims <= 60 && (d.intents["P"]!!.stance == Stance.BACK || d.intents["P"]!!.target == "E2"),
        "v4 adaptive K: within the budget, same decision") { "sims ${d.sims} ${d.intents["P"]?.code()} adapted ${tac.adapted}" }
}
