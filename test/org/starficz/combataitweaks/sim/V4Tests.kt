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
        v4ControllerTests()
        v4FleetTests()
        v4LiveTests()
        v4BackTimeTests()
        v4SwitchTests()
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

/** The controller seam (docs/v4-design.md §8.1): #1 is exactly CAT's steering, #2 hands the ship to the mimic, the record. */
private fun v4ControllerTests() {
    val plan = org.starficz.combataitweaks.plan.Controllers
    val cat = org.starficz.combataitweaks.plan.CatSteerController
    val mim = org.starficz.combataitweaks.plan.MimicController
    check(plan.inGame(mim) === cat && plan.inGame(cat) === cat && plan.byName("mimic") === mim && plan.byName(null) === cat,
        "v4 controller: the frame AI never takes the offline-only stand-in; the default is CAT's steering")
    // #1 = Steer.velocity on the same view, both stances
    val v = org.starficz.combataitweaks.plan.SteerView(4)
    v.add(0f, 0f, 10f, 0f, 50f, 0); v.add(800f, 100f, 0f, 0f, 50f, 1); v.add(-300f, 400f, 0f, 0f, 50f, 1)
    for (stance in listOf(org.starficz.combataitweaks.plan.ControlIntent.PRESS, org.starficz.combataitweaks.plan.ControlIntent.BACK)) {
        val inp = org.starficz.combataitweaks.plan.ControlInput()
        inp.view = v; inp.self = 0; inp.range = 400f; inp.maxSpeed = 200f; inp.intent.target = 1; inp.intent.stance = stance
        val out = org.starficz.combataitweaks.plan.ControlCommands()
        cat.control(inp, out)
        val ref = FloatArray(3)
        org.starficz.combataitweaks.plan.Steer.velocity(v, 0, if (stance == org.starficz.combataitweaks.plan.ControlIntent.BACK)
            org.starficz.combataitweaks.plan.SteerMode.RETREAT else org.starficz.combataitweaks.plan.SteerMode.ADVANCE, 1, 400f, 200f, ref)
        check(out.vx == ref[0] && out.vy == ref[1] && (out.heading == ref[2] || (out.heading.isNaN() && ref[2].isNaN())) &&
            out.shield == org.starficz.combataitweaks.plan.ControlCommands.LEAVE && out.vent == org.starficz.combataitweaks.plan.ControlCommands.LEAVE,
            "v4 controller #1: CAT's steering, engines only (stance $stance)") { "${out.vx},${out.vy} vs ${ref.toList()}" }
    }
    // in the sim: the mimic stand-in takes P out of CAT's steering (no vanilla info here: it drifts), CAT presses E1
    val snap = v4Snap(100f)
    val opts = Options.build(snap)
    val recs = ArrayList<org.starficz.combataitweaks.plan.ControlRecord>()
    val rc = VanillaSim(snap, VanillaSimParams(), catPolicy = opts.policy(mapOf("P" to Intent()), ctlLog = { recs += it })).run()
    opts.controller = mim
    val rm = VanillaSim(snap, VanillaSimParams(), catPolicy = opts.policy(mapOf("P" to Intent()))).run()
    fun endGap(r: Map<String, VanillaSim.Result>): Float { val t = r["P"]!!.timeline; return hypot(t.x[t.steps - 1] - 820f, t.y[t.steps - 1]) }
    check(endGap(rc) < 700f && kotlin.math.abs(endGap(rm) - 820f) < 5f, "v4 controller #2: the mimic flies the CAT ship, not CAT's steering") {
        "cat ${endGap(rc)} mimic ${endGap(rm)}" }
    // the record: every 5 steps, P by CAT ("cat"), its features and thrust; nothing logged without the switch
    val p = recs.filter { it.id == "P" }
    check(p.size == 40 && p.all { it.controller == "cat" && it.x.size == org.starficz.combataitweaks.plan.ControlFeatures.NAMES.size } &&
        p.any { it.thrust and org.starficz.combataitweaks.plan.Thrust.ACCELERATE != 0 } && p[0].json().startsWith("{\"s\":0.0,\"id\":\"P\""),
        "v4 controller record: P's frames every 0.25 s with features and engine bits") { "${p.size} ${p.firstOrNull()?.json()}" }
    // the same run with the log on and off is identical (the log only reads)
    val r0 = VanillaSim(snap, VanillaSimParams(), catPolicy = Options.build(snap).policy(mapOf("P" to Intent()))).run()
    check(r0["P"]!!.timeline.x.contentEquals(rc["P"]!!.timeline.x) && r0["E1"]!!.outcome!!.hullLost.contentEquals(rc["E1"]!!.outcome!!.hullLost),
        "v4 controller record: logging changes nothing in the run")
    // the calibration's taken scale: half the damage landing on side 0
    val half = VanillaSim(snap, VanillaSimParams(takenScale = floatArrayOf(0.5f, 1f)), catPolicy = Options.build(snap).policy(mapOf("P" to Intent()))).run()
    check(half["P"]!!.outcome!!.hullLost.last() < r0["P"]!!.outcome!!.hullLost.last() && r0["P"]!!.outcome!!.hullLost.last() > 0f,
        "v4 calibration: the taken scale cuts the damage landing on its side")
}

