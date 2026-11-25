package org.starficz.combataitweaks.sim.model

// Pure: no game API. The capture's arithmetic over vanilla's hidden state, kept here so the unit tests reach it.

object CaptureMath {
    /**
     * The fire tracker's timer states (trackers/OOoO.java, RC7), by ordinal: idle, charging, fired this frame,
     * cooling down (trackers/D.java: idle -> charging on fire, charging -> fired once the charge time passes, fired ->
     * cooling down the next frame, cooling down -> idle once the cooldown passes).
     */
    const val TIMER_IDLE = 0
    const val TIMER_CHARGING = 1
    const val TIMER_FIRED = 2
    const val TIMER_COOLDOWN = 3

    /**
     * Seconds to the next shot of a projectile burst under way, from the fire tracker's timer (trackers/B.java,
     * D.java, RC7). In a burst the tracker sets the timer's charge time to 0 and its cooldown to the burst delay
     * (B.java:148-151); after each shot the timer leaves "fired" the next frame (B.java:52-53 forces the trigger off
     * there, D.java:35-38) and cools down for the burst delay, then charges for 0 s and fires (the burst holds the
     * trigger, B.java:56-61). So: cooling down at [progress] (elapsed / cooldown) -> (1 - progress) x [burstDelay];
     * just fired -> the whole delay; idle or charging -> the next frame (0).
     */
    fun burstNextShot(state: Int, progress: Float, burstDelay: Float): Float = when (state) {
        TIMER_COOLDOWN -> (1f - progress.coerceIn(0f, 1f)) * burstDelay
        TIMER_FIRED -> burstDelay
        else -> 0f
    }

    /**
     * The newest samples common to every series (vanilla appends one to each per tick, so they're the same length
     * unless a list was read mid-tick), oldest first: each array cut to the shortest's length from its newest end.
     */
    fun newestAligned(series: List<FloatArray>): List<FloatArray> {
        val n = series.minOfOrNull { it.size } ?: 0
        return series.map { if (it.size == n) it else it.copyOfRange(it.size - n, it.size) }
    }

    /**
     * The statistics' shape check on real values: every duration is a tracker interval (0.75-1.25 s, I.java:24) and
     * every BACKING_OFF sample is 0 or 1 (I.java:55-63). False: the series are read in another order than expected.
     */
    fun statsPlausible(dur: FloatArray, backing: FloatArray): Boolean =
        dur.all { it in 0.749f..1.251f } && backing.all { it == 0f || it == 1f }

    /**
     * The collision module's hold base (`ø00000` = max speed / mean(acceleration, deceleration), capped at 5;
     * CollisionAnalysisModule.java:689-697, RC7) is in 0..5, or NaN for a ship with neither acceleration nor
     * deceleration. Anything else: the floats are read in another order than expected.
     */
    fun collisionHoldPlausible(hold: Float): Boolean = hold.isNaN() || hold in 0f..5.0001f

    /** A sticky avoid flag's hold in engine seconds: a quarter of the base (:520-534), on the ship's clock ([timeMult]); 0 for NaN. */
    fun collisionWindow(hold: Float, timeMult: Float): Float =
        if (hold.isNaN()) 0f else 0.25f * hold / (if (timeMult > 0f) timeMult else 1f)

    /** A weapon size's name (WeaponAPI.WeaponSize) as SimWeapon.size counts it: 1 small, 2 medium, 3 large, 0 other or none. */
    fun sizeCode(name: String?): Int = when (name) { "SMALL" -> 1; "MEDIUM" -> 2; "LARGE" -> 3; else -> 0 }
}
