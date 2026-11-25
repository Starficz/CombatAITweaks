package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.vanilla.*

// Pure: no game API. The learned micro-controller's seam in the vanilla-mimic sim (docs/v4-design.md §8.1; the
// controller itself is in ml/): one vanilla ship whose movement, shield, vent and mobility system are overridden per
// channel while everything else (targeting, the attack module, autofire, the other systems) stays the mimic's.
// A minimal stand-in for v4's plan/Controller.kt seam (vv-v4); merge the two later.

/**
 * One controlled ship's channel commands. [LEAVE] on a channel: the mimic's own rule decides it. The controller sets
 * them in [decide], which the sim calls on the ship's decision cadence ([period]) once its target for the step is known.
 */
class ShipOverride(val shipId: String, val period: Float = 0.5f) {
    /** [LEAVE], 0..7: thrust toward the bearing to its target + k x 45° (counter-clockwise), [HOLD]: brake. */
    @JvmField var move = LEAVE
    /** [LEAVE] (the mimic's shield AI), 0 down, 1 up. */
    @JvmField var shield = LEAVE
    /** [LEAVE] (the mimic's vent module), 0 never, 1 vent now (when it can). */
    @JvmField var vent = LEAVE
    /** [LEAVE] (the mimic's system AI), 0 hold, 1 use when ready. Mobility systems only; others stay the mimic's. */
    @JvmField var system = LEAVE
    /** The controller: called on the cadence with the sim, the ship and the time; sets the channels above. */
    internal var decide: ((VanillaSim, Agent, Float) -> Unit)? = null
    internal var index = -1
    internal var nextAt = 0f
    /**
     * The mimic's own command this step, read before the channels override it (an input to the controller: what
     * vanilla would do now): thrust bits as forward / sideways (+1 forward / left), brake, the facing it wants
     * (degrees), and whether it was read this step ([mimicAt] the time; NaN: none yet).
     */
    @JvmField var mimicFx = 0f
    @JvmField var mimicSx = 0f
    @JvmField var mimicDecel = false
    @JvmField var mimicFacing = Float.NaN
    @JvmField var mimicAt = Float.NaN

    companion object {
        const val LEAVE = -2
        const val HOLD = 8
    }
}

/** The controlled agent when [a] is it and alive. */
internal fun VanillaSim.overrideOf(a: Agent): ShipOverride? = shipOverride?.takeIf { it.index == a.index }

/** Runs the controller when its next decision is due (from the movement hook, or after the ship's own decisions). */
internal fun VanillaSim.overrideDecide(a: Agent, time: Float) {
    val ov = overrideOf(a) ?: return
    if (time + 1e-4f < ov.nextAt) return
    ov.nextAt = time + ov.period
    ov.decide?.invoke(this, a, time)
    // a vent command starts now when it can
    val st = a.stepper ?: return
    val def = a.def ?: return
    if (ov.vent == 1 && !a.down() && def.canVent && st.flux > 0.02f * st.maxFlux) st.vent()
}

/** The movement channel: replaces the maneuver's thrust with the commanded direction (the facing stays the mimic's). */
internal fun VanillaSim.overrideMove(a: Agent, cmd: VanillaSim.Cmd, time: Float, wantFacing: Float = Float.NaN) {
    val ov = overrideOf(a) ?: return
    ov.mimicFx = (if (cmd.fwd) 1f else 0f) - (if (cmd.back) 1f else 0f)
    ov.mimicSx = (if (cmd.left) 1f else 0f) - (if (cmd.right) 1f else 0f)
    ov.mimicDecel = cmd.decel; ov.mimicFacing = wantFacing; ov.mimicAt = time
    overrideDecide(a, time)
    if (ov.move == ShipOverride.LEAVE) return
    cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false
    if (ov.move == ShipOverride.HOLD) { cmd.decel = true; cmd.jetHeading = Float.NaN; return }
    val h = overrideBearing(a) + 45f * ov.move
    moveInDirection(a, h, cmd)
    cmd.jetHeading = h
}

/** The bearing the movement directions are relative to: its target's, else the nearest enemy's, else its facing. */
internal fun VanillaSim.overrideBearing(a: Agent): Float {
    val t = overrideTarget(a)
    return if (t == null) a.body.facing else angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
}

/** Its target (the mimic's pick), else the nearest live enemy ship; null: none. */
internal fun VanillaSim.overrideTarget(a: Agent): Agent? {
    if (a.target >= 0 && alive(agents[a.target])) return agents[a.target]
    var best: Agent? = null; var bd = Float.MAX_VALUE
    for (e in agents) if (e.owner != a.owner && e.owner in 0..1 && alive(e)) {
        val d = dist(a, e)
        if (d < bd) { bd = d; best = e }
    }
    return best
}

/** The shield channel, after the mimic's shield AI ran (an overload or vent keeps it down). */
internal fun VanillaSim.overrideShield(a: Agent) {
    val ov = overrideOf(a) ?: return
    if (ov.shield == ShipOverride.LEAVE) return
    val st = a.stepper ?: return
    if (a.def?.shield == ShieldKind.NONE || a.down()) return
    st.shieldDown = ov.shield == 0
}

/** The vent channel owns venting: the mimic's vent module stands down. */
internal fun VanillaSim.overrideOwnsVent(a: Agent): Boolean = overrideOf(a)?.let { it.vent != ShipOverride.LEAVE } == true

/**
 * The system channel for a mobility system (the mimic's [mobilityAI] otherwise): true when it took the decision.
 * Use: when ready, not down, and the flux allows it; a running system runs out on its own.
 */
internal fun VanillaSim.overrideMobility(a: Agent, run: org.starficz.combataitweaks.sim.systems.MobilityRun, time: Float): Boolean {
    val ov = overrideOf(a) ?: return false
    if (ov.system == ShipOverride.LEAVE) return false
    if (ov.system == 1 && !run.on && run.ready() && !a.down()) {
        val st = a.stepper
        if (st == null || st.flux + run.info.fluxPerUse <= st.maxFlux) {
            if (run.info.fluxPerUse > 0f) st?.addFlux(run.info.fluxPerUse)
            run.use(); a.sysStarts += time
        }
    }
    return true
}