/** The fleet layer's M2 rules (docs/v4-design.md §5.4, §5.7, §6.5): engagements followed, walls, the calibration. */
private fun v4FleetTests() {
    fun fb(t: Float, enemies: Set<String>, eRate: Double, oRate: Double, killAll: Double = 0.0) =
        org.starficz.combataitweaks.plan2.ClusterFeedback(t, 0, listOf("P"), enemies, 0.0, 0.0, 0.0, killAll, Double.NaN, eRate, oRate, false)
    val fleet = org.starficz.combataitweaks.plan2.Fleet()
    // the same fight across snapshots (an enemy joins): one engagement; a different fight: another
    val e1 = fleet.feed(listOf(fb(0f, setOf("A", "B"), 10.0, 100.0)))[0]!!
    val e2 = fleet.feed(listOf(fb(2f, setOf("A", "B", "C"), 10.0, 100.0)))[0]!!
    val e3 = fleet.feed(listOf(fb(3f, setOf("X"), 10.0, 100.0)))[0]!!
    check(e1 === e2 && e3 !== e1, "v4 fleet: an engagement is followed by its enemies") { "${e1.key} ${e2.key} ${e3.key}" }
    // walled: no progress, rising cost, over the span; not before the span; progress or a falling cost isn't a wall
    val f2 = org.starficz.combataitweaks.plan2.Fleet()
    var e = f2.feed(listOf(fb(0f, setOf("A"), 10.0, 100.0)))[0]!!
    check(f2.wall(e) == org.starficz.combataitweaks.plan2.Wall.NONE, "v4 fleet: no wall before the history spans the window")
    for (t in 1..12) e = f2.feed(listOf(fb(t.toFloat(), setOf("A"), 10.0, 100.0 + t)))[0]!!
    check(f2.wall(e) == org.starficz.combataitweaks.plan2.Wall.WALLED, "v4 fleet: no progress and rising cost is a wall")
    val f3 = org.starficz.combataitweaks.plan2.Fleet()
    var g = f3.feed(listOf(fb(0f, setOf("A"), 200.0, 100.0)))[0]!!
    for (t in 1..12) g = f3.feed(listOf(fb(t.toFloat(), setOf("A"), 200.0, 100.0)))[0]!!
    check(f3.wall(g) == org.starficz.combataitweaks.plan2.Wall.NONE, "v4 fleet: a fight making progress is not walled")
    val f4 = org.starficz.combataitweaks.plan2.Fleet()
    var h = f4.feed(listOf(fb(0f, setOf("A"), 10.0, 200.0)))[0]!!
    for (t in 1..12) h = f4.feed(listOf(fb(t.toFloat(), setOf("A"), 10.0, 200.0 - 10.0 * t)))[0]!!
    check(f4.wall(h) == org.starficz.combataitweaks.plan2.Wall.NONE, "v4 fleet: a falling cost is not a wall yet")
    h = f4.feed(listOf(fb(13f, setOf("A"), 10.0, 50.0, killAll = 0.9)))[0]!!
    check(f4.wall(h) == org.starficz.combataitweaks.plan2.Wall.WON, "v4 fleet: enemies dying in most draws is a won fight")
    // the feedback of a real decision: P's cluster, its enemies, rates from the draws
    val tac = Tactical(null, sims = 12, k = 3, passCands = 3)
    val d = tac.run(v4Snap(100f))
    val (fbs, ships) = org.starficz.combataitweaks.plan2.Feedback.of(d, 10f)
    check(fbs.size == 1 && fbs[0].ships == listOf("P") && "E1" in fbs[0].enemies && ships["P"] != null && d.finalDraws.size == 3 &&
        fbs[0].ownRate >= 0.0 && fbs[0].enemyRate >= 0.0, "v4 fleet: feedback from the published intents' draws") {
        "${fbs.map { it.ships to it.enemies }} ${d.finalDraws.size}" }
    // the calibration: the sim forecasts P losing L over 10 s, the snapshot 10 s on shows 2 L: the scale on side 0 rises
    val cal = org.starficz.combataitweaks.plan2.Calibration()
    val s0 = v4Snap(100f)
    val draws = List(3) { org.starficz.combataitweaks.plan2.Draw(emptyMap(), lost = mapOf("P" to 300f, "E1" to 0f, "E2" to 0f)) }
    val dec = org.starficz.combataitweaks.plan2.Decision(emptyMap(), emptyMap(), DoubleArray(3), DoubleArray(3), 3, 0, emptyList(),
        Options.build(s0), draws)
    check(cal.before(s0, 10f) == null, "v4 calibration: no scale before a forecast matures")
    cal.after(s0, dec)
    val s1 = Snapshot(10f, s0.ships, s0.params, emptyMap(), emptyMap(), DamageInputs(s0.inputs.shooters, emptyList(), emptyList(),
        s0.inputs.defenses.mapValues { (id, x) -> if (id == "P") v4Defense("P", 0, false, 400f, 100000f) else x }), setOf("P"))
    val sc = cal.before(s1, 10f)
    check(sc != null && sc[0] > 1f && sc[1] == 1f && cal.samples.size == 1, "v4 calibration: real losses over the forecast raise that side's scale") {
        "${sc?.toList()} ${cal.samples.map { it.toList() }}" }
    // a ship showing more points later (restored) is no negative loss: the scale stays finite (a NaN scale poisoned every sim)
    val cal2 = org.starficz.combataitweaks.plan2.Calibration()
    cal2.after(s0, dec)
    val s2 = Snapshot(10f, s0.ships, s0.params, emptyMap(), emptyMap(), DamageInputs(s0.inputs.shooters, emptyList(), emptyList(),
        s0.inputs.defenses.mapValues { (id, x) -> if (id == "P") v4Defense("P", 0, false, 5000f, 100000f) else x }), setOf("P"))
    val sc2 = cal2.before(s2, 10f)
    check(sc2 != null && sc2[0].isFinite() && sc2[0] < 1f, "v4 calibration: restored points don't make the scale NaN") { "${sc2?.toList()}" }
}

