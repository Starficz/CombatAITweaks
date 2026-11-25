package org.starficz.combataitweaks.sim

// Unit tests for the vanilla sim's objective rules (vv-capture9obj, 2026-11-24): the move-to maneuver's steering
// (maneuvers ooOo, _c65.java, RC7), the capture state machine (BattleObjective.advance) and the task conversions an
// ownership change causes (CombatTaskManager.java:729-759).

import kotlin.math.abs
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.moveSteerHeading
import org.starficz.combataitweaks.sim.vanilla.moveSteerOf
import org.starficz.combataitweaks.sim.vanilla.moveSteerRefresh
import org.starficz.combataitweaks.sim.vanilla.moveAimPoint
import org.starficz.combataitweaks.sim.vanilla.setMoveTo
import org.starficz.combataitweaks.sim.vanilla.objectivesStep
import org.starficz.combataitweaks.sim.vanilla.taskKind
import org.starficz.combataitweaks.sim.vanilla.pickOrders

internal fun objectivesTests() {
    moveSteerTests()
    captureTests()
    captureStateTests()
    navBuoyTests()
}

private fun objDef(id: String, own: Int, hc: HullClass, r: Float) = SimDefense(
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

/**
 * A destroyer "D" (owner 1) at the origin and the enemy [enemies] (id, x, y, hull class); objectives [objs]; "D"'s
 * assignment [asg] on ([ax], [ay]).
 */
internal fun objScene(enemies: List<Triple<String, Float, Float>>, enemyClass: HullClass = HullClass.DESTROYER,
                      objs: List<ObjectiveInfo> = emptyList(), asg: String = "", ax: Float = Float.NaN, ay: Float = Float.NaN,
                      friends: List<Pair<String, Pair<Float, Float>>> = emptyList(), dCap: Pair<Float, Float> = -1f to -1f, nav: Float = -1f): VanillaSim {
    val ships = ArrayList<SimShip>()
    val defs = HashMap<String, SimDefense>()
    val vis = HashMap<String, VanillaInfo>()
    fun vi(a: String, x: Float, y: Float) = VanillaInfo(personality = "steady", recklessMode = false,
        weapons = listOf(WeaponInfo(0, WeaponSize.MEDIUM, WeaponKind.BALLISTIC, false, 0f, 120f, 700f, 50f, true, false, false, false, 100f)),
        threatRange = 900f, projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f,
        assignment = a, assignmentX = x, assignmentY = y)
    ships += ship("D", owner = 1, hull = HullClass.DESTROYER, radius = 60f, maxSpeed = 100f, objCapRange = dCap.first, objCapRate = dCap.second, navBonus = nav)
    defs["D"] = objDef("D", 1, HullClass.DESTROYER, 60f); vis["D"] = vi(asg, ax, ay)
    for ((id, p) in friends) {
        ships += ship(id, owner = 1, x = p.first, y = p.second, hull = HullClass.DESTROYER, radius = 60f, maxSpeed = 100f)
        defs[id] = objDef(id, 1, HullClass.DESTROYER, 60f); vis[id] = vi(asg, ax, ay)
    }
    for ((id, x, y) in enemies) {
        ships += ship(id, owner = 0, x = x, y = y, hull = enemyClass, radius = 60f, maxSpeed = 0f, accel = 0f, decel = 0f)
        defs[id] = objDef(id, 0, enemyClass, 60f); vis[id] = vi("", Float.NaN, Float.NaN)
    }
    val snap = Snapshot(
        time = 100f, ships = ships, params = SimParams(2), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(), defs, DamageRules()),
        cat = emptySet(), vanilla = vis, mapHalfW = 9000f, mapHalfH = 9000f, objectives = objs,
    )
    return VanillaSim(snap).also { it.run() }
}

