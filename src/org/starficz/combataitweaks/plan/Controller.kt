package org.starficz.combataitweaks.plan

// Pure: no game API. v4's one low-level controller seam (docs/v4-design.md §8.1, "one controller"): the intent and the
// ship / field state in, per-frame commands out. The frame AI (FrameAI.move) and the sim's CAT steering
// (VanillaSim.CatSteering.move) both call it, so a learned policy later drops into both places at once.

/** The intent the controller flies (the tactical layer's, or v3's orders read as one). Stances: [PRESS], [HOLD], [BACK]. */
class ControlIntent {
    /** [PRESS], [HOLD] or [BACK]. */
    var stance = PRESS
    /** Its target as an index into the host's [SteerView] (-1: none). */
    var target = -1
    /** 0 normal, 1 bleed, 2 vent now (v4's FluxUse order). */
    var flux = 0
    /** Use its mobility system now. */
    var sys = false
    /** The fleet layer's goal code (plan2 Goal.code; 0: ENGAGE / none). */
    var goal = 0
    // the tactical goal (#3 [GoalController], [TacticalGoal]; docs/oracle-design.md §4.1-4.4): the defaults are "none", and
    // the other controllers read none of it
    /** [TacticalGoal.band]; [TacticalGoal.NONE]: fly [stance] at [ControlInput.range]. */
    var band = TacticalGoal.NONE
    var side = TacticalGoal.AUTO
    /** The flank's ally as an index into the host's [SteerView] (-1: none named: [GoalController.autoAlly]). */
    var ally = -1
    var disengage = TacticalGoal.ALLIES
    var face = TacticalGoal.FACE_HOST
    var fire = TacticalGoal.FIRE_ALL
    var shieldPosture = TacticalGoal.SHIELD_DEFAULT

    /** No goal: the goal fields back to their defaults. */
    fun clearGoal() {
        band = TacticalGoal.NONE; side = TacticalGoal.AUTO; ally = -1; disengage = TacticalGoal.ALLIES; face = TacticalGoal.FACE_HOST; fire = TacticalGoal.FIRE_ALL
        shieldPosture = TacticalGoal.SHIELD_DEFAULT
    }

    companion object {
        const val PRESS = 0
        const val HOLD = 1
        const val BACK = 2
    }
}

/**
 * The state a controller reads, filled by its host each time it is asked. The field is [view] (everyone's motion,
 * [SteerView]) with the ship at [self]; the rest is the ship's own state. Levels are 0..1 shares of max.
 */
class ControlInput {
    val intent = ControlIntent()
    var view: SteerView? = null
    var self = -1
    /** Centre distance the stance holds from the target (approach range plus any stand-off), as the host resolved it. */
    var range = 0f
    var maxSpeed = 0f
    /** Seconds since the snapshot (the sim) or game time (the frame AI). */
    var time = 0f
    /** Seconds the ship has held its current stance. */
    var since = 0f
    var flux = 0f; var hardFlux = 0f; var hull = 1f
    var shieldUp = false; var venting = false; var overloaded = false; var sysReady = false
    /** The controllers' scratch (one input per host and thread). */
    val scratch = FloatArray(4)
    // the goal controller's extra inputs ([GoalController]; the others ignore them)
    /** Its approach range on the target (centre distance, Pursuit.approachDistance), without any stand-off. */
    var approach = 0f
    /** Its CAT facing inputs (weapons, front shield, incoming fire) for the facing modes; null: none. */
    var facingShip: FacingShip? = null
    /** The target's stable key for the facing's hysteresis ([FacingShip.forTarget]): the sim's agent index, the game's hash. */
    var targetKey = -1
    /** Re-choose the facing now (the steering's cadence); else hold the last choice's offset from the target's bearing. */
    var chooseFacing = true
}

/**
 * One controller decision. Every channel has a "leave" value: the host's own rule decides it (today the shield, vent,
 * system and weapons rules stay in their hosts; implementation #1 drives the engines only).
 */
