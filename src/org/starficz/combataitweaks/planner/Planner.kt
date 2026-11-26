package org.starficz.combataitweaks.planner

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.CombatEngineAPI
import org.starficz.combataitweaks.capture.AitCapture
import org.starficz.combataitweaks.capture.captureDamage
import org.starficz.combataitweaks.capture.captureMissingDefenses
import org.starficz.combataitweaks.capture.captureMotion
import org.starficz.combataitweaks.capture.captureVanilla
import org.starficz.combataitweaks.capture.captureAvoid
import org.starficz.combataitweaks.capture.captureObjectives
import org.starficz.combataitweaks.capture.captureHulks
import org.starficz.combataitweaks.capture.tickCaptureHistory
import org.starficz.combataitweaks.CatDevHooks
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.motion.Pursuit
import org.starficz.combataitweaks.sim.model.NEVER
import org.starficz.combataitweaks.sim.model.SimShip
import org.starficz.combataitweaks.plan.Bracket
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.TargetRule
import org.starficz.combataitweaks.sim.model.SimParams
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.frame.V3Ships
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.ceil
import org.starficz.combataitweaks.plan.*
/** What the planner publishes after every sim (docs/v3-design.md §4, §8). */
class Orders(
    val cycle: Int,
    /**
     * CAT ship id -> raw damage (every delivery) its sim has landing on it per [INCOMING_BIN] seconds from [snapTime],
     * for the first [INCOMING_SECONDS]: the frame AI's shield reads it (shots not fired yet).
     */
    val incoming: Map<String, FloatArray>,
    /** Sims run on this snapshot so far (this one included). */
    val sims: Int,
    /** CAT ship id -> game time by which it must have turned back ([NEVER]: not within the horizon). */
    val retreatAt: Map<String, Float>,
    /** CAT ships that end in trouble even retreating now. */
    val unsaveable: Set<String>,
    /** CAT ship id -> its search state, for the trace (filled only while a dev listener is attached: [CatDevHooks.tracing]). */
    val search: Map<String, String>,
    /** CAT ships whose vent now passed the vent test on this snapshot (§7.2; empty until that sim has run). */
    val ventOk: Set<String>,
    /**
     * CAT ships whose vent-now branch beat their hold branch in the search
     * ([org.starficz.combataitweaks.plan.Search]): the frame AI vents them without its threat veto.
     */
    val ventGreedy: Set<String>,
    /**
     * CAT ships flying a bleed branch -> seconds the frame AI holds their shield down from [snapTime]
     * ([org.starficz.combataitweaks.plan.CatShield.bleeding]); re-planned every snapshot.
     */
    val bleed: Map<String, Float>,
    /** Game time of the snapshot the sim ran on. */
    val snapTime: Float,
    /** CAT ship id -> seconds after [snapTime] it overloads (absent: not within the horizon). */
    val overloadAt: Map<String, Float>,
    /**
     * CAT ship id -> the enemy it advances on (its flown target rule's pick at the snapshot in the plan's sims,
     * [org.starficz.combataitweaks.plan.Search.targetOf]), and the centre distance it holds.
     */
    val target: Map<String, String>,
    val range: Map<String, Float>,
    val ships: Int,
    val captureMs: Float,
    val simMs: Float,
    /**
     * CAT ship id -> the target rule it flies ([TargetRule], docs/v3-design.md §14 "Net value and target rules"; absent:
     * closest): the trace shows which rule each ship flew and when it switched.
     */
    val rule: Map<String, TargetRule> = emptyMap(),
    /** Active-search `t = 0` mobility system commands ([SysOrder]). */
    val sysOrder: Map<String, SysOrder> = emptyMap(),
    /**
     * v4 ([org.starficz.combataitweaks.config.V4Tuning.v4Live]): every CAT ship's held intent these orders fly, and
     * the snapshot time of the decision that chose it (-1: v3.5's orders).
     */
    val v4: Map<String, org.starficz.combataitweaks.plan2.Intent> = emptyMap(),
    val v4DecisionTime: Float = -1f,
    /**
     * The snapshot's ships by id (the goal controller's approach range on any target, Pursuit.approachDistance; the
     * frame AI reads it only under GoalTuning.goalController).
     */
    val simShips: Map<String, SimShip> = emptyMap(),
) {
    companion object {
        const val INCOMING_BIN = org.starficz.combataitweaks.plan.CatShield.INCOMING_BIN
        const val INCOMING_SECONDS = 4f
    }
}