/** v4 in the game (plan2 Live, ModelJson): the models' reader, the held intents as orders, the cadence. */
private fun v4LiveTests() {
    // the game's model reader: numbers as the offline reader reads them (double -> float -> double), feature lists checked
    val nb = org.starficz.combataitweaks.plan2.RolloutFeatures.BASE.size
    val nc = org.starficz.combataitweaks.plan2.RolloutFeatures.CAND.size
    fun q(l: List<String>) = l.joinToString(",") { "\"$it\"" }
    fun v(n: Int, x: String) = (0 until n).joinToString(",") { x }
    val rj = """{"name": "t", "base": [${q(org.starficz.combataitweaks.plan2.RolloutFeatures.BASE)}], "cand": [${q(org.starficz.combataitweaks.plan2.RolloutFeatures.CAND)}],
        "mean": [${v(nb, "0.1")}], "std": [${v(nb, "1.0")}], "stanceW": [[${v(nb, "0")}],[${v(nb, "0")}],[${v(nb, "0")}]], "stanceB": [1.0, 0, 0],
        "fluxW": [[${v(nb, "0")}],[${v(nb, "0")}],[${v(nb, "0")}]], "fluxB": [1, 0, -2.5e-1], "sysW": [${v(nb, "0")}], "sysB": -1,
        "cMean": [${v(nc, "0")}], "cStd": [${v(nc, "1")}], "candW": [${v(nc, "0.3333333333333333")}]}"""
    val rm = org.starficz.combataitweaks.plan2.ModelJson.rollout(rj, "t")
    check(rm.mean[0] == 0.1f.toDouble() && rm.fluxB[2] == -0.25 && rm.sysB == -1.0 && rm.candW[0] == 0.33333334f.toDouble() &&
        rm.stanceW.size == 3 && rm.stanceW[0].size == nb, "v4 live: the model reader reads the stand-in (float precision)")
    val bad = runCatching { org.starficz.combataitweaks.plan2.ModelJson.rollout(rj.replace("\"flux\",", "\"fluxx\","), "t") }
    check(bad.isFailure, "v4 live: a stand-in with other features is refused")
    val tn = org.starficz.combataitweaks.plan2.TerminalFeatures.NAMES
    val tm = org.starficz.combataitweaks.plan2.ModelJson.terminal("""{"names": [${q(tn)}], "mean": [${v(tn.size, "1")}], "std": [${v(tn.size, "2")}],
        "w": [${v(tn.size, "0.5")}], "b": 3, "scale": 10}""", "t")
    check(tm.value(DoubleArray(tn.size) { 3.0 }) == (3.0 + tn.size * 0.5) * 10.0, "v4 live: the model reader reads the terminal value")

    // the live path: a decision, then its orders on the same snapshot as the sim flies the intent's first window
    val snap = v4Snap()
    val live = org.starficz.combataitweaks.plan2.V4Live(Tactical(null, sims = 60, k = 3, passCands = 12), every = 0.5f)
    check(live.due(snap) && live.orders(snap, 0.25f, 16) == null, "v4 live: no orders before the first decision")
    val d = live.decide(snap)
    val lo = live.orders(snap, 0.25f, 16)!!
    val i = d.intents["P"]!!
    val o = lo.ships["P"]!!
    val pol = d.options.policy(d.intents)
    check(lo.fresh && o.intent == i && o.back == (pol.retreatAt("P") <= 0f) && o.bleed == pol.bleed("P") && o.vent == pol.ventsNow("P"),
        "v4 live: the orders fly the decision's intent") { "${i.code()} back ${o.back}" }
    check(o.target == (i.target ?: d.options.ships["P"]!!.nearest) && o.incoming != null && o.incoming!!.size == 16,
        "v4 live: the target and the forecast bins") { "${o.target}" }
    check(!live.due(Snapshot(0.3f, snap.ships, snap.params, snap.targetingRadius, snap.ownTargetRadius, snap.inputs, snap.cat)) &&
        live.due(Snapshot(0.5f, snap.ships, snap.params, snap.targetingRadius, snap.ownTargetRadius, snap.inputs, snap.cat)),
        "v4 live: a search every v4Every game seconds")
    // held: re-published on a later snapshot, not fresh, the forecast moved on and the system order keeps its issue time
    val later = Snapshot(0.3f, snap.ships, snap.params, snap.targetingRadius, snap.ownTargetRadius, snap.inputs, snap.cat)
    val lo2 = live.orders(later, 0.25f, 16)!!
    val o2 = lo2.ships["P"]!!
    check(!lo2.fresh && lo2.decisionTime == 0f && o2.intent == i && o2.sys.issuedAt == o.sys.issuedAt, "v4 live: the intent held between decisions")
    // a new round in the same engine (no ship in common): nothing published, a search due
    val round = Snapshot(5f, snap.ships, snap.params, snap.targetingRadius, snap.ownTargetRadius, snap.inputs, setOf("E9"))
    check(live.orders(round, 0.25f, 16) == null && live.due(round), "v4 live: a new round's ships drop the held decision")
    // bins: shifted by the snapshot's age on the decision's raw
    val raw = FloatArray(40) { (it + 1).toFloat() }
    val b0 = org.starficz.combataitweaks.plan2.V4Live.incomingBins(raw, 0, 5, 3)
    val b1 = org.starficz.combataitweaks.plan2.V4Live.incomingBins(raw, 6, 5, 3)
    check(b0.toList() == listOf(5f, 5f, 5f) && b1.toList() == listOf(5f, 5f, 5f) &&
        org.starficz.combataitweaks.plan2.V4Live.incomingBins(raw, 36, 5, 3).toList() == listOf(4f, 0f, 0f), "v4 live: forecast bins shift and end") {
        "${b0.toList()} ${b1.toList()}" }
}

