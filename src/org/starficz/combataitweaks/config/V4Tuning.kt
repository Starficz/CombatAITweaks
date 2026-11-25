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

    // ---- v4 in the game (planner Planner + plan2 Live): the tactical layer behind a switch; the fleet layer and the
    // calibration stay off (M2 is untuned)

    /**
     * v4 in the game: 1 runs plan2's tactical search in the live planner (the r1T configuration: the rollout stand-in and
     * the terminal value from data/config/combataitweaks/v4/) and the frame AI flies its intents; 0: v3.5's planner.
     * Read when a battle's planner starts.
     */
    val v4Live by knob("v4Live", 0f, 0f, 1f, Group.V4)
    /**
     * v4 in the game: least game seconds between two tactical searches' snapshots (a search starts on the first
     * snapshot due once the last one has finished); the published intents are held in between and re-published on every
     * snapshot (fresh targets, ranges and forecast age). 0: a search on every snapshot the search thread is free for.
     */
    val v4Every by knob("v4Every", 0.5f, 0f, 5f, Group.V4)

    // ---- the fleet layer (M2 structure, plan2 Fleet; docs/v4-design.md §5.4, §5.7, §6.5): offline only, untuned

    /** v4 fleet: seconds between fleet cycles (sooner when a fight is unwinnable). */
    val v4FleetEvery by knob("v4FleetEvery", 2.5f, 0.5f, 30f, Group.V4)
    /** v4 fleet: seconds of tactical feedback kept per engagement. */
    val v4FleetHistory by knob("v4FleetHistory", 25f, 5f, 120f, Group.V4)
    /** v4 fleet: a fight is unwinnable when every candidate was rejected and a ship of it dies in more than this share of draws. */
    val v4UnwinDeath by knob("v4UnwinDeath", 0.5f, 0f, 1f, Group.V4)
    /** v4 fleet: a fight's history must span this many seconds before it can be walled. */
    val v4WallSpan by knob("v4WallSpan", 10f, 0f, 60f, Group.V4)
    /** v4 fleet: walled when its enemies lose under this share of what its ships lose (mean rates over the history). */
    val v4WallRatio by knob("v4WallRatio", 0.5f, 0f, 5f, Group.V4)
    /** v4 fleet: a fight is won (overkill) when all its enemies die in more than this share of the last cycle's draws. */
    val v4WonShare by knob("v4WonShare", 0.5f, 0f, 1f, Group.V4)
    /** v4 fleet: value a reassignment costs per second of travel, per 1,000 of the ship's worth. */
    val v4TravelCost by knob("v4TravelCost", 100f, 0f, 10000f, Group.V4)
    /** v4 calibration: weight of each new sample in the running log-mean scale per side. */
    val v4CalRate by knob("v4CalRate", 0.3f, 0f, 1f, Group.V4)
    /** v4 calibration: bounds of the scale on damage landing on a side. */
    val v4CalMin by knob("v4CalMin", 0.5f, 0.1f, 1f, Group.V4)
    val v4CalMax by knob("v4CalMax", 1.5f, 1f, 10f, Group.V4)
    /** v4 calibration: a side's sample counts only when the sim or the snapshots show at least this much lost (hull + armor points). */
    val v4CalMinLoss by knob("v4CalMinLoss", 200f, 0f, 100000f, Group.V4)

    // ---- back-off timing (2026-11-25, scratchpad v4-debug): the "when" v3's retreat-time bisection searched

    /**
     * v4 back-off timing in the search space: 1 offers each pressing or holding ship "back off at t" for every t of
     * [BACK_TIMES] (s from the snapshot) as stance candidates; the sim flies the intent until t, then retreats. In the
     * game the published retreat time is the decision's snapshot time + t (the frame AI retreats once it is due, so in
     * practice only t = 0, the back stance, retreats before the next decision). 0: off (back off now or never).
     */
    val v4BackTimes by knob("v4BackTimes", 0f, 0f, 1f, Group.V4)
    /** The back-off times [v4BackTimes] offers (s from the snapshot; multiples of the rollout's 0.5 s decision step). */
    val BACK_TIMES = floatArrayOf(1.5f, 3f, 5f, 7f)

    /**
     * v4's in-rollout re-decision (C): every this many seconds after [v4Window] each rolled-out CAT ship weighs keeping
     * its stance against backing off now (a backing ship: against pressing again) by the switch model (plan2
     * SwitchModel: the fleet-value gain of that switch, fitted on paired switched sims), and switches when the predicted
     * gain beats [v4ReMargin]. 0: off (the stand-in alone). Only with a switch model loaded.
     */
    val v4ReDecide by knob("v4ReDecide", 0f, 0f, 5f, Group.V4)
    /** v4 in-rollout re-decision: the least predicted gain (net value points) a switch needs. */
    val v4ReMargin by knob("v4ReMargin", 0f, -1000f, 5000f, Group.V4)

    /** Ensures `V4Tuning`'s knobs are registered in [Tuning] when [Tuning] initializes first. */
    internal fun ensureRegistered() {}
}
