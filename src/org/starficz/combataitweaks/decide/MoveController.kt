package org.starficz.combataitweaks.decide

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipCommand
import com.fs.starfarer.api.combat.ShipSystemAPI
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags
import org.lazywizard.lazylib.MathUtils
import org.starficz.combataitweaks.CombatAIConfig
import org.starficz.combataitweaks.CombatAIv2
import org.starficz.combataitweaks.predictor.OptionRequest
import org.starficz.combataitweaks.predictor.PredictorManager.Companion.ADVANCE
import org.starficz.combataitweaks.predictor.PredictorManager.Companion.BACK_OFF
import org.starficz.combataitweaks.predictor.PredictorManager.Companion.DEFENSE_SUFFIX
import org.starficz.combataitweaks.predictor.PredictorManager.Companion.HOLD
import org.starficz.combataitweaks.predictor.PredictorManager.Companion.STANDOFF
import org.starficz.combataitweaks.predictor.PredictorManager.Companion.SYSTEM_SUFFIX
import org.starficz.combataitweaks.predictor.RequestResult
import org.starficz.combataitweaks.runtime.CombatScan
import org.starficz.combataitweaks.runtime.VanillaManeuver
import org.starficz.combataitweaks.runtime.VanillaTarget
import org.starficz.combataitweaks.sim.OwnPlan
import org.starficz.combataitweaks.sim.Pursuit
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.WeaponAPI
import org.starficz.combataitweaks.predictor.Constants
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Owns the ship's movement (plan §8.2 to §8.4). Main thread.
 * - [options] lists the branches to predict: `HOLD`, `BACK_OFF` and `ADVANCE`, and system variants of the last two
 *   when the ship has a known mobility system ready (milestone 4a: `BACK_OFF` is vanilla's direction, straight
 *   away from the target).
 * - [decide] runs [MoveDecider] on the fresh results every decision tick.
 * - [apply] sets the state's flags every frame (each for 0.1 s), thrusts directly where vanilla won't back off
 *   (automated ships), and uses or blocks the mobility system.
 */
