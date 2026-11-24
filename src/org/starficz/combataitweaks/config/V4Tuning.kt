package org.starficz.combataitweaks.config

import org.starficz.combataitweaks.config.Tuning.Group
import org.starficz.combataitweaks.config.Tuning.knob

/**
 * v4's tactical-layer behaviour values (`Group.V4`; plan2, docs/v4-design.md §6), kept in a separate initializer so
 * [Tuning]'s `<clinit>` stays under the huge-method limit (as [JudgeTuning]); every knob is in [Tuning.knobs].
 */
object V4Tuning {
    /**
     * v4: roll salts every comparison runs under (docs/v4-design.md §6.3): the incumbent and each candidate share them,
     * so a paired gain cancels the luck the change doesn't touch. 3 (§13.4): sims/s measured on p6 captures (2026-11-24,
     * one thread, 30-60 ms a sim) put a 48-sim snapshot at 15 candidates under 3 salts.
     */
    val v4K by knob("v4K", 3f, 2f, 16f, Group.V4)
    /** v4: most sims a snapshot's tactical search runs (incumbent and candidates, all salts). */
    val v4Sims by knob("v4Sims", 48f, 6f, 2000f, Group.V4)
    /** v4: most candidates (one ship's intent changed each) a coordinate-ascent pass runs, all salts at once. */
    val v4PassCands by knob("v4PassCands", 12f, 1f, 500f, Group.V4)
    /** v4: risk weight lambda: score = mean value - lambda x (mean - the worst draw's value). */
    val v4RiskLambda by knob("v4RiskLambda", 0.5f, 0f, 3f, Group.V4)
    /**
     * v4: extra price per draw of a CAT ship's death, x its worth (hull x 3 + armor), on top of the net value's own
     * [Tuning.deathCost]: the risk term's death penalty (§6.3).
     */
    val v4DeathRisk by knob("v4DeathRisk", 0.5f, 0f, 5f, Group.V4)
    /** v4: price per draw of an overload begun within the horizon, x the ship's worth (the overload tail is in net value). */
    val v4OverloadRisk by knob("v4OverloadRisk", 0.05f, 0f, 1f, Group.V4)
    /**
     * v4 acceptance (§6.3): the paired mean gain must beat this many standard errors of the paired gains (and be
     * positive in at least K - 1 of K draws).
     */
    val v4AcceptZ by knob("v4AcceptZ", 1f, 0f, 5f, Group.V4)
    /** v4 acceptance: the least paired mean gain (net value points) a change needs, whatever the spread. */
    val v4MinGain by knob("v4MinGain", 25f, 0f, 1000f, Group.V4)
    /** v4 contingency (§6.1): a pressing ship backs off for the rest of the sim under this hull level... */
    val v4HullFloor by knob("v4HullFloor", 0.3f, 0f, 1f, Group.V4)
    /** v4 contingency: ...or once it has lost this share of max hull since the snapshot, whichever floor is lower. */
    val v4HullDrop by knob("v4HullDrop", 0.25f, 0f, 1f, Group.V4)
    /** v4: seconds the bleed intent holds the shield down from t = 0 (then CAT's shield rule). */
    val v4Bleed by knob("v4Bleed", 2f, 0.25f, 10f, Group.V4)
    /** v4: the hold-range stance is offered only when it keeps the ship at least this much (su) beyond its approach range. */
    val v4HoldMin by knob("v4HoldMin", 100f, 0f, 2000f, Group.V4)
    /** v4: most target candidates per ship (current, nearest, most vulnerable, allies' focus, quickest kill). */
    val v4Targets by knob("v4Targets", 4f, 1f, 6f, Group.V4)
    /** v4 engagement clusters (§6.2): seconds of closing at both top speeds added to the reach that puts an enemy in a ship's fight. */
    val v4ClusterTime by knob("v4ClusterTime", 2f, 0f, 10f, Group.V4)

    /**
     * v4's rollout continuation (§6.1): seconds each candidate intent is flown before the learned stand-in
     * (plan2 RolloutModel) decides for the ship at every 0.5 s decision point.
     */
    val v4Window by knob("v4Window", 1f, 0.5f, 10f, Group.V4)

    /**
     * v4 adaptive K (§6.3): extra salts for a candidate close to passing or whose draws differ from the incumbent's in
     * deaths (and for the incumbent, once a pass); 0: off.
     */
    val v4AdaptK by knob("v4AdaptK", 0f, 0f, 8f, Group.V4)
    /** v4 adaptive K: most candidates a pass that get the extra salts. */
    val v4AdaptMax by knob("v4AdaptMax", 3f, 0f, 50f, Group.V4)

    /**
     * v4: 1 gives v4's sims the incoming-fire forecast (the last decision's first draw: CAT's shield rule reads it) and
     * the re-plan vents (ReplanDrops at every re-plan point, on that forecast), as v3's published-plan sims; 0: off.
     */
    val v4Forecast by knob("v4Forecast", 0f, 0f, 1f, Group.V4)

    /** Ensures `V4Tuning`'s knobs are registered in [Tuning] when [Tuning] initializes first. */
    internal fun ensureRegistered() {}
}