/** v4's back-off timing (v4BackTimes): the intent "press, back off at t", its candidates, code, sim flight and live orders. */
private fun v4BackTimeTests() {
    val snap = v4Snap(100f)
    val opts0 = Options.build(snap)
    check(opts0.alternatives("P", Intent()).none { it.intent.backAt >= 0f }, "v4 back times: none offered when off")
    check(opts0.normalize("P", Intent(backAt = 3f)).backAt == -1f, "v4 back times: dropped by normalize when off")
    Tuning.set("v4BackTimes", 1f)
    try {
        val opts = Options.build(snap)
        val alts = opts.alternatives("P", Intent())
        check(org.starficz.combataitweaks.config.V4Tuning.BACK_TIMES.all { t -> alts.any { it.intent.backAt == t && it.intent.stance == Stance.PRESS && it.part == Part.STANCE } },
            "v4 back times: each time offered as a stance candidate") { alts.map { it.intent.code() }.toString() }
        check(alts.none { it.intent.stance == Stance.BACK && it.intent.backAt >= 0f }, "v4 back times: the back stance has no time")
        check(opts.alternatives("P", Intent(backAt = 3f)).any { it.intent.backAt == -1f && it.intent.stance == Stance.PRESS }, "v4 back times: clearing the time offered")
        check(opts.normalize("P", Intent(backAt = 3f)).backAt == 3f && opts.normalize("P", Intent(stance = Stance.BACK, backAt = 3f)).backAt == -1f,
            "v4 back times: normalize keeps a press's time, drops a back's")
        check(Intent(backAt = 3f).code() == "p@3nh:-" && Intent(backAt = 1.5f).code() == "p@1.5nh:-" && Intent().code() == "pnh:-", "v4 back times: the trace code")
        check(Intent(backAt = 3f).changed(Intent()) == Part.STANCE, "v4 back times: a time change is a stance change")
        val pol = opts.policy(mapOf("P" to Intent(backAt = 3f)))
        check(pol.retreatAt("P") == 3f, "v4 back times: the policy's retreat time") { "${pol.retreatAt("P")}" }
        // flown: P presses E1 (east) for 3 s, then backs off: it ends west of pressing all horizon, east of backing at 0;
        // with the stand-in (press, persistent) the timed back-off still fires at its decision point
        fun run(i: Intent, m: org.starficz.combataitweaks.plan2.RolloutModel?): Map<String, VanillaSim.Result> {
            val o = Options.build(snap); o.model = m
            return VanillaSim(snap, VanillaSimParams(), catPolicy = o.policy(mapOf("P" to i))).run()
        }
        fun endX(r: Map<String, VanillaSim.Result>) = r["P"]!!.timeline.x.last()
        fun xAt(r: Map<String, VanillaSim.Result>, t: Float) = r["P"]!!.timeline.x[(t / DT).toInt() - 1]
        for (m in listOf(null, fixedModel(0))) {
            val press = run(Intent(), m); val timed = run(Intent(backAt = 3f), m); val back = run(Intent(stance = Stance.BACK), m)
            // (backing off from 0 holds at the edge of E1's reach, so its end isn't a bound on the timed one's)
            check(endX(timed) < endX(press) - 50f && xAt(timed, 6f) < xAt(press, 6f) - 20f, "v4 back times: pressed, then backed off (stand-in ${m != null})") {
                "press ${endX(press)} timed ${endX(timed)} back ${endX(back)}" }
            check(kotlin.math.abs(xAt(timed, 2.5f) - xAt(press, 2.5f)) < 1f, "v4 back times: the same flight as press before t (stand-in ${m != null})") {
                "${xAt(timed, 2.5f)} vs ${xAt(press, 2.5f)}" }
        }
        // live: the published retreat time is the decision's time + t + the frame AI's buffer; back = false
        val live = org.starficz.combataitweaks.plan2.V4Live(Tactical(null, sims = 60, k = 3, passCands = 12), every = 0.5f)
        live.decide(snap)
        val o = live.orders(snap, 0.25f, 16)!!.ships["P"]!!
        val want = if (o.intent.stance != Stance.BACK && o.intent.backAt > 0f) o.intent.backAt + Tuning.retreatBuffer else org.starficz.combataitweaks.sim.model.NEVER
        check(o.retreatAt == want && o.back == (o.intent.stance == Stance.BACK), "v4 back times: the live retreat time") { "${o.intent.code()} ${o.retreatAt}" }
    } finally {
        Tuning.set("v4BackTimes", 0f)
    }
}

