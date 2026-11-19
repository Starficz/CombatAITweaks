package org.starficz.combataitweaks.predictor


import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.ShieldAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ViewportAPI
import com.fs.starfarer.api.input.InputEventAPI
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin
import kotlinx.coroutines.*
import org.lwjgl.opengl.GL11
import org.starficz.combataitweaks.CombatAIConfig
import org.starficz.combataitweaks.CombatAIv2
import org.starficz.combataitweaks.capture.captureDamage
import org.starficz.combataitweaks.capture.captureMissingDefenses
import org.starficz.combataitweaks.decide.MoveController
import org.starficz.combataitweaks.decide.MoveState
import org.starficz.combataitweaks.capture.captureMotion
import org.starficz.combataitweaks.capture.captureVanilla
import org.starficz.combataitweaks.sim.DamageInputs
import org.starficz.combataitweaks.sim.DamageSim
import org.starficz.combataitweaks.sim.OwnFire
import org.starficz.combataitweaks.sim.Coupling
import org.starficz.combataitweaks.sim.Reactions
import org.starficz.combataitweaks.sim.SideFire
import org.starficz.combataitweaks.sim.SimParams
import org.starficz.combataitweaks.sim.Timeline
import org.starficz.combataitweaks.sim.World
import org.starficz.combataitweaks.sim.FleetSim
import org.starficz.combataitweaks.sim.FleetPlan
import org.starficz.combataitweaks.sim.FleetPlanner
import org.starficz.combataitweaks.sim.CommitOrder
import org.starficz.combataitweaks.sim.CommitPlanner
import org.starficz.combataitweaks.sim.Schedule
import org.starficz.combataitweaks.sim.NEVER
import org.starficz.combataitweaks.sim.DT
import org.starficz.combataitweaks.sim.Tuning
import org.starficz.combataitweaks.ui.ConfigDialog.Companion.ENABLE_CAT_AI_TAG
import java.awt.Color
import java.util.*
import java.util.concurrent.Executors
import org.starficz.combataitweaks.sim.Scratch
import org.starficz.combataitweaks.sim.PredictedBranch
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.cos
import kotlin.math.sin
import kotlin.text.removePrefix

