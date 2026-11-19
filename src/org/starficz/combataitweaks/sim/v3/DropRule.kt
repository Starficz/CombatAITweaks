package org.starficz.combataitweaks.sim.v3

// Pure: no game API (docs/v3-design.md §14 "The drop rule shared"). The frame AI (FrameAI.overloadDrop) and the sim
// (VanillaSim, CAT drop-branch ships) both call it, as both steer with Steer.

import kotlin.math.max
import kotlin.math.min

/**
 * The drop branch's shield drop (docs/v3-design.md §14): vanilla's overload-avoidance drop (shields.md §1.4.2) as
 * FrameAI.overloadDrop flies it, with its gates. Before 2026-11-19 the sim ran vanilla's looser rule (VanillaSim's
 * evalDrop: no "really overloads" gate, no re-arm, no least time down) for CAT drop ships while the frame AI ran this
 * one, so planned drops didn't happen as simmed (n63, n64: drop-branch loss under-predicted ~30 %, 5 overloads flown
 * on d in n64; agents/ovl64).
 *
 * - [wants]: the test on one moment's state;
 * - [Latch]: when a test may run and how long a drop holds the shield down.
 */
object DropRule {
    /** Seconds of incoming fire (the planner's forecast) a drop must overload the shield within (n59 agents/drop59). */
    const val HORIZON = 3f
    /**
     * After a drop ends, seconds before another may start (n59: shields flickered down and up every ~0.5 s under
     * sustained fire, taking hold-level losses; agents/drop59).
     */
    const val REARM = 3f
    /** Least time a drop holds the shield down (FrameAI's MIN_SHIELD_UP: against chatter). */
    const val MIN_DOWN = 0.5f
    /** No drop below this flux level (vanilla's eval). */
    const val MIN_LEVEL = 0.2f

    /**
     * Whether the shield should come down now. Flux state: [flux], [hardFlux], [maxFlux]. Incoming shield flux a
     * second: [past] (taken over the last second) and [next] (forecast over the next second); [ahead]: shield flux
     * forecast over the next [HORIZON] s. [armor]: the worst armor cell's condition, (left - 0.5) x 2, floored at 0;
     * [hull]: hull points; [ord]: 2 frigate .. 5 capital; [front]: a front shield; [limit]: seconds of tanking below
     * which it drops (frigate 1, capital 3, else 2).
     * - no drop under [MIN_LEVEL] flux, or with no incoming;
     * - no drop unless [ahead] would really overload the shield (vanilla's "big volume already inbound" exception as a
     *   total: n59, a shield dropped mid-DEM-payload with a third of the flux bar used, falcon 4,240 hull);
     * - kept up when low on hull with the armor gone (or a front shield), or when the armor isn't clearly better than
     *   the free flux and the shield lasts over ord s;
     * - else down when the shield can tank under [limit] s: (free flux + soft flux x (1 - level)) / max(past, next).
     */
    fun wants(flux: Float, hardFlux: Float, maxFlux: Float, past: Float, next: Float, ahead: Float, armor: Float,
              hull: Float, ord: Int, front: Boolean, limit: Float): Boolean {
        val level = flux / max(1f, maxFlux)
        if (level < MIN_LEVEL) return false
        val rate = max(past, next)
        if (rate <= 0f) return false
        if (ahead < maxFlux - flux) return false
        val soft = max(0f, flux - hardFlux)
        val tank = (maxFlux - flux + soft * min(1f, 1f - level)) / rate
        if (hull < 150f * ord && (armor < 0.2f || front)) return false
        if (armor - 0.2f < 1f - level && tank > ord) return false
        return tank < limit
    }

    /**
     * The planner's incoming fire for one ship as a sim's drop rule reads it: the raw damage (all deliveries) landing
     * on it by each step ([raw], cumulative, as [org.starficz.combataitweaks.sim.VanillaSim.Result.rawAll]) in an
     * earlier sim of this ship's branch whose snapshot was [offset] s before this one's. The frame AI reads the same
     * thing (Orders.incoming: the newest sim's raw on the ship), so a sim of the drop branch gates its drops on what
     * the planner will be forecasting at that moment, not on hits already in flight alone.
     */
    class Forecast(private val raw: FloatArray, private val offset: Float) {
        /**
         * Raw damage landing over [window] s from [t] (seconds from this sim's snapshot); scaled up from the part the
         * earlier run still covers when that is at least [MIN_COVER] s; null when less (the caller falls back).
         */
        fun sum(t: Float, window: Float): Float? {
            val end = raw.size * org.starficz.combataitweaks.sim.DT
            val a = t + offset
            val b = min(end, a + window)
            if (a < 0f || b - a < min(window, MIN_COVER)) return null
            return (at(b) - at(a)) * window / (b - a)
        }

        private fun at(x: Float): Float {
            val i = (x / org.starficz.combataitweaks.sim.DT).toInt() - 1
            return if (i < 0) 0f else raw[min(i, raw.size - 1)]
        }
    }

    /** A [Forecast] must still cover this many seconds of a window to be used. */
    const val MIN_COVER = 1f

    /**
     * When the test may run and how long a drop holds (FrameAI.shields' latch): a drop goes on while the test holds
     * (each pass re-arms it), lasts at least [MIN_DOWN], and once over no new one starts for [REARM] s.
     */
    class Latch {
        /** When the last drop pass started (seconds, the caller's clock). */
        var droppedAt = -99f
            private set

        /** Whether the test may run at [now]. */
        fun canDrop(now: Float): Boolean = now - droppedAt < MIN_DOWN || now - droppedAt > MIN_DOWN + REARM

        /**
         * The shield's state at [now] while it would otherwise be up: true = down. [test] runs only when allowed
         * ([canDrop]).
         */
        fun down(now: Float, test: () -> Boolean): Boolean {
            if (canDrop(now) && test()) droppedAt = now
            return now - droppedAt < MIN_DOWN
        }
    }
}