/**
 * v3's fleet planner (docs/v3-design.md §7): one thread per battle, pulling snapshots from the main thread. It asks
 * for a snapshot, the main thread captures one in [advance], the thread runs its sims on it and publishes [Orders],
 * then asks again. Per snapshot (§7.2): the carried plan first, then bisection sims until every ship's retreat time
 * has settled or [Tuning.maxSims] have run, then the vent test for ships with a quiet gap now; orders go out after
 * every sim.
 *
 * The thread ends by itself once no snapshot comes for [IDLE_SECONDS] (the battle is over or paused); [advance]
 * starts a new one when needed.
 */
class Planner private constructor() {
    companion object {
        private const val KEY = "CAT_V3_PLANNER"
        private const val IDLE_SECONDS = 5L
        private const val LOG_EVERY = 10f

        fun get(engine: CombatEngineAPI): Planner =
            engine.customData.getOrPut(KEY) { Planner() } as Planner

        fun existing(engine: CombatEngineAPI): Planner? = engine.customData[KEY] as? Planner

        /**
         * Planner snapshots whose orders reached the game, over every battle of this game session: v3's decision count,
         * the tuning harness's equivalent of the old predictor's batches (dynamic speed, the `batches=` rate).
         */
        @Volatile @JvmStatic var snapshotsTotal = 0
            private set

        /** v4's tactical searches whose intents were published, over every battle of this game session (v4Live). */
        @Volatile @JvmStatic var v4DecisionsTotal = 0
            private set
    }

    private val wantSnapshot = AtomicBoolean(true)
    private val inbox = LinkedBlockingQueue<Pair<Snapshot, Float>>(1)
    private val published = AtomicReference<Orders?>(null)
    @Volatile private var thread: Thread? = null

    /** The newest orders (any thread). */
    fun orders(): Orders? = published.get()

    // main-thread stats
    private var cycle = 0
    private var seenCycle = 0
    private var captureMsSum = 0f
    private var captureMsMax = 0f
    private var simMsSum = 0f
    private var simMsMax = 0f
    private var ageSum = 0f
    private var counted = 0
    private var failures = 0
    @Volatile private var threadFailures = 0
    private var lastLog = -1f
    private var lastCapture = -99f
    private var lastSnapSeen = -1f
    /** CAT ships already given a low-CR retreat order this battle (so a player cancellation is respected). */
    private val crRetreated = HashSet<String>()
    private var snapshots = 0

    /**
     * Issues a free fighting retreat order once per CAT ship whose CR drops below
     * min([Tuning.crRetreatMax], [Tuning.crRetreatShare] x starting CR).
     */
    private fun checkCrRetreat(engine: CombatEngineAPI) {
        if (Tuning.crRetreatMax <= 0f) return
        for (s in engine.ships) {
            if (!s.isAlive || s.isHulk || s.isFighter || s.isRetreating || s.isStation || s.isStationModule) continue
            if (V3Ships.of(s) == null || s.id in crRetreated) continue
            if (engine.isUIAutopilotOn && engine.playerShip === s) continue
            if (!s.losesCRDuringCombat() || !Tuning.crRetreat(s.currentCR, s.crAtDeployment)) continue
            val fm = engine.getFleetManager(s.owner) ?: continue
            val member = fm.getDeployedFleetMember(s) ?: continue
            val tasks = fm.getTaskManager(s.isAlly) ?: continue
            tasks.orderRetreat(member, false, false)
            if (s.isRetreating) crRetreated += s.id
        }
    }

