package org.starficz.combataitweaks.sim

// The sim fork and the planning fork (tools/oracle, docs/oracle-design.md §9): a fork of a running sim goes on
// bit-identical to the original, a new salt moves it, a policy change mid-run, and a planning fork at a world's first
// step equals a sim of the snapshot.

import org.starficz.combataitweaks.oracle.Battle
import org.starficz.combataitweaks.oracle.PlanFork
import org.starficz.combataitweaks.oracle.SimFork
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan2.Intent
import org.starficz.combataitweaks.plan2.Options
import org.starficz.combataitweaks.plan2.Score
import org.starficz.combataitweaks.plan2.Stance
import org.starficz.combataitweaks.sim.model.*

private fun fkDefense(id: String, owner: Int, shieldOn: Boolean, hull: Float, maxFlux: Float) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = if (shieldOn) ShieldKind.OMNI else ShieldKind.NONE, shieldArc = 360f, shieldOffset = 0f, shieldOn = shieldOn,
    shieldActiveArc = if (shieldOn) 360f else 0f, unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f,
    shieldDamageTakenMult = 1f, shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = maxFlux, dissipation = 50f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hull, maxHull = hull,
    modules = emptyList(), owner = owner, system = null,
)

private fun fkGun(damage: Float, flux: Float, range: Float = 700f) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 360f, angle = 0f, range = range,
    mode = FireMode.PROJECTILE, damage = damage, emp = 0f, kind = DamageKind.ENERGY, softFlux = true,
    chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 0.5f, fluxCost = flux,
    phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = -1, maxAmmo = 0,
    ammoPerSecond = 0f, reloadSize = 0f, speed = 900f, spread = 0f, conservative = false, noAim = false,
    missile = null, sustainedDps = damage * 2f, lessVsShields = false,
)

/** Two CAT frigates against two vanilla ones closing, shields and guns on both sides (shots in flight). */
private fun fkSnap(steps: Int = 200, cat: Set<String> = setOf("P", "Q")): Snapshot {
    val ships = listOf(ship("P", 0, x = 0f, y = 0f, facing = 0f), ship("Q", 0, x = 0f, y = 300f, facing = 0f),
        ship("E1", 1, x = 1200f, y = 0f, facing = 180f), ship("E2", 1, x = 1200f, y = 400f, facing = 180f))
    val defs = mapOf("P" to fkDefense("P", 0, true, 1500f, 3000f), "Q" to fkDefense("Q", 0, false, 1500f, 3000f),
        "E1" to fkDefense("E1", 1, true, 1500f, 3000f), "E2" to fkDefense("E2", 1, false, 1500f, 3000f))
    val shooters = ships.map { s -> SimShooter(s.id, s.owner, 0f, 0f, 3000f, 50f, 1f, 0f, FloatArray(6) { 1f }, listOf(fkGun(120f, 60f))) }
    return Snapshot(0f, ships, SimParams(steps), emptyMap(), emptyMap(), DamageInputs(shooters, emptyList(), emptyList(), defs), cat)
}