// Global Coroutine scope so we don't leak thread pools between combat engagements
object PredictorThreadPool {
    // Leave cores for the game's own threads (main loop, GC, sound): the predictor reruns as soon as it finishes, so
    // it would otherwise keep every core busy for the whole battle.
    // cat.threads (the tuning servers: several games share the machine) caps it
    private val threads = (Integer.getInteger("cat.threads") ?: (Runtime.getRuntime().availableProcessors() - 2))
        .coerceAtLeast(1)
    private val threadFactory = ThreadFactory { r ->
        Thread(r).apply {
            name = "Starficz-CAT-Predictor-Worker-${UUID.randomUUID().toString().take(4)}"
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    val dispatcher = Executors.newFixedThreadPool(threads, threadFactory).asCoroutineDispatcher()
    val scope = CoroutineScope(dispatcher + SupervisorJob())
}

class PredictorManager private constructor() {

    companion object {

        private const val DATA_KEY = "CAT_PREDICTOR"
        const val FLAG_KEY = "NEEDS_CAT_PREDICTOR"
        private const val MIN_BATCH_INTERVAL = 0.1f
        /** A fleet forecast older than this (game seconds) isn't used: the ships act on their own forecasts only. */
        private const val FLEET_MAX_AGE = 1f
        /** Option names (plan §7); the vent decision reads HOLD and BACK_OFF. */
        const val HOLD = "HOLD"
        /** The standoff `HOLD` (plan §13.4): what the `HOLD` state is judged by and flies. */
        const val STANDOFF = "STANDOFF"
        const val ADVANCE = "ADVANCE"
        const val BACK_OFF = "BACK_OFF"
        const val SYSTEM_SUFFIX = "+SYSTEM"
        /** The option with the ship's defensive system used now (plan §11b). */
        const val DEFENSE_SUFFIX = org.starficz.combataitweaks.decide.MoveRule.DEFENSE_SUFFIX
        fun getInstance(engine: CombatEngineAPI): PredictorManager {
            if (!engine.customData.containsKey(DATA_KEY)) {
                engine.customData[DATA_KEY] = PredictorManager()
            }
            return engine.customData[DATA_KEY] as PredictorManager
        }
    }

    /** The damage inputs of the newest batch, for the trace recorder. */
    @Volatile var latestDamageInputs: org.starficz.combataitweaks.sim.DamageInputs? = null
        private set
    @Volatile private var isSimulating = false
    /** Batches finished, their worker wall time (ms) and branches, for the battle check's throughput line. */
    var batchesCompleted = 0
        private set
    var batchMillisTotal = 0L
        private set
    var branchesTotal = 0
        private set
    @Volatile private var lastBatchMillis = 0L
    @Volatile private var lastBatchBranches = 0
    /** The plan search's last batch: moves forecast, ships following the plan, of those holding. */
    @Volatile private var lastPlanMoves = 0
    @Volatile private var lastPlanShips = 0
    @Volatile private var lastPlanHolds = 0
    /** Over the battle: moves forecast and taken, and ship-batches following the plan and holding by it. */
    var planMovesTried = 0
        private set
    var planMovesTaken = 0
        private set
    var planShipBatches = 0
        private set
    var planHoldShipBatches = 0
        private set
    /** The commit plan's doom check: ship-batches found doomed (even retreating alone now ends in trouble). */
    var commitDoomedShipBatches = 0
        private set
    private var lastBatchStart = -1f
    private val outputRef = AtomicReference<SimulationOutput?>(null)

    /** Latest options each CAT ship asked for, with when it asked. */
    private val pendingRequests = HashMap<String, Pair<Float, List<OptionRequest>>>()
    private var latestResults: Map<String, Map<String, RequestResult>> = emptyMap()
    private var latestEnemyTimelines: Map<String, Timeline> = emptyMap()

    private val resultTimestamps = HashMap<String, Float>()
    private val timelineTimestamps = HashMap<String, Float>()

    /** Asks for [options] to be predicted for [ship] in the next batch; replaces what it asked for before. */
    fun request(ship: ShipAPI, options: List<OptionRequest>) {
        val engine = Global.getCombatEngine() ?: return
        pendingRequests[ship.id] = engine.getTotalElapsedTime(false) to options
    }

    /** The newest predicted options of [shipId] by name (empty when there are none). */
    fun results(shipId: String): Map<String, RequestResult> = latestResults[shipId] ?: emptyMap()

    /** The newest fleet forecast (every ship on its nearest enemy), set on the main thread when a batch lands. */
    private var latestFleet: FleetOutlook? = null
    /**
     * A batch kept as a snapshot (traced games, docs/vanilla-sim-plan.md): its inputs from the launch, written once
     * the batch lands with its commit schedules.
     */
    private var pendingSnapshot: org.starficz.combataitweaks.sim.Snapshot? = null

    /** The fleet plan ([FleetPlanner]): each CAT ship's advance (CLOSE) or hold, kept across batches. */
    private val fleetPlans = HashMap<String, FleetPlan>()
    /** When a move last changed each ship's plan choice (game time): it stays put for [Tuning.fleetPlanLock]. */
    private val planChangedAt = HashMap<String, Float>()

    /** [shipId]'s choice in the fleet plan (CLOSE: advance, HOLD: hold), or null when the plan search is off. */
    fun fleetPlanOf(shipId: String): FleetPlan? = if (Tuning.planSearch()) fleetPlans[shipId] else null

    /** The commit plan from the last batch: each CAT ship's schedule, in seconds from [commitSnapshot]. */
    private var commitSchedules: Map<String, Schedule> = emptyMap()
    private var commitSnapshot = -999f
    /** The last batch's latency (snapshot to landing), for [Tuning.commitMargin]. */
    private var commitLatency = 0.1f
    private var commitGuesses: Map<String, Pair<Float, Float>> = emptyMap()
    /** Ships falling back to vent (sticky until they have vented): since when. */
    private val fallback = HashMap<String, Float>()
    private val fallbackVented = HashSet<String>()

    /**
     * What the commit plan has [ship] do now ([CommitPlanner.order]): advance, retreat or vent. Null when the plan is
     * off, stale or has no schedule for it (its own rules decide then). A retreat or vent makes it fall back (sticky).
     */
    fun commitOrderOf(ship: ShipAPI, now: Float): CommitOrder? {
        // the schedule runs from its snapshot over the horizon: a late plan keeps being flown for half of it rather
        // than every ship losing its order at once (2026-11-16: whole-fleet retreats when batches failed)
        if (!Tuning.commitPlan() || now - commitSnapshot > Tuning.horizon * 0.5f) return null
        val schedule = commitSchedules[ship.id]
        val falling = ship.id in fallback
        if (schedule == null && !falling) return null
        val margin = Tuning.commitMargin * commitLatency
        // retreats come the margin early; vents at their forecast time (the old direct vents: early too)
        val order = CommitPlanner.order(schedule, now - commitSnapshot, margin, falling,
            ventMargin = if (Tuning.commitVentDirect >= 0.5f) margin else 0f)
        if (order != CommitOrder.ADVANCE && !falling) fallback[ship.id] = now
        return order
    }

    /** Ships rejoin once they have vented, drained, or after [Tuning.commitFallbackTimeout]; the dead leave. */
    private fun updateFallback(byId: Map<String, ShipAPI>, now: Float) {
        val it = fallback.entries.iterator()
        while (it.hasNext()) {
            val (id, since) = it.next()
            val s = byId[id]
            val venting = s?.fluxTracker?.isVenting == true
            if (venting) fallbackVented += id
            val done = s == null || !s.isAlive || s.isHulk ||
                (!venting && (id in fallbackVented || s.fluxLevel < 0.05f)) ||
                now - since > Tuning.commitFallbackTimeout
            if (done) { it.remove(); fallbackVented -= id }
        }
    }

    /**
     * The commit plan's search (worker thread): bisect every CAT ship's retreat time and vent offset at once, one
     * fleet forecast per round ([CommitPlanner]), then forecast the settled plan for the outlook.
     */
    private suspend fun commitPlan(
        world: World, catIds: Set<String>, inputs: org.starficz.combataitweaks.sim.DamageInputs, snapshotTime: Float,
        falling: Set<String>, guesses: Map<String, Pair<Float, Float>>,
        /** The batch's full input for the vanilla sim (Tuning.fleetVanilla), or null: FleetSim. */
        vanillaBase: org.starficz.combataitweaks.sim.Snapshot? = null,
    ): FleetOutlook = coroutineScope {
        val horizon = world.params.steps * DT
        // one fleet forecast: the vanilla sim when it has the batch's input, else FleetSim
        fun forecast(sch: Map<String, Schedule>, firing: Set<Int>? = null, resolve: Set<String>? = null,
                     policy: Map<String, FloatArray> = emptyMap()): org.starficz.combataitweaks.sim.FleetResult =
            if (vanillaBase != null) org.starficz.combataitweaks.sim.VanillaSim(vanillaBase.withSchedules(sch),
                world = world, firing = firing, shieldPolicy = policy).fleet(resolve)
            else FleetSim.run(world.fleet(catIds, schedules = sch), inputs, firing = firing, resolve = resolve, schedules = sch)
        val res = Tuning.commitResolution.coerceAtLeast(DT)
        // the doom check for a ship in trouble with the fleet advancing: it alone retreats now (no vent), the rest of
        // its side advance and the enemies close on their nearest; only the enemies' fire, only that ship resolved.
        // Still in trouble: nothing it does gets it out, so it retreats now, no bisection
        suspend fun doomCheck(ids: List<String>, base: Map<String, Schedule>): Set<String> = ids.map { id ->
            async {
                val ship = world.byId[id] ?: return@async null
                // the others as in the fleet-wide round (falling back, venting, advancing); this one retreats now
                val alone = HashMap(base).apply { put(id, Schedule(0f)) }
                val enemies = world.ships.mapTo(HashSet()) { it.owner }.apply { remove(ship.owner) }
                val r = forecast(alone, firing = enemies, resolve = setOf(id))
                val fs = r.ships[id] ?: return@async null
                val d = fs.defense
                val j = CommitPlanner.judge(fs.outcome, alone[id]!!, d.hull * Tuning.commitHullLoss,
                    maxOf(1f, d.hull * Tuning.commitVentHull), d.unfoldTime + Tuning.ventBuffer, horizon,
                    ventArmorLimit = maxOf(1f, (d.armor?.rating ?: 0f) * Tuning.commitVentArmor))
                id.takeIf { j.trouble >= 0f }
            }
        }.awaitAll().filterNotNull().toSet()
        val doomed = HashSet<String>()
        val why = HashMap<String, String>()
        // ships venting now: their vent runs on (captured), they back off through it and rejoin after
        val fixed = HashMap<String, Schedule>()
        val ships = ArrayList<CommitPlanner.Ship>()
        for (id in catIds) {
            val d = inputs.defenses[id] ?: continue
            if (d.isVenting) {
                fixed[id] = Schedule(0f, NEVER, d.flux / d.ventRate.coerceAtLeast(1f))
                continue
            }
            // the first round is the whole fleet advancing (the retreat guesses aren't used); the vent offsets carry
            val g = guesses[id]
            ships += CommitPlanner.Ship(id, id in falling, NEVER, g?.second ?: 0f)
        }
        fun schedules(final: Boolean): Map<String, Schedule> {
            val m = HashMap<String, Schedule>(fixed)
            for (s in ships) {
                val d = inputs.defenses[s.id]!!
                m[s.id] = CommitPlanner.schedule(s, d.flux, d.ventRate, final)
            }
            return m
        }
        var rounds = 0
        val maxRounds = Tuning.commitRounds.toInt().coerceAtLeast(1)
        while (rounds < maxRounds) {
            val sch = schedules(false)
            val r = forecast(sch)
            rounds++
            val troubled = ArrayList<String>()
            val trade = Tuning.commitTrade >= 0.5f
            for (s in ships) {
                val fs = r.ships[s.id] ?: continue
                val d = fs.defense
                val j = CommitPlanner.judge(fs.outcome, sch[s.id]!!, d.hull * Tuning.commitHullLoss,
                    maxOf(1f, d.hull * Tuning.commitVentHull), d.unfoldTime + Tuning.ventBuffer, horizon,
                    if (trade) CommitPlanner.dealt(r.ships, s.id) else null,
                    (d.armor?.rating ?: 0f) * Tuning.commitArmorSlack,
                    maxOf(1f, (d.armor?.rating ?: 0f) * Tuning.commitVentArmor))
                s.flux = fs.outcome.flux
                if (rounds == 1 && !s.fallback && j.trouble >= 0f) troubled += s.id
                // why the plan sends it back (the user: whole-fleet retreats): its verdict in the all-advance round
                if (rounds == 1) why[s.id] = when {
                    s.fallback -> "falling"
                    j.trouble >= 0f -> "%s@%.1f".format(j.kind, j.trouble)
                    else -> "ok"
                }
                CommitPlanner.update(s, j, res, horizon)
            }
            // after the fleet-wide advance: solo doom checks for the ships in trouble there
            if (rounds == 1 && troubled.isNotEmpty() && Tuning.commitDoomCheck >= 0.5f) {
                doomed += doomCheck(troubled, sch)
                for (s in ships) if (s.id in doomed) { s.doom(); why[s.id] = "doomed:" + (why[s.id] ?: "") }
            }
            if (CommitPlanner.settled(ships, res)) break
        }
        val final = schedules(true)
        val full = forecast(final)
        // the vent check on vanilla's default targeting (ventCheckFleet; the user, 2026-11-16: the single-ship worst
        // case, every enemy that could commit committing, is too harsh): each ship with a vent worth doing retreats and
        // vents now while everyone else flies the plan; only the enemies fire, only it is resolved. Hull and armor it
        // loses until the vent ends, the shield is back up and the buffer has passed
        val ventChecks = if (Tuning.ventCheckFleet >= 0.5f) ships.filter { it.id !in fixed }.mapNotNull { s ->
            val d = inputs.defenses[s.id] ?: return@mapNotNull null
            val ventSeconds = d.flux / d.ventRate.coerceAtLeast(1f)
            // out of a fight a ship vents above ventLevelOutOfFight with no minimum length (the vent rule decides
            // which applies), so check every vent the rule could take
            val skip = if (Tuning.ventLevelOutOfFight > 0f) d.flux < Tuning.ventLevelOutOfFight * d.maxFlux
                else ventSeconds < Tuning.commitMinVentSeconds || d.flux < 0.2f * d.maxFlux
            if (skip) return@mapNotNull null
            async {
                val sch = HashMap(final).apply { put(s.id, Schedule(0f, 0f, ventSeconds)) }
                val own = world.byId[s.id]?.owner ?: return@async null
                val enemies = world.ships.mapTo(HashSet()) { it.owner }.apply { remove(own) }
                // greedy vents (ventGreedy) compare against the plan's final forecast, where everyone fires
                val greedy = Tuning.ventGreedy >= 0.5f
                val r = forecast(sch, firing = if (greedy) null else enemies, resolve = setOf(s.id))
                val o = r.ships[s.id]?.outcome ?: return@async null
                val end = ((if (o.ventEnd >= 0f) o.ventEnd else ventSeconds) + d.unfoldTime + Tuning.ventBuffer)
                    .coerceAtMost(horizon)
                val i = o.at(end)
                if (!greedy) return@async s.id to floatArrayOf(o.hullLost[i], o.armorLost[i], end)
                // and the whole horizon, venting now against flying the plan
                val last = o.steps - 1
                val plan = full.ships[s.id]?.outcome
                s.id to floatArrayOf(o.hullLost[i], o.armorLost[i], end, o.hullLost[last], o.armorLost[last],
                    plan?.hullLost?.get(plan.steps - 1) ?: 0f, plan?.armorLost?.get(plan.steps - 1) ?: 0f)
            }
        }.awaitAll().filterNotNull().toMap() else emptyMap()
        // overloads ahead (highFluxDefense): shield on (the plan) against the cheapest shield-drop windows that keep the
        // ship out of the overload (ShieldWindows: found on the shield-on forecast, checked by a forecast with them,
        // refined up to twice when a later overload remains) against venting now
        val windowsBy = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()
        val defenseChoice = if (Tuning.highFluxDefense >= 0.5f && vanillaBase != null) ships.filter { it.id !in fixed }.mapNotNull { s ->
            val fs = full.ships[s.id] ?: return@mapNotNull null
            val d = fs.defense
            if (d.shield == org.starficz.combataitweaks.sim.ShieldKind.NONE || fs.outcome.overloadStart < 0f) return@mapNotNull null
            async {
                val plan = fs.outcome
                val fpd = d.fluxPerDamage * d.shieldDamageTakenMult
                fun find(o: org.starficz.combataitweaks.sim.DefenseOutcome, existing: FloatArray) =
                    org.starficz.combataitweaks.sim.ShieldWindows.find(o.flux, o.shieldFlux, o.overloadStart, d.maxFlux,
                        d.upkeep, fpd, d.unfoldTime, existing = existing)
                var windows = find(plan, FloatArray(0))
                var drop = Float.MAX_VALUE
                if (windows != null) {
                    var r = forecast(final, resolve = setOf(s.id), policy = mapOf(s.id to windows))
                    for (pass in 0 until 2) {
                        val o = r.ships[s.id]?.outcome ?: break
                        if (o.overloadStart < 0f) break
                        val more = find(o, windows!!) ?: break
                        windows = more
                        r = forecast(final, resolve = setOf(s.id), policy = mapOf(s.id to windows))
                    }
                    r.ships[s.id]?.outcome?.let { o -> drop = o.hullLost[o.steps - 1] * Tuning.hullWeight + o.armorLost[o.steps - 1] }
                }
                val w = Tuning.hullWeight
                val on = plan.hullLost[plan.steps - 1] * w + plan.armorLost[plan.steps - 1]
                val vc = ventChecks[s.id]
                val vent = if (vc != null && vc.size >= 7) vc[3] * w + vc[4] else Float.MAX_VALUE
                val best = when { vent < on && vent < drop -> "VENT"; drop < on -> "DROP"; else -> "ON" }
                if (best == "DROP") windowsBy[s.id] = windows!!
                fun f(x: Float) = if (x < Float.MAX_VALUE) "%.0f".format(x) else "-"
                s.id to "%s on %s drop %s vent %s%s".format(best, f(on), f(drop), f(vent),
                    if (best == "DROP") " w " + windows!!.joinToString(",") { "%.2f".format(it) } else "")
            }
        }.awaitAll().filterNotNull().toMap() else emptyMap()
        val approach = catIds.associateWith { id ->
            val own = world.byId[id]?.owner
            world.ships.filter { !it.isModule && !it.isFighter && it.owner != own }
                .mapNotNull { e -> world.approachRange(id, e.id)?.let { e.id to it } }.toMap()
        }
        FleetOutlook(snapshotTime, full, commit = final,
            commitGuesses = ships.associate { it.id to (it.retreat() to it.ventOffset()) }, commitRounds = rounds + 1,
            commitDoomed = doomed.size, approach = approach, ventChecks = ventChecks, defenseChoice = defenseChoice,
            shieldWindows = HashMap(windowsBy),
            why = why + fixed.keys.associateWith { "venting" })
    }

    /** The newest fleet forecast, or null when there is none from the last [FLEET_MAX_AGE] seconds. */
    fun fleetOutlook(now: Float): FleetOutlook? = latestFleet?.takeIf { now - it.startTime <= FLEET_MAX_AGE }

    fun advance(engine: CombatEngineAPI) {
        val completedOutput = outputRef.getAndSet(null)
        val currentTime = engine.getTotalElapsedTime(false)

        if (completedOutput != null) {
            latestResults = mergeWithRetention(
                oldMap = latestResults,
                newMap = completedOutput.results,
                timestamps = resultTimestamps,
                currentTime = currentTime,
                isOverridden = { oldKey, newBatch -> newBatch.containsKey(oldKey) }
            )

            latestEnemyTimelines = mergeWithRetention(
                oldMap = latestEnemyTimelines,
                newMap = completedOutput.enemyTimelines,
                timestamps = timelineTimestamps,
                currentTime = currentTime,
                isOverridden = { oldKey, newBatch -> newBatch.containsKey(oldKey) }
            )

            completedOutput.fleet?.let { f ->
                latestFleet = f
                org.starficz.combataitweaks.runtime.FlightRecorder.get(engine)?.onForecast(f, currentTime - f.startTime)
                org.starficz.combataitweaks.runtime.TraceRecorder.get(engine)?.recordFleet(currentTime, f, currentTime - f.startTime)
                pendingSnapshot?.takeIf { it.time == f.startTime }?.let { p ->
                    pendingSnapshot = null
                    org.starficz.combataitweaks.runtime.TraceRecorder.get(engine)?.recordSnapshot(
                        org.starficz.combataitweaks.sim.Snapshot(p.time, p.ships, p.params, p.targetingRadius,
                            p.ownTargetRadius, p.inputs, p.cat, p.falling, f.commit, p.extraDefenses, p.extraPointDefense,
                            p.settings, p.vanilla))
                }
                if (f.commitRounds > 0) {
                    commitSchedules = f.commit
                    commitSnapshot = f.startTime
                    commitLatency = (currentTime - f.startTime).coerceIn(0.02f, 0.5f)
                    commitGuesses = f.commitGuesses
                    // the plan counters, read as: ships planned, those not advancing now, forecasts run
                    lastPlanShips = f.commit.size
                    lastPlanHolds = f.commit.values.count { it.retreatAt <= commitLatency * Tuning.commitMargin }
                    lastPlanMoves = f.commitRounds
                    planMovesTaken += f.commitRounds
                    commitDoomedShipBatches += f.commitDoomed
                }
                // the plan search's flip for this batch (one ship changes its mind)
                f.move?.let { (move, _) ->
                    fleetPlans.putAll(move.changes)
                    for (id in move.changes.keys) planChangedAt[id] = currentTime
                    planMovesTaken++
                }
                planMovesTried += lastPlanMoves
                planShipBatches += lastPlanShips
                planHoldShipBatches += lastPlanHolds
            }
            batchesCompleted++
            batchMillisTotal += lastBatchMillis
            branchesTotal += lastBatchBranches
            isSimulating = false
        }

        // plan §9: at most 10 batches a second, so faster simulation means spare CPU, not more batches
        if (!isSimulating && pendingRequests.isNotEmpty() && currentTime - lastBatchStart >= MIN_BATCH_INTERVAL) {
            val freshestRequests = pendingRequests.filter { currentTime - it.value.first <= 0.1f }
                .mapValues { it.value.second }

            pendingRequests.clear()

            if (freshestRequests.isNotEmpty()) {
                val aiShipIds = freshestRequests.keys
                val snapshotTime = engine.getTotalElapsedTime(false)
                // the trace reads every hit and the detail arrays; otherwise runs are lean (plan: garbage)
                val lean = !org.starficz.combataitweaks.runtime.TraceRecorder.enabled()
                val motion = engine.captureMotion(aiShipIds)
                val damageInputs = engine.captureDamage(aiShipIds)
                latestDamageInputs = damageInputs

                // the fleet plan as it stands (main thread): ships advancing or holding follow the plan and may be
                // flipped; the rest are forecast doing what they do now
                val planMode = Tuning.planSearch()
                // the commit plan's state for this batch (main thread): who is falling back, and last batch's
                // settled times as first guesses, moved to this snapshot
                val commitMode = Tuning.commitPlan()
                val falling = HashSet<String>()
                val guesses = HashMap<String, Pair<Float, Float>>()
                if (commitMode) {
                    updateFallback(engine.ships.associateBy { it.id }, currentTime)
                    falling += fallback.keys
                    val dt = snapshotTime - commitSnapshot
                    for ((id, g) in commitGuesses) {
                        val (r, o) = g
                        val vent = if (r >= NEVER || o >= NEVER) NEVER else r + o - dt
                        val nr = if (id in falling) 0f else if (r >= NEVER) NEVER else (r - dt).coerceAtLeast(0f)
                        val no = if (vent >= NEVER || nr >= NEVER) 0f else (vent - nr).coerceAtLeast(0f)
                        guesses[id] = nr to no
                    }
                }
                // the vanilla sim's input for this batch (Tuning.fleetVanilla): every ship's defences and vanilla AI
                // inputs, captured here on the main thread
                val vanillaBase = if (commitMode && org.starficz.combataitweaks.sim.Tuning.fleetVanilla >= 0.5f) {
                    val (extra, extraPd) = engine.captureMissingDefenses(damageInputs)
                    val shipIds = motion.ships.mapTo(HashSet()) { it.id }
                    org.starficz.combataitweaks.sim.Snapshot(snapshotTime, motion.ships,
                        SimParams(Constants.TOTAL_FUTURE_STATES), motion.targetingRadius, motion.ownTargetRadius, damageInputs,
                        aiShipIds.filterTo(HashSet()) { it in damageInputs.defenses && it in shipIds }, HashSet(falling),
                        extraDefenses = extra, extraPointDefense = extraPd, vanilla = engine.captureVanilla())
                } else null
                // a snapshot of this batch (traced commit-plan games, every TraceRecorder.SNAPSHOT_EVERY s)
                if (commitMode && org.starficz.combataitweaks.runtime.TraceRecorder.get(engine)?.snapshotDue(snapshotTime) == true) {
                    // the vanilla sim's input already holds this frame's captures: not taken twice (main thread)
                    val (extra, extraPd) = vanillaBase?.let { it.extraDefenses to it.extraPointDefense }
                        ?: engine.captureMissingDefenses(damageInputs)
                    val shipIds = motion.ships.mapTo(HashSet()) { it.id }
                    pendingSnapshot = org.starficz.combataitweaks.sim.Snapshot(snapshotTime, motion.ships,
                        SimParams(Constants.TOTAL_FUTURE_STATES), motion.targetingRadius, motion.ownTargetRadius, damageInputs,
                        aiShipIds.filterTo(HashSet()) { it in damageInputs.defenses && it in shipIds }, HashSet(falling),
                        extraDefenses = extra, extraPointDefense = extraPd,
                        settings = org.starficz.combataitweaks.sim.Tuning.describe(), vanilla = vanillaBase?.vanilla ?: engine.captureVanilla())
                }
                val planned = HashMap<String, FleetPlan>()
                val flippable = HashSet<String>()
                if (planMode) {
                    val byId = engine.ships.associateBy { it.id }
                    fleetPlans.keys.retainAll { id -> byId[id]?.let { it.isAlive && !it.isHulk } == true }
                    for (id in aiShipIds) {
                        when (byId[id]?.customData?.get(CombatAIv2.BEHAVIOR_STATE) as? String) {
                            MoveState.ADVANCE.name, MoveState.HOLD.name -> {
                                planned[id] = fleetPlans.getOrPut(id) { FleetPlan.CLOSE }
                                // just changed: kept as it is a while (it's still in the plan, just not moved)
                                val since = currentTime - (planChangedAt[id] ?: -999f)
                                if (since >= org.starficz.combataitweaks.sim.Tuning.fleetPlanLock) flippable += id
                            }
                            MoveState.BACK_OFF.name, MoveState.DISENGAGE.name -> planned[id] = FleetPlan.BACK_OFF
                            MoveState.VENTING.name -> planned[id] = FleetPlan.HOLD
                            else -> planned[id] = FleetPlan.CLOSE
                        }
                    }
                }

                isSimulating = true
                lastBatchStart = currentTime
                PredictorThreadPool.scope.launch {
                    val started = System.nanoTime()
                    try {
                        // the sim world (base once, one branch per option), then each branch's damage
                        val world = World(motion.ships, SimParams(Constants.TOTAL_FUTURE_STATES), motion.targetingRadius,
                            motion.ownTargetRadius)

                        val wanted = freshestRequests.filterKeys { id ->
                            damageInputs.defenses.containsKey(id) && world.byId.containsKey(id)
                        }
                        // each side's fire on the enemies, on base paths: allies' part of the trade (plan §13.3)
                        val sides = wanted.keys.mapNotNull { world.byId[it]?.owner }.toSet()
                        // the fleet forecast (everyone on their nearest enemy), next to the side fire
                        // and each CAT ship's escape forecast, the danger call: it backs off, its friends hold, and
                        // the enemies keep firing at their nearest ship (only their fire, only that ship resolved)
                        val fleetJob = if (org.starficz.combataitweaks.sim.Tuning.fleetForecast >= 0.5f) async {
                            val catIds = wanted.keys
                            if (commitMode) {
                                return@async commitPlan(world, catIds, damageInputs, snapshotTime, falling, guesses, vanillaBase)
                            }
                            val escapes = catIds.map { id ->
                                async {
                                    val ship = world.byId[id] ?: return@async null
                                    val plans = HashMap<String, FleetPlan>()
                                    for (s in world.ships) {
                                        if (s.owner == ship.owner && !s.isFighter && !s.isModule) plans[s.id] = FleetPlan.HOLD
                                    }
                                    plans[id] = FleetPlan.BACK_OFF
                                    val enemies = world.ships.mapTo(HashSet()) { it.owner }.apply { remove(ship.owner) }
                                    id to FleetSim.run(world.fleet(catIds, plans), damageInputs, firing = enemies, resolve = setOf(id))
                                }
                            }
                            if (!planMode) {
                                val full = FleetSim.run(world.fleet(catIds), damageInputs)
                                return@async FleetOutlook(snapshotTime, full, escapes.awaitAll().filterNotNull().toMap())
                            }
                            // the plan search: the plan as it stands, and each candidate move from it (single
                            // flips, nearby groups together, each side's whole line)
                            val held = planned.filter { (id, p) -> id in catIds && p != FleetPlan.CLOSE }
                            val canFlip = flippable.filter { it in catIds }
                            val moves = FleetPlanner.moves(planned, canFlip, { world.byId[it]?.owner },
                                { world.byId[it]?.let { s -> s.x to s.y } },
                                org.starficz.combataitweaks.sim.Tuning.fleetPlanGroupRange)
                            val jobs = moves.map { move ->
                                async {
                                    val p = HashMap(held)
                                    for ((id, to) in move.changes) if (to == FleetPlan.CLOSE) p.remove(id) else p[id] = to
                                    move to FleetSim.run(world.fleet(catIds, p), damageInputs)
                                }
                            }
                            val full = FleetSim.run(world.fleet(catIds, held), damageInputs)
                            val best = FleetPlanner.bestMove(full, jobs.awaitAll(),
                                org.starficz.combataitweaks.sim.Tuning.fleetPlanOwnWeight,
                                if (org.starficz.combataitweaks.sim.Tuning.fleetPlanScore >= 0.5f)
                                    org.starficz.combataitweaks.sim.Tuning.fleetPlanMarginKill
                                else org.starficz.combataitweaks.sim.Tuning.fleetPlanMargin)
                            lastPlanMoves = moves.size
                            lastPlanShips = canFlip.size
                            lastPlanHolds = canFlip.count { planned[it] == FleetPlan.HOLD }
                            FleetOutlook(snapshotTime, full, escapes.awaitAll().filterNotNull().toMap(), planned, best)
                        } else null
                        val sideFire = sides.map { owner ->
                            async { owner to SideFire.compute(owner, world.base, damageInputs) }
                        }.awaitAll().toMap()
                        // a ship with nothing to predict (under the commit plan: venting, or no target) gets no results;
                        // one ship's failure stays its own: it used to cancel the batch, the plan with it, and every
                        // CAT ship lost its order at once (2026-11-16, whole-fleet retreats)
                        val jobs = wanted.map { (shipId, options) ->
                            async {
                                if (options.isEmpty()) return@async shipId to emptyMap<String, RequestResult>()
                                shipId to try {
                                    predictOptions(world, shipId, options, damageInputs, snapshotTime,
                                        sideFire[world.byId[shipId]!!.owner] ?: emptyMap(), lean)
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    com.fs.starfarer.api.Global.getLogger(PredictorManager::class.java)
                                        .warn("CAT: prediction for $shipId failed: $e")
                                    emptyMap<String, RequestResult>()
                                }
                            }
                        }

                        val resultsMap = jobs.awaitAll().toMap()
                        lastBatchMillis = (System.nanoTime() - started) / 1_000_000
                        lastBatchBranches = resultsMap.values.sumOf { it.size }
                        val baseEnemyTimelines = world.base.filterKeys { it !in aiShipIds }

                        outputRef.set(SimulationOutput(baseEnemyTimelines, resultsMap, fleetJob?.await()))
                    } catch (e: Throwable) {
                        // Throwable, not Exception: an Error (NoClassDefFoundError, StackOverflowError...) used to
                        // escape here and leave isSimulating stuck at true, silently killing the predictor.
                        Global.getLogger(PredictorManager::class.java).error("CAT predictor simulation failed", e)
                        isSimulating = false
                    }
                }
            }
        }
    }

    /**
     * One CAT ship's options. Movement is simulated for every option; the damage only once when no enemy commits
     * to the ship (plan §9 budget): then nothing re-plans around its path, and every option reads the hold
     * branch's damage.
     *
     * When the ship's fire makes committed enemies back off or overload (plan §13.8), the branch runs a second time
     * with those reactions. The vent-now outcome stays the first run's: the ship doesn't fire while venting.
     */
    private suspend fun predictOptions(
        world: World, shipId: String, options: List<OptionRequest>, inputs: DamageInputs, snapshotTime: Float,
        sideHits: Map<String, List<org.starficz.combataitweaks.sim.Hit>>, lean: Boolean,
    ): Map<String, RequestResult> = coroutineScope {
        // each block below runs start to end on one worker thread (nothing suspends inside), so the thread's pool
        // is safe to reset at its start
        fun pool() = if (lean) Scratch.local().also { it.reset() } else null
        val ship = world.byId[shipId]!!
        val owner = ship.owner
        val own = OwnFire(ship.maneuverTargetId, resolveTargets = true, sideHits = sideHits)
        val branches = options.map { it to world.branch(shipId, it.plan) }
        val quiet = branches.all { it.second.committed.isEmpty() }
        val holdBranch = branches.firstOrNull { it.first.name == HOLD } ?: branches.first()
        val shared = if (quiet) {
            DamageSim.run(shipId, owner, holdBranch.second.timelines, inputs, withVent = branches.any { it.first.withVent },
                own, pool = pool(), ownSystem = holdBranch.first.system)
        } else null
        branches.map { (req, branch) ->
            async {
                // quiet: every option reads the hold branch's damage, except one with another defensive system
                // (torpedoes with no ship committed: the system is what changes the outcome)
                val predicted = when {
                    !quiet -> DamageSim.branch(world, shipId, req.plan, branch, inputs, req.withVent, own,
                        if (lean) Scratch.local() else null, req.system)
                    req.system === holdBranch.first.system -> PredictedBranch(branch, shared, Coupling.NONE)
                    else -> PredictedBranch(branch, DamageSim.run(shipId, owner, branch.timelines, inputs, req.withVent,
                        own, pool = pool(), ownSystem = req.system), Coupling.NONE)
                }
                val final = predicted.branch
                val damage = predicted.damage
                val coupling = predicted.coupling
                RequestResult(
                    name = req.name,
                    plan = req.plan,
                    outlook = DamageOutlook(snapshotTime, damage),
                    shipTimeline = final.timelines[shipId]!!,
                    committed = final.committed,
                    pursuitTimelines = final.committed.keys.associateWith { final.timelines[it]!! },
                    approachRange = final.approachRange,
                    clearRange = final.clearRange,
                    standoffRange = final.standoffRange,
                    reactions = coupling.reactions,
                )
            }
        }.awaitAll().associateBy { it.name }
    }

    /** Newest hold-position result for [shipId], or null. For the overlay, debugging tools and the battle check. */
    fun latestHoldResult(shipId: String): RequestResult? = latestResults[shipId]?.get(HOLD)

    /** Newest result of option [name] for [shipId], or null (the trace). */
    fun latestResult(shipId: String, name: String): RequestResult? = latestResults[shipId]?.get(name)

    /** Base-world path (current plan, then coast) of a non-CAT ship from the latest batch, or null. */
    fun latestBaseTimeline(shipId: String): Timeline? = latestEnemyTimelines[shipId]

    private inline fun <K, V> mergeWithRetention(
        oldMap: Map<K, V>,
        newMap: Map<K, V>,
        timestamps: HashMap<K, Float>,
        currentTime: Float,
        threshold: Float = 0.5f,
        isOverridden: (K, Map<K, V>) -> Boolean
    ): Map<K, V> {
        val merged = mutableMapOf<K, V>()

        for ((key, value) in oldMap) {
            val age = currentTime - (timestamps[key] ?: currentTime)
            if (age > threshold || isOverridden(key, newMap)) {
                timestamps.remove(key)
            } else {
                merged[key] = value
            }
        }

        for ((key, value) in newMap) {
            merged[key] = value
            timestamps[key] = currentTime
        }

        return merged
    }

    fun renderDebug(viewport: ViewportAPI) {
        val engine = Global.getCombatEngine() ?: return
        val shipMap = engine.ships.associateBy { it.id }

        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS)
        GL11.glDisable(GL11.GL_TEXTURE_2D)
        GL11.glDisable(GL11.GL_DEPTH_TEST)
        GL11.glEnable(GL11.GL_BLEND)
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA)

        for ((shipId, timeline) in latestEnemyTimelines) {
            val ship = shipMap[shipId] ?: continue
            if (ship.isStationModule || ship.isFighter || !viewport.isNearViewport(ship.location, 2000f)) continue
            GL11.glColor4f(0.6f, 0.6f, 0.6f, 0.3f)
            drawTimeline(timeline)
        }

        val drawnShips = HashSet<String>()
        for ((shipId, options) in latestResults) {
            val ship = shipMap[shipId] ?: continue
            if (ship.isStationModule || !viewport.isNearViewport(ship.location, 2000f)) continue
            drawnShips.add(shipId)
            val driven = ship.customData[MoveController.OPTION] as? String

            for ((name, result) in options) {
                // heat colour: flux the shield would take over the horizon (hull lost for shieldless ships)
                val normal = result.outlook.result?.normal
                val dangerRatio = when {
                    normal == null -> 0f
                    ship.shield != null && ship.shield.type != ShieldAPI.ShieldType.NONE ->
                        normal.potentialFluxEnd / ship.maxFlux.coerceAtLeast(1f)
                    else -> normal.hullLost[normal.steps - 1] / ship.maxHitpoints.coerceAtLeast(1f)
                }
                val hue = 0.55f * (1f - dangerRatio.coerceIn(0f, 1f))
                val heatmapColor = Color.getHSBColor(hue, 1f, 1f)
                GL11.glColor4f(heatmapColor.red / 255f, heatmapColor.green / 255f, heatmapColor.blue / 255f,
                    if (name == driven) 0.9f else 0.35f)
                drawTimeline(result.shipTimeline, if (name == driven) 3f else 1.5f)

                // the hold-position branch shows the enemy plan: each committed enemy's pursuit path (red) and the
                // ring at the range it closes to (faint red, around the ship's current position)
                if (name != HOLD) continue
                for ((enemyId, path) in result.pursuitTimelines) {
                    val enemy = shipMap[enemyId] ?: continue
                    GL11.glColor4f(1f, 0.15f, 0.1f, if (enemy.isFighter) 0.35f else 0.8f)
                    drawTimeline(path)
                    if (!enemy.isFighter) {
                        GL11.glColor4f(1f, 0.15f, 0.1f, 0.25f)
                        GL11.glLineWidth(1f)
                        drawCircle(ship.location.x, ship.location.y, result.committed[enemyId] ?: continue)
                    }
                }
            }
        }

        GL11.glLineWidth(4f)
        for (shipId in drawnShips) {
            val ship = shipMap[shipId] ?: continue
            when (ship.customData[CombatAIv2.BEHAVIOR_STATE] as? String) {
                MoveState.ADVANCE.name -> GL11.glColor4f(0f, 1f, 0f, 0.8f)
                MoveState.HOLD.name -> GL11.glColor4f(0.5f, 1f, 0f, 0.8f)
                MoveState.BACK_OFF.name -> GL11.glColor4f(1f, 0.5f, 0f, 0.8f)
                MoveState.DISENGAGE.name -> GL11.glColor4f(1f, 0f, 0f, 0.8f)
                MoveState.VENTING.name -> GL11.glColor4f(1f, 1f, 1f, 0.8f)
                else -> continue
            }
            drawCircle(ship.location.x, ship.location.y, ship.collisionRadius * 1.2f)
        }
        GL11.glPopAttrib()
    }