    /**
     * The sims' workers (Tuning.workers - 1; the planner thread runs one sim itself): null with 1. Idle workers time
     * out, so a battle's pool leaves no threads behind.
     */
    private val pool: java.util.concurrent.ThreadPoolExecutor? = (Tuning.workers.toInt() - 1).takeIf { it >= 1 }?.let { n ->
        var made = 0
        java.util.concurrent.ThreadPoolExecutor(n, n, 10L, TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()) { r ->
            Thread(r, "CAT-v3-sim-${++made}").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
        }.apply { allowCoreThreadTimeOut(true) }
    }

    // planner-thread state: each CAT ship's retreat search (brackets, last sim), shared with the runner's v3plan
    private val search = org.starficz.combataitweaks.plan.Search(pool = pool)
    private val brackets get() = search.brackets

    /**
     * v4 in the game ([org.starficz.combataitweaks.config.V4Tuning.v4Live], read at every snapshot: the tuning harness
     * plays its rounds in one engine): plan2's tactical search with the shipped models ([V4Game]) on its own thread, the
     * sims on [pool]. Made on the first v4 snapshot; a new round's ships (none in common with the held decision) start it
     * cold ([org.starficz.combataitweaks.plan2.V4Live.decide]).
     */
    @Volatile private var v4Made: org.starficz.combataitweaks.plan2.V4Live? = null
    /** The v4 path for this snapshot, or null: v3.5 (v4Live off, or the models failed to load). */
    private fun v4(): org.starficz.combataitweaks.plan2.V4Live? {
        if (org.starficz.combataitweaks.config.V4Tuning.v4Live == 0f) return null
        v4Made?.let { return it }
        val m = V4Game.models() ?: return null
        return org.starficz.combataitweaks.plan2.V4Live(org.starficz.combataitweaks.plan2.Tactical(pool, model = m.rollout, terminal = m.terminal))
            .also { v4Made = it }
    }
    /** The v4 search's thread (one; idle, it times out like the pool's). */
    private val v4Exec by lazy {
        java.util.concurrent.ThreadPoolExecutor(1, 1, 10L, TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()) { r ->
            Thread(r, "CAT-v4-search").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
        }.apply { allowCoreThreadTimeOut(true) }
    }
    private val v4Busy = AtomicBoolean(false)
    // v4 stats (search thread writes, main thread reads for the log): searches, their wall ms sum / max, sims, failures
    @Volatile private var v4Searches = 0
    @Volatile private var v4MsSum = 0f
    @Volatile private var v4MsMax = 0f
    @Volatile private var v4SimsSum = 0
    @Volatile private var v4Failures = 0
    /** Held re-publications (planner thread). */
    @Volatile private var v4Held = 0

    /** Main thread, every unpaused frame. */
    fun advance(engine: CombatEngineAPI) {
        val now = engine.getTotalElapsedTime(false)
        checkCrRetreat(engine)
        val ids = HashSet<String>()
        for (s in engine.ships) if (s.isAlive && !s.isHulk && !s.isRetreating && V3Ships.of(s) != null) ids += s.id
        if (ids.isEmpty()) {
            // no CAT ships: snapshots only for a dev listener (a vanilla-vs-vanilla capture)
            val dev = CatDevHooks.listener
            if (dev != null && engine.ships.any { !it.isFighter && !it.isHulk && it.isAlive && it.owner == 0 } &&
                engine.ships.any { !it.isFighter && !it.isHulk && it.isAlive && it.owner == 1 }) {
                if (now < lastCapture || now - lastCapture >= Tuning.snapshotInterval) {
                    lastCapture = now
                    engine.tickCaptureHistory()
                }
                if (dev.wantsVanillaSnapshot(now)) {
                    try {
                        dev.snapshot(engine, capture(engine, emptySet(), now), now)
                    } catch (e: Throwable) {
                        failures++
                        Global.getLogger(Planner::class.java).error("CAT v3: vanilla trace snapshot capture failed", e)
                    }
                }
            }
            return
        }
        // v4's models: read on the main thread (the game's loader), once a session
        if (org.starficz.combataitweaks.config.V4Tuning.v4Live != 0f) V4Game.models()
        ensureThread()

        // new orders: stats, and the dev listener (main thread)
        orders()?.takeIf { it.cycle != seenCycle }?.let { o ->
            seenCycle = o.cycle
            counted++
            captureMsSum += o.captureMs; captureMsMax = maxOf(captureMsMax, o.captureMs)
            simMsSum += o.simMs; simMsMax = maxOf(simMsMax, o.simMs)
            ageSum += now - o.snapTime
            if (o.snapTime != lastSnapSeen) { lastSnapSeen = o.snapTime; snapshots++; snapshotsTotal++ }
            CatDevHooks.listener?.orders(engine, now, o)
        }

        if (now - lastCapture >= Tuning.snapshotInterval && wantSnapshot.compareAndSet(true, false)) {
            lastCapture = now
            val started = System.nanoTime()
            try {
                val snap = capture(engine, ids, now)
                val ms = (System.nanoTime() - started) / 1e6f
                inbox.offer(snap to ms)
                CatDevHooks.listener?.snapshot(engine, snap, now)
            } catch (e: Throwable) {
                failures++
                Global.getLogger(Planner::class.java).error("CAT v3: snapshot capture failed", e)
                wantSnapshot.set(true)
            }
        }

        if (lastLog < 0f) lastLog = now
        if (now - lastLog >= LOG_EVERY || engine.isCombatOver) {
            lastLog = now
            log(engine, now)
        }
    }