private fun moveSteerTests() {
    // two enemy destroyers 900 east of D (a cluster), the move-to point 4000 north: the heading leans away from them
    // (west of north) and the slide goes toward the point's side (_c65.java:140-198)
    run {
        val sim = objScene(listOf(Triple("E1", 900f, -100f), Triple("E2", 900f, 100f)))
        val d = sim.agents.first { it.id == "D" }
        d.body.x = 0f; d.body.y = 0f
        with(sim) {
            setMoveTo(d, 0f, 4000f, 1f)
            val s = moveSteerOf(d)
            moveSteerRefresh(d, s, 0f)
            check(s.tgt >= 0, "move-to: two enemies within 2200 give the maneuver a target") { "tgt ${s.tgt}" }
            val h = moveSteerHeading(d, s, 0f)
            // away (180 deg, weight 1 - 900/5500 = 0.84) + 0.5 north + the slide: west of north, well past 90
            check(h > 100f && h < 180f, "move-to: an enemy cluster to the east turns the heading west of north") { "h $h" }
            // the point within 1000: straight there
            setMoveTo(d, 0f, 800f, 1f)
            check(abs(shortestRotation(moveSteerHeading(d, s, 0f), 90f)) < 1f, "move-to: within 1000 of the point, straight there")
        }
    }
    // the nearest enemy beyond 1500: only the way to the point counts
    run {
        val sim = objScene(listOf(Triple("E1", 1800f, -100f), Triple("E2", 1800f, 100f)))
        val d = sim.agents.first { it.id == "D" }
        d.body.x = 0f; d.body.y = 0f
        with(sim) {
            setMoveTo(d, 0f, 4000f, 1f)
            val s = moveSteerOf(d)
            moveSteerRefresh(d, s, 0f)
            check(abs(shortestRotation(moveSteerHeading(d, s, 0f), 90f)) < 1f, "move-to: the nearest enemy beyond 1500 -> straight to the point")
        }
    }
    // no enemy within 2200: no target; within 2000 the aim point corrects a sideways drift
    run {
        val sim = objScene(listOf(Triple("E1", 5000f, 0f)))
        val d = sim.agents.first { it.id == "D" }
        d.body.x = 0f; d.body.y = 0f; d.body.vx = 50f; d.body.vy = 50f
        with(sim) {
            setMoveTo(d, 0f, 1500f, 1f)
            val s = moveSteerOf(d)
            moveSteerRefresh(d, s, 0f)
            check(s.tgt == -1, "move-to: no enemy within 2200 -> no target")
            moveAimPoint(d, s.aim)
            check(s.aim[0] < -1f && s.aim[1] < 1500f, "move-to: an eastward drift aims west of the point") { "${s.aim.toList()}" }
        }
    }
    // an order's move-to clears BasicShipAI.target (BasicShipAI.java:832-835, 862-864): the response has no target ship
    run {
        val sim = objScene(listOf(Triple("E1", 5000f, 0f)), asg = "CAPTURE", ax = 0f, ay = 4000f)
        val d = sim.agents.first { it.id == "D" }
        d.body.x = 0f; d.body.y = 0f; d.body.vx = 0f; d.body.vy = 0f
        with(sim) {
            d.target = sim.agents.first { it.id == "E1" }.index
            check(pickOrders(d, 0f), "order move-to: a CAPTURE 4000 away moves there")
            check(d.mv == org.starficz.combataitweaks.sim.vanilla.MV_MOVE, "order move-to: the move-to maneuver") { "mv ${d.mv}" }
            check(d.orderNoTarget, "order move-to: BasicShipAI.target is cleared")
            check(d.target >= 0, "order move-to: the working (MANEUVER_TARGET) target stays") { "target ${d.target}" }
        }
    }
}

private fun captureTests() {
    val obj = ObjectiveInfo("obj0", 3000f, 0f, 100, "nav_buoy")
    // [ex]: the enemy's x (owner 0); D (owner 1, CAPTURE on obj0) sits on the objective; the objective starts [own]
    fun scene(ex: Float, own: Int, dOn: Boolean = true): Pair<VanillaSim, org.starficz.combataitweaks.sim.vanilla.ObjState> {
        val sim = objScene(listOf(Triple("E1", ex, 0f)), objs = listOf(obj), asg = "CAPTURE", ax = 3000f, ay = 0f)
        val d = sim.agents.first { it.id == "D" }
        d.body.x = if (dOn) 3000f else -6000f; d.body.y = 0f
        sim.agents.first { it.id == "E1" }.let { it.body.x = ex; it.body.y = 0f }
        d.task = null
        val o = sim.objStates[0]
        o.owner = own; o.capOwner = own; o.progress = if (own == 100) 0f else 10f; o.dir = 0f; o.tick = 0f; o.convertAt = -1f
        sim.objectiveFlips.clear()
        return sim to o
    }
    fun advance(sim: VanillaSim, seconds: Float) { var t = 0f; while (t < seconds) { sim.objectivesStep(t); t += DT } }
    // alone on a neutral objective: captured after 10 s (BattleObjective.java:85-170), not before
    run {
        val (sim, o) = scene(9000f, 100)
        advance(sim, 9.5f)
        check(o.owner == 100, "capture: 9.5 s alone on a neutral objective -> still neutral") { "owner ${o.owner} progress ${o.progress}" }
        advance(sim, 1.5f)
        check(o.owner == 1 && sim.objectiveFlips.size == 1 && sim.objectiveFlips[0].to == 1, "capture: 10 s alone -> the capturer's") { "owner ${o.owner}" }
    }
    // contested (an enemy within 700 too): no progress
    run {
        val (sim, o) = scene(3400f, 100)
        advance(sim, 12f)
        check(o.owner == 100 && o.progress == 0f, "capture: both sides within 700 -> no progress") { "owner ${o.owner} progress ${o.progress}" }
    }
    // held by the enemy, D alone on it: neutral after 10 s, D's 10 s after that
    run {
        val (sim, o) = scene(9000f, 0)
        advance(sim, 10.5f)
        check(o.owner == 100, "capture: a held objective, the other side alone -> neutral after 10 s") { "owner ${o.owner}" }
        advance(sim, 11f)
        check(o.owner == 1, "capture: ... then captured 10 s later") { "owner ${o.owner}" }
    }
    // the conversion: CAPTURE on its own objective -> CONTROL with an enemy within 3000 of it, else released
    run {
        val (sim, _) = scene(4500f, 100)
        // the enemy outside the cap range (700) but within 3000
        advance(sim, 12f)
        val d = sim.agents.first { it.id == "D" }
        check(taskKind(d) == "CONTROL", "capture: CAPTURE on an objective now held, an enemy within 3000 -> CONTROL") { taskKind(d) }
        val (sim2, _) = scene(9000f, 100)
        advance(sim2, 12f)
        val d2 = sim2.agents.first { it.id == "D" }
        check(taskKind(d2) == "", "capture: ... no enemy within 3000 -> released") { "'${taskKind(d2)}'" }
    }
}

