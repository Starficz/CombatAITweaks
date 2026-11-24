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
import org.starficz.combataitweaks.trace.TraceRecorder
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
    /** CAT ship id -> its search state, for the trace. */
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
        /** Captured snapshots kept in memory for [switchSnaps], and the least game time between two recorded. */
        private const val RECENT_SNAPSHOTS = 8
        private const val SWITCH_SNAPSHOT_EVERY = 1f

        fun get(engine: CombatEngineAPI): Planner =
            engine.customData.getOrPut(KEY) { Planner() } as Planner

        fun existing(engine: CombatEngineAPI): Planner? = engine.customData[KEY] as? Planner

        /**
         * Planner snapshots whose orders reached the game, over every battle of this game session: v3's decision count,
         * the tuning harness's equivalent of the old predictor's batches (dynamic speed, the `batches=` rate).
         */
        @Volatile @JvmStatic var snapshotsTotal = 0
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
    /** Whether this battle is traced (set by the main thread): the planner then writes each sim's predictions. */
    @Volatile private var tracing = false
    /** Prediction lines built on the planner thread, written to the trace by the main thread ([advance]). */
    private val traceLines = java.util.concurrent.ConcurrentLinkedQueue<String>()
    /** Snapshot times whose verification confirmed a branch switch (planner thread -> main thread). */
    private val switchSnaps = java.util.concurrent.ConcurrentLinkedQueue<Float>()
    /** CAT ships already given a low-CR retreat order this battle (so a player cancellation is respected). */
    private val crRetreated = HashSet<String>()
    /** Main thread: the last captured snapshots (traced games), by time; and the last switch snapshot recorded. */
    private val recent = java.util.LinkedHashMap<Float, Snapshot>()
    private var lastSwitchRecorded = -99f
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

    /** Main thread, every unpaused frame. */
    fun advance(engine: CombatEngineAPI) {
        val now = engine.getTotalElapsedTime(false)
        checkCrRetreat(engine)
        val ids = HashSet<String>()
        for (s in engine.ships) if (s.isAlive && !s.isHulk && !s.isRetreating && V3Ships.of(s) != null) ids += s.id
        if (ids.isEmpty()) {
            val rec = TraceRecorder.get(engine)
            if (rec != null && engine.ships.any { !it.isFighter && !it.isHulk && it.isAlive && it.owner == 0 } &&
                engine.ships.any { !it.isFighter && !it.isHulk && it.isAlive && it.owner == 1 }) {
                if (now < lastCapture || now - lastCapture >= Tuning.snapshotInterval) {
                    lastCapture = now
                    engine.tickCaptureHistory()
                }
                if (rec.snapshotDue(now)) {
                    try {
                        capture(engine, emptySet(), now)
                    } catch (e: Throwable) {
                        failures++
                        Global.getLogger(Planner::class.java).error("CAT v3: vanilla trace snapshot capture failed", e)
                    }
                }
            }
            return
        }
        ensureThread()

        val recorder = TraceRecorder.get(engine)
        tracing = recorder != null
        while (true) { val line = traceLines.poll() ?: break; recorder?.recordLine(line) }
        // snapshots whose search confirmed a branch switch: recorded for the offline runner (at most one a second)
        while (true) {
            val t = switchSnaps.poll() ?: break
            if (recorder == null || t - lastSwitchRecorded < SWITCH_SNAPSHOT_EVERY) continue
            recent[t]?.let { recorder.recordSnapshot(it); lastSwitchRecorded = t }
        }
        // new orders: stats and the trace (main thread: the recorder isn't thread-safe)
        orders()?.takeIf { it.cycle != seenCycle }?.let { o ->
            seenCycle = o.cycle
            counted++
            captureMsSum += o.captureMs; captureMsMax = maxOf(captureMsMax, o.captureMs)
            simMsSum += o.simMs; simMsMax = maxOf(simMsMax, o.simMs)
            ageSum += now - o.snapTime
            if (o.snapTime != lastSnapSeen) { lastSnapSeen = o.snapTime; snapshots++; snapshotsTotal++ }
            TraceRecorder.get(engine)?.recordV3Cycle(now, o.snapTime, o.ships, o.captureMs, o.simMs, o.overloadAt.size,
                o.sims, o.retreatAt.count { it.value - now < Tuning.retreatBuffer }, o.unsaveable.size, o.ventOk.size, o.ventGreedy.size,
                o.rule.size)
        }

        if (now - lastCapture >= Tuning.snapshotInterval && wantSnapshot.compareAndSet(true, false)) {
            lastCapture = now
            val started = System.nanoTime()
            try {
                val snap = capture(engine, ids, now)
                val ms = (System.nanoTime() - started) / 1e6f
                inbox.offer(snap to ms)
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
        // traced games keep a snapshot every few seconds for the offline runner (under the game's tuning), and the
        // last few in memory, for the ones whose search confirms a branch switch ([switchSnaps])
        TraceRecorder.get(engine)?.let { rec ->
            val traced = Snapshot(now, motion.ships, SimParams(steps), motion.targetingRadius, motion.ownTargetRadius,
                damage, cat, extraDefenses = extra, extraPointDefense = extraPd, settings = Tuning.describe(), vanilla = vanilla,
                mapHalfW = engine.mapWidth / 2f, mapHalfH = engine.mapHeight / 2f, obstacles = hulks, avoid0 = avoid0, avoid1 = avoid1,
                aitSettings = aitSettings, objectives = objectives)
            if (rec.snapshotDue(now)) rec.recordSnapshot(traced)
            else {
                recent[now] = traced
                while (recent.size > RECENT_SNAPSHOTS) recent.remove(recent.keys.first())
            }
        }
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
                plan(snap, captureMs)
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
        val onSim = { st: org.starficz.combataitweaks.plan.Search.Step ->
            if (tracing) traceLines += predictionLine(snap, st.results, st.sim, st.kind, st.tries, st.vents, st.cands, st.ok,
                troubles = st.troubles, branch = st.branch, chosen = st.chosen, rule = st.rule, rules = st.rules)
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
        if (tracing && (search.chosen() != before || search.rules() != rulesBefore)) switchSnaps += snap.time
        started = System.nanoTime()
        val (st, cands, ok) = search.ventTest(snap, sims + 1) ?: return
        if (tracing) traceLines += predictionLine(snap, st.results, st.sim, "vent", st.tries, st.vents, cands, ok, chosen = st.chosen,
            rule = search.rules(), rules = search.rules())
        publish(snap, st.results, byId, st.sim, captureMs, (System.nanoTime() - started) / 1e6f, ok)
    }

    /**
     * One sim's predictions for the trace (`v3s`): per CAT ship its retreat try and sim vent time, the trouble the
     * judge found, the sim's vent start/end and first overload, flux and hard flux (levels, every 1 s), position
     * (every 2 s), and armor / hull lost by the end. Vent-test sims also list the candidates and those that passed.
     * Target rules (docs/v3-design.md §14): `ru` the rule simmed, `rc` the one flown after the sim, `tg` the t = 0
     * target (c closest, v vulnerable, q quick kill, f focus; written when the rules are on). Times are seconds from
     * the snapshot (`snap`); -1 = none.
     */
    private fun predictionLine(snap: Snapshot, r: Map<String, VanillaSim.Result>, sim: Int, kind: String,
                               tries: Map<String, Float>, vents: Map<String, Float>,
                               cands: Set<String> = emptySet(), ok: Set<String> = emptySet(),
                               troubles: Map<String, Float> = emptyMap(),
                               branch: Map<String, org.starficz.combataitweaks.plan.Branch> = emptyMap(),
                               chosen: Map<String, org.starficz.combataitweaks.plan.Branch> = emptyMap(),
                               rule: Map<String, TargetRule> = emptyMap(), rules: Map<String, TargetRule> = emptyMap()): String {
        fun n(x: Float, d: Int = 2): String = if (x >= NEVER) "-1" else if (x.isNaN()) "null" else String.format(java.util.Locale.ROOT, "%.${d}f", x)
        val sb = StringBuilder(256 + 300 * snap.cat.size)
        sb.append("{\"k\":\"v3s\",\"snap\":").append(n(snap.time)).append(",\"sim\":").append(sim)
            .append(",\"kind\":\"").append(kind).append("\",\"ships\":{")
        var first = true
        for (id in snap.cat) {
            val res = r[id] ?: continue
            val o = res.outcome ?: continue
            if (!first) sb.append(',')
            first = false
            val maxFlux = maxOf(1f, res.maxFlux)
            sb.append('"').append(id).append("\":{\"try\":").append(n(tries[id] ?: NEVER))
                .append(",\"va\":").append(n(vents[id] ?: NEVER))
                .append(",\"tr\":").append(n(troubles[id] ?: Judge.trouble(id, r, Tuning.tradeRatio, Tuning.tradeSlack)))
                .append(",\"vs\":").append(n(o.ventStart)).append(",\"ve\":").append(n(o.ventEnd))
                .append(",\"ov\":").append(n(o.overloadStart))
                .append(",\"al\":").append(n(o.armorLost[o.steps - 1], 0)).append(",\"hl\":").append(n(o.hullLost[o.steps - 1], 0))
            if (id in cands) sb.append(",\"vc\":").append(id in ok)
            // the branch search: the branch simmed (h hold, d drop, v vent now), and the one flown after this sim
            branch[id]?.let { sb.append(",\"br\":\"").append(it.code).append('"') }
            chosen[id]?.let { sb.append(",\"ch\":\"").append(it.code).append('"') }
            sb.append(",\"ru\":\"").append((rule[id] ?: TargetRule.CLOSEST).code)
                .append("\",\"rc\":\"").append((rules[id] ?: TargetRule.CLOSEST).code).append('"')
            res.targets?.getOrNull(0)?.let { sb.append(",\"tg\":\"").append(it).append('"') }
            sb.append(",\"fx\":[")
            val every = (1f / org.starficz.combataitweaks.sim.model.DT).toInt()
            var i = every - 1
            var k = 0
            while (i < o.steps) { if (k++ > 0) sb.append(','); sb.append(n(o.flux[i] / maxFlux)); i += every }
            sb.append("],\"hx\":[")
            i = every - 1; k = 0
            while (i < o.steps) { if (k++ > 0) sb.append(','); sb.append(n(o.hardFlux[i] / maxFlux)); i += every }
            sb.append("],\"xy\":[")
            i = 2 * every - 1; k = 0
            while (i < o.steps) {
                if (k++ > 0) sb.append(',')
                sb.append(n(res.timeline.x[i], 0)).append(',').append(n(res.timeline.y[i], 0))
                i += 2 * every
            }
            sb.append("]}")
        }
        sb.append("}}")
        return sb.toString()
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
            search[id] = this.search.describe(id)
            val r = results[id] ?: continue
            r.outcome?.let { o -> if (o.overloadStart >= 0f) overloads[id] = o.overloadStart }
            // the flown rule's pick at t = 0 (the plan's), not this sim's when it tested another rule
            val t = this.search.targetOf(id) ?: r.targets?.firstOrNull { it != null } ?: continue
            val me = byId[id] ?: continue
            targets[id] = t
            ranges[id] = Pursuit.approachDistance(me, byId[t]?.collisionRadius ?: 0f)
        }
        published.set(Orders(++cycle, incoming, sims, retreat, unsaveable, search, ventOk, ventGreedy, bleed, snap.time, overloads, targets, ranges,
            snap.cat.size, captureMs, simMs, this.search.rules(), this.search.sysOrders()))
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
    }
}
