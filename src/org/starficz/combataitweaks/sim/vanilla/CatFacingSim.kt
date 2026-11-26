package org.starficz.combataitweaks.sim.vanilla

import org.starficz.combataitweaks.plan.Facing
import org.starficz.combataitweaks.plan.FacingShip
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.angleOf
import org.starficz.combataitweaks.sim.model.FireMode
import org.starficz.combataitweaks.sim.model.ShieldKind

/**
 * CAT's facing ([Facing], [org.starficz.combataitweaks.config.Tuning.catFacing]) for the sim's CAT ships: the same
 * scorer the frame AI runs, filled from the agents. Re-chosen at the steering's cadence, held (as an offset from the
 * target's bearing) between.
 */
internal class CatFacingSim(private val sim: VanillaSim) {
    private val agents = sim.agents
    private val ships = arrayOfNulls<FacingShip>(agents.size)
    /** Each agent's non-PD sustained dps and gun reach (constant over the run), for the incoming fire by bearing. */
    private val dps = FloatArray(agents.size) { k ->
        agents[k].shooter?.weapons?.filter { !it.pd }?.sumOf { it.sustainedDps.toDouble() }?.toFloat() ?: 0f
    }

    private fun ship(a: Agent): FacingShip = ships[a.index] ?: build(a).also { ships[a.index] = it }

    private fun build(a: Agent): FacingShip {
        val ws = a.shooter?.weapons ?: emptyList()
        val s = FacingShip(ws.size, agents.size)
        for (w in ws) {
            if (w.pd || w.noAim) continue
            val beam = w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM
            s.addWeapon(w.slotAngle, w.arc, w.sustainedDps, if (beam) 0f else w.speed, w.turnRate, w.range)
        }
        val d = a.def
        s.frontShield = d != null && d.shield == ShieldKind.FRONT
        s.shieldArc = d?.shieldArc ?: 0f
        s.shieldOffset = d?.shieldOffset ?: 0f
        s.radius = a.ship.collisionRadius
        return s
    }

    /**
     * The heading [a] turns to toward target [t] (an agent index): chosen anew when [choose] (the steering's cadence),
     * else the held offset; NaN when it has nothing to aim (no weapons).
     */
    fun heading(a: Agent, t: Agent, choose: Boolean): Float {
        val s = ship(a)
        if (s.n == 0) return Float.NaN
        val b = a.body; val tb = t.body
        if (!choose && s.forTarget == t.index) return Facing.held(s, b.x, b.y, tb.x, tb.y)
        prepare(a, s)
        return Facing.choose(s, b.x, b.y, b.vx, b.vy, b.facing, t.index, tb.x, tb.y, tb.vx, tb.vy, t.ship.collisionRadius)
    }

    /** [a]'s facing inputs with this step's turning and incoming fire ([prepare]): the goal controller's facing modes. */
    fun prepared(a: Agent): FacingShip = ship(a).also { prepare(a, it) }

    /** [a]'s facing inputs as they are (its last choice's hysteresis: [Facing.held]); null before the first. */
    fun of(a: Agent): FacingShip? = ships[a.index]

    /** [a]'s turning now, and the fire reaching it by bearing (front shields only: the facing's cover term). */
    private fun prepare(a: Agent, s: FacingShip) {
        val b = a.body
        s.maxTurnRate = a.lim.maxTurnRate; s.turnAccel = a.lim.turnAcceleration
        s.clearThreats()
        if (s.frontShield) for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !sim.alive(e) || dps[e.index] <= 0f) continue
            val dx = b.x - e.body.x; val dy = b.y - e.body.y
            val reach = e.ship.gunReach + e.ship.collisionRadius + a.ship.collisionRadius
            if (dx * dx + dy * dy > reach * reach) continue
            s.addThreat(angleOf(-dx, -dy), dps[e.index])
        }
    }
}
