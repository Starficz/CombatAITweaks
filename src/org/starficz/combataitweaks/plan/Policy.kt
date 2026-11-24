package org.starficz.combataitweaks.plan

// Pure: no game API (docs/v3-design.md §5).

import org.starficz.combataitweaks.sim.model.NEVER
import org.starficz.combataitweaks.config.Tuning
/** Steps between a sim CAT ship's re-picks of its target by its rule ([TargetRule]; 0.5 s). */
const val RETARGET_STEPS = 10
/** Steps between re-steers (0.25 s). */
const val STEER_STEPS = 5

/** Active-search decision for a CAT-controlled directional mobility ship system (published in `Orders.sysOrder`). */
enum class SysAction(val code: String) {
    /** Do not activate (for active Burn Drive: keep burning unless safety auto-stop triggers). */
    HOLD("h"),
    /** Activate immediately at t = 0 along current facing / movement direction. */
    USE("u"),
    /** Toggle off an active Burn Drive at t = 0. */
    STOP("s"),
    /** Turn nose to [SysOrder.heading], fire once aligned with a clear dash corridor, then release facing. */
    TURN_AND_BURN("t"),
}

/**
 * What the sim reads of v4's intents (plan2, docs/v4-design.md §6.1) beyond what [CatPolicy] already carries (retreat,
 * bleed, vent now, system orders). Read once per run per CAT ship.
 */
interface CatIntents {
    /** The enemy [id] flies at and fires on while it lives (its rule's pick after); null: its rule's pick. */
    fun pinned(id: String): String?
    /** Distance (su) [id] keeps beyond its approach range ([org.starficz.combataitweaks.sim.motion.Pursuit]); 0: press. */
    fun standoff(id: String): Float
    /**
     * The contingency rule (§6.1): the hull level under which [id] backs off for the rest of the run, as it does after
     * an overload that starts in the run; NaN: no contingency (backing off already).
     */
    fun hullFloor(id: String): Float
}

/** Planner command for one ship's mobility system, tagged with the snapshot time it was issued at. */
data class SysOrder(val action: SysAction, val issuedAt: Float = -1f, val heading: Float = Float.NaN)

/**
 * What v3's CAT ships do in one sim run (docs/v3-design.md §5), in seconds from the snapshot: each advances on the
 * enemy its target [rule] picks (closest by default) until its [retreatAt], then retreats; at its [ventAt] it vents
 * (shield down until the vent ends and the shield is back up), and after that it advances again. Absent: never.
 */
class CatPolicy(
    private val retreatAt: Map<String, Float> = emptyMap(),
    private val ventAt: Map<String, Float> = emptyMap(),
    /**
     * Ships flying a bleed branch ([Branch.BLEED_SHORT], [Branch.BLEED_LONG]; [Search]): seconds their shield is held
     * down from t = 0 ([CatShield.bleeding]), then CAT's shield rule raises it again. Absent: the rule alone (hold).
     */
    private val bleed: Map<String, Float> = emptyMap(),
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
     * Each CAT ship's incoming fire as the planner forecasts it ([CatShield.Forecast], from an earlier sim of its
     * branch): CAT's shield rule reads it as the frame AI reads the published orders. Absent: the sim's own queued hits
     * and seen fire only.
     */
    private val incoming: Map<String, CatShield.Forecast> = emptyMap(),
    /**
     * Seconds every ship's retreat comes before its [retreatAt] in this sim: the frame AI retreats once the published
     * retreat time is within [Tuning.retreatBuffer] (FrameAI.move), so the sims that forecast the flown plan (the search's
     * published-plan sims) use that lead; the search's own tries use 0 (each sim tests the exact retreat time it records).
     */
    private val retreatLead: Float = 0f,
    /**
     * Ships diverted off an enemy that dies anyway (the overkill diversion, [Search.verify]): ship -> the enemy id its
     * target pick skips under every rule, closest included. Absent: none.
     */
    private val avoid: Map<String, String> = emptyMap(),
    /**
     * The forecast's later re-plans ([ReplanDrops], [Tuning.replanDrops]): CAT ships decide vents and renew their bleed
     * at every re-plan point of this sim. False: the plan's own drops only (the search's tries at level 1).
     */
    val replan: Boolean = false,
    /**
     * Each CAT ship's hold forecast for the re-plans' vent test ([ReplanDrops.vent]): the raw landing on it in its last
     * hold sim (else its last sim of any branch), as Search.ventTest reads it. Absent: no re-plan vents for it.
     */
    private val holdForecast: Map<String, CatShield.Forecast> = emptyMap(),
    /** Ships starting on the vent-now branch (vent at t = 0 independently of any later post-retreat [ventAt]). */
    private val ventNow: Set<String> = emptySet(),
    /** Active-search `t = 0` mobility system commands per ship id. */
    private val sysOrders: Map<String, SysOrder> = emptyMap(),
    /** v4's intents (plan2, docs/v4-design.md §6.1): a pinned target, a stand-off and the contingency rule. Null: v3. */
    val intents: CatIntents? = null,
) {
    fun retreatAt(id: String): Float = (retreatAt[id] ?: NEVER).let { if (it >= NEVER) it else it - retreatLead }
    fun ventAt(id: String): Float = ventAt[id] ?: NEVER
    fun bleed(id: String): Float = bleed[id] ?: 0f
    fun rule(id: String): TargetRule = rule[id] ?: TargetRule.CLOSEST
    fun previous(id: String): String? = previous[id]
    fun incoming(id: String): CatShield.Forecast? = incoming[id]
    fun avoid(id: String): String? = avoid[id]
    fun holdForecast(id: String): CatShield.Forecast? = holdForecast[id]
    fun ventsNow(id: String): Boolean = id in ventNow
    fun sysOrder(id: String): SysOrder? = sysOrders[id]
}