private fun captureStateTests() {
    fun advance(sim: VanillaSim, seconds: Float) { var t = 0f; while (t < seconds) { sim.objectivesStep(t); t += DT } }
    fun scene(obj: ObjectiveInfo, dx: Float, cap: Pair<Float, Float> = -1f to -1f): VanillaSim {
        val sim = objScene(listOf(Triple("E1", 9000f, 0f)), objs = listOf(obj), asg = "CAPTURE", ax = obj.x, ay = obj.y, dCap = cap)
        sim.agents.first { it.id == "D" }.let { it.body.x = dx; it.body.y = 0f; it.task = null }
        sim.agents.first { it.id == "E1" }.let { it.body.x = 9000f; it.body.y = 0f }
        // (objScene ran the sim: back to the snapshot's state)
        sim.objStates[0].let { o -> o.owner = obj.owner; o.capOwner = obj.owner; o.progress = 0f; o.dir = 0f; o.rate = 1f; o.tick = 0f; o.convertAt = -1f; o.load(obj) }
        sim.objectiveFlips.clear()
        return sim
    }
    // the snapshot's capture state (BattleObjective's capProgress / capOwner / capDir / controllerCapRate / tracker):
    // 7 of 10 s toward side 1, moving up at x1 -> neutral turns side 1's about 3 s later, not at 10 s
    run {
        val obj = ObjectiveInfo("obj0", 3000f, 0f, 100, "nav_buoy", progress = 7f, capTime = 10f, capSide = 1, capDir = 1f, capRate = 1f, checkIn = 0.4f)
        val sim = scene(obj, 3000f)
        val o = sim.objStates[0]
        check(o.progress == 7f && o.capOwner == 1 && o.tick == 0.4f, "capture state: loaded from the snapshot") { "progress ${o.progress} capOwner ${o.capOwner}" }
        advance(sim, 3.5f)
        check(o.owner == 1 && sim.objectiveFlips.size == 1, "capture state: 7 of 10 s -> captured ~3 s on") { "owner ${o.owner} progress ${o.progress}" }
    }
    // Electronic Warfare (ElectronicWarfare.java:100-104): cap range 1000 counts a ship 1000 out (+200); rate x5 caps in 2 s
    run {
        val obj = ObjectiveInfo("obj0", 3000f, 0f, 100, "nav_buoy")
        val far = scene(obj, 2000f)
        advance(far, 12f)
        check(far.objStates[0].owner == 100, "capture EW: default range, 1000 out -> not counted") { "owner ${far.objStates[0].owner}" }
        val ew = scene(obj, 2000f, 1000f to 5f)
        advance(ew, 3.5f)
        check(ew.objStates[0].owner == 1, "capture EW: range 1000 counts 1000 out, x5 captures within 3.5 s") { "owner ${ew.objStates[0].owner} progress ${ew.objStates[0].progress}" }
    }
}

private fun navBuoyTests() {
    // a nav buoy taken: the side's top speed +5 % (CoordinatedManeuversScript.updateForSide, PER_BUOY), the bonus 3 -> 8
    val obj = ObjectiveInfo("obj0", 3000f, 0f, 100, "nav_buoy", progress = 9.5f, capTime = 10f, capSide = 1, capDir = 1f, capRate = 1f, checkIn = 0.5f)
    val sim = objScene(listOf(Triple("E1", 9000f, 0f)), objs = listOf(obj), asg = "CAPTURE", ax = 3000f, ay = 0f, nav = 3f)
    val d = sim.agents.first { it.id == "D" }
    d.body.x = 3000f; d.body.y = 0f
    sim.objStates[0].let { o -> o.owner = 100; o.capOwner = 100; o.progress = 0f; o.dir = 0f; o.tick = 0f; o.load(obj) }
    val before = d.cruiseLim.maxSpeed
    var t = 0f; while (t < 1.5f) { sim.objectivesStep(t); t += DT }
    check(sim.objStates[0].owner == 1 && d.navBonus == 8f && abs(d.cruiseLim.maxSpeed - before * 1.08f / 1.03f) < 0.01f,
        "nav buoy: taken -> the side's bonus +5 %, top speed scaled") { "owner ${sim.objStates[0].owner} bonus ${d.navBonus} speed $before -> ${d.cruiseLim.maxSpeed}" }
    val e = sim.agents.first { it.id == "E1" }
    check(e.navBonus == -1f, "nav buoy: the other side (unknown bonus) unchanged") { "${e.navBonus}" }
}
