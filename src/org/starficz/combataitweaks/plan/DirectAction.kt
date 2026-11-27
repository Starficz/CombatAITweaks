package org.starficz.combataitweaks.plan

// Pure: no game API. The actuator interface between the oracle's search (vv-search) and the executor, controller #4
// [DirectController] (docs/oracle-design.md §4 draft 3, §4.3b, §5.4; brief A). The search fills one [DirectAction] per
// CAT ship at each decision point; both hosts (the sim's CatSteering and the game's FrameAI) fly it until the next one.

/**
 * Movement (§4.1): one of 8 thrust directions relative to the ship's facing at each frame (the direction turns with the
 * ship), at [angle] = ordinal x 45 degrees counter-clockwise from the nose (the user: true angles, not the
 * hull-dependent sum of two commands). The controller holds the angle by pulse-width modulating the engine commands
 * ([ThrustPwm]). Always thrusting: there is no "none".
 */
enum class MoveDir {
    FORWARD, FORWARD_LEFT, LEFT, BACK_LEFT, BACK, BACK_RIGHT, RIGHT, FORWARD_RIGHT;

    /** Degrees counter-clockwise from the nose (left of the nose is +90). */
    val angle: Float get() = ordinal * 45f
}

/**
 * Facing (§4.2): which end to cover when 2 or more enemies in range span wider than the shield arc. Ignored otherwise
 * (1 enemy in range: face it at the best-dps angle; a narrower spread: face the middle).
 */
enum class Cover { LEFT, MIDDLE, RIGHT }

/**
 * Fire discipline (§4.3), by autofire groups only (the user, 2026-11-27): the ship's weapons are regrouped once into
 * [FireRole] groups; ALL autofires roles 1-3, EFFICIENT roles 1-2, HOLD role 1. Missiles (role 4) never autofire.
 */
enum class FireStance { ALL, EFFICIENT, HOLD }

/** Flux (§4.5, brief assumption 5): for the whole step the shield is up (CAT's shield rule) or down (bleed); or vent now. */
enum class FluxMode { SHIELD, BLEED, VENT }

/**
 * One missile launch on command (§4.3b): the weapon in slot [slotId] fires at [time] (host time: seconds since the
 * snapshot in the sim, combat time in the game) at the ship [target] (ship id), so a time-on-target salvo can be flown.
 * Not ready then: it fires at the first frame it can within [org.starficz.combataitweaks.config.DirectTuning.directLateWindow],
 * else it is dropped (both logged).
 */
class MissileLaunch(val slotId: String, val time: Float, val target: String)

/** One CAT ship's action from the search, held until the next decision. */
class DirectAction {
    var move = MoveDir.FORWARD
    var cover = Cover.MIDDLE
    var fire = FireStance.EFFICIENT
    var flux = FluxMode.SHIELD
    /** Use the mobility system at the action's start (a no-op when it isn't ready); false: hold it. */
    var system = false
    /** Focus target (ship id): movement, facing and the efficiency test are judged on it; null: the closest enemy. */
    var target: String? = null
    /** Launches to fly, in any order. */
    val launches = ArrayList<MissileLaunch>()
    /**
     * The parity test's schedule (host absolute time; NaN: none, the search's actions): from [testFrom] the direction
     * turns by the test knobs from [testBase] ([testMove]), and every missile weapon launches at each launch tick
     * ([testLaunchTick]) at the focus target.
     */
    var testFrom = Float.NaN
    var testBase = MoveDir.FORWARD

    /** A compact code for logs: move, cover, fire, flux, system, then the launch count. */
    fun code(): String = "m${move.ordinal}c${cover.ordinal}f${fire.ordinal}x${flux.ordinal}s${if (system) 1 else 0}l${launches.size}"

    fun copy(): DirectAction = DirectAction().also { c ->
        c.move = move; c.cover = cover; c.fire = fire; c.flux = flux; c.system = system; c.target = target
        c.launches.addAll(launches)
        c.testFrom = testFrom; c.testBase = testBase
    }

    companion object {
        /** The parity test's action from [org.starficz.combataitweaks.config.DirectTuning]'s test knobs (target: the closest enemy). */
        fun fromTuning(): DirectAction = DirectAction().also { a ->
            val t = org.starficz.combataitweaks.config.DirectTuning
            a.move = MoveDir.entries[t.directTestMove.toInt().coerceIn(0, 7)]
            a.cover = Cover.entries[t.directTestCover.toInt().coerceIn(0, 2)]
            a.fire = FireStance.entries[t.directTestFire.toInt().coerceIn(0, 2)]
            a.flux = FluxMode.entries[t.directTestFlux.toInt().coerceIn(0, 2)]
        }

        /**
         * The test launch tick in (prev, now] (absolute times; [from] the test's start), NaN: none
         * ([org.starficz.combataitweaks.config.DirectTuning.directTestLaunchEvery]).
         */
        fun testLaunchTick(from: Float, prev: Float, now: Float): Float {
            val e = org.starficz.combataitweaks.config.DirectTuning.directTestLaunchEvery
            if (e <= 0f || from.isNaN() || now < from) return Float.NaN
            val k = kotlin.math.floor((now - from) / e)
            val tick = from + k * e
            return if (tick > prev && k >= 1f) tick else Float.NaN
        }

        /** The test action's direction at [sinceStart] s after it began ([org.starficz.combataitweaks.config.DirectTuning.directTestEvery]). */
        fun testMove(base: MoveDir, sinceStart: Float): MoveDir {
            val t = org.starficz.combataitweaks.config.DirectTuning
            if (t.directTestEvery <= 0f || sinceStart < 0f) return base
            val k = (sinceStart / t.directTestEvery).toInt()
            return MoveDir.entries[(base.ordinal + k * t.directTestTurn.toInt()) % 8]
        }
    }
}
