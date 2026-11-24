package org.starficz.combataitweaks.sim

// Unit tests for the vanilla sim's objective rules (vv-capture9obj, 2026-11-24): the move-to maneuver's steering
// (maneuvers ooOo, _c65.java, RC7).

import kotlin.math.abs
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.moveSteerHeading
import org.starficz.combataitweaks.sim.vanilla.moveSteerOf
import org.starficz.combataitweaks.sim.vanilla.moveSteerRefresh
import org.starficz.combataitweaks.sim.vanilla.moveAimPoint
import org.starficz.combataitweaks.sim.vanilla.setMoveTo

internal fun objectivesTests() {
    moveSteerTests()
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
                      friends: List<Pair<String, Pair<Float, Float>>> = emptyList()): VanillaSim {
    val ships = ArrayList<SimShip>()
    val defs = HashMap<String, SimDefense>()
    val vis = HashMap<String, VanillaInfo>()
    fun vi(a: String, x: Float, y: Float) = VanillaInfo(personality = "steady", recklessMode = false,
        weapons = listOf(WeaponInfo(0, WeaponSize.MEDIUM, WeaponKind.BALLISTIC, false, 0f, 120f, 700f, 50f, true, false, false, false, 100f)),
        threatRange = 900f, projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f,
        assignment = a, assignmentX = x, assignmentY = y)
    ships += ship("D", owner = 1, hull = HullClass.DESTROYER, radius = 60f, maxSpeed = 100f)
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
}
