package org.starficz.combataitweaks.plan

// Pure: no game API (docs/v3-design.md §14 "The CAT shield rule shared"). The frame AI (FrameAI.shields) and the sim
// (VanillaSim.catShield, CAT ships) both call it, as both steer with Steer.

import org.starficz.combataitweaks.config.GoalTuning
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.model.DT
import kotlin.math.min

/**
 * CAT's shield rule (the frame AI's, FrameAI.shields; the sim runs the same on its own state for CAT ships):
 *
 * - up when fire reaches the ship within the shield's raise time + [Tuning.shieldMargin] ([window]): fire it can see
 *   now (a hostile beam on it, a hostile missile that could reach it at its top speed ([missileNear]), a shot whose
 *   straight path passes within its radius + [Tuning.threatPad] ([shotPasses])) or fire the planner forecasts (shots not
 *   fired yet: [Forecast.fireIn] in the sim, the published orders' bins ([binsAny]) in game);
 * - a raised shield stays up at least [Tuning.minShieldUp] ([held]);
 * - otherwise down, so hard flux drains;
 * - the bleed branches ([Branch.BLEED_SHORT], [Branch.BLEED_LONG]) hold it down for their duration from the plan's
 *   start whatever the rule says ([bleeding]), then the rule takes over again.
 */
object CatShield {
    /** The planner's incoming-fire forecast bin (s): the orders' layout (Orders.INCOMING_BIN), which the sim mirrors. */
    const val INCOMING_BIN = 0.25f

    /** Seconds ahead the rule looks for fire: the shield's raise time + [Tuning.shieldMargin]. */
    fun window(unfoldTime: Float): Float = unfoldTime + Tuning.shieldMargin

    // the goal's shield posture (docs/oracle-design.md §4.4, [TacticalGoal.shield]): the rule's three parameters, CAT's for
    // [TacticalGoal.SHIELD_DEFAULT] (the forms above), GoalTuning's aggressive / conservative ones otherwise

    /** [window] under [posture]. */
    fun window(unfoldTime: Float, posture: Int): Float = when (posture) {
        TacticalGoal.SHIELD_AGGRESSIVE -> unfoldTime + GoalTuning.goalShieldAggMargin
        TacticalGoal.SHIELD_CONSERVATIVE -> unfoldTime + GoalTuning.goalShieldConsMargin
        else -> window(unfoldTime)
    }

    /** [held] under [posture]. */
    fun held(on: Boolean, sinceRaised: Float, posture: Int): Boolean = when (posture) {
        TacticalGoal.SHIELD_AGGRESSIVE -> on && sinceRaised < GoalTuning.goalShieldAggMinUp
        TacticalGoal.SHIELD_CONSERVATIVE -> on && sinceRaised < GoalTuning.goalShieldConsMinUp
        else -> held(on, sinceRaised)
    }

    /** The pad on the ship's radius a seen shot must pass within ([shotPasses], [missileNear]) under [posture]. */
    fun pad(posture: Int): Float = when (posture) {
        TacticalGoal.SHIELD_AGGRESSIVE -> GoalTuning.goalShieldAggPad
        TacticalGoal.SHIELD_CONSERVATIVE -> GoalTuning.goalShieldConsPad
        else -> Tuning.threatPad
    }

    /** A bleed branch's drop: [sincePlan] s after the plan's snapshot, with its duration [bleed] (0: none). */
    fun bleeding(sincePlan: Float, bleed: Float): Boolean = bleed > 0f && sincePlan >= 0f && sincePlan < bleed

    /** A shield raised [sinceRaised] s ago that is on ([on]) stays up for [Tuning.minShieldUp] (against chatter). */
    fun held(on: Boolean, sinceRaised: Float): Boolean = on && sinceRaised < Tuning.minShieldUp

    /** A hostile missile at ([dx], [dy]) from the ship could reach it (radius + pad [r]) within [window] at [maxSpeed]. */
    fun missileNear(dx: Float, dy: Float, maxSpeed: Float, window: Float, r: Float): Boolean {
        val reach = maxSpeed * window + r
        return dx * dx + dy * dy <= reach * reach
    }

    /**
     * A hostile shot at ([dx], [dy]) from the ship moving ([vx], [vy]) relative to it passes within [r] of its centre
     * within [window] seconds (straight path, closest approach clamped to the window).
     */
    fun shotPasses(dx: Float, dy: Float, vx: Float, vy: Float, window: Float, r: Float): Boolean {
        val v2 = vx * vx + vy * vy
        val t = if (v2 < 1f) 0f else (-(dx * vx + dy * vy) / v2).coerceIn(0f, window)
        val cx = dx + vx * t; val cy = dy + vy * t
        return cx * cx + cy * cy <= r * r
    }

    /**
     * The published orders' forecast ([bins] of [bin] s from the orders' snapshot, raw damage landing on the ship) has
     * fire in the bins from [age] to [age] + [window] (whole bins, both ends included): the frame AI's predicted fire.
     */
    fun binsAny(bins: FloatArray, age: Float, window: Float, bin: Float): Boolean {
        val from = (age / bin).toInt().coerceAtLeast(0)
        val to = ((age + window) / bin).toInt()
        for (k in from..min(to, bins.size - 1)) if (bins[k] > 0f) return true
        return false
    }

    /**
     * The planner's incoming fire for one ship as a sim's CAT shield rule reads it: the raw damage (all deliveries)
     * landing on it by each step ([raw], cumulative, as [org.starficz.combataitweaks.sim.VanillaSim.Result.rawAll]) in an
     * earlier sim of this ship's branch whose snapshot was [offset] s before this one's. The frame AI reads the same
     * thing (Orders.incoming: the newest sim's raw on the ship, in [bin] s bins), so a sim's CAT ship raises its shield
     * on what the planner will be forecasting at that moment, not on hits already in flight alone.
     */
    class Forecast(private val raw: FloatArray, private val offset: Float, private val bin: Float = INCOMING_BIN) {
        private val per = (bin / DT + 0.5f).toInt().coerceAtLeast(1)

        /**
         * Fire landing in the bins from [t] to [t] + [window] (seconds from this sim's snapshot) as the frame AI bins
         * it ([binsAny], the orders' bins as Planner.publish builds them); null when the earlier run no longer covers
         * [t] (the caller falls back to what it can see).
         */
        fun fireIn(t: Float, window: Float): Boolean? {
            val age = t + offset
            if (age < 0f) return null
            val from = (age / bin).toInt()
            if (from * per - 1 >= raw.size - 1) return null
            val to = ((age + window) / bin).toInt()
            for (k in from..to) {
                val end = min(raw.size - 1, (k + 1) * per - 1)
                val start = k * per - 1
                if (end < 0 || start >= raw.size - 1) break
                if (raw[end] - (if (start >= 0) raw[start] else 0f) > 0f) return true
            }
            return false
        }

        /**
         * Raw damage landing from [t] (seconds from this sim's snapshot) over [window] s in the earlier run, as
         * [Judge.ventGap] counts a vent window: the step at [t] through the step after [t] + [window], clipped to the
         * run's end ([Judge.windowRaw]). Null when the earlier run no longer covers [t] (no forecast: no decision).
         */
        fun rawIn(t: Float, window: Float): Float? {
            val age = t + offset
            if (age < 0f) return null
            val i = (age / DT + 0.5f).toInt()
            if (i > raw.size - 1) return null
            return Judge.windowRaw(raw, i, window)
        }

        /** Raw landing over [window] s from the earlier run's own start (its snapshot; [Judge.windowRaw]). */
        fun rawFromStart(window: Float): Float = Judge.windowRaw(raw, 0, window)
    }
}