    private fun drawCircle(cx: Float, cy: Float, radius: Float, segments: Int = 64) {
        GL11.glBegin(GL11.GL_LINE_LOOP)
        for (i in 0 until segments) {
            val theta = 2.0 * Math.PI * i / segments
            GL11.glVertex2f(cx + (radius * cos(theta)).toFloat(), cy + (radius * sin(theta)).toFloat())
        }
        GL11.glEnd()
    }

    private fun drawTimeline(timeline: Timeline, width: Float = 2f) {
        GL11.glLineWidth(width)
        GL11.glBegin(GL11.GL_LINE_STRIP)
        for (i in 0 until timeline.steps) {
            GL11.glVertex2f(timeline.x[i], timeline.y[i])
        }
        GL11.glEnd()

        GL11.glBegin(GL11.GL_LINES)
        for (i in 0 until timeline.steps step 20) {
            val facingRad = Math.toRadians(timeline.facing[i].toDouble())
            val p2x = timeline.x[i] + (50f * cos(facingRad)).toFloat()
            val p2y = timeline.y[i] + (50f * sin(facingRad)).toFloat()
            GL11.glVertex2f(timeline.x[i], timeline.y[i])
            GL11.glVertex2f(p2x, p2y)
        }
        GL11.glEnd()
    }
}