class ControlCommands {
    /** Desired velocity (su/s; NaN: none); the host's thrust controller turns it into engine commands. */
    var vx = Float.NaN; var vy = Float.NaN
    /** Desired facing (degrees; NaN: the host's / vanilla's). */
    var heading = Float.NaN
    /** Engine commands as [Thrust] bits (-1: derive them from [vx], [vy]). A learned policy sets these directly. */
    var thrust = -1
    /** Turn: -1 right, 0 none, 1 left, [LEAVE] the host's. */
    var turn = LEAVE
    /** Shield: 0 down, 1 up, [LEAVE] the host's rule. */
    var shield = LEAVE
    /** Shield facing (degrees; NaN: the host's aim). */
    var shieldFacing = Float.NaN
    /** Vent: 0 hold, 1 vent now, [LEAVE] the host's rule. */
    var vent = LEAVE
    /** System: 0 hold, 1 use now, [LEAVE] the host's rule. */
    var system = LEAVE
    /** Fire groups allowed to fire (bit per group; [LEAVE]: autofire as the host runs it). */
    var groups = LEAVE
    /** A facing the controller owns (degrees; NaN: the host's, vanilla's or catFacing): the host turns the ship to it. */
    var facing = Float.NaN
    /** Fire discipline ([TacticalGoal.FIRE_ALL]..: [FireHold] per weapon); [LEAVE]: everything fires as the host runs it. */
    var fire = LEAVE
    /** The shield rule's posture ([TacticalGoal.SHIELD_DEFAULT]..: [CatShield]'s posture forms); [LEAVE]: CAT's rule. */
    var shieldPosture = LEAVE

    fun reset() {
        vx = Float.NaN; vy = Float.NaN; heading = Float.NaN; thrust = -1; turn = LEAVE; shield = LEAVE
        shieldFacing = Float.NaN; vent = LEAVE; system = LEAVE; groups = LEAVE; facing = Float.NaN; fire = LEAVE
        shieldPosture = LEAVE
    }

    companion object { const val LEAVE = -2 }
}

/** The seam: one ship's per-frame commands from its intent and state. Implementations are stateless or per host. */
interface ShipController {
    val name: String
    /** Only the detached runner may select it; the frame AI refuses it. */
    val offlineOnly: Boolean get() = false
    /**
     * The host flies the ship by its own vanilla AI with the intent applied (no per-frame [control] call): the sim's
     * vanilla mimic. Only a host that has a vanilla AI to hand the ship to supports it (the sim).
     */
    val hostFlown: Boolean get() = false
    /** It flies the tactical goal ([ControlIntent]'s goal fields, [GoalController]): the hosts fill them and its inputs. */
    val flyGoals: Boolean get() = false
    /** Fills [out] (reset first) for [inp]. */
    fun control(inp: ControlInput, out: ControlCommands)
}

/**
 * Implementation #1: today's CAT press / hold / back steering, the shared [Steer] on the host's view, advancing on the
 * target at [ControlInput.range] or retreating under [ControlIntent.BACK]. Engines only: shield, vent, system and
 * weapons are left to the hosts' rules (CAT's shield rule, the vent orders, the mobility orders, autofire).
 */
object CatSteerController : ShipController {
    override val name = "cat"
    override fun control(inp: ControlInput, out: ControlCommands) {
        out.reset()
        val v = inp.view ?: return
        val buf = inp.scratch
        val mode = if (inp.intent.stance == ControlIntent.BACK) SteerMode.RETREAT else SteerMode.ADVANCE
        Steer.velocity(v, inp.self, mode, inp.intent.target, inp.range, inp.maxSpeed, buf)
        out.vx = buf[0]; out.vy = buf[1]; out.heading = buf[2]
    }
}

