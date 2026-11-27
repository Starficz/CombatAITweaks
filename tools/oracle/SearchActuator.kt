package org.starficz.combataitweaks.oracle

// Offline only. The interface the draft-3 search (brief B) flies its actions through: the executor's sim side
// (brief A, DirectController on vv-exec) implements it. Defined here so the executor-independent parts can be built
// and tested first; the coordinator reconciles it with the executor's own (scratchpad/search/STATE.md).
//
// Nothing here runs a sim: no implementation exists on this branch, and no search runs on a stand-in.

import org.starficz.combataitweaks.sim.VanillaSim

/**
 * Thrust directions relative to the ship's facing (§4.1, brief A §1): code k is k x 45 degrees counter-clockwise from
 * the nose (Starsector's angle sense: left of the nose is facing + 90). Always thrusting: there is no "none".
 * Diagonals are two commands at once (forward or back, plus a strafe).
 */
internal object Dir {
    const val N = 8
    const val F = 0
    const val FL = 1
    const val L = 2
    const val BL = 3
    const val B = 4
    const val BR = 5
    const val R = 6
    const val FR = 7
    val NAMES = arrayOf("F", "FL", "L", "BL", "B", "BR", "R", "FR")

    /** Degrees from the nose (counter-clockwise). */
    fun rel(code: Int): Float = code * 45f

    /** The forward (+1 forward, -1 back, 0 none) and lateral (+1 left, -1 right, 0 none) commands of [code]. */
    fun forward(code: Int): Int = when (code) { F, FL, FR -> 1; B, BL, BR -> -1; else -> 0 }
    fun lateral(code: Int): Int = when (code) { L, FL, BL -> 1; R, FR, BR -> -1; else -> 0 }
}

/** Fire stance (§4.3): all, efficient only, hold (no flux-using weapon fires; point defense always does). */
internal enum class FireStance(val key: String) { ALL("all"), EFFICIENT("eff"), HOLD("hold") }

/** Flux for one step (§4.5, brief A assumption 5): shield up (CAT's shield rule), shield down the whole step, vent now. */
internal enum class FluxMode(val key: String) { UP("up"), DOWN("down"), VENT("vent") }

/** System (§4.6): hold or use now (CAT-controlled mobility systems; others stay with their AI). */
internal enum class SysMode(val key: String) { HOLD("hold"), USE("use") }

/** The facing rule's choice when it offers 3 (§4.2): cover the left end, the middle, the right end. */
internal enum class Cover(val key: String) { MIDDLE("mid"), LEFT("left"), RIGHT("right") }

/** One CAT ship's orders for one step (from a decision point to the next), every channel. */
internal class ShipOrder(
    /** Its focus target (agent index): movement, facing and efficiency are relative to it (brief A §7). */
    val target: Int,
    /** [Dir] code. */
    val dir: Int,
    val cover: Cover = Cover.MIDDLE,
    val fire: FireStance = FireStance.EFFICIENT,
    val flux: FluxMode = FluxMode.UP,
    val sys: SysMode = SysMode.HOLD,
)

/** One timed missile launch (§4.3b, brief A §4): weapon [weapon] (its index in the ship's shooter) of [ship] at [target] at step [step]. */
internal class MissileLaunch(val ship: Int, val weapon: Int, val target: Int, val step: Int)

/** What the search needs from the executor's sim side. */
internal interface SearchActuator {
    /**
     * [a]'s best-dps angle: the offset from its nose, degrees counter-clockwise, that puts the most non-PD, non-missile
     * dps on a target (brief A §2, assumption 3; once per ship per battle, the same function as the game's).
     */
    fun bestDpsAngle(run: VanillaSim.Run, a: VanillaSim.Agent): Float

    /** How many facing choices the coverage rule offers [a] on [target] now: 1 (no choice) or 3 ([Cover]). */
    fun coverChoices(run: VanillaSim.Run, a: VanillaSim.Agent, target: Int): Int

    /** Whether [a] is flown by the executor (a live CAT ship it controls). */
    fun controls(run: VanillaSim.Run, a: VanillaSim.Agent): Boolean

    /** Flies [order] on [a] in [run] from step [i] (its next) held until step [end]; directions relative to the facing as it turns. */
    fun apply(run: VanillaSim.Run, a: VanillaSim.Agent, order: ShipOrder, i: Int, end: Int)

    /** Queues [launch] (fired at its step, its target set for the missile). */
    fun launch(run: VanillaSim.Run, launch: MissileLaunch)

    /**
     * Seconds from launch to arrival at its target of each missile [launch] fired (NaN: no arrival yet, or the missile
     * died first): the salvo's measured flight times (§4.3b).
     */
    fun arrivals(run: VanillaSim.Run, launch: MissileLaunch): FloatArray
}
