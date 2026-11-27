package org.starficz.combataitweaks.config

import org.starficz.combataitweaks.config.Tuning.Group
import org.starficz.combataitweaks.config.Tuning.knob

/**
 * The executor's values (`Group.DIRECT`; controller #4 [org.starficz.combataitweaks.plan.DirectController],
 * docs/oracle-design.md §4 draft 3, brief A), in their own initializer as [V4Tuning]; every knob is in [Tuning.knobs].
 *
 * Two kinds: the rule parameters every action is flown with, and a test action ([directController] and the
 * `directTest*` knobs): one action every CAT ship of a game flies, for the sim-vs-game parity test. Nothing reads the
 * test action unless [directController] is 1 (the frame AI) or a replay asks for it, so the defaults change nothing.
 */
object DirectTuning {
    /** Facing: an enemy is "in range" within weapon range + both ships' targeting radii - this (su; the user: 50-100). */
    val directRangeBuffer by knob("directRangeBuffer", 75f, 50f, 100f, Group.DIRECT)
    /**
     * Regrouping, against shields: a flux-using gun is efficient when the enemy fleet's mean shield flux it raises per
     * point of its own flux is at least this (1: more than it costs).
     */
    val directEffShield by knob("directEffShield", 1f, 0f, 10f, Group.DIRECT)
    /** Regrouping, no shielded enemy: a flux-using gun is efficient when its damage per point of own flux is at least this. */
    val directEffHull by knob("directEffHull", 1f, 0f, 10f, Group.DIRECT)
    /** Missile launches: a launch not ready at its time fires at the first frame it can within this many seconds, else it is dropped. */
    val directLateWindow by knob("directLateWindow", 0.5f, 0f, 2f, Group.DIRECT)
    /** Missile launches: seconds before its time a launch's aim point is held (turrets swing to it before they fire). */
    val directAimLead by knob("directAimLead", 1f, 0f, 3f, Group.DIRECT)
    /** Emergency override: a collision predicted (straight lines) within this many seconds takes over the direction. */
    val directCollideTime by knob("directCollideTime", 0.5f, 0f, 2f, Group.DIRECT)

    /** Switch: 0 (default) the frame AI flies CAT's steering; 1 the executor with the test action, from [directFrom] on. */
    val directController by knob("directController", 0f, 0f, 1f, Group.DIRECT)
    /** Test action: game seconds (combat time) from which the frame AI flies it. */
    val directFrom by knob("directFrom", 0f, 0f, 3600f, Group.DIRECT)
    /** Test action: the movement direction ([org.starficz.combataitweaks.plan.MoveDir] ordinal: 0 forward, counter-clockwise by 45). */
    val directTestMove by knob("directTestMove", 0f, 0f, 7f, Group.DIRECT)
    /** Test action: the cover choice (0 left, 1 middle, 2 right). */
    val directTestCover by knob("directTestCover", 1f, 0f, 2f, Group.DIRECT)
    /** Test action: the fire stance (0 all, 1 efficient, 2 hold). */
    val directTestFire by knob("directTestFire", 1f, 0f, 2f, Group.DIRECT)
    /** Test action: flux (0 CAT's shield rule, 1 bleed, 2 vent at its start). */
    val directTestFlux by knob("directTestFlux", 0f, 0f, 2f, Group.DIRECT)
    /** Test action: switch the direction every this many seconds by [directTestTurn] steps of 45 (0: never). */
    val directTestEvery by knob("directTestEvery", 0f, 0f, 60f, Group.DIRECT)
    val directTestTurn by knob("directTestTurn", 2f, 1f, 7f, Group.DIRECT)
    /**
     * Test action: every this many seconds from [directFrom] (0: never) every missile weapon of every CAT ship is told
     * to launch at that tick at its focus target (the parity test's timed launches).
     */
    val directTestLaunchEvery by knob("directTestLaunchEvery", 0f, 0f, 120f, Group.DIRECT)

    internal fun ensureRegistered() {}
}