/** v4's in-rollout re-decision (v4ReDecide): the switch model's rule and its flight in the sim. */
private fun v4SwitchTests() {
    val nb = org.starficz.combataitweaks.plan2.RolloutFeatures.BASE.size
    fun sw(back: Double, press: Double) = org.starficz.combataitweaks.plan2.SwitchModel(DoubleArray(nb), DoubleArray(nb) { 1.0 },
        DoubleArray(nb), back, DoubleArray(nb), press)
    val st = org.starficz.combataitweaks.plan.RolloutState(); val c = org.starficz.combataitweaks.plan.RolloutChoice()
    st.stance = 0; c.stance = 0; sw(100.0, -100.0).redecide(st, c, 0f)
    check(c.stance == 2, "v4 switch: a pressing ship backs off when backing gains")
    st.stance = 0; c.stance = 0; sw(-100.0, 100.0).redecide(st, c, 0f)
    check(c.stance == 0, "v4 switch: a pressing ship keeps pressing when backing loses")
    st.stance = 2; c.stance = 2; sw(-100.0, 100.0).redecide(st, c, 0f)
    check(c.stance == 0, "v4 switch: a backing ship presses again when pressing gains")
    st.stance = 2; c.stance = 2; sw(100.0, 50.0).redecide(st, c, 60f)
    check(c.stance == 2, "v4 switch: the margin holds a small gain back")
    // in the sim: pressing E1 under a press stand-in; a switch model that always backs off turns P back after the window
    val snap = v4Snap(100f)
    fun run(m: org.starficz.combataitweaks.plan2.SwitchModel?, every: Float): Map<String, VanillaSim.Result> {
        val o = Options.build(snap); o.model = fixedModel(0); o.switchModel = m
        Tuning.set("v4ReDecide", every)
        try { return VanillaSim(snap, VanillaSimParams(), catPolicy = o.policy(mapOf("P" to Intent()))).run() } finally { Tuning.set("v4ReDecide", 0f) }
    }
    fun endX(r: Map<String, VanillaSim.Result>) = r["P"]!!.timeline.x.last()
    val press = run(null, 0f); val off = run(sw(100.0, -100.0), 0f); val switched = run(sw(100.0, -100.0), 1f)
    check(endX(off) == endX(press), "v4 switch: off (v4ReDecide 0) changes nothing")
    check(endX(switched) < endX(press) - 50f, "v4 switch: the re-decision's back-off is flown") { "${endX(switched)} vs ${endX(press)}" }
}
