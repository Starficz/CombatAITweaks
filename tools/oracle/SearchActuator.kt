package org.starficz.combataitweaks.oracle

// Offline only. What the draft-3 search (brief B) needs from the executor's sim side (brief A, DirectController on
// vv-exec): its actions are the executor's [DirectAction] (plan/DirectAction.kt, vv-exec cb7992f), with the executor's
// names and types (MoveDir, Cover, FireStance, FluxMode SHIELD / BLEED / VENT, MissileLaunch(slotId, time, target),
// ship ids as strings, host time). The executor implements [SearchActuator]; the coordinator reconciles the two.
//
// Nothing here runs a sim: no implementation exists on this branch, and no search runs on a stand-in.

import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.DirectAction
import org.starficz.combataitweaks.plan.MissileLaunch
import org.starficz.combataitweaks.plan.MoveDir
import org.starficz.combataitweaks.sim.VanillaSim

/**
 * Direction codes: code k = [MoveDir] ordinal k = k x 45 degrees counter-clockwise from the nose (Starsector's sense:
 * left of the nose is facing + 90). The executor flies true 45-degree angles relative to the facing (PWM of the
 * thrust commands).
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

    fun move(code: Int): MoveDir = MoveDir.entries[code]
}

/** What the search needs from the executor's sim side. */
internal interface SearchActuator {
    /** The CAT side's policy in every search sim: the executor's controller (no stand-in). */
    val policy: CatPolicy

    /**
     * [a]'s best-dps angle: the offset from its nose, degrees counter-clockwise, that puts the most non-PD, non-missile
     * dps on a target (brief A §2, assumption 3; the same function as the game's).
     */
    fun bestDpsAngle(run: VanillaSim.Run, a: VanillaSim.Agent): Float

    /**
     * The executor's "in range" of [a] on [e], centre to centre (weapon range + both targeting ellipses - the buffer,
     * brief A assumption 4): the start time's reach (decision A5).
     */
    fun inRange(run: VanillaSim.Run, a: VanillaSim.Agent, e: VanillaSim.Agent): Float

    /** How many facing choices the coverage rule offers [a] on [target] (ship id) now: 1 (no choice) or 3 (Cover). */
    fun coverChoices(run: VanillaSim.Run, a: VanillaSim.Agent, target: String?): Int

    /** Whether [a] is flown by the executor (a live CAT ship it controls). */
    fun controls(run: VanillaSim.Run, a: VanillaSim.Agent): Boolean

    /** Flies [action] on [a] in [run] from step [i] (its next) held until step [end]. */
    fun apply(run: VanillaSim.Run, a: VanillaSim.Agent, action: DirectAction, i: Int, end: Int)

    /** [a]'s missile weapons now (live ammo; [MissileWeapon.slotId] the launch's slot). */
    fun missiles(run: VanillaSim.Run, a: VanillaSim.Agent): List<MissileWeapon>

    /**
     * Seconds from launch to arrival at its target of each missile [launch] fired in [run] (empty: not fired, late
     * launches dropped by the executor; NaN: no arrival yet, or the missile died first): the measured flight times
     * (§4.3b).
     */
    fun arrivals(run: VanillaSim.Run, launch: MissileLaunch): FloatArray
}
