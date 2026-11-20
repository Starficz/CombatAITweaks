package org.starficz.combataitweaks.sim.weapons

import kotlin.math.min

/**
 * A weapon mount's turn rate as vanilla's turret tracker sets it each frame (translation of obfuscated code:
 * combat.entities.ship.A.C.super(ship, weapon, tracker, slot, rate, idle), C.java:47-77, RC4; called from
 * J.java:803-815 with the spec's turn rate and idle = the fire tracker's idle state, 0 while disabled):
 * - [rate] is the spec's turn rate with the ship's weapon turn rate bonus (beams: the beam one) applied;
 * - a missile hardpoint doesn't turn (0), unless the hull has MISSILE_HARDPOINTS_ROTATE and the slot points within
 *   90 degrees of the bow;
 * - a hardpoint (a slot neither turret nor hidden) turns at a quarter, capped at 360 unless the weapon has the
 *   NO_TURN_RATE_BOOST_WHEN_IDLE hint (vanilla's quirk: the hint lifts the cap), idle or not;
 * - a turret (or hidden slot) turns at 5x, capped at 360, while idle (not charging, firing or cooling down), unless
 *   it has that hint; at [rate] otherwise.
 * The live WeaponAPI.getTurnRate() reads the tracker's current value: the idle rate most of the time (83 % of
 * captured samples, capture audit 2026-11-20), which the sim then used while firing too. A setTurnRateOverride wins
 * over both (no vanilla script calls it).
 */
object TurretRate {
    /** The idle boost on turrets, and the cap on it. */
    private const val IDLE_MULT = 5f
    private const val CAP = 360f
    /** A hardpoint's share of the rate. */
    private const val HARDPOINT_MULT = 0.25f

    /** The rate while charging, firing or cooling down. */
    fun steady(rate: Float, missileLocked: Boolean, hardpoint: Boolean, noIdleBoost: Boolean): Float = when {
        missileLocked -> 0f
        hardpoint -> (rate * HARDPOINT_MULT).let { if (it > CAP && !noIdleBoost) CAP else it }
        else -> rate
    }

    /** The rate while idle. */
    fun idle(rate: Float, missileLocked: Boolean, hardpoint: Boolean, noIdleBoost: Boolean): Float = when {
        missileLocked || hardpoint || noIdleBoost -> steady(rate, missileLocked, hardpoint, noIdleBoost)
        else -> min(rate * IDLE_MULT, CAP)
    }

    /**
     * The rate of a mount with [steady] and [idle] rates (idle <= 0: older snapshots, one rate), [cycling] or not
     * (charging, firing or cooling down).
     */
    fun now(steady: Float, idle: Float, cycling: Boolean): Float = if (cycling || idle <= 0f) steady else idle
}