/**
 * Implementation #2, offline only: the vanilla mimic flies the intent (VanillaSim: the ship goes to the mimic's own
 * AI, its target held as an ordered one and vanilla's back-off flag set under BACK for the decision window, the vent,
 * bleed and system of the intent applied at t = 0; after the window vanilla decides). A stand-in for the learned
 * controller, never the game's: the frame AI refuses it.
 */
object MimicController : ShipController {
    override val name = "mimic"
    override val offlineOnly = true
    override val hostFlown = true
    override fun control(inp: ControlInput, out: ControlCommands) { out.reset() }
}

object Controllers {
    /** Every controller by name (the replay's REPLAY_V4_CTRL). */
    val all: List<ShipController> = listOf(CatSteerController, MimicController, GoalController)
    fun byName(name: String?): ShipController = all.firstOrNull { it.name == name } ?: CatSteerController
    /** The frame AI's controller: never an offline-only one. */
    fun inGame(c: ShipController): ShipController = if (c.offlineOnly) CatSteerController else c
}

/**
 * One frame of one ship for the future learner (§8.1 pipeline step 1; the sim logs it, the PatchLib decision logger
 * will log the game's): the state features ([ControlFeatures.NAMES], in that order), the intent, and the commands
 * flown. Commands from the sim are read off the ship's motion and state over the step: the engine bits whose next
 * velocity is closest to the one it reached ([Thrust.choose]), the turn's sign, the shield, a vent or system start.
 */
data class ControlRecord(
    val snapTime: Float, val id: String, val time: Float,
    /** Who flew it: a [ShipController.name], or "vanilla" for the mimic's own ships. */
    val controller: String,
    val stance: Int, val target: String?, val flux: Int, val sys: Boolean,
    val x: FloatArray,
    val thrust: Int, val turn: Int, val shield: Boolean, val vent: Boolean, val system: Boolean,
    /** Fire groups that fired (bits; -1: not recorded by this host). */
    val groups: Int = -1,
) {
    fun json(): String {
        val sb = StringBuilder(256)
        sb.append("{\"s\":").append(r2(snapTime)).append(",\"id\":\"").append(id).append("\",\"t\":").append(r2(time))
            .append(",\"c\":\"").append(controller).append("\",\"i\":[").append(stance).append(',').append(flux).append(',')
            .append(if (sys) 1 else 0).append("],\"tg\":").append(if (target == null) "null" else "\"$target\"").append(",\"x\":[")
        for (k in x.indices) { if (k > 0) sb.append(','); sb.append(Math.round(x[k] * 1000f) / 1000f) }
        sb.append("],\"y\":[").append(thrust).append(',').append(turn).append(',').append(if (shield) 1 else 0).append(',')
            .append(if (vent) 1 else 0).append(',').append(if (system) 1 else 0).append(',').append(groups).append("]}")
        return sb.toString()
    }

    private fun r2(v: Float) = Math.round(v * 100f) / 100f

    override fun equals(other: Any?) = other is ControlRecord && json() == other.json()
    override fun hashCode() = json().hashCode()
}

/** The learner's per-frame state features (§8.1 inputs), ship frame where a direction matters. */
object ControlFeatures {
    val NAMES = listOf(
        // own state
        "flux", "hard", "hull", "speed", "vFwd", "vSide", "shield", "venting", "overloaded", "sysReady", "since",
        // the target, in the ship's frame: distance over gun reach, bearing (cos, sin), its facing relative to the
        // bearing back to us (cos), its flux and hull, closing speed over top speed
        "tgtGap", "tgtCos", "tgtSin", "tgtFaceCos", "tgtFlux", "tgtHull", "tgtClosing",
        // the field: nearest enemy gap over its reach, enemies whose reach covers it, raw landed on it in the last second
        // over max hull, the planner's forecast of fire landing in the next 1 / 2 / 4 s (1, 0, -1 unknown)
        "nearGap", "inReachN", "rawRecent", "fc1", "fc2", "fc4",
    )
}