class CATCombatPlugin : BaseEveryFrameCombatPlugin() {

    override fun advance(amount: Float, events: List<InputEventAPI>?) {
        val engine = Global.getCombatEngine() ?: return
        // reasons with numbers only when something reads them (the trace)
        org.starficz.combataitweaks.decide.Explain.enabled = org.starficz.combataitweaks.runtime.TraceRecorder.enabled()

        val v3 = org.starficz.combataitweaks.v3.frame.V3Ships.enabled()
        for (ship in engine.ships) {
            if (ship.isFighter || ship.isHulk || !ship.isAlive) continue
            if (ship.hasListenerOfClass(CombatAIv2::class.java)) continue
            // v3 (docs/v3-design.md): a frame AI wrapping vanilla's, checked every frame (it re-wraps if replaced)
            if (v3 || org.starficz.combataitweaks.v3.frame.V3Ships.of(ship) != null) {
                if (wantsCatAI(ship)) org.starficz.combataitweaks.v3.frame.V3Ships.install(engine, ship)
                continue
            }
            if (!wantsCatAI(ship)) continue

            val existingTag = ship.variant.tags.find { it.startsWith(CombatAIConfig.TAG_PREFIX) }
            val currentConfig = if (existingTag != null) {
                CombatAIConfig.fromJsonString(existingTag.removePrefix(CombatAIConfig.TAG_PREFIX))
            } else CombatAIConfig()
            ship.addListener(CombatAIv2(ship, currentConfig))
        }

        if (engine.isPaused) return
        if (engine.customData[PredictorManager.FLAG_KEY] == true) PredictorManager.getInstance(engine).advance(engine)
        if (v3) org.starficz.combataitweaks.v3.plan.Planner.get(engine).advance(engine)
        // battle trace for offline analysis (dev mode or -Dcat.trace=true); also in battles without CAT ships, so the
        // same ships can be compared under vanilla's AI
        org.starficz.combataitweaks.runtime.TraceRecorder.get(engine)?.advance(engine)
        org.starficz.combataitweaks.runtime.FlightRecorder.get(engine)?.advance()
    }

    /**
     * Ships enabled in the refit dialog, plus every SCY hull: the config dialog says those must use this AI, but
     * before, only SCY ships the player had opened and saved in the dialog got it (and no NPC ones).
     */
    private fun wantsCatAI(ship: ShipAPI): Boolean {
        if (ship.hullSpec.isPhase) return false
        return ship.variant.hasTag(ENABLE_CAT_AI_TAG) || ship.hullSpec.sourceMod?.id == "SCY"
    }

    // Dev mode only: predicted paths (heat-coloured by incoming flux) and a ring showing each ship's behaviour state.
    override fun renderInWorldCoords(viewport: ViewportAPI) {
        if (!Global.getSettings().isDevMode) return
        val engine = Global.getCombatEngine() ?: return
        if (engine.customData[PredictorManager.FLAG_KEY] != true) return

        PredictorManager.getInstance(engine).renderDebug(viewport)
    }
}