    private fun capture(engine: CombatEngineAPI, ids: Set<String>, now: Float): Snapshot {
        val motion = engine.captureMotion(ids)
        val damage = engine.captureDamage(ids)
        val (extra, extraPd) = engine.captureMissingDefenses(damage)
        val shipIds = motion.ships.mapTo(HashSet()) { it.id }
        val steps = ceil(Tuning.horizon / DT).toInt()
        val cat = ids.filterTo(HashSet()) { it in damage.defenses && it in shipIds }
        val vanilla = engine.captureVanilla()
        val hulks = engine.captureHulks()
        val avoid0 = engine.captureAvoid(0); val avoid1 = engine.captureAvoid(1)
        val aitSettings = AitCapture.readSettings()
        val objectives = engine.captureObjectives()
        // no settings: a sim in the game runs under the live tuning (a non-empty one would reset it)
        return Snapshot(now, motion.ships, SimParams(steps), motion.targetingRadius, motion.ownTargetRadius, damage,
            cat, extraDefenses = extra, extraPointDefense = extraPd, vanilla = vanilla,
            mapHalfW = engine.mapWidth / 2f, mapHalfH = engine.mapHeight / 2f, obstacles = hulks, avoid0 = avoid0, avoid1 = avoid1,
            aitSettings = aitSettings, objectives = objectives)
    }

