package org.starficz.combataitweaks.plan

// Pure: no game API. The actuator interface between the oracle's search (vv-search) and the executor, controller #4
// DirectController (docs/oracle-design.md §4 draft 3, §4.3b, §5.4; brief A). The search fills one [DirectAction] per
// CAT ship at each decision point; both hosts (the sim's CatSteering and the game's FrameAI) fly it until the next one.
// Only the interface lives here so far: the controller itself waits on the F1-F4 questions (scratchpad exec/STATE.md).

/**
 * Movement (§4.1): one of 8 thrust directions relative to the ship's facing at each frame (the direction turns with the
 * ship). [thrust] is the engine command set as [Thrust] bits; the diagonals give both commands. Always thrusting: there
 * is no "none".
 */
enum class MoveDir(val thrust: Int) {
    FORWARD(Thrust.ACCELERATE),
    FORWARD_LEFT(Thrust.ACCELERATE or Thrust.LEFT),
    LEFT(Thrust.LEFT),
    BACK_LEFT(Thrust.BACKWARDS or Thrust.LEFT),
    BACK(Thrust.BACKWARDS),
    BACK_RIGHT(Thrust.BACKWARDS or Thrust.RIGHT),
    RIGHT(Thrust.RIGHT),
    FORWARD_RIGHT(Thrust.ACCELERATE or Thrust.RIGHT),
}

/**
 * Facing (§4.2): which end to cover when 2 or more enemies in range span wider than the shield arc. Ignored otherwise
 * (1 enemy in range: face it at the best-dps angle; a narrower spread: face the middle).
 */
enum class Cover { LEFT, MIDDLE, RIGHT }

/** Fire discipline (§4.3), by autofire groups. Missiles are never on autofire; point defense fires in every stance. */
enum class FireStance { ALL, EFFICIENT, HOLD }

/** Flux (§4.5, brief assumption 5): for the whole step the shield is up (CAT's shield rule) or down (bleed); or vent now. */
enum class FluxMode { SHIELD, BLEED, VENT }

/**
 * One missile launch on command (§4.3b): the weapon in slot [slotId] fires at [time] (host time: seconds since the
 * snapshot in the sim, combat time in the game) at the ship [target] (ship id), so a time-on-target salvo can be flown.
 */
class MissileLaunch(val slotId: String, val time: Float, val target: String)

/** One CAT ship's action from the search, held until the next decision. */
class DirectAction {
    var move = MoveDir.FORWARD
    var cover = Cover.MIDDLE
    var fire = FireStance.EFFICIENT
    var flux = FluxMode.SHIELD
    /** Use the mobility system now (a no-op when it isn't ready); false: hold it. */
    var system = false
    /** Focus target (ship id): movement, facing and the efficiency test are judged on it. */
    var target: String? = null
    /** Launches still to fly, in time order; the controller drops each once fired. */
    val launches = ArrayList<MissileLaunch>()

    /** A compact code for logs: move, cover, fire, flux, system, then the launch count. */
    fun code(): String = "m${move.ordinal}c${cover.ordinal}f${fire.ordinal}x${flux.ordinal}s${if (system) 1 else 0}l${launches.size}"
}
