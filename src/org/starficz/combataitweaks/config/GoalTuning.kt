package org.starficz.combataitweaks.config

import org.starficz.combataitweaks.config.Tuning.Group
import org.starficz.combataitweaks.config.Tuning.knob

/**
 * The goal controller's values (`Group.GOAL`; [org.starficz.combataitweaks.plan.GoalController], docs/oracle-design.md
 * §4.1-4.4, §4.10, milestone O1), in their own initializer as [V4Tuning]; every knob is in [Tuning.knobs].
 *
 * Two kinds: the geometry and rule parameters every goal is flown with, and a test goal ([goalController] and the
 * `goalTest*` knobs): one goal every CAT ship of a game flies, for the sim-vs-game parity test (E4). Nothing reads the
 * test goal unless [goalController] is 1 (the frame AI) or a replay asks for it (tools/replay GoalReplay), so the
 * defaults change nothing.
 */
object GoalTuning {
    /**
     * Switch: 0 (default) the frame AI flies CAT's steering ([org.starficz.combataitweaks.plan.CatSteerController]);
     * 1 the goal controller with the test goal below, from [goalFrom] on (the parity test, E4).
     */
    val goalController by knob("goalController", 0f, 0f, 1f, Group.GOAL)
    /** Test goal: game seconds (combat time) from which the frame AI flies it; before, CAT's steering. */
    val goalFrom by knob("goalFrom", 0f, 0f, 3600f, Group.GOAL)
    /** Test goal: the range band ([org.starficz.combataitweaks.plan.TacticalGoal.band]; -1 none: the planner's stance). */
    val goalTestBand by knob("goalTestBand", 0f, -1f, 3f, Group.GOAL)
    /** Test goal: the lateral motion ([org.starficz.combataitweaks.plan.TacticalGoal.side], 0..5; a flank takes the nearest ally on the target). */
    val goalTestSide by knob("goalTestSide", 0f, 0f, 5f, Group.GOAL)
    /** Test goal: the disengage direction for the out-of-reach band (0 toward allies, 1 away from the threat). */
    val goalTestDisengage by knob("goalTestDisengage", 0f, 0f, 1f, Group.GOAL)
    /** Test goal: the facing mode (-1 the host's: vanilla's; 0 nose, 1 shield, 2 broadside left, 3 right). */
    val goalTestFacing by knob("goalTestFacing", -1f, -1f, 3f, Group.GOAL)
    /** Test goal: fire discipline (0 all, 1 efficient only, 2 hold every flux-using weapon). */
    val goalTestFire by knob("goalTestFire", 0f, 0f, 2f, Group.GOAL)
    /** Test goal: shield posture (0 CAT's rule, 1 aggressive, 2 conservative). */
    val goalTestShield by knob("goalTestShield", 0f, 0f, 2f, Group.GOAL)
    /**
     * Test goal: the target (0 the planner's, 1 the closest enemy by centre distance less its radius, the sim's
     * default pick, so both hosts fly at the same ship).
     */
    val goalTestTarget by knob("goalTestTarget", 1f, 0f, 1f, Group.GOAL)

    /** The gun-reach band: centre distance this far inside own gun reach + radius + the target's radius. */
    val goalEdgeIn by knob("goalEdgeIn", 100f, 0f, 1000f, Group.GOAL)
    /** The out-of-reach band: this far beyond the target's gun reach + its radius + own radius. */
    val goalOutMargin by knob("goalOutMargin", 100f, 0f, 2000f, Group.GOAL)
    /**
     * Flying to a bearing and range round the target: seconds in which the velocity field closes the arc still to go
     * and the range error (each at most the top speed together).
     */
    val goalArrive by knob("goalArrive", 1f, 0.25f, 5f, Group.GOAL)
    /** Flying to a bearing: within this of the ring (su) the range correction takes at most [goalRadialShare] of the top speed. */
    val goalRingBand by knob("goalRingBand", 500f, 0f, 3000f, Group.GOAL)
    /** Flying to a bearing near the ring: the most of its top speed the range correction takes (the arc gets the rest). */
    val goalRadialShare by knob("goalRadialShare", 0.7f, 0f, 1f, Group.GOAL)
    /**
     * Flying to a flank bearing: within this many degrees of the opposite side either way round is as short; it keeps
     * its own way round (tangential velocity), else goes counter-clockwise.
     */
    val goalRearTie by knob("goalRearTie", 20f, 0f, 90f, Group.GOAL)
    /** Broadside: a weapon counts as side-arc when its slot centre is at least this many degrees off nose and tail. */
    val goalBroadMin by knob("goalBroadMin", 30f, 0f, 90f, Group.GOAL)
    /**
     * "Efficient only", against a shield: a flux-using weapon fires while the enemy shield flux it raises per point of
     * its own flux is at least this (1: more than it costs).
     */
    val goalEffShield by knob("goalEffShield", 1f, 0f, 10f, Group.GOAL)
    /** "Efficient only", against hull or armor: a flux-using weapon fires while its damage per point of own flux is at least this. */
    val goalEffHull by knob("goalEffHull", 1f, 0f, 10f, Group.GOAL)
    /** Flank allies: its side's ships on the same target within this many su of it (its cluster mates there). */
    val goalAllyRange by knob("goalAllyRange", 3000f, 0f, 10000f, Group.GOAL)

    /** Shield posture "aggressive": the rule's look-ahead margin past the raise time (CAT's: [Tuning.shieldMargin]). */
    val goalShieldAggMargin by knob("goalShieldAggMargin", 0.05f, 0f, 2f, Group.GOAL)
    /** Shield posture "aggressive": seconds a raised shield stays up at least (CAT's: [Tuning.minShieldUp]). */
    val goalShieldAggMinUp by knob("goalShieldAggMinUp", 0.25f, 0f, 3f, Group.GOAL)
    /** Shield posture "aggressive": the pad on its radius a shot must pass within (CAT's: [Tuning.threatPad]). */
    val goalShieldAggPad by knob("goalShieldAggPad", 0f, 0f, 300f, Group.GOAL)
    /** Shield posture "conservative": the look-ahead margin past the raise time. */
    val goalShieldConsMargin by knob("goalShieldConsMargin", 0.8f, 0f, 3f, Group.GOAL)
    /** Shield posture "conservative": seconds a raised shield stays up at least. */
    val goalShieldConsMinUp by knob("goalShieldConsMinUp", 1.5f, 0f, 5f, Group.GOAL)
    /** Shield posture "conservative": the pad on its radius a shot must pass within. */
    val goalShieldConsPad by knob("goalShieldConsPad", 100f, 0f, 500f, Group.GOAL)

    internal fun ensureRegistered() {}
}