class MoveController(
    private val ship: ShipAPI, private val config: CombatAIConfig, private val defense: DefenseController,
) {

    private val decider = MoveDecider()
    private val profile = MobilityPhases.of(ship)

    /** The latest decision; null while there is no fresh prediction (vanilla moves on its own). */
    var choice: MoveChoice? = null
        private set
    private var driven: RequestResult? = null
    /** The commit plan's order at the last decision (null: off or stale). */
    private var commitOrder: org.starficz.combataitweaks.sim.CommitOrder? = null
    private var target: ShipAPI? = null
    private var holdRange = -1f
    private var lastHoldOk = true
    private var lastRepick = -99f
    private var lastVanillaBackOffFree = false
    private var holdTarget: ShipAPI? = null
    /** The last strafe maneuver CAT handed vanilla: when, on whom, at what surface range. */
    private var issuedAt = -99f
    private var issuedTarget: ShipAPI? = null
    private var issuedRange = 0f
    private var issuedManeuver: Any? = null

    /**
     * The options to predict next. [latest] is the ship's newest results: their committed enemies set the escape
     * direction and the 4b back-off directions. The 4b directions are only asked for while backing off is in play
     * (the ship is backing off, or holding wasn't ok last time), to keep the branch count down.
     * - `HOLD`: keep still (the vent's hold option); `STANDOFF`: the `HOLD` state, just outside every enemy's gun
     *   reach (plan §13.4, its own safety and flux).
     * - `ADVANCE`: close to range and stay (its flux limit); `ADVANCE~`: do it for [REACTION_TIME], then escape (its
     *   safety).
     * - `+DEFENSE` (plan §11b): `HOLD`, `STANDOFF` and `BACK_OFF` with the defensive system used now, when it can be;
     *   every other option keeps it off.
     */
    fun options(target: ShipAPI?, latest: Map<String, RequestResult>): List<OptionRequest> {
        val plain = if (profile != null) MobilityPhases.plainPhases(ship) else emptyList()
        val sys = profile?.let { MobilityPhases.systemPhases(ship, it) }
        val off = defense.plainPlan()
        val on = defense.defensePlan()
        val list = ArrayList<OptionRequest>(14)
        // the commit plan decides the movement: the one single-ship branch left is the vent check's, venting while
        // backing off; none while it is venting already (the user: the rest is wasted CPU). ADVANCE's approach range
        // comes with the plan; with no target, vanilla keeps its own vent logic
        if (org.starficz.combataitweaks.sim.Tuning.commitPlan()) {
            if (target != null && !ship.fluxTracker.isVenting) {
                list += OptionRequest(BACK_OFF, OwnPlan.BackAway(target.id, plain), withVent = true)
            }
            return list
        }
        list += OptionRequest(HOLD, OwnPlan.Hold(plain), withVent = true)
        if (on != null) list += OptionRequest(HOLD + DEFENSE_SUFFIX, OwnPlan.Hold(plain), withVent = false, on)
        if (target != null) {
            val committed = latest[HOLD]?.committed?.keys ?: emptySet()
            val centre = threatCentre(committed)
            // the escape: straight away from the threat (or from the target when nothing commits yet)
            val escape = centre?.let { (cx, cy) -> OwnPlan.Thrust(ship.location.x - cx, ship.location.y - cy, plain) }
                ?: OwnPlan.BackAway(target.id, plain)
            fun thenEscape(first: OwnPlan) = OwnPlan.Then(first, REACTION_TIME, escape)
            val state = choice?.state
            // branches the decision can't pick are skipped (lossless): no ADVANCE while flux keeps it disengaged,
            // and no 4b directions while vanilla's own back-off is ok and free (ties go to it)
            val advanceMatters = !(state == MoveState.DISENGAGE && ship.fluxLevel > config.reengageIfFluxDropsBelowLevel)
            val backingOffMatters = (state == MoveState.BACK_OFF || state == MoveState.DISENGAGE || !lastHoldOk) &&
                !lastVanillaBackOffFree
            list += OptionRequest(STANDOFF, OwnPlan.Standoff(target.id, plain), withVent = false)
            list += OptionRequest(BACK_OFF, OwnPlan.BackAway(target.id, plain), withVent = true)
            if (on != null) {
                list += OptionRequest(STANDOFF + DEFENSE_SUFFIX, OwnPlan.Standoff(target.id, plain), withVent = false, on)
                list += OptionRequest(BACK_OFF + DEFENSE_SUFFIX, OwnPlan.BackAway(target.id, plain), withVent = false, on)
            }
            if (advanceMatters) {
                // with the fleet plan deciding and the worst case not counting for this officer, the "then escape"
                // branch answers nothing (the danger call is the safety): the plain ADVANCE is flown instead
                if (!planDecides()) {
                    list += OptionRequest(ADVANCE + ESCAPE, thenEscape(OwnPlan.Approach(target.id, plain)), withVent = false)
                }
                // keeping it up (close to range and stay): the flux it builds, for the advance flux limit
                list += OptionRequest(ADVANCE, OwnPlan.Approach(target.id, plain), withVent = false)
            }
            if (sys != null) {
                list += OptionRequest(BACK_OFF + SYSTEM_SUFFIX, OwnPlan.BackAway(target.id, sys), withVent = false)
                if (advanceMatters) {
                    list += OptionRequest(ADVANCE + ESCAPE + SYSTEM_SUFFIX,
                        OwnPlan.Then(OwnPlan.Approach(target.id, sys), REACTION_TIME, escape), withVent = false)
                }
            }
            // toward the friendly ships whenever backing off is in play: it wins ties, so it isn't covered by the
            // "vanilla's back-off is free" shortcut
            if (state == MoveState.BACK_OFF || state == MoveState.DISENGAGE || !lastHoldOk) {
                allyDirection()?.let { (dx, dy) ->
                    list += OptionRequest(MoveRule.ALLY_BACK_OFF, OwnPlan.Thrust(dx, dy, plain), withVent = false)
                }
            }
            if (backingOffMatters && centre != null) {
                for ((name, dir) in backOffDirections(centre)) {
                    list += OptionRequest(name, OwnPlan.Thrust(dir.first, dir.second, plain), withVent = false)
                }
            }
        }
        // every option without the suffix keeps the defensive system off
        if (off == null) return list
        return list.map { if (it.system != null) it else OptionRequest(it.name, it.plan, it.withVent, off) }
    }

    /**
     * Toward the DPS-weighted centre of the friendly ships within [ALLY_RANGE] (the help that can bail this ship out),
     * or null when there are none, they are already within [ALLY_CLOSE], or the way leads off the map.
     */
    private fun allyDirection(): Pair<Float, Float>? {
        val engine = Global.getCombatEngine() ?: return null
        val scan = CombatScan.of(engine)
        var cx = 0f; var cy = 0f; var total = 0f
        for (k in scan.ships.indices) {
            val ally = scan.ships[k]
            if (ally === ship || ally.owner != ship.owner) continue
            if (ally.isRetreating || ally.isStationModule) continue
            if (MathUtils.getDistanceSquared(ally.location, ship.location) > ALLY_RANGE * ALLY_RANGE) continue
            val dps = scan.dps(ally)
            if (dps <= 0f) continue
            cx += ally.location.x * dps; cy += ally.location.y * dps; total += dps
        }
        if (total <= 0f) return null
        val dx = cx / total - ship.location.x
        val dy = cy / total - ship.location.y
        val len = sqrt(dx * dx + dy * dy)
        if (len < ALLY_CLOSE) return null
        val reach = ship.maxSpeed * Constants.PREDICTION_DURATION
        val endX = ship.location.x + dx / len * reach; val endY = ship.location.y + dy / len * reach
        if (abs(endX) > engine.mapWidth / 2f - EDGE_MARGIN || abs(endY) > engine.mapHeight / 2f - EDGE_MARGIN) return null
        return (dx / len) to (dy / len)
    }

    /** The DPS-weighted centre of the committed enemies (non-fighter ships), or null when none is around. */
    private fun threatCentre(committed: Set<String>): Pair<Float, Float>? {
        if (committed.isEmpty()) return null
        val engine = Global.getCombatEngine() ?: return null
        val scan = CombatScan.of(engine)
        var cx = 0f; var cy = 0f; var total = 0f
        for (k in scan.ships.indices) {
            val enemy = scan.ships[k]
            if (enemy.id !in committed) continue
            val dps = scan.dps(enemy).coerceAtLeast(1f)
            cx += enemy.location.x * dps; cy += enemy.location.y * dps; total += dps
        }
        return if (total > 0f) (cx / total) to (cy / total) else null
    }

    /**
     * Plan §7 back-off directions (milestone 4b): away from the threat [centre], and +-35, +-70 degrees from it.
     * Directions that could reach within [EDGE_MARGIN] of the map edge within the horizon at full speed are dropped.
     */
    private fun backOffDirections(centre: Pair<Float, Float>): List<Pair<String, Pair<Float, Float>>> {
        val engine = Global.getCombatEngine() ?: return emptyList()
        val away = Math.toDegrees(atan2((ship.location.y - centre.second).toDouble(),
            (ship.location.x - centre.first).toDouble())).toFloat()
        val reach = ship.maxSpeed * Constants.PREDICTION_DURATION
        val halfW = engine.mapWidth / 2f - EDGE_MARGIN
        val halfH = engine.mapHeight / 2f - EDGE_MARGIN
        return DIRECTIONS.mapNotNull { offset ->
            val rad = Math.toRadians((away + offset).toDouble())
            val dx = cos(rad).toFloat(); val dy = sin(rad).toFloat()
            val endX = ship.location.x + dx * reach; val endY = ship.location.y + dy * reach
            if (abs(endX) > halfW || abs(endY) > halfH) null
            else (BACK_OFF + "@" + (if (offset > 0f) "+" else "") + offset.toInt()) to (dx to dy)
        }
    }

    /** One decision tick. Returns null (and drops the decision) without a fresh `HOLD` prediction. */
    fun decide(now: Float, target: ShipAPI, results: Map<String, RequestResult>, vent: VentController): MoveChoice? {
        val fresh = results.values.filter { now - it.outlook.startTime <= VentController.MAX_AGE }
        val options = fresh.mapNotNull { r ->
            val kind = when {
                r.name.startsWith(ADVANCE) -> MoveKind.ADVANCE
                r.name.startsWith(BACK_OFF) -> MoveKind.BACK_OFF
                else -> MoveKind.HOLD
            }
            r.outlook.moveOption(r.name, kind, r.name.endsWith(SYSTEM_SUFFIX), now, ship.maxFlux, r.name.contains(ESCAPE),
                standoff = r.name.startsWith(STANDOFF), defense = r.name.endsWith(DEFENSE_SUFFIX))
        }
        val hullLimit = hullLimit()
        lastHoldOk = options.firstOrNull { it.name == STANDOFF }?.let { MoveRule.ok(it, hullLimit) } ?: true
        lastVanillaBackOffFree = options.firstOrNull { it.name == BACK_OFF }?.let { MoveRule.ok(it, hullLimit) && it.cost <= 0f } ?: false
        // without the commit plan every decision needs HOLD; the plan's orders don't (only the vent branch is predicted)
        if (options.none { it.kind == MoveKind.HOLD } && !org.starficz.combataitweaks.sim.Tuning.commitPlan()) {
            standDown()
            return null
        }
        val advance = fresh.firstOrNull { it.name == ADVANCE + ESCAPE } ?: fresh.firstOrNull { it.name == ADVANCE }
        val gap = advance?.let { MathUtils.getDistance(ship.location, target.location) - it.approachRange } ?: 0f
        // the fleet forecast (everyone on their nearest enemy), blended into the ADVANCE tests by personality
        val engine = Global.getCombatEngine()
        val outlook = engine?.let { org.starficz.combataitweaks.predictor.PredictorManager.getInstance(it).fleetOutlook(now) }
        val c = decider.decide(now, inputs(options, vent.activeVent?.option?.name, hullLimit, gap.coerceAtLeast(0f),
            outlook?.advanceOption(ship.id, now, ship.maxFlux), outlook?.escapeOption(ship.id, now, ship.maxFlux),
            org.starficz.combataitweaks.sim.Tuning.worstCaseWeight(personality()),
            fleetPlanAdvance = outlook?.let { engine?.let { e -> org.starficz.combataitweaks.predictor.PredictorManager
                .getInstance(e).fleetPlanOf(ship.id) } }?.let { it == org.starficz.combataitweaks.sim.FleetPlan.CLOSE },
            commit = engine?.let { org.starficz.combataitweaks.predictor.PredictorManager.getInstance(it)
                .commitOrderOf(ship, now) }.also { commitOrder = it }))
        choice = c
        driven = c.option?.let { o -> fresh.firstOrNull { it.name == o.name } } ?: fresh.firstOrNull { it.name == HOLD }
        this.target = target
        ship.setCustomData(TARGET, target)
        ship.setCustomData(TRACE, c.reason)
        ship.setCustomData(OPTION, c.option?.name)
        return c
    }

    /** Hull lost over the horizon above this makes an option not ok (the vent's limit). */
    private fun hullLimit(): Float {
        // movement's own limit when set (sim/Tuning); else the vent's, as before
        val move = org.starficz.combataitweaks.sim.Tuning.maxHullDamageLevelToMove
        if (move >= 0f) return ship.maxHitpoints * move
        return if (ship.hullLevel < config.stopVentingBelowHullLevel) VentRule.HULL_EPSILON
        else ship.maxHitpoints * config.maxHullDamageLevelToVent
    }

    /** The ship's personality as its AI uses it: the AI config's override, else its captain's (null: none). */
    private fun personality(): String? =
        runCatching { ship.shipAI?.config?.personalityOverride }.getOrNull() ?: ship.captain?.personalityAPI?.id

    /** The fleet plan decides advance or hold, and this ship's officer doesn't lean on the worst case. */
    private fun planDecides(): Boolean = org.starficz.combataitweaks.sim.Tuning.commitPlan() ||
        (org.starficz.combataitweaks.sim.Tuning.planSearch() &&
            org.starficz.combataitweaks.sim.Tuning.worstCaseWeight(personality()) < 0.5f)

    private fun inputs(
        options: List<MoveOption>, ventOption: String?, hullLimit: Float, gap: Float,
        fleetAdvance: MoveOption? = null, fleetEscape: MoveOption? = null, worstCaseWeight: Float = 1f,
        fleetPlanAdvance: Boolean? = null, commit: org.starficz.combataitweaks.sim.CommitOrder? = null,
    ) = MoveInputs(
        options = options,
        venting = ship.fluxTracker.isVenting,
        ventOption = ventOption,
        fluxLevel = ship.fluxLevel,
        hullLimit = hullLimit,
        previous = decider.state,
        advanceGap = gap,
        forceAdvanceIfFluxBelowLevel = config.forceAdvanceIfFluxBelowLevel,
        backoffIfFluxAboveLevel = config.backoffIfFluxAboveLevel,
        backoffIfHardfluxAboveLevel = config.backoffIfHardfluxAboveLevel,
        reengageIfFluxDropsBelowLevel = config.reengageIfFluxDropsBelowLevel,
        maxFluxLevelRaiseToHarass = config.maxFluxLevelRaiseToHarass,
        defenseLead = defense.lead(),
        fleetAdvance = fleetAdvance,
        fleetEscape = fleetEscape,
        worstCaseWeight = worstCaseWeight,
        fleetPlanAdvance = fleetPlanAdvance,
        commit = commit,
    )

    /**
     * With CAT standing down (no enemy ship near, plan §8.5) the defensive system is still CAT's: used when keeping on
     * as vanilla does is worse than with it (torpedoes with no ship near). `HOLD` stands in for vanilla's movement.
     */
    fun standingDownDefense(now: Float, results: Map<String, RequestResult>): Boolean {
        fun option(name: String, defense: Boolean) = results[name]?.takeIf { now - it.outlook.startTime <= VentController.MAX_AGE }
            ?.outlook?.moveOption(name, MoveKind.HOLD, false, now, ship.maxFlux, defense = defense)
        val hold = option(HOLD, false) ?: return false
        val withSystem = option(HOLD + DEFENSE_SUFFIX, true) ?: return false
        if (ship.fluxTracker.isVenting) return false
        return MoveRule.withDefense(inputs(listOf(hold, withSystem), null, hullLimit(), 0f), hold) === withSystem
    }

    /** Gives the ship back to vanilla (no enemies, no prediction, standing down). */
    fun standDown() {
        choice = null
        driven = null
        decider.reset()
        holdRange = -1f
        ship.setCustomData(TRACE, null)
        ship.setCustomData(OPTION, null)
        ship.setCustomData(CombatAIv2.USE_MOVEMENT_SYSTEM_TO_BACKOFF, false)
        ship.setCustomData(CombatAIv2.USE_MOVEMENT_SYSTEM_TO_ADVANCE, false)
    }

    /** Every frame: the flags of the current state (plan §8.4), direct thrust, the mobility system. */
    fun apply(holdWhileVenting: Boolean) {
        val c = choice ?: return
        val target = target?.takeIf { it.isAlive && !it.isHulk }
        // make vanilla maneuver on the ship CAT predicted against, so the range flags apply to it. Vanilla takes
        // the override when it next picks a maneuver and then clears it, so it is set every frame (as vanilla's
        // own DarkenedGazeSystemAI does)
        if (c.state != MoveState.HOLD) holdRange = -1f
        val standoffRange = driven?.takeIf { it.name.startsWith(STANDOFF) }?.standoffRange?.takeIf { it > 0f }
        if (target != null && c.state == MoveState.HOLD) {
            if (standoffRange != null) {
                // vanilla's strafe backs up only once it is 100 inside its range: start that at the standoff
                holdRange = standoffRange + STANDOFF_BAND
                holdTarget = target
            } else if (holdRange < 0f || holdTarget !== target) {
                // no standoff (no prediction for it): the range it had when it started holding
                holdRange = MathUtils.getDistance(ship.location, target.location)
                holdTarget = target
            }
        }
        if (target != null) {
            val ai = ship.shipAI
            ai?.setTargetOverride(target)
            val now = Global.getCombatEngine()?.getTotalElapsedTime(false) ?: 0f
            // ADVANCE and HOLD: hand vanilla the strafe maneuver itself (the override doesn't count while an order
            // brings its own maneuver, e.g. escorting the flagship), re-issued before it runs out
            val centre = when (c.state) {
                MoveState.ADVANCE -> advanceRange(target)
                MoveState.HOLD -> holdRange.takeIf { it > 0f }
                else -> null
            }
            val issued = centre != null && issueStrafe(now, target, centre - ship.collisionRadius - target.collisionRadius)
            // otherwise: a maneuver vanilla picked earlier runs for 2-5 s; when it is on another ship, have it
            // re-pick now (at most once a second, so vanilla's own maneuvers still get to run)
            if (!issued && ai != null && VanillaTarget.of(ship) !== target && now - lastRepick >= REPICK_INTERVAL) {
                ai.cancelCurrentManeuver()
                lastRepick = now
            }
        } else { issuedTarget = null; issuedManeuver = null }
        val flags = ship.aiFlags
        if (c.state == MoveState.ADVANCE && target != null && org.starficz.combataitweaks.sim.Tuning.advanceSpacing >= 0.5f) {
            advanceSpacing(Global.getCombatEngine()?.getTotalElapsedTime(false) ?: 0f, target)
        }
        when (c.state) {
            MoveState.ADVANCE -> {
                flags.setFlag(AIFlags.DO_NOT_BACK_OFF, FLAG_DURATION)
                flags.setFlag(AIFlags.HARASS_MOVE_IN, FLAG_DURATION)
                flags.unsetFlag(AIFlags.HARASS_MOVE_IN_COOLDOWN)
                flags.unsetFlag(AIFlags.BACK_OFF)
                flags.unsetFlag(AIFlags.DO_NOT_PURSUE)
                flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE)
                // the lever that actually brings it closer: cap the range vanilla holds at its engagement range
                val range = target?.let { advanceRange(it) } ?: 0f
                if (range > 0f) flags.setFlag(AIFlags.BACK_OFF_MAX_RANGE, FLAG_DURATION, range + Pursuit.PRESS_IN)
            }
            MoveState.HOLD -> {
                // the standoff backs up as enemies close: vanilla's strafe does that only without DO_NOT_BACK_OFF
                // (it also backs up with worse flux than its target, which only adds distance). Keeping still
                // without a standoff stops it backing off at all
                if (standoffRange != null) flags.unsetFlag(AIFlags.DO_NOT_BACK_OFF)
                else flags.setFlag(AIFlags.DO_NOT_BACK_OFF, FLAG_DURATION)
                flags.unsetFlag(AIFlags.BACK_OFF)
                flags.unsetFlag(AIFlags.DO_NOT_PURSUE)
                // the standoff's range (or the one it had when it started holding): no closer (vanilla would press
                // in), no further
                if (target != null) {
                    flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, FLAG_DURATION, holdRange)
                    flags.setFlag(AIFlags.BACK_OFF_MAX_RANGE, FLAG_DURATION, holdRange)
                }
            }
            MoveState.BACK_OFF, MoveState.DISENGAGE -> {
                flags.setFlag(AIFlags.BACK_OFF, FLAG_DURATION)
                flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION)
                flags.unsetFlag(AIFlags.DO_NOT_BACK_OFF)
                flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE)
                if (c.state == MoveState.DISENGAGE) {
                    val clear = driven?.clearRange?.takeIf { it > 0f } ?: DEFAULT_CLEAR_RANGE
                    flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, FLAG_DURATION, clear.coerceIn(MIN_CLEAR_RANGE, MAX_CLEAR_RANGE))
                } else flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE)
                // a 4b direction is flown directly; vanilla's own direction too for automated ships, which ignore
                // BACK_OFF unless venting (plan §8.4)
                val plan = driven?.plan
                val field = fieldHeading()
                if (field != null && field.isEmpty()) holdPosition()
                else if (field != null) thrust(field[0], field[1])
                else if (plan is OwnPlan.Thrust) thrust(plan.dirX, plan.dirY)
                else if (target != null && !vanillaBacksOff()) {
                    thrust(ship.location.x - target.location.x, ship.location.y - target.location.y)
                }
            }
            MoveState.VENTING -> {
                // plan §8.4: a safe vent CAT chose to do in place holds position; any other vent backs off
                if (holdWhileVenting) {
                    flags.setFlag(AIFlags.DO_NOT_BACK_OFF, FLAG_DURATION)
                    flags.setFlag(AIFlags.DO_NOT_BACK_OFF_EVEN_WHILE_VENTING, FLAG_DURATION)
                    flags.unsetFlag(AIFlags.BACK_OFF)
                    flags.unsetFlag(AIFlags.DO_NOT_PURSUE)
                    flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE)
                    flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE)
                } else {
                    flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, FLAG_DURATION, DEFAULT_CLEAR_RANGE)
                    flags.setFlag(AIFlags.BACK_OFF, FLAG_DURATION)
                    flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION)
                    flags.unsetFlag(AIFlags.DO_NOT_BACK_OFF)
                    flags.unsetFlag(AIFlags.DO_NOT_BACK_OFF_EVEN_WHILE_VENTING)
                    flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE)
                    // falling back under the commit plan: the vent's way back climbs the field too
                    fieldHeading()?.let { if (it.isEmpty()) holdPosition() else thrust(it[0], it[1]) }
                }
            }
        }
        applySystem(c)
    }

    /**
     * The strafe maneuver on [target] at [surface] range (plan §8.4): handed over again as soon as vanilla runs
     * something else (it ran out, or vanilla picked another), or the target or range changed. When the current
     * maneuver can't be read, on a timer instead. False when vanilla's AI can't take one.
     */
    private fun issueStrafe(now: Float, target: ShipAPI, surface: Float): Boolean {
        val last = issuedManeuver
        if (last != null && issuedTarget === target && abs(surface - issuedRange) <= RANGE_TOLERANCE) {
            val current = VanillaManeuver.isCurrent(ship, last)
            if (current == true || (current == null && now - issuedAt < REISSUE_INTERVAL)) return true
        }
        val maneuver = VanillaManeuver.strafe(ship, target, surface, MANEUVER_SECONDS) ?: return false
        issuedManeuver = maneuver; issuedAt = now; issuedTarget = target; issuedRange = surface
        return true
    }

    /**
     * The range ADVANCE closes to on [target]: the driven branch's, or under the commit plan (no ADVANCE branch) the
     * plan's approach range; null without either.
     */
    private fun advanceRange(target: ShipAPI): Float? {
        driven?.approachRange?.takeIf { it > 0f }?.let { return it }
        val engine = Global.getCombatEngine() ?: return null
        val now = engine.getTotalElapsedTime(false)
        return org.starficz.combataitweaks.predictor.PredictorManager.getInstance(engine).fleetOutlook(now)
            ?.approachRange(ship.id, target.id)?.takeIf { it > 0f }
    }

    /** Vanilla backs off on the BACK_OFF flag unless its AI config forbids it outside a vent (automated ships). */
    private fun vanillaBacksOff(): Boolean = ship.shipAI?.config?.backingOffWhileNotVentingAllowed != false

    /**
     * Thrusts toward world direction (dx, dy) with the engine commands, the move the back-off branches predict.
     * Only the movement commands are touched (vanilla keeps turning, shielding and firing). Blocks remove every
     * command of a type, ours included, so a type we give is never blocked.
     */
    /**
     * The commit plan's retreat ([org.starficz.combataitweaks.sim.RetreatField]): the direction out of the enemies'
     * reach and behind the allies, from the ships as they are now; null unless the plan has this ship falling back
     * and the field is on.
     */
    private fun fieldHeading(): FloatArray? {
        val order = commitOrder ?: return null
        if (order == org.starficz.combataitweaks.sim.CommitOrder.ADVANCE ||
            org.starficz.combataitweaks.sim.Tuning.fieldRetreat < 0.5f) return null
        val engine = Global.getCombatEngine() ?: return null
        // live ships make the field; wrecks only block (weight 0, owner -1: no side's threat or cover)
        val ships = engine.ships.filter { s ->
            !s.isFighter && !s.isStationModule && (s.isHulk || (s.isAlive && s.owner in 0..1))
        }
        val self = ships.indexOf(ship).takeIf { it >= 0 } ?: return null
        val f = org.starficz.combataitweaks.sim.RetreatField.Ships(ships.size)
        for ((k, s) in ships.withIndex()) {
            f.x[k] = s.location.x; f.y[k] = s.location.y
            f.vx[k] = s.velocity.x; f.vy[k] = s.velocity.y; f.radius[k] = s.collisionRadius
            f.hullLevel[k] = s.hullLevel; f.explosion[k] = s.shipExplosionRadius
            if (s.isHulk) { f.owner[k] = -1; continue }
            f.owner[k] = s.owner
            // only ships holding the line cover: not backing off (CAT's state, or vanilla's flag), venting,
            // overloaded or retreating from the battle
            val state = s.customData[org.starficz.combataitweaks.CombatAIv2.BEHAVIOR_STATE]?.toString()
            f.cover[k] = state != "BACK_OFF" && state != "VENTING" && !s.fluxTracker.isVenting &&
                !s.fluxTracker.isOverloaded && !s.isRetreating &&
                s.aiFlags?.hasFlag(com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags.BACKING_OFF) != true
            var reach = 0f
            for (w in s.allWeapons) {
                if (w.isDecorative || w.slot.isDecorative ||
                    w.type == com.fs.starfarer.api.combat.WeaponAPI.WeaponType.MISSILE) continue
                if (w.range > reach) reach = w.range
            }
            f.reach[k] = reach + s.collisionRadius
            f.closing[k] = org.starficz.combataitweaks.sim.RetreatField.closing(s.maxSpeed,
                s.system?.let { org.starficz.combataitweaks.capture.mobilityInfo(it) },
                org.starficz.combataitweaks.sim.Tuning.retreatBufferSeconds)
            f.weight[k] = org.starficz.combataitweaks.sim.RetreatField.weight(when (s.hullSize) {
                com.fs.starfarer.api.combat.ShipAPI.HullSize.FRIGATE -> org.starficz.combataitweaks.sim.HullClass.FRIGATE
                com.fs.starfarer.api.combat.ShipAPI.HullSize.DESTROYER -> org.starficz.combataitweaks.sim.HullClass.DESTROYER
                com.fs.starfarer.api.combat.ShipAPI.HullSize.CRUISER -> org.starficz.combataitweaks.sim.HullClass.CRUISER
                com.fs.starfarer.api.combat.ShipAPI.HullSize.CAPITAL_SHIP -> org.starficz.combataitweaks.sim.HullClass.CAPITAL
                else -> org.starficz.combataitweaks.sim.HullClass.OTHER
            })
        }
        // far enough back (every enemy ship the buffer out of reach): hold there (an empty direction)
        if (org.starficz.combataitweaks.sim.RetreatField.beyondBuffer(f, self, ship.collisionRadius)) return FloatArray(0)
        return org.starficz.combataitweaks.sim.RetreatField.heading(f, self, ship.maxSpeed, ship.collisionRadius)
    }

    // advance spacing (Tuning.advanceSpacing): the side to strafe (+1 left, -1 right, 0 none), whether forward thrust
    // is held, and when they were last worked out
    private var spacingSide = 0
    private var spacingHoldForward = false
    private var spacingAt = -99f
    /** Why the last spacing correction was made, for the trace. */
    var spacingReason: String? = null
        private set

    /**
     * Keeps an advancing ship out of its allies' way, on top of vanilla's strafe: every [SPACING_EVERY] s it works out
     * a sideways strafe, applied every frame. First match:
     * 1. an ally within both radii + [SPACING_GAP] and closing: strafe away from it (and no forward thrust while it is
     *    ahead);
     * 2. an ally or a wreck on the line to the target, nearer than the target: strafe to the side away from it;
     * 3. in an ally's line of fire to its target (any size; vanilla only steps out for allies its own size or bigger):
     *    strafe out of the lane.
     */
    private fun advanceSpacing(now: Float, target: ShipAPI) {
        if (now - spacingAt >= SPACING_EVERY) {
            spacingAt = now
            spacingSide = 0; spacingHoldForward = false; spacingReason = null
            val engine = Global.getCombatEngine()
            if (engine != null) workOutSpacing(engine, target)
            ship.setCustomData(SPACING_TRACE, spacingReason)
        }
        if (spacingSide != 0) {
            val (go, stop) = if (spacingSide > 0) ShipCommand.STRAFE_LEFT to ShipCommand.STRAFE_RIGHT
                else ShipCommand.STRAFE_RIGHT to ShipCommand.STRAFE_LEFT
            ship.giveCommand(go, null, 0)
            ship.blockCommandForOneFrame(stop)
        }
        if (spacingHoldForward) ship.blockCommandForOneFrame(ShipCommand.ACCELERATE)
    }

    private fun workOutSpacing(engine: com.fs.starfarer.api.combat.CombatEngineAPI, target: ShipAPI) {
        val px = ship.location.x; val py = ship.location.y
        val rad = Math.toRadians(ship.facing.toDouble())
        val fx = cos(rad).toFloat(); val fy = sin(rad).toFloat()
        val lx = -fy; val ly = fx   // left of facing
        // the side (+1 left) that moves along the world direction (wx, wy)
        fun sideOf(wx: Float, wy: Float) = if (wx * lx + wy * ly >= 0f) 1 else -1
        val others = engine.ships.filter { it !== ship && !it.isFighter && !it.isShuttlePod && !it.isStationModule &&
            (it.isHulk || (it.owner == ship.owner && it.isAlive)) }
        // 1. too close and closing
        for (o in others) {
            if (o.isHulk) continue
            val dx = o.location.x - px; val dy = o.location.y - py
            val d = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-3f)
            if (d > ship.collisionRadius + o.collisionRadius + SPACING_GAP) continue
            val closing = ((ship.velocity.x - o.velocity.x) * dx + (ship.velocity.y - o.velocity.y) * dy) / d
            if (closing <= 0f) continue
            spacingSide = sideOf(-dx, -dy)
            spacingHoldForward = dx * fx + dy * fy > 0f
            spacingReason = "too close to ${o.hullSpec.hullId}"
            return
        }
        // 2. in the path to the target
        val tx = target.location.x - px; val ty = target.location.y - py
        val tl = sqrt(tx * tx + ty * ty).coerceAtLeast(1e-3f)
        val ux = tx / tl; val uy = ty / tl
        var nearest = Float.MAX_VALUE
        for (o in others) {
            val ox = o.location.x - px; val oy = o.location.y - py
            val along = ox * ux + oy * uy
            if (along <= 0f || along >= tl - target.collisionRadius) continue
            val across = ox * -uy + oy * ux
            if (kotlin.math.abs(across) > ship.collisionRadius + o.collisionRadius + PATH_PAD) continue
            if (along < nearest) {
                nearest = along
                // away from the obstacle, across the path
                val s = if (across >= 0f) -1f else 1f
                spacingSide = sideOf(-uy * s, ux * s)
                spacingReason = (if (o.isHulk) "wreck " else "ally ") + "${o.hullSpec.hullId} in the path"
            }
        }
        if (spacingSide != 0) return
        // 3. in an ally's line of fire
        for (o in others) {
            if (o.isHulk) continue
            val t = o.shipTarget?.takeIf { it.isAlive && it.owner != o.owner } ?: continue
            val ax = t.location.x - o.location.x; val ay = t.location.y - o.location.y
            val al = sqrt(ax * ax + ay * ay).coerceAtLeast(1e-3f)
            val vx = ax / al; val vy = ay / al
            val sx = px - o.location.x; val sy = py - o.location.y
            val along = sx * vx + sy * vy
            if (along <= o.collisionRadius || along >= al - t.collisionRadius) continue
            val across = sx * -vy + sy * vx
            if (kotlin.math.abs(across) > ship.collisionRadius + LANE_PAD) continue
            val s = if (across >= 0f) 1f else -1f
            spacingSide = sideOf(-vy * s, vx * s)
            spacingReason = "in ${o.hullSpec.hullId}'s line of fire"
            return
        }
    }

    /** Holds position (the retreat buffer): brakes, no thrust or strafe; vanilla keeps turning, shielding and firing. */
    private fun holdPosition() {
        ship.giveCommand(ShipCommand.DECELERATE, null, 0)
        for (cmd in arrayOf(ShipCommand.ACCELERATE, ShipCommand.ACCELERATE_BACKWARDS, ShipCommand.STRAFE_LEFT,
                ShipCommand.STRAFE_RIGHT)) ship.blockCommandForOneFrame(cmd)
    }

    private fun thrust(dx: Float, dy: Float) {
        val len = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-3f)
        val rad = Math.toRadians(ship.facing.toDouble())
        val fx = cos(rad).toFloat(); val fy = sin(rad).toFloat()
        val forward = (dx * fx + dy * fy) / len
        val left = (-dx * fy + dy * fx) / len   // left of facing is facing + 90
        when {
            forward > AXIS_DEADZONE -> { ship.giveCommand(ShipCommand.ACCELERATE, null, 0); ship.blockCommandForOneFrame(ShipCommand.ACCELERATE_BACKWARDS) }
            forward < -AXIS_DEADZONE -> { ship.giveCommand(ShipCommand.ACCELERATE_BACKWARDS, null, 0); ship.blockCommandForOneFrame(ShipCommand.ACCELERATE) }
            else -> { ship.blockCommandForOneFrame(ShipCommand.ACCELERATE); ship.blockCommandForOneFrame(ShipCommand.ACCELERATE_BACKWARDS) }
        }
        when {
            left > AXIS_DEADZONE -> { ship.giveCommand(ShipCommand.STRAFE_LEFT, null, 0); ship.blockCommandForOneFrame(ShipCommand.STRAFE_RIGHT) }
            left < -AXIS_DEADZONE -> { ship.giveCommand(ShipCommand.STRAFE_RIGHT, null, 0); ship.blockCommandForOneFrame(ShipCommand.STRAFE_LEFT) }
            else -> { ship.blockCommandForOneFrame(ShipCommand.STRAFE_LEFT); ship.blockCommandForOneFrame(ShipCommand.STRAFE_RIGHT) }
        }
        ship.blockCommandForOneFrame(ShipCommand.DECELERATE)
    }

    /**
     * Plan §8.3: use the system when the driven option is a system variant (a toggle stays on while it is);
     * otherwise block vanilla's use for systems v1 overrode. Publishes SCY's two keys either way.
     */
    private fun applySystem(c: MoveChoice) {
        val useSystem = c.option?.system == true
        val backingOff = c.state == MoveState.BACK_OFF || c.state == MoveState.DISENGAGE
        ship.setCustomData(CombatAIv2.USE_MOVEMENT_SYSTEM_TO_BACKOFF, useSystem && backingOff)
        ship.setCustomData(CombatAIv2.USE_MOVEMENT_SYSTEM_TO_ADVANCE, useSystem && c.state == MoveState.ADVANCE)
        if (profile?.enforceOverride == true) useSystem(ship, useSystem)
    }

    companion object {
        /** Advance spacing (Tuning.advanceSpacing): how often it is worked out, and its distances. */
        const val SPACING_EVERY = 0.25f
        /** Custom data key: why the last spacing correction was made (null: none), for the trace. */
        const val SPACING_TRACE = "CAT_ADVANCE_SPACING"
        const val SPACING_GAP = 150f
        const val PATH_PAD = 50f
        const val LANE_PAD = 50f
        /** Custom-data keys: the latest decision's reason line, and the option it drives. */
        const val TRACE = "CAT_MOVE_TRACE"
        const val OPTION = "CAT_MOVE_OPTION"
        /** The ship CAT advances on and backs off from (for the trace). */
        const val TARGET = "CAT_MOVE_TARGET"
        private const val FLAG_DURATION = 0.1f
        /** Disengage range when nothing commits (v1's value), and the clamp on the computed one. */
        private const val DEFAULT_CLEAR_RANGE = 2500f
        private const val MIN_CLEAR_RANGE = 1000f
        private const val MAX_CLEAR_RANGE = 4000f
        private const val AXIS_DEADZONE = 0.3f
        private const val EDGE_MARGIN = 300f
        private val DIRECTIONS = listOf(0f, 35f, -35f, 70f, -70f)
        /** Suffix of the options judged "do it, then escape". */
        const val ESCAPE = "~"
        private const val REPICK_INTERVAL = 1f
        /** A handed-over strafe maneuver lasts [MANEUVER_SECONDS] (vanilla: +-0.5 s); re-issued after this. */
        private const val REISSUE_INTERVAL = 1f
        private const val MANEUVER_SECONDS = 3f
        /**
         * Translation of obfuscated code (StrafeTargetManeuverV2): the strafe closes in beyond its range + 20 and
         * backs up only inside its range - 100. The standoff flies its range + this, so it backs up at the standoff
         * and never sits closer than the sim has it.
         */
        private const val STANDOFF_BAND = 100f
        /** A range change bigger than this re-issues the maneuver at once. */
        private const val RANGE_TOLERANCE = 50f
        /** Friendly ships within this range count as help; within [ALLY_CLOSE] the ship is already with them. */
        private const val ALLY_RANGE = 3000f
        private const val ALLY_CLOSE = 300f
        /**
         * How long the ship keeps doing an option before it can turn around: the decision's 0.5 s hysteresis plus
         * about 0.2 s of decision tick and prediction age. The "then escape" options switch to the escape here.
         */
        val REACTION_TIME get() = org.starficz.combataitweaks.sim.Tuning.reactionTime

        /** Turns the ship's system on ([use]) or keeps it off: toggles flip to match, others fire or are blocked. */
        fun useSystem(ship: ShipAPI, use: Boolean) {
            val sys = ship.system ?: return
            if (sys.specAPI.isToggle) {
                if (!sys.isCoolingDown && (use xor sys.isOn)) ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0)
            } else if (use && sys.state == ShipSystemAPI.SystemState.IDLE) {
                ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0)
            } else if (!use) {
                ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
            }
        }
    }
}
