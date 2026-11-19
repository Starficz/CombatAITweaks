package org.starficz.combataitweaks.sim.v3

// Pure: no game API (docs/v3-design.md §7).

import org.starficz.combataitweaks.sim.NEVER
import kotlin.math.max
import kotlin.math.min

/**
 * One CAT ship's retreat-time search (docs/v3-design.md §7.1, §7.4), in seconds relative to the current snapshot.
 *
 * - [safe]: the latest retreat time known to stay out of trouble ([NEVER]: advancing the whole horizon was fine;
 *   [NONE]: no evidence). [fail]: the earliest retreat time known to end in trouble ([NONE]: none).
 * - Each sim tests one try ([update]); [next] is the halving rule: no trouble -> later, trouble -> earlier.
 * - [shift] moves the evidence to a newer snapshot; evidence older than [maxAge] seconds is dropped, so retreat times
 *   can move later again when things improve.
 */
class Bracket(private val maxAge: Float = 1.5f) {
    companion object {
        const val NONE = -1f
        /** A try this close to now that still ends in trouble: the ship can't be saved by retreating. */
        const val NOW = 0.25f
        const val MIN_RESOLUTION = 0.25f
        const val REL_RESOLUTION = 0.25f
    }

    var safe = NONE
        private set
    var fail = NONE
        private set
    /** Age (seconds) of each bound's evidence. */
    private var safeAge = 0f
    private var failAge = 0f
    /** Retreating now still ends in trouble (this snapshot). */
    var unsaveable = false
        private set
    /**
     * Unsaveable on the last snapshot and not yet re-tested on this one: the next sim tries retreating now first
     * ([validation]) and the plan keeps retreating now until then. Before n55 [shift] dropped the verdict, so every
     * snapshot re-walked never -> half -> ... -> 0 (n52: a third of the snapshots that hit the sim cap did only that).
     */
    var carried = false
        private set

    /** A newer snapshot [dt] seconds later: times move closer, old evidence goes. */
    fun shift(dt: Float) {
        carried = unsaveable || carried
        unsaveable = false
        if (safe != NONE && safe < NEVER) safe = max(0f, safe - dt)
        if (fail != NONE) fail -= dt
        safeAge += dt; failAge += dt
        if (safe != NONE && safeAge > maxAge) safe = NONE
        if (fail != NONE && (failAge > maxAge || fail <= 0f)) fail = NONE
    }

    /** One sim's result: retreating at [t] (or [NEVER]) ended in trouble at [trouble] seconds, or -1 for none. */
    fun update(t: Float, trouble: Float) {
        carried = false
        if (trouble < 0f) {
            safe = if (t >= NEVER) NEVER else if (safe == NONE || safe >= NEVER) t else max(safe, t)
            safeAge = 0f
            if (t >= NEVER) fail = NONE
            // the newer evidence wins a contradiction
            if (fail != NONE && fail <= safe) fail = NONE
        } else {
            // advancing all along ended in trouble at T: retreating at T or later is no different
            val f = if (t >= NEVER) trouble else t
            fail = if (fail == NONE) f else min(fail, f)
            failAge = 0f
            if (safe != NONE && safe >= fail) safe = NONE
            if (t < NOW) unsaveable = true
        }
    }

    /**
     * The final unsaveable check passed ([Search.verify], [org.starficz.combataitweaks.sim.Tuning.v3FinalUCheck]):
     * retreating at [t] (now) in the published plan's own sim ended in no trouble. The verdict and its carry are
     * dropped and the sim is recorded as evidence ([update]): [published] stays [t] (validated by that sim), and the
     * next snapshot searches later retreat times again instead of re-testing "now" first.
     */
    fun clearUnsaveable(t: Float) {
        unsaveable = false
        update(t, -1f)
    }

    private fun tolerance(lo: Float) = max(MIN_RESOLUTION, REL_RESOLUTION * lo)

    /** Whether another sim would move its answer by more than the resolution. */
    /**
     * With no failing time known, only "advancing all horizon is fine" (safe = NEVER) is settled. Before 2026-11-19 any
     * safe time counted: once a failing time aged out, a finite safe time stayed "settled", the never-retreat probe
     * never ran, and [shift] walked the safe time down to 0 each snapshot (the check re-confirming it) until the ship
     * was ordered to retreat now with no trouble predicted; with the retreat field's hold beyond the buffer it froze in
     * place at the start of battles (n55-n58; agents/freeze57).
     */
    fun settled(): Boolean = when {
        unsaveable -> true
        fail == NONE -> safe >= NEVER
        else -> fail - lo() <= tolerance(lo())
    }

    private fun lo() = if (safe == NONE || safe >= NEVER) 0f else safe

    /** The retreat time to test next. */
    fun next(): Float = when {
        unsaveable -> 0f
        fail == NONE -> NEVER                 // nothing fails: try advancing the whole horizon
        settled() -> lo()
        else -> (lo() + fail) / 2f
    }

    /** What the sim checking the current plan tests first: the known safe time, else the next try. */
    fun validation(): Float = if (carried) 0f else if (safe != NONE && (fail != NONE || safe >= NEVER)) safe else next()

    /**
     * The retreat time to act on now: unsaveable -> now; the latest known safe; with only a failing time known -> now
     * (no evidence that waiting is safe); with no evidence at all -> never.
     */
    fun published(): Float = when {
        unsaveable || carried -> 0f
        safe != NONE -> safe
        fail != NONE -> 0f
        else -> NEVER
    }

    override fun toString(): String {
        fun f(x: Float) = when { x == NONE -> "-"; x >= NEVER -> "inf"; else -> "%.2f".format(x) }
        return "safe ${f(safe)} fail ${f(fail)}${if (unsaveable) " U" else if (carried) " (U)" else ""}"
    }
}
