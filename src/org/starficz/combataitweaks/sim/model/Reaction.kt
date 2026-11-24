package org.starficz.combataitweaks.sim.model

import org.starficz.combataitweaks.sim.*

/**
 * When a ship's AI backs off under flux. Translation of obfuscated code: vanilla's StrafeTargetManeuverV2 backs off
 * - while its hard flux level is over a threshold, or its flux level over 0.9 (+ a fifth of the CR offset), unless
 *   its target is overloaded for 3 s more or venting for 4 s more;
 * - and always while it is overloaded or venting, unless DO_NOT_BACK_OFF.
 *
 * The hard flux threshold depends on the personality (reckless and aggressive 0.8, steady 0.5, cautious and timid
 * 0.3), drops per hull size the target is larger, + 0.1 for phase ships, + the CR offset.
 *
 * The vanilla sim's strafe (VanillaSim) applies these rules with [forPersonality] and the captured [crOffset]; the
 * other captured fields are kept in snapshots but not read (v2 read them; the vanilla sim takes the personality,
 * automated ships and DO_NOT_BACK_OFF from [VanillaInfo]).
 */
class BackOffTraits(
    /**
     * Hard flux level it backs off at against a target its own size. The sim reads only [crOffset] (the strafe's
     * thresholds come from [forPersonality] by the ship's personality): the others are no longer captured and keep
     * these defaults, so older snapshots still decode.
     */
    val base: Float = 0.8f,
    /** Lowered this much per hull size the target is larger, ... */
    val sizeStep: Float = 0.15f,
    /** ... but not below this. */
    val floor: Float = 0.3f,
    val phase: Boolean = false,
    /** Vanilla raises both thresholds as peak CR runs out (0 while it lasts), a quarter of it for phase ships. */
    val crOffset: Float,
    /** False for AIs that only back off while overloaded or venting (automated ships). */
    val onFlux: Boolean = true,
    /** False with DO_NOT_BACK_OFF: it never backs off. */
    val atAll: Boolean = true,
) {
    companion object {
        /** Personality values (base, step, floor); unknown personalities get the aggressive ones (latest back-off). */
        fun forPersonality(id: String?): Triple<Float, Float, Float> = when (id) {
            "reckless" -> Triple(0.8f, 0.05f, 0.5f)
            "steady" -> Triple(0.5f, 0.15f, 0.2f)
            "cautious", "timid" -> Triple(0.3f, 0.15f, 0.1f)
            else -> Triple(0.8f, 0.15f, 0.3f)
        }
    }
}