    private fun ensureThread() {
        if (thread?.isAlive == true) return
        thread = Thread(::loop, "CAT-v3-planner").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    /** The planner thread. */
    private fun loop() {
        while (true) {
            val (snap, captureMs) = inbox.poll(IDLE_SECONDS, TimeUnit.SECONDS) ?: return
            try {
                val live = v4()
                if (live != null) planV4(live, snap, captureMs) else plan(snap, captureMs)
            } catch (e: Throwable) {
                threadFailures++
                Global.getLogger(Planner::class.java).error("CAT v3: planner sim failed", e)
            } finally {
                wantSnapshot.set(true)
            }
        }
    }

    /**
     * One snapshot's sims (docs/v3-design.md §7.2, §14, [Search]): the branch search's rounds, the verification of
     * branch switches and target-rule moves, the safe vent test. Orders go out after every sim (a round's sims, run at
     * once, publish together) except a target-rule move's: its forecast is of a plan not flown unless kept.
     */
    private fun plan(snap: Snapshot, captureMs: Float) {
        val byId = snap.ships.associateBy { it.id }
        var started = System.nanoTime()
        val dev = CatDevHooks.listener
        val onSim = { st: org.starficz.combataitweaks.plan.Search.Step ->
            dev?.sim(snap, st)
            // a rule test's, the safe retarget test's or the overkill diversion test's forecast is of a plan not flown (unless kept: then the next
            // published sim flies it)
            if (st.kind != "rule" && st.kind != "safe" && st.kind != "divert" && st.kind != "sys") {
                publish(snap, st.results, byId, st.sim, captureMs, (System.nanoTime() - started) / 1e6f, emptySet())
                started = System.nanoTime()
            }
        }
        var sims = search.run(snap, Tuning.maxSims.toInt().coerceAtLeast(1), onSim)
        val before = search.chosen()
        val rulesBefore = search.rules()
        sims += search.verify(snap, sims + 1, onSim)
        // a branch switch or a kept target-rule move: the snapshot is recorded for the offline runner
        if (dev != null && (search.chosen() != before || search.rules() != rulesBefore)) dev.branchSwitch(snap.time)
        started = System.nanoTime()
        val (st, cands, ok) = search.ventTest(snap, sims + 1) ?: return
        dev?.sim(snap, org.starficz.combataitweaks.plan.Search.Step(st.sim, st.tries, st.vents, st.results, chosen = st.chosen,
            kind = "vent", cands = cands, ok = ok, rule = search.rules(), rules = search.rules()))
        publish(snap, st.results, byId, st.sim, captureMs, (System.nanoTime() - started) / 1e6f, ok)
    }

    /**
     * v4 on one snapshot (planner thread): a tactical search starts on the search thread when one is due
     * ([org.starficz.combataitweaks.plan2.V4Live.due]) and none is running; the latest decision's intents are published
     * as orders on this snapshot either way (held between searches: fresh targets, ranges and forecast age).
     */
    private fun planV4(live: org.starficz.combataitweaks.plan2.V4Live, snap: Snapshot, captureMs: Float) {
        if (live.due(snap) && v4Busy.compareAndSet(false, true)) {
            v4Exec.execute {
                val t0 = System.nanoTime()
                try {
                    val d = live.decide(snap)
                    val ms = (System.nanoTime() - t0) / 1e6f
                    v4Searches++; v4MsSum += ms; v4MsMax = maxOf(v4MsMax, ms); v4SimsSum += d.sims
                } catch (e: Throwable) {
                    v4Failures++
                    Global.getLogger(Planner::class.java).error("CAT v4: tactical search failed", e)
                } finally {
                    v4Busy.set(false)
                }
            }
        }
        val started = System.nanoTime()
        val lo = live.orders(snap, Orders.INCOMING_BIN, (Orders.INCOMING_SECONDS / Orders.INCOMING_BIN).toInt()) ?: return
        if (lo.fresh) v4DecisionsTotal++ else v4Held++
        val retreat = HashMap<String, Float>(); val targets = HashMap<String, String>(); val ranges = HashMap<String, Float>()
        val bleed = HashMap<String, Float>(); val vent = HashSet<String>(); val sys = HashMap<String, SysOrder>()
        val incoming = HashMap<String, FloatArray>(); val intents = HashMap<String, org.starficz.combataitweaks.plan2.Intent>()
        val trace = HashMap<String, String>()
        for ((id, o) in lo.ships) {
            retreat[id] = if (o.back) snap.time else NEVER
            targets[id] = o.target; ranges[id] = o.range
            if (o.bleed > 0f) bleed[id] = o.bleed
            if (o.vent) vent += id
            sys[id] = o.sys
            o.incoming?.let { incoming[id] = it }
            intents[id] = o.intent
            if (CatDevHooks.tracing) trace[id] = "v4 " + o.intent.code() + (if (lo.fresh) "" else " held")
        }
        published.set(Orders(++cycle, incoming, live.lastSims, retreat, emptySet(), trace, emptySet(), vent, bleed, snap.time,
            emptyMap(), targets, ranges, snap.cat.size, captureMs, (System.nanoTime() - started) / 1e6f, emptyMap(), sys,
            intents, lo.decisionTime))
    }

    private fun publish(snap: Snapshot, results: Map<String, VanillaSim.Result>, byId: Map<String, SimShip>, sims: Int,
                        captureMs: Float, simMs: Float, ventOk: Set<String>) {
        val overloads = HashMap<String, Float>()
        val targets = HashMap<String, String>()
        val ranges = HashMap<String, Float>()
        val retreat = HashMap<String, Float>()
        val unsaveable = HashSet<String>()
        val search = HashMap<String, String>()
        val incoming = HashMap<String, FloatArray>()
        val plan = this.search.published()
        val ventGreedy = this.search.greedy()
        val bleed = this.search.bleeds()
        val per = (Orders.INCOMING_BIN / org.starficz.combataitweaks.sim.model.DT).toInt().coerceAtLeast(1)
        val nBins = (Orders.INCOMING_SECONDS / Orders.INCOMING_BIN).toInt()
        for (id in snap.cat) {
            (this.search.sysResult(id)?.rawAll ?: results[id]?.rawAll)?.let { raw ->
                val bins = FloatArray(nBins)
                for (k in 0 until nBins) {
                    val end = minOf(raw.size - 1, (k + 1) * per - 1)
                    val start = k * per - 1
                    if (end < 0 || start >= raw.size - 1) break
                    bins[k] = raw[end] - (if (start >= 0) raw[start] else 0f)
                }
                incoming[id] = bins
            }
            if (id !in brackets) continue
            val p = plan[id] ?: NEVER
            retreat[id] = if (p >= NEVER) NEVER else snap.time + p
            if (this.search.unsaveable(id)) unsaveable += id
            // the frame AI's trace string only ([CatDevHooks.tracing])
            if (CatDevHooks.tracing) search[id] = this.search.describe(id)
            val r = results[id] ?: continue
            r.outcome?.let { o -> if (o.overloadStart >= 0f) overloads[id] = o.overloadStart }
            // the flown rule's pick at t = 0 (the plan's), not this sim's when it tested another rule
            val t = this.search.targetOf(id) ?: r.targets?.firstOrNull { it != null } ?: continue
            val me = byId[id] ?: continue
            targets[id] = t
            ranges[id] = Pursuit.approachDistance(me, byId[t]?.collisionRadius ?: 0f)
        }
        published.set(Orders(++cycle, incoming, sims, retreat, unsaveable, search, ventOk, ventGreedy, bleed, snap.time, overloads, targets, ranges,
            snap.cat.size, captureMs, simMs, this.search.rules(), this.search.sysOrders(), simShips = byId))
    }

    private fun log(engine: CombatEngineAPI, now: Float) {
        var frames = 0; var bad = 0; var ships = 0; var stale = 0
        for (s in engine.ships) {
            val f = V3Ships.of(s) ?: continue
            if (!s.isAlive || s.isHulk) continue
            ships++; frames += f.audit.shieldFrames; bad += f.audit.shieldBad
            // its AI hasn't run for a second: the game (or another mod) replaced it
            if (engine.playerShip !== s && now - f.lastRun > 1f) stale++
        }
        val n = counted.coerceAtLeast(1)
        Global.getLogger(Planner::class.java).info(
            "CAT v3: t=%.0f ships=%d snapshots=%d sims=%d capture=%.1f/%.1f ms sim=%.1f/%.1f ms (avg/max) orders age=%.2f s failures=%d/%d audit shield=%d/%d stale=%d"
                .format(now, ships, snapshots, counted, captureMsSum / n, captureMsMax,
                    simMsSum / n, simMsMax, ageSum / n,
                    failures, threadFailures, frames, bad, stale))
        if (v4Made != null) {
            val ns = v4Searches.coerceAtLeast(1)
            Global.getLogger(Planner::class.java).info(
                "CAT v4: t=%.0f decisions=%d (total %d) held=%d search=%.0f/%.0f ms (avg/max) sims=%.1f every=%.2f s failures=%d"
                    .format(now, v4Searches, v4DecisionsTotal, v4Held, v4MsSum / ns, v4MsMax, v4SimsSum.toFloat() / ns,
                        org.starficz.combataitweaks.config.V4Tuning.v4Every, v4Failures))
        }
    }
}
