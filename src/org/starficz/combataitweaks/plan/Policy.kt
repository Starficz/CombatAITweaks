package org.starficz.combataitweaks.plan

// Pure: no game API (docs/v3-design.md §5).

import org.starficz.combataitweaks.sim.model.NEVER
import org.starficz.combataitweaks.config.Tuning
/** Steps between a sim CAT ship's re-picks of its target by its rule ([TargetRule]; 0.5 s). */
const val RETARGET_STEPS = 10
/** Steps between re-steers (0.25 s). */
const val STEER_STEPS = 5

/**
 * What v3's CAT ships do in one sim run (docs/v3-design.md §5), in seconds from the snapshot: each advances on the
 * enemy its target [rule] picks (closest by default) until its [retreatAt], then retreats; at its [ventAt] it vents
 * (shield down until the vent ends and the shield is back up), and after that it advances again. Absent: never.
 */
class CatPolicy(
    private val retreatAt: Map<String, Float> = emptyMap(),
    private val ventAt: Map<String, Float> = emptyMap(),
    /**
     * Ships flying the drop branch ([Search]): their shield also comes down by vanilla's overload-avoidance rule
     * (the sim's evalDrop, shields.md §1.4.2), taking the fire on armor when the shield would overload within 1-3 s.
     */
    private val drop: Set<String> = emptySet(),
    /**
     * Each ship's target rule ([TargetRule], docs/v3-design.md §14 "Net value and target rules"), re-applied at every
     * retarget step; absent: [TargetRule.CLOSEST] (the pick before 2026-11-19).
     */
    private val rule: Map<String, TargetRule> = emptyMap(),
    /**
     * Each ship's target on the previous snapshot's plan (enemy id): the rules other than closest favour it a little
     * at t = 0 ([Tuning.vulnStick], [Tuning.timeStick]), so the live ship doesn't flip between near-equal targets every snapshot.
     */
    private val previous: Map<String, String> = emptyMap(),
    /**
     * Drop-branch ships' incoming fire as the planner forecasts it ([DropRule.Forecast], from an earlier sim of the
     * branch): the drop rule's gates read it, as the frame AI's read the published orders. Absent: the sim's own
     * queued hits and recent fire.
     */
    private val incoming: Map<String, DropRule.Forecast> = emptyMap(),
) {
    fun retreatAt(id: String): Float = retreatAt[id] ?: NEVER
    fun ventAt(id: String): Float = ventAt[id] ?: NEVER
    fun drops(id: String): Boolean = id in drop
    fun rule(id: String): TargetRule = rule[id] ?: TargetRule.CLOSEST
    fun previous(id: String): String? = previous[id]
    fun incoming(id: String): DropRule.Forecast? = incoming[id]
}