internal fun forkTests() {
    val snap = fkSnap()
    // E1: forked at several steps (odd and even, the fire and shield cadences), both go on bit-identical
    val e = SimFork.e1(snap, { VanillaSimParams(rollSalt = 3) }, { CatPolicy() }, listOf(1, 37, 100, 199))
    for (x in e) check(x.ok, "fork: at step ${x.at} the fork and the original go on bit-identical (results, whole state, unforked run)") {
        "results ${x.results.take(3)} state ${x.state.take(3)} ref ${x.reference.take(3)}" }
    // the same with v4's intents flown by the stand-in-free policy (pins, stand-off, contingency)
    val opts = Options.build(snap)
    val e4 = SimFork.e1(snap, { VanillaSimParams(rollSalt = 0) }, { opts.policy(mapOf("P" to Intent(Stance.BACK), "Q" to Intent(target = "E2"))) },
        listOf(13, 120))
    check(e4.all { it.ok }, "fork: v4 intents (back off, pinned target) fork bit-identical") { e4.joinToString { "${it.at}: ${it.results.take(2)} ${it.state.take(2)}" } }

    // a new salt from the fork step: it runs, the results move, nothing breaks
    val a = SimFork.start(snap, VanillaSimParams(rollSalt = 3, realRolls = true))
    a.stepTo(60)
    val b = SimFork.fork(a, salt = 77)
    check(b.sim.params.rollSalt == 77 && a.sim.params.rollSalt == 3, "fork: the new salt is the fork's own")
    a.stepTo(200); b.stepTo(200)
    val ra = a.results(); val rb = b.results()
    // (this fight has no roll that changes its outcome; on captures a new salt moves the results: replay model fork-check)
    check(rb.values.all { r -> r.timeline.x.all { it.isFinite() } } && ra.keys == rb.keys, "fork: a new salt's run is sane")

    // a policy change mid-run: the same policy again changes nothing; a held back-off moves P away
    val c1 = SimFork.start(snap); c1.stepTo(200); val r1 = c1.results()
    val c2 = SimFork.start(snap); c2.stepTo(50); c2.repolicy(CatPolicy()); c2.stepTo(200)
    val d2 = SimFork.diffResults(r1, c2.results())
    check(d2.isEmpty(), "repolicy: the same policy mid-run leaves the run bit-identical") { d2.take(3).toString() }
    val c3 = SimFork.start(snap); c3.stepTo(50)
    val p3 = c3.sim.agents.first { it.id == "P" }
    c3.repolicy(CatPolicy(retreatAt = mapOf("P" to 50 * DT))); c3.steer.holdStance(p3, 2); c3.stepTo(200)
    val r3 = c3.results()
    check(r3["P"]!!.timeline.x[199] < r1["P"]!!.timeline.x[199] - 100f, "repolicy: a held back-off from 2.5 s pulls P back") {
        "x at 10 s ${r3["P"]!!.timeline.x[199]} vs ${r1["P"]!!.timeline.x[199]}" }
    check(c3.steer.mode(p3, 9f) == org.starficz.combataitweaks.plan.SteerMode.RETREAT, "repolicy: the held back-off retreats to the end")

    // CatPolicy.shifted: times later by dt, none where none
    val sh = CatPolicy(retreatAt = mapOf("P" to 1f), bleed = mapOf("P" to 2f), window = 1f).shifted(30f)
    check(sh.retreatAt("P") == 31f && sh.retreatAt("Q") >= NEVER && sh.bleed("P") == 32f && sh.bleed("Q") == 0f && sh.window == 31f,
        "policy shifted: retreat, bleed and window move, absent ones stay absent")

    // a planning fork at a world's first step: as a sim of the snapshot (results and v4 values)
    val diag = SimDebug.diagnostics
    SimDebug.diagnostics = false
    try {
        for (intents in listOf(emptyMap(), mapOf("P" to Intent(Stance.BACK)), mapOf("Q" to Intent(target = "E2")))) {
            val pol = opts.policy(intents)
            val ref = VanillaSim(snap, VanillaSimParams(rollSalt = 2), catPolicy = pol).run()
            val world = SimFork.start(Battle.worldSnapshot(snap, 1200, snap.cat), VanillaSimParams(rollSalt = 2))
            val fr = PlanFork.start(world, opts.policy(intents), 2).results(200)
            val vr = opts.ships.keys.map { Score.ship(it, ref).value }; val vf = opts.ships.keys.map { Score.ship(it, fr).value }
            check(vr == vf, "plan fork at step 0: v4 values equal a sim of the snapshot ($intents)") { "$vr vs $vf" }
            val vd = org.starficz.combataitweaks.oracle.valueDiff(ref, fr)
            check(vd.isEmpty(), "plan fork at step 0: every result field a planner reads equals a sim of the snapshot ($intents)") { vd.toString() }
        }
        // a planning fork later: its results start at the fork (hull lost and times from then)
        val world = SimFork.start(Battle.worldSnapshot(snap, 1200, snap.cat), VanillaSimParams())
        world.stepTo(300)
        val wr = world.results()
        val fr = PlanFork.start(world, opts.policy(emptyMap()), 0).results(200)
        check(fr.values.all { it.timeline.steps == 200 && (it.outcome?.steps ?: 200) == 200 }, "plan fork later: 200 steps from the fork")
        check(fr.keys.all { id -> val o = fr[id]!!.outcome ?: return@all true; o.hullLost[0] >= 0f &&
            kotlin.math.abs(fr[id]!!.defense!!.hull - (fr[id]!!.defense!!.maxHull - wr[id]!!.outcome!!.hullLost[299])) < 0.01f },
            "plan fork later: hull lost from the fork, its defence as at the fork")
        check(wr.values.any { (it.outcome?.hullLost?.get(299) ?: 0f) > 0f }, "plan fork later: the world had taken damage by then")
    } finally { SimDebug.diagnostics = diag }

    // the forecast's error switches: off by default; the bias round trip leaves the planner's engines as they were
    check(!org.starficz.combataitweaks.oracle.FcNoise.parse(null).on && !org.starficz.combataitweaks.oracle.FcBias.parse("").on,
        "forecast error: off by default")
    val w = SimFork.start(snap)
    val bias = org.starficz.combataitweaks.oracle.FcBias(damage = 0.9f, engine = 0.8f)
    val v0 = w.sim.agents[0].lim.maxSpeed
    bias.toWorld(w)
    check(w.sim.params.takenScale?.get(0) == 0.9f && kotlin.math.abs(w.sim.agents[0].lim.maxSpeed - 0.8f * v0) < 1e-3f, "forecast error: the world's bias on")
    val pf = SimFork.fork(w); bias.toPlanner(pf)
    check(pf.sim.params.takenScale == null && kotlin.math.abs(pf.sim.agents[0].lim.maxSpeed - v0) < 1e-3f, "forecast error: a planning fork back on the planner's model")
    val nz = SimFork.fork(w); org.starficz.combataitweaks.oracle.FcNoise(pos = 10f).apply(nz, 1L)
    check(nz.sim.agents[0].body.x != w.sim.agents[0].body.x, "forecast error: noise moves a draw's ships")
}
