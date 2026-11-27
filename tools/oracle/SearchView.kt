package org.starficz.combataitweaks.oracle

// Offline only. A plain view of a run's state at one decision point, all the draft-3 search's rules read (fights,
// focus assignment, direction order, vetoes): the pure parts take it, so they are tested without a sim. [of] reads it
// off a running sim; the best-dps angle comes from the executor ([SearchActuator.bestDpsAngle]).

import kotlin.math.hypot
import kotlin.math.max
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.vanilla.liveTarget

/** One ship (no fighters, no modules) at the decision point. Angles in degrees, Starsector's sense. */
internal class ShipView(
    /** Its agent index (the run's agent order, the same in every sim of a root). */
    val agent: Int,
    val id: String,
    val owner: Int,
    /** Flown by the executor (a CAT ship the search decides for). */
    val controlled: Boolean,
    /** Alive, and a combat ship (not nonCombat): an enemy to target, an ally whose fire counts. */
    val alive: Boolean,
    val x: Float, val y: Float, val vx: Float, val vy: Float, val facing: Float,
    val radius: Float,
    val maxSpeed: Float, val maxTurnRate: Float,
    /** Engine limits for the vetoes' path prediction (Motion.maxAccelToward's: forward, back, strafe factor). */
    val accel: Float = 0f, val decel: Float = 0f, val strafe: Float = 0f,
    /** Longest non-missile weapon range that can fire at ships (SimShip.gunReach). */
    val gunReach: Float,
    /** Gun dps: non-PD, non-missile sustained (the assignment's, decision A1; [SearchDrive.gunDps]). */
    val dps: Float,
    /** Effective hit points now (the Lanchester value's, [Lanchester.agentHp]). */
    val effHp: Float,
    /** Best-dps angle, degrees from the nose (executor); 0 for ships it doesn't fly. */
    val bestDps: Float = 0f,
    /** Its ship target now (agent index, -1 none): vanilla's for ships the search doesn't fly. */
    val target: Int = -1,
    /** Base top speed, without its mobility system (the assignment's start time, decision A5). */
    val baseSpeed: Float = maxSpeed,
)

/** A hulk or asteroid: position, velocity, radius. */
internal class ObstacleView(val x: Float, val y: Float, val vx: Float, val vy: Float, val r: Float)

internal class SearchView(val time: Float, val ships: List<ShipView>, val obstacles: List<ObstacleView> = emptyList()) {
    private val byAgent = HashMap<Int, ShipView>().apply { for (s in ships) put(s.agent, s) }
    fun ship(agent: Int): ShipView = byAgent[agent] ?: error("no ship $agent in the view")
    fun has(agent: Int): Boolean = agent in byAgent

    /** The controlled ships, in agent order. */
    val controlled: List<ShipView> get() = ships.filter { it.controlled && it.alive }

    /** [a]'s live enemies. */
    fun enemies(a: ShipView): List<ShipView> = ships.filter { it.alive && it.owner != a.owner && it.owner in 0..1 }

    /** [a]'s live allies (itself excluded), the ships the search doesn't fly among them. */
    fun allies(a: ShipView): List<ShipView> = ships.filter { it.alive && it.owner == a.owner && it.agent != a.agent }

    companion object {
        /** Surface-to-surface gap. */
        fun gap(a: ShipView, e: ShipView): Float = hypot(a.x - e.x, a.y - e.y) - a.radius - e.radius

        /** In [a]'s fight (§5.4, v4's rule): within the longer gun reach plus [time] s of closing at both top speeds. */
        fun near(a: ShipView, e: ShipView, time: Float): Boolean =
            gap(a, e) <= max(a.gunReach, e.gunReach) + (a.maxSpeed + e.maxSpeed) * time

        /**
         * [run]'s state now: its ships ([VanillaSim.agents]) with [dps] by agent index (guns only), [controls] and
         * [bestDps] from the executor; the field's hulks as obstacles (no asteroids in the sim: decision M6).
         */
        fun of(run: VanillaSim.Run, dps: FloatArray, controls: (VanillaSim.Agent) -> Boolean, bestDps: (VanillaSim.Agent) -> Float): SearchView {
            val sim = run.sim
            val ships = sim.agents.map { a ->
                val ctl = controls(a)
                val b = a.body
                val t = if (run.next == 0) sim.liveTarget(a) ?: -1 else a.target
                ShipView(a.index, a.id, a.owner, ctl, sim.alive(a) && a.info?.nonCombat != true, b.x, b.y, b.vx, b.vy, b.facing,
                    a.ship.collisionRadius, a.lim.maxSpeed, a.lim.maxTurnRate, a.lim.acceleration, a.lim.deceleration,
                    a.lim.strafeFactor, a.ship.gunReach, dps[a.index], Lanchester.agentHp(run, a), if (ctl) bestDps(a) else 0f, t,
                    a.baseLim.maxSpeed)
            }
            val f = sim.field
            val obs = (0 until f.n).map { ObstacleView(f.x[it], f.y[it], f.vx[it], f.vy[it], f.r[it]) }
            return SearchView(run.next * DT, ships, obs)
        }
    }
}
