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
    /** Seconds [id] has held its current stance before the snapshot (the rollout's "time since the stance changed"). */
    fun since(id: String): Float = 0f
    /**
     * The rollout continuation (docs/v4-design.md §6.1): at every decision point (each [RETARGET_STEPS] steps from
     * t = 0) the sim fills [s] for each live CAT ship; fill [out] and return true to act (the sim applies it from then
     * on), false to keep flying the intent (the first decision window). The contingency's back-off overrides it.
     */
    fun rollout(id: String, s: RolloutState, out: RolloutChoice): Boolean = false
}

/** Most target candidates a rollout decision sees ([RolloutState]): the current target and the nearest enemies. */
const val ROLLOUT_CANDS = 6

/**
 * One CAT ship's state at a rollout decision point, filled by the sim (VanillaSim's CatSteering), read by v4's
 * continuation policy (plan2.RolloutPolicy). Levels are 0..1 shares of max; rates per second.
 */
class RolloutState {
    var time = 0f
    var flux = 0f; var hardFlux = 0f; var hull = 1f; var armor = 1f
    var overloaded = false; var venting = false; var shield = false; var canVent = false
    /** Raw damage landing on it a second over the last 1.5 s, over its max hull (the snapshot's recent damage before t = 0). */
    var inRate = 0f
    /** Summed sustained dps of the live enemies whose gun reach covers it, and of allies whose gun reach covers its target, over its own dps (+1). */
    var threat = 0f; var support = 0f
    /** Its target: edge gap over its gun reach, closing speed over its top speed, flux, hull, down. */
    var gap = 0f; var closing = 0f; var tgtFlux = 0f; var tgtHull = 1f; var tgtDown = false; var hasTarget = false
    var sysReady = false
    /** 0 press, 1 hold range, 2 back off (as flown now, the contingency included), and seconds since it last changed. */
    var stance = 0; var since = 0f
    /** Target candidates: agent index, edge gap over its gun reach, flux, hull, down, the current target, the nearest, the danger round it (other enemies' dps near it over its own). */
    var nCands = 0
    val cIdx = IntArray(ROLLOUT_CANDS); val cGap = FloatArray(ROLLOUT_CANDS); val cFlux = FloatArray(ROLLOUT_CANDS)
    val cHull = FloatArray(ROLLOUT_CANDS); val cDown = BooleanArray(ROLLOUT_CANDS); val cCur = BooleanArray(ROLLOUT_CANDS)
    val cNear = BooleanArray(ROLLOUT_CANDS); val cDanger = FloatArray(ROLLOUT_CANDS)
}

/** A rollout decision ([CatIntents.rollout]): stance 0 / 1 / 2, target candidate (-1: keep), flux 0 none / 1 bleed / 2 vent, system use. */
class RolloutChoice {
    var stance = 0; var target = -1; var flux = 0; var sys = false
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
    /**
     * The low-level controller CAT ships fly by ([ShipController], docs/v4-design.md §8.1): CAT's steering by default;
     * the replay may pick the offline-only vanilla-mimic stand-in ([MimicController]).
     */
    val controller: ShipController = CatSteerController,
    /** The learner's record of every step of this run ([ControlRecord]); null: off (the replay's REPLAY_V4_CTRLLOG). */
    val controlLog: ((ControlRecord) -> Unit)? = null,
    /** Seconds since the snapshot the intents are flown before the continuation ([MimicController]'s window). */
    val window: Float = 0f,
    /**
     * Each CAT ship's executor action at the run's start ([DirectAction], docs/oracle-design.md §4 draft 3), flown when
     * [controller] flies them ([ShipController.flyDirect], [DirectController]); launch times are sim time. Absent: the
     * action's defaults (forward, efficient, CAT's shield, the closest enemy). The search sets later ones on the running
     * sim (VanillaSim.CatSteering.setDirect).
     */
    val direct: Map<String, DirectAction> = emptyMap(),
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
    fun direct(id: String): DirectAction? = direct[id]

    /**
     * This policy [dt] s later in sim time (a run that didn't start at this policy's snapshot: the offline planning
     * fork and battle loop, tools/oracle): retreat, vent and bleed times, the window, the intents' "since" and the
     * rollout's clock move by [dt]. The forecasts aren't moved: they must be empty.
     */
    fun shifted(dt: Float): CatPolicy {
        require(incoming.isEmpty() && holdForecast.isEmpty()) { "CatPolicy.shifted: forecasts unsupported" }
        fun sh(m: Map<String, Float>) = m.mapValues { (_, v) -> if (v >= NEVER) v else v + dt }
        val inner = intents
        val moved = if (inner == null) null else object : CatIntents {
            override fun pinned(id: String) = inner.pinned(id)
            override fun standoff(id: String) = inner.standoff(id)
            override fun hullFloor(id: String) = inner.hullFloor(id)
            override fun since(id: String) = inner.since(id) - dt
            override fun rollout(id: String, s: RolloutState, out: RolloutChoice): Boolean {
                val t = s.time
                s.time = t - dt
                try { return inner.rollout(id, s, out) } finally { s.time = t }
            }
        }
        return CatPolicy(sh(retreatAt), sh(ventAt), bleed.mapValues { (_, v) -> if (v > 0f) v + dt else v }, rule, previous,
            incoming, retreatLead, avoid, replan, holdForecast, ventNow, sysOrders, moved, controller, controlLog, window + dt,
            direct.mapValues { (_, a) -> a.copy().also { c -> c.launches.clear(); a.launches.mapTo(c.launches) { MissileLaunch(it.slotId, it.time + dt, it.target) } } })
    }
}
