package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.max
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.VanillaSim.Fighter
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*

// The maneuver target as vanilla's maneuvers read it: an enemy ship or an enemy fighter / drone. Vanilla's target is
// a Ship either way (BasicShipAI.target, StrafeTargetManeuverV2's target); the strafe and the pursuit read its place,
// size, flux and state the same way for both (RC7). Part of the vanilla-mimic sim ([VanillaSim]).

/**
 * A maneuver target seen from [viewer]: the ship [agent] or the fighter [fighter] (exactly one is set). A fighter has
 * no overload or vent state the sim tracks, hull size FIGHTER, and the threat [viewer]'s evaluator gives it
 * ([fighterEntry], [fighterReach]). Its flux level is not captured (snapshots keep its hard flux level only): the
 * hard flux level stands in (a lower bound; fighters have no shields, so it is ~0).
 */
internal class Tgt(@JvmField var agent: Agent?, @JvmField var fighter: Fighter?, private val viewer: Agent, private val sim: VanillaSim) {
    val body: Body get() = agent?.body ?: fighter!!.body
    val ship: SimShip get() = agent?.ship ?: fighter!!.ship
    val id: String get() = agent?.id ?: fighter!!.id
    /** Its agent index; -1 for a fighter. */
    val index: Int get() = agent?.index ?: -1
    /** The target code [Fighters.kt]'s [tBody] reads: an agent index, or -2 - the fighter's index. */
    val code: Int get() = agent?.index ?: (-2 - fighter!!.index)
    val isFighter: Boolean get() = agent == null
    val phased: Boolean get() = agent?.phased ?: false
    val retreatOrder: Boolean get() = agent?.retreatOrder ?: false
    val info get() = agent?.info
    fun ord(): Int = agent?.ord() ?: 1
    fun flux(): Float = agent?.flux() ?: fighter!!.ship.hardFluxLevel
    fun hard(): Float = agent?.hard() ?: fighter!!.ship.hardFluxLevel
    /** A fighter's free flux: its capacity (80-400) isn't captured; 0 stands in (every ship has more but at 0). */
    fun fluxAvailable(): Float = agent?.fluxAvailable() ?: 0f
    fun overloadLeft(): Float = agent?.overloadLeft() ?: 0f
    fun venting(): Boolean = agent?.venting() ?: false
    fun ventLeft(): Float = agent?.ventLeft() ?: 0f
    fun down(): Boolean = agent?.down() ?: false
    fun disabled(ovl: Float, vent: Float): Boolean = agent?.disabled(ovl, vent) ?: false
    fun threatRange(): Float = agent?.threatRange() ?: sim.fighterReach(viewer, fighter!!.index)
    // (an unarmed ship has no shooter: before 2026-11-25 this fell through to the fighter's and threw, a crash only)
    val shooter get() = agent.let { if (it != null) it.shooter else sim.inputs.shooterById[fighter!!.ship.id] }
}

/** [a]'s maneuver target now (a ship or a fighter), or null. Reuses [Agent.tgtView] (zero allocation). */
internal fun VanillaSim.tgtOf(a: Agent): Tgt? = when {
    a.target >= 0 -> a.tgtView.also { it.agent = agents[a.target]; it.fighter = null }
    a.ftgt >= 0 -> a.tgtView.also { it.agent = null; it.fighter = fighterList[a.ftgt] }
    else -> null
}

/** [e] as a maneuver target seen from [a]. */
internal fun VanillaSim.tgt(a: Agent, e: Agent) = Tgt(e, null, a, this)

/** [a]'s target as a code: an agent index, -2 - a fighter's index, -1 none. */
internal fun tgtCode(a: Agent): Int = if (a.target >= 0) a.target else if (a.ftgt >= 0) -2 - a.ftgt else -1

/** Sets [a]'s target from a code ([tgtCode]). */
internal fun setTgtCode(a: Agent, code: Int) {
    a.target = if (code >= 0) code else -1
    a.ftgt = if (code <= -2) -2 - code else -1
}

/** The target [code] is alive (a ship with hull left, a fighter in space). */
internal fun VanillaSim.codeAlive(code: Int): Boolean =
    if (code >= 0) agents[code].stepper?.let { it.hull > 0f } ?: true else code <= -2 && !fighterList[-2 - code].dead

internal fun VanillaSim.dist(a: Agent, t: Tgt) = length(t.body.x - a.body.x, t.body.y - a.body.y)

/** radii(a, t) for a ship or fighter target (a fighter: its collision radius). */
internal fun VanillaSim.radii(a: Agent, t: Tgt): Float = t.agent?.let { radii(a, it) } ?: (a.ship.collisionRadius + t.ship.collisionRadius)

/** Closing speed of [t] on [a] (positive: approaching). */
internal fun VanillaSim.closing(t: Tgt, a: Agent): Float {
    val dx = a.body.x - t.body.x; val dy = a.body.y - t.body.y
    val d = max(1e-3f, length(dx, dy))
    return ((t.body.vx - a.body.vx) * dx + (t.body.vy - a.body.vy) * dy) / d
}

/** Its hull level now: a fighter's hit points over its maximum. */
internal fun VanillaSim.hullLevelOf(t: Tgt): Float {
    val ag = t.agent
    if (ag != null) return hullLevelOf(ag)
    val f = t.fighter!!
    return (f.hp / max(1f, f.maxHp)).coerceIn(0f, 1f)
}

/** [t]'s threat to [a] ([enemyThreat]; a fighter: its entry's aimed weight, [fighterEntry]). */
internal fun VanillaSim.enemyThreat(a: Agent, t: Tgt, d: Float, time: Float): Float =
    t.agent?.let { enemyThreat(a, it, d, time) } ?: kotlin.math.abs(fighterEntry(a, t.fighter!!.index, time))

/** [bearingRate] to a ship. */
internal fun VanillaSim.bearingRate(a: Agent, e: Agent): Float = bearingRate(a, tgt(a, e))

/** [leadBearing] to a ship. */
internal fun VanillaSim.leadBearing(a: Agent, e: Agent, proj: Float = a.info?.projectileSpeed ?: 10000f): Float = leadBearing(a, tgt(a, e), proj)

/** [aheadOfFriends]: never vs a fighter (it is smaller than any ship: N.java:236-306, RC7). */
internal fun VanillaSim.aheadOfFriends(a: Agent, t: Tgt): Boolean = t.agent?.let { aheadOfFriends(a, it) } ?: false

/** AI Tweaks' facing vs a ship target; vs a fighter vanilla's [current]. */
internal fun VanillaSim.aitOverrideFacing(a: Agent, t: Tgt, current: Float): Float = t.agent?.let { aitOverrideFacing(a, it, current) } ?: current
