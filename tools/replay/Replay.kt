package org.starficz.combataitweaks.replay

// The detached runner (docs/vanilla-sim-plan.md): replays traced games' forecast snapshots outside the game and scores
// each model's forecast against what the trace shows happened next. Build and run with tools/replay.ps1.

import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.plan.Search
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.plan.*
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.*

/** One ship's forecast from a snapshot, per sim step (DT). Arrays a model doesn't forecast are null. */
class ShipForecast(
    val owner: Int,
    val x: FloatArray, val y: FloatArray,
    val flux: FloatArray? = null, val maxFlux: Float = 1f,
    val hullLost: FloatArray? = null, val armorLost: FloatArray? = null,
    /** Seconds from the snapshot to its first overload (-1: none). */
    val overloadStart: Float = -1f,
    /** Raw damage landed on it by each step, before shields and armor. */
    val raw: FloatArray? = null,
    /** As a shooter: projectile and missile damage fired per step, and what landed on ships. */
    val fired: FloatArray? = null, val landed: FloatArray? = null,
    /** Facing per step (degrees), for the pair printout. */
    val facing: FloatArray? = null,
    /** Seconds from the snapshot of each ship-system use (the system tally). */
    val sysStarts: List<Float> = emptyList(),
    /** The sim's defence outcome (v3plan models; REPLAY_OVLDUMP reads its flux accounting). */
    val outcome: DefenseOutcome? = null,
    /** Its target per step (vanilla models; REPLAY_POSDUMP). */
    val targets: Array<String?>? = null,
    /** Raw landed on it per step, every delivery (vanilla models; REPLAY_SHIPDUMP). */
    val rawAll: FloatArray? = null,
    /** Its vent starts, s from the snapshot (vanilla models; REPLAY_SHIPDUMP). */
    val vents: List<Float> = emptyList(),
    /** Raw landed on it per source id, [projectile, missile, beam] (vanilla models; REPLAY_SHIPDUMP with REPLAY_RAWBY). */
    val rawByDel: Map<String, FloatArray> = emptyMap(),
)

/** A forecast model under test. */
interface Model {
    val name: String
    fun run(s: Snapshot): Map<String, ShipForecast>
}

/**
 * The vanilla-mimic sim ([VanillaSim]) with CAT ships advancing on their closest enemy all horizon (the default
 * [org.starficz.combataitweaks.plan.CatPolicy]); only for snapshots with vanilla AI inputs. With [oracle], CAT ships
 * fly their real paths from the trace ([Reality.path]); with [oracleAll], every ship does.
 */
private val oracleIds = System.getenv("REPLAY_ORACLE_IDS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }

class Vanilla(private val params: VanillaSimParams = VanillaSimParams(), override val name: String = "vanilla",
              private val oracle: Boolean = false, private val oracleAll: Boolean = false,
              /**
               * The executor's parity model (vanilla-direct): from DirectTuning.directFrom on, a snapshot of a game that
               * flew the test action (directController 1 in its captured tuning) has every CAT ship fly it by the
               * executor, on the frame AI's schedule (direction turns and launch ticks from directFrom); otherwise
               * CAT's steering as [Vanilla].
               */
              private val direct: Boolean = false) : Model {
    var reality: Reality? = null
    /** The per-shot fire audit's CSV writer (REPLAY_AUDIT), and the trace folder being replayed. */
    var auditOut: AuditWriter? = null
    var folder = ""
    override fun run(s: Snapshot): Map<String, ShipForecast> {
        if (s.vanilla.isEmpty()) return emptyMap()
        // REPLAY_FREE=<id prefix>,...: with oracleAll, those ships still fly the sim's own rules (one ship's own motion
        // error among neighbours on their real paths)
        val free = System.getenv("REPLAY_FREE")?.split(',')?.filter { it.isNotBlank() } ?: emptyList()
        // REPLAY_REALSHIELD_VANILLA=<seconds>: every vanilla ship's shield follows the trace from the snapshot + that shift
        // (0: the real schedule; another: the placebo), the vanilla shield AIs' decisions aside (SimDebug.realShieldVanilla)
        System.getenv("REPLAY_REALSHIELD_VANILLA")?.toFloatOrNull()?.let { shift ->
            val r = reality
            org.starficz.combataitweaks.sim.SimDebug.realShieldVanilla = if (r == null) null
                else s.vanilla.keys.mapNotNull { id -> r.shieldPath(id, s.time + shift, s.params.steps)?.let { id to it } }.toMap()
        }
        // REPLAY_ORACLE_IDS=<prefix>,...: v-oracle flies these ships on their real paths instead of the CAT ships
        val ids = if (oracleAll) s.ships.filter { sh -> !sh.isFighter && !sh.isModule && free.none { sh.id.startsWith(it) } }.map { it.id }
            else oracleIds?.let { p -> s.ships.filter { sh -> !sh.isFighter && p.any { sh.id.startsWith(it) } }.map { it.id } } ?: s.cat.toList()
        val paths = if (!oracle && !oracleAll) null
            else reality?.let { r -> ids.mapNotNull { id -> r.path(id, s.time, s.params.steps)?.let { id to it } }.toMap() }
        val audit = auditOut?.let { FireAudit() }
        val dt = org.starficz.combataitweaks.config.DirectTuning
        val directOn = direct && dt.directController != 0f && s.time >= dt.directFrom
        val dlog = directLogOut
        if (directOn && dlog != null) org.starficz.combataitweaks.sim.SimDebug.directLog = { l -> synchronized(dlog) { dlog.println("$folder ${s.time} $l"); dlog.flush() } }
        val sim = if (directOn) {
            val base = org.starficz.combataitweaks.plan.DirectAction.fromTuning()
            VanillaSim(s, params, paths, audit = audit, catPolicy = org.starficz.combataitweaks.plan.CatPolicy(
                controller = org.starficz.combataitweaks.plan.DirectController,
                direct = s.cat.associateWith { base.copy().also { a -> a.testFrom = dt.directFrom; a.testBase = base.move } }))
        } else VanillaSim(s, params, paths, audit = audit)
        val results = sim.run()
        if (audit != null) auditOut!!.write(folder, s, audit, results)
        // REPLAY_OBJDUMP=<file>: the objectives' forecast ownership changes per snapshot (Objectives.kt)
        objDump?.let { w -> if (s.objectives.isNotEmpty()) synchronized(w) {
            w.println("{\"f\":\"$folder\",\"s\":${s.time},\"flips\":[" + sim.objectiveFlips.joinToString(",") {
                "[\"${it.id}\",${it.time},${it.from},${it.to}]" } + "]}"); w.flush() } }
        return results.mapValues { (_, r) ->
            ShipForecast(r.owner, r.timeline.x, r.timeline.y, r.outcome?.flux, r.maxFlux, r.outcome?.hullLost,
                r.outcome?.armorLost, r.outcome?.overloadStart ?: -1f, r.raw, r.fired, r.landed, r.timeline.facing, r.sysStarts,
                targets = r.targets, outcome = r.outcome, vents = r.vents, rawAll = r.rawAll, rawByDel = r.rawByDel)
        }
    }
}

/**
 * v3's planner replayed (docs/v3-design.md §7, [org.starficz.combataitweaks.plan.Search]): per snapshot a cold
 * search (no carried plan: stored snapshots are seconds apart) run until every ship settles or [maxSims] sims, then the
 * published plan's own sim is the forecast. Stability per snapshot is kept for [report]: sims to settle, whether it
 * settled, and per ship how often its published retreat time changed by more than 0.5 s between sims.
 */
class V3Plan(override val name: String = "v3plan", private val maxSims: Int = 30,
             private val params: VanillaSimParams = VanillaSimParams(),
             private val useMargin: Boolean = true,
             /**
              * Re-sims of the published plan under other roll salts ([VanillaSimParams.rollSalt]) for the dealt audit's
              * winner's-curse check (0: none).
              */
             private val resims: Int = 0,
             /**
              * Tuning overrides for this model's search (`-Dcat.tune.<name>` while it runs, so every sim's
              * [Tuning.apply] keeps them; a snapshot's own setting of the same name still wins), e.g. another
              * maxSims or cost weight.
              */
             private val tune: Map<String, Float> = emptyMap(),
             /** The sim-budget study this model's plans go to ([BudgetStudy]); null: none. */
             private val study: BudgetStudy? = null) : Model {
    private val simsHist = java.util.TreeMap<Int, Int>()
    private var unsettled = 0
    private var snaps = 0
    private var flips = 0
    private var shipSnaps = 0
    private var retreatNow = 0
    private var retreatSoon = 0
    /** Set by main per folder: what really happened, for the trouble check. */
    var reality: Reality? = null
    /** Set by main per folder: its name (the dealt audit's dump). */
    var folder = ""
    /** The planner's dealt against the trace ([DealtAudit]). */
    private val dealtAudit = DealtAudit()
    /** Turning, facing and shield arc misses of the CAT ships in the published plan's sim ([FacingAudit]). */
    private val facingAudit = FacingAudit()
    // the first sim's trouble (advance all along) against real overloads within 10 s, ships not overloaded at the snapshot
    private var hit = 0; private var miss = 0; private var falseAlarm = 0; private var quiet = 0
    // every search sim of the hold branch ("bis"), per CAT ship not overloaded at the snapshot: an overload predicted
    // within 10 s, against a real one (the in-game audit agents/drop59 q9 counts the same on the v3s records); and the
    // vent branch's sims likewise
    private val branchOvl = java.util.TreeMap<String, IntArray>()
    private val leads = ArrayList<Float>()
    // the branch search (docs/v3-design.md §14): ship-snapshots per number of branches, where the search's numbers
    // favour a switch, the switches verification confirmed (by branch), each with every branch's loss; wall time
    private val branchCount = java.util.TreeMap<Int, Int>()
    private val favoured = java.util.TreeMap<String, Int>()
    private val confirmed = java.util.TreeMap<String, Int>()
    private val switchRows = ArrayList<String>()
    private var wallNs = 0L
    private var verifySims = 0
    // the final unsaveable check: ship-snapshots marked unsaveable after the search, re-checked,
    // cleared; bleed-branch ship-snapshots of the published plan: count, the plan sim's armor (cell points) + hull
    // lost by +10 s against the real, |error|, flux level error at +5 s, overloads within 10 s sim / real; the overload
    // cost: plan-sim CAT ship-snapshots with an overload tail past the horizon, their tail seconds and cost
    private var uMarked = 0; private var uChecked = 0; private var uCleared = 0
    /** The flux tie-break's decisions, summed over the fresh searches ([Search.tieBestShips] and the rest). */
    private val tieAcc = IntArray(5)
    /** The safe retarget test's statistics, summed over the fresh searches ([Search.safeStats]). */
    private val safeAcc = java.util.TreeMap<String, Int>()
    /** The overkill diversion's statistics, summed ([Search.divertStats]), and the kept ones' death-time change. */
    private val divertAcc = java.util.TreeMap<String, Int>()
    private var divertSlip = 0.0
    private val dropAcc = DoubleArray(8)
    private val ovlAcc = DoubleArray(3)
    /**
     * REPLAY_DECISIONS=<file>: per CAT ship-snapshot, the published plan (branch, target rule, retreat, unsaveable,
     * target) and its plan sim's hull, armor and flux at the horizon; the golden check's fine-grained record.
     */
    private val decisions = System.getenv("REPLAY_DECISIONS")?.takeIf { it.isNotBlank() }
        ?.let { java.io.PrintWriter(java.io.FileWriter(it, true)) }
    /** REPLAY_WORKERS (default 1): sims a round runs at once, as Tuning.workers in the game. */
    private val pool = (System.getenv("REPLAY_WORKERS")?.toIntOrNull() ?: 1).let { w ->
        if (w <= 1) null else java.util.concurrent.Executors.newFixedThreadPool(w - 1) { r -> Thread(r).apply { isDaemon = true } }
    }

    // the branch search's evidence (docs/v3-design.md §14 "Branch search: one deviation per cluster"): search and
    // verification sims; (ship, branch) pairs and those done (validated and settled) when the search ended; rows of a
    // branch's net value under -2 x the ship's worth while the published plan's own sim has it alive, after the search
    // and after verification, all branches and the flown one; per cluster size (1, 2-3, 4-6, 7+) the ship-snapshots'
    // other branches (ship, branch), their search tries, and the tries with no cluster-mate off its own chosen branch
    private var simsSearch = 0L; private var simsVerify = 0L
    private var pairsAll = 0; private var pairsDone = 0
    private val deathRows = IntArray(4)
    private val altPairs = IntArray(4); private val altTries = IntArray(4); private val altClean = IntArray(4)
    private val sizeHist = Array(5) { IntArray(4) }
    private val clustersPerSnap = DoubleArray(5)
    private fun bucket(size: Int) = if (size <= 1) 0 else if (size <= 3) 1 else if (size <= 6) 2 else 3

    override fun run(s: Snapshot): Map<String, ShipForecast> {
        if (tune.isEmpty()) return runSearch(s)
        for ((k, v) in tune) System.setProperty("cat.tune.$k", v.toString())
        try {
            Tuning.apply(s.settings)
            return runSearch(s)
        } finally {
            for (k in tune.keys) System.clearProperty("cat.tune.$k")
            Tuning.apply(s.settings)
        }
    }

    /**
     * The shield ablations (replay only; [org.starficz.combataitweaks.sim.SimDebug]): REPLAY_NOFORECAST=1, the sim's CAT
     * shield rule without the planner's forecast; REPLAY_REALFORECAST=1, with the raw that really landed on the ship as
     * its forecast (REPLAY_FORECASTSHIFT: from that many seconds later, the placebo); REPLAY_REALSHIELD=<shift>, the
     * trace's own shield state instead of the rule.
     */
    /** REPLAY_FORECASTSEQ's published forecasts, per CAT ship: (snapshot time, 0.25 s bins) in time order. */
    private val forecastSeq: Map<String, List<Pair<Float, FloatArray>>>? by lazy {
        val f = System.getenv("REPLAY_FORECASTSEQ")?.takeIf { it.isNotBlank() } ?: return@lazy null
        val m = HashMap<String, ArrayList<Pair<Float, FloatArray>>>()
        File(f).forEachLine { line ->
            val o = JsonR(line).parseObj()
            // the orders keep 4 s of bins (Orders.INCOMING_SECONDS, planner/Planner.kt:81)
            if (o.has("rb")) m.getOrPut(o.s("id")) { ArrayList() } += o.f("s") to o.floats("rb").copyOf(16)
        }
        for (l in m.values) l.sortBy { it.first }
        m
    }

    private fun shieldOracles(s: Snapshot) {
        // REPLAY_REALVENTS=<seconds>: the real vents' starts from the snapshot + that shift (0: real; else the placebo)
        org.starficz.combataitweaks.sim.SimDebug.realVents = System.getenv("REPLAY_REALVENTS")?.toFloatOrNull()?.let { shift ->
            reality?.let { r ->
                s.cat.associateWith { id ->
                    val out = BooleanArray(s.params.steps)
                    val l = r.ships[id] ?: emptyList()
                    for (k in 1 until l.size) if (l[k].vent && !l[k - 1].vent) {
                        val i = ((l[k].t - 0.125f - s.time - shift) / DT).toInt()
                        if (i in out.indices) out[i] = true
                    }
                    out
                }
            }
        }
        org.starficz.combataitweaks.sim.SimDebug.seqForecast = forecastSeq?.let { seq ->
            { id: String, t: Float, window: Float ->
                seq[id]?.let { l ->
                    // the newest published plan by then (this snapshot's own first), as the frame AI reads the orders
                    val now = s.time + t
                    // REPLAY_FORECASTSEQ_OWN=1: this snapshot's own plan only (the control: no later re-plans)
                    val p = if (System.getenv("REPLAY_FORECASTSEQ_OWN") == "1") l.firstOrNull { abs(it.first - s.time) < 1e-3f }
                        else l.lastOrNull { it.first <= now + 1e-3f }
                    if (p == null || now - p.first > Tuning.maxOrderAge) false
                    else CatShield.binsAny(p.second, now - p.first, window, CatShield.INCOMING_BIN)
                }
            }
        }
        org.starficz.combataitweaks.sim.SimDebug.noForecast = System.getenv("REPLAY_NOFORECAST") == "1"
        org.starficz.combataitweaks.sim.SimDebug.shieldWhy = System.getenv("REPLAY_SHIELDWHY") == "1"
        org.starficz.combataitweaks.sim.SimDebug.strayShots = System.getenv("REPLAY_STRAYSHOTS") == "1"
        org.starficz.combataitweaks.sim.SimDebug.forecastCap = System.getenv("REPLAY_FORECASTCAP")?.toFloatOrNull() ?: 0f
        org.starficz.combataitweaks.sim.SimDebug.realForecast = if (System.getenv("REPLAY_REALFORECAST") != "1") null else reality?.let { r ->
            s.cat.associateWith { id ->
                val raw = FloatArray(s.params.steps)
                for (h in r.hitAll[id] ?: emptyList()) {
                    // REPLAY_FORECASTSHIFT: the placebo, the real raw that many seconds later
                    val k = ((h.t - s.time - (System.getenv("REPLAY_FORECASTSHIFT")?.toFloatOrNull() ?: 0f)) / DT).toInt()
                    if (k in raw.indices) raw[k] += h.raw
                }
                for (k in 1 until raw.size) raw[k] += raw[k - 1]
                raw
            }
        }
        // REPLAY_REALSHIELD=<seconds>: from the snapshot + that shift (0: the real schedule; another: the placebo, a
        // real schedule out of step with the fire)
        System.getenv("REPLAY_REALSHIELD")?.toFloatOrNull()?.let { shift ->
            val r = reality
            org.starficz.combataitweaks.sim.SimDebug.realShield =
                if (r == null) null else s.cat.mapNotNull { id -> r.shieldPath(id, s.time + shift, s.params.steps)?.let { id to it } }.toMap()
        }
    }

    private fun runSearch(s: Snapshot): Map<String, ShipForecast> {
        if (s.vanilla.isEmpty() || s.cat.isEmpty()) return emptyMap()
        shieldOracles(s)
        val search = org.starficz.combataitweaks.plan.Search(params, useMargin, pool)
        val byIdS = s.ships.associateBy { it.id }
        val allyIds = search.clusters(s, byIdS)
        // the search's own deviation clusters (set when its run starts); the ally-radius ones when it has none (rr)
        var clusterIds: Map<String, Int> = allyIds
        var clusterSize: Map<Int, Int> = allyIds.values.groupingBy { it }.eachCount()
        var clustersRead = false
        // cluster sizes per CAT ship-snapshot: ally radius (Tuning.clusterRange), fight clusters at 0 / 3 / 6 s of closing
        // (cold: no previous targets), and the search's own
        for ((k, c) in listOf(allyIds, search.fightClusters(s, byIdS, 0f, emptyMap()), search.fightClusters(s, byIdS, 3f, emptyMap()),
                search.fightClusters(s, byIdS, 6f, emptyMap())).withIndex()) {
            val size = c.values.groupingBy { it }.eachCount()
            for (id in c.keys) sizeHist[k][bucket(size[c[id]] ?: 1)]++
            clustersPerSnap[k] += size.size.toDouble()
        }
        val altBy = HashMap<String, IntArray>()
        var last: Map<String, Float>? = null
        val started = System.nanoTime()
        val watch = System.getenv("REPLAY_SHIP")?.let { pre -> s.cat.firstOrNull { it.startsWith(pre) } }
        val lastRaw = HashMap<org.starficz.combataitweaks.plan.Branch, Map<String, Float>>()
        // REPLAY_VENTRAW=1: every CAT ship's last vent-branch sim: raw landed on it by source, and its hull lost
        val ventRaw = if (System.getenv("REPLAY_VENTRAW") == "1") HashMap<String, Pair<Map<String, Float>, FloatArray>>() else null
        // REPLAY_VENTTL=<id prefix>: that ship's last vent-branch sim, per 0.5 s: raw landed (all deliveries), hull and armor lost, flux
        val ventTl = System.getenv("REPLAY_VENTTL")?.takeIf { it.isNotBlank() }
        val ventTlLast = HashMap<String, org.starficz.combataitweaks.sim.VanillaSim.Result>()
        // REPLAY_DEATHDEBUG=1: the search sims behind each flown-branch death-sized row at decision time (printed below)
        val deathDbg = if (System.getenv("REPLAY_DEATHDEBUG") == "1") ArrayList<Search.Step>() else null
        val n = search.run(s, maxSims) { st ->
            if (st.kind == "bis") deathDbg?.add(st)
            if (!clustersRead) {
                clustersRead = true
                search.clusterMap().takeIf { it.isNotEmpty() }?.let { m -> clusterIds = m; clusterSize = m.values.groupingBy { it }.eachCount() }
            }
            if (st.kind == "bis") {
                val off = st.branch.filter { (o, ob) -> ob != st.chosen[o] }.keys
                for (id in off) {
                    val acc = altBy.getOrPut(id + st.branch[id]!!.code) { IntArray(2) }
                    acc[0]++
                    // clean by the search's own rule when it has one, else by the ally radius
                    val clean = if (search.clusterMap().isNotEmpty()) search.isClean(id, off)
                        else clusterIds[id].let { c -> off.none { o -> o != id && c != null && clusterIds[o] == c } }
                    if (clean) acc[1]++
                }
            }
            if (watch != null) st.branch[watch]?.let { b -> st.results[watch]?.let { lastRaw[b] = it.rawBy } }
            ventTl?.let { pre -> for ((id, b) in st.branch) if (b == org.starficz.combataitweaks.plan.Branch.VENT && id.startsWith(pre))
                st.results[id]?.let { r -> ventTlLast[id] = r } }
            if (ventRaw != null) for ((id, b) in st.branch) if (b == org.starficz.combataitweaks.plan.Branch.VENT) st.results[id]?.let { r ->
                ventRaw[id] = r.rawBy to (r.outcome?.let { o -> floatArrayOf(o.hullLost[o.steps - 1], o.armorLost[o.steps - 1],
                    o.shieldFluxEnd, o.ventEnd, (r.rawAll?.last() ?: 0f), o.potentialFluxEnd) } ?: FloatArray(6)) }
            if (st.kind == "bis") reality?.let { real ->
                for ((id, b) in st.branch) {
                    if (b.bleed() > 0f) continue
                    val r0 = real.at(id, s.time) ?: continue
                    if (r0.ovl) continue
                    val o = st.results[id]?.outcome ?: continue
                    val pred = o.overloadStart in 0f..10f
                    val ro = real.ships[id]!!.any { it.ovl && it.t > s.time && it.t <= s.time + 10f }
                    // by the ship's try: advancing all along (retreat never) or retreating at some time
                    val key = b.code + if ((st.tries[id] ?: org.starficz.combataitweaks.sim.model.NEVER) >= org.starficz.combataitweaks.sim.model.NEVER) " never" else " retreat"
                    val acc = branchOvl.getOrPut(key) { IntArray(4) }
                    acc[0]++; if (pred) acc[1]++; if (ro) acc[2]++; if (pred && ro) acc[3]++
                }
            }
            if (st.sim == 1) reality?.let { real ->
                for ((id, tr) in st.troubles) {
                    if (st.branch[id] != org.starficz.combataitweaks.plan.Branch.HOLD) continue
                    val rs = real.ships[id] ?: continue
                    val r0 = real.at(id, s.time) ?: continue
                    if (r0.ovl) continue
                    val onset = rs.firstOrNull { it.ovl && it.t > s.time && it.t <= s.time + 10f }?.t
                    when {
                        tr >= 0f && onset != null -> { hit++; leads += onset - (s.time + tr) }
                        tr < 0f && onset != null -> miss++
                        tr >= 0f -> falseAlarm++
                        else -> quiet++
                    }
                }
            }
            val now = search.published()
            last?.let { prev -> for ((id, v) in now) { val p = prev[id] ?: continue
                if ((p >= org.starficz.combataitweaks.sim.model.NEVER) != (v >= org.starficz.combataitweaks.sim.model.NEVER) ||
                    (v < org.starficz.combataitweaks.sim.model.NEVER && kotlin.math.abs(v - p) > 0.5f)) flips++ } }
            last = now
        }
        snaps++; simsHist.merge(n, 1, Int::plus)
        simsSearch += n
        // the search's own: the ships a deviation reaches (its cluster, or its coupled ships + itself)
        for (id in s.cat) sizeHist[4][bucket(if (search.clusterMap().isNotEmpty()) search.reachOf(id) else clusterSize[clusterIds[id]] ?: 1)]++
        clustersPerSnap[4] += clusterSize.size.toDouble()
        val defsAt = s.fullInputs().defenses
        val netAfterSearch = HashMap<String, Float>()
        for (id in s.cat) for (b in org.starficz.combataitweaks.plan.Branch.entries) {
            if (search.bracket(id, b) == null) continue
            pairsAll++; if (search.done(id, b)) pairsDone++
            search.netOf(id, b)?.let { netAfterSearch[id + b.code] = it }
            if (b != search.chosenOf(id)) {
                val k = bucket(if (search.clusterMap().isNotEmpty()) search.reachOf(id) else clusterSize[clusterIds[id]] ?: 1)
                altPairs[k]++
                altBy[id + b.code]?.let { altTries[k] += it[0]; altClean[k] += it[1] }
            }
        }
        val chosenAfterSearch = s.cat.associateWith { search.chosenOf(it) }
        val pubAfterSearch = search.published()
        if (!search.brackets.values.all { it.settled() }) unsettled++
        for (v in search.published().values) { shipSnaps++; if (v < 0.25f) retreatNow++ else if (v < 2f) retreatSoon++ }
        for ((id, r) in ventTlLast) r.outcome?.let { o ->
            val per = (0.5f / DT).roundToInt()
            val sb = StringBuilder("venttl %.2f %s".format(s.time, id.take(8)))
            var k = per
            while (k <= o.steps) {
                val i = k - 1
                sb.append("\n  t+%.1f raw %.0f hull %.0f armor %.0f flux %.0f hard %.0f shUp %s shFlux %.0f".format(k * DT, r.rawAll?.get(minOf(i, (r.rawAll?.size ?: 1) - 1)) ?: 0f,
                    o.hullLost[i], o.armorLost[i], o.flux[i], o.hardFlux[i], if (o.shieldUp.isEmpty()) "?" else if (o.shieldUp[i]) "1" else "0",
                    if (o.shieldFlux.isEmpty()) 0f else o.shieldFlux[i]))
                k += per
            }
            println(sb)
        }
        ventRaw?.forEach { (id, v) -> println("ventraw %.2f %s hull %.0f armor %.0f shieldflux %.0f ventend %.2f rawall %.0f potential %.0f %s".format(s.time, id,
            v.second[0], v.second[1], v.second[2], v.second[3], v.second[4], v.second[5],
            v.first.entries.joinToString(" ") { "${it.key}=%.0f".format(it.value) })) }
        val favouredNow = s.cat.associateWith { search.bestOf(it) }
        // REPLAY_SHIP=<id prefix>: that ship's branch losses on every snapshot
        System.getenv("REPLAY_SHIP")?.let { pre -> s.cat.firstOrNull { it.startsWith(pre) }?.let { id ->
            println("ship $name t=%.1f %s: ".format(s.time, id.take(8)) + org.starficz.combataitweaks.plan.Branch.entries
                .filter { search.bracket(id, it) != null }.joinToString("  ") { b -> "${b.code} %.0f".format(search.lossOf(id, b) ?: Float.NaN) } +
                "  favoured ${search.bestOf(id)?.code ?: "?"}")
            // who hit it in each branch's last sim (raw damage landed, all deliveries), largest first
            val hulls = s.ships.associate { it.id to it.hullClass.name.take(5).lowercase() }
            for ((b, by) in lastRaw) println("    ${b.code} raw by source: " + by.entries.sortedByDescending { it.value }.take(5)
                .joinToString(", ") { "${hulls[it.key] ?: "?"} ${it.key.take(8)} %.0f".format(it.value) })
        } }
        uMarked += s.cat.count { search.unsaveable(it) }
        val nv = search.verify(s, n + 1)
        verifySims += nv; simsVerify += nv
        uChecked += search.finalChecked; uCleared += search.finalCleared
        tieAcc[0] += search.tieBestShips; tieAcc[1] += search.tieSwitch; tieAcc[2] += search.tieSwitchKept
        tieAcc[3] += search.tieRule; tieAcc[4] += search.tieRuleKept
        for ((k, v) in search.safeStats) safeAcc.merge(k, v, Int::plus)
        for ((k, v) in search.divertStats) divertAcc.merge(k, v, Int::plus)
        divertSlip += search.divertSlipSum
        wallNs += System.nanoTime() - started
        val defs = s.fullInputs().defenses
        for (id in s.cat) {
            val opts = org.starficz.combataitweaks.plan.Branch.entries.filter { search.bracket(id, it) != null }
            branchCount.merge(opts.size, 1, Int::plus)
            val fav = favouredNow[id] ?: continue
            if (fav == org.starficz.combataitweaks.plan.Branch.HOLD) continue
            favoured.merge(fav.name, 1, Int::plus)
            val ok = search.chosenOf(id) == fav
            if (ok) confirmed.merge(fav.name, 1, Int::plus)
            val d = defs[id] ?: continue
            fun pub(b: org.starficz.combataitweaks.plan.Branch) = search.bracket(id, b)?.published()?.let {
                if (it >= org.starficz.combataitweaks.sim.model.NEVER) "never" else "%.2f".format(it) } ?: "-"
            switchRows += "  t=%.1f %s %s flux %.2f hard %.2f -> %s %s: ".format(s.time, id.take(8),
                s.ships.firstOrNull { it.id == id }?.hullClass ?: "?", d.flux / d.maxFlux, d.hardFlux / d.maxFlux, fav.code,
                if (ok) "CONFIRMED" else "rejected") + opts.joinToString("  ") { b ->
                "${b.code} %.0f (retreat %s)".format(search.lossOf(id, b) ?: Float.NaN, pub(b)) }
        }
        val r = search.planSim(s).results
        study?.add(name, s, folder, search)
        decisions?.let { out ->
            val pub = search.published()
            for (id in s.cat) {
                val o = r[id]?.outcome
                val last = (o?.steps ?: 0) - 1
                out.println("%s %s t=%.1f %s %s %s ret=%s u=%b tgt=%s hull=%.3f armor=%.3f flux=%.3f".format(name,
                    File(folder).name, s.time, id, search.chosenOf(id).code, search.ruleOf(id).code,
                    pub[id]?.let { if (it >= org.starficz.combataitweaks.sim.model.NEVER) "never" else "%.3f".format(it) } ?: "-",
                    search.unsaveable(id), search.targetOf(id) ?: "-",
                    if (last >= 0) o!!.hullLost[last] else Float.NaN, if (last >= 0) o!!.armorLost[last] else Float.NaN,
                    if (last >= 0) o!!.flux[last] else Float.NaN))
            }
            out.flush()
        }
        for (id in s.cat) {
            val worth = defsAt[id]?.worth ?: continue
            val o = r[id]?.outcome ?: continue
            val d = r[id]?.defense ?: continue
            if (o.hullLost[o.steps - 1] >= d.hull - 1f) continue
            for (b in org.starficz.combataitweaks.plan.Branch.entries) {
                if (netAfterSearch[id + b.code]?.let { it < -2f * worth } == true) {
                    deathRows[0]++; if (b == chosenAfterSearch[id]) deathRows[1]++
                    if (b == chosenAfterSearch[id] && deathDbg != null) {
                        val t = pubAfterSearch[id] ?: NEVER
                        fun ft(x: Float) = if (x >= NEVER) "inf" else "%.2f".format(x)
                        println("deathrow %s %s t=%.2f %s %s pub %s net %.0f worth %.0f; plan sim net %.0f".format(name, folder, s.time, id.take(8), b.code, ft(t),
                            netAfterSearch[id + b.code], worth, org.starficz.combataitweaks.plan.Judge.net(id, r)))
                        for (st in deathDbg) {
                            if (st.branch[id] != b) continue
                            val tt = st.tries[id] ?: NEVER
                            val atPub = tt == t || (t < Tuning.retreatNow && tt < Tuning.retreatNow)
                            val offTry = s.cat.count { o -> o != id && (st.tries[o] ?: NEVER) != (pubAfterSearch[o] ?: NEVER) }
                            val offBr = st.branch.count { (o, ob) -> o != id && ob != st.chosen[o] }
                            val nt = org.starficz.combataitweaks.plan.Judge.net(id, st.results)
                            println("    sim %2d try %s%s net %.0f lost %.0f trouble %.2f | others off published try %d, off chosen branch %d (clean %s) %s".format(st.sim, ft(tt),
                                if (atPub) "*" else " ", nt, org.starficz.combataitweaks.plan.Judge.lostAtEnd(id, st.results), st.troubles[id] ?: -1f,
                                offTry, offBr, search.isClean(id, st.branch.filter { (o, ob) -> ob != st.chosen[o] }.keys), st.deviators.joinToString(",") { it.take(4) }))
                        }
                    }
                }
                if (search.netOf(id, b)?.let { it < -2f * worth } == true) {
                    deathRows[2]++; if (b == search.chosenOf(id)) deathRows[3]++
                }
            }
        }
        for (id in s.cat) {
            val tail = org.starficz.combataitweaks.plan.Judge.overloadTail(id, r)
            if (tail > 0f) { ovlAcc[0]++; ovlAcc[1] += tail; ovlAcc[2] += org.starficz.combataitweaks.plan.Judge.overloadCost(id, r) }
        }
        reality?.let { real ->
            for (id in s.cat) {
                if (search.chosenOf(id).bleed() <= 0f) continue
                val o = r[id]?.outcome ?: continue
                val r0 = real.at(id, s.time) ?: continue
                val k = (10f / DT).roundToInt() - 1
                if (k >= o.steps) continue
                val (h1, a1) = real.lost(id, s.time, s.time + 10f)
                val f = o.armorHpLost[k] + o.hullLost[k]
                dropAcc[0]++; dropAcc[1] += f; dropAcc[2] += h1 + a1; dropAcc[3] += abs(f - h1 - a1)
                real.at(id, s.time + 5f)?.let { r5 ->
                    val i5 = (5f / DT).roundToInt() - 1
                    dropAcc[4] += abs(o.flux[i5] / maxOf(1f, r[id]!!.maxFlux) - r5.flux / maxOf(1f, r5.maxFlux)); dropAcc[7]++
                }
                if (!r0.ovl) {
                    if (o.overloadStart in 0f..10f) dropAcc[5]++
                    if (real.ships[id]!!.any { it.ovl && it.t > s.time && it.t <= s.time + 10f }) dropAcc[6]++
                }
            }
        }
        val again = (1..resims).map { k ->
            params.rollSalt = k
            try { search.planSim(s).results } finally { params.rollSalt = 0 }
        }
        reality?.let { dealtAudit.add(name, s, r, it, search, folder, again) }
        facingAudit.add(name, s, r) { id -> search.targetOf(id) }
        return r.mapValues { (_, x) ->
            ShipForecast(x.owner, x.timeline.x, x.timeline.y, x.outcome?.flux, x.maxFlux, x.outcome?.hullLost,
                x.outcome?.armorLost, x.outcome?.overloadStart ?: -1f, x.raw, x.fired, x.landed, x.timeline.facing, x.sysStarts,
                x.outcome)
        }
    }

    fun report() {
        dealtAudit.print(name)
        val sn = maxOf(1, snaps).toDouble()
        System.err.println(("cluster search $name: sims per snapshot %.2f (search %.2f, verify %.2f); " +
            "branches done when the search ended %d of %d (%.1f%%); death-sized rows (net < -2 x worth, plan sim alive) after the search %d (flown branch %d), " +
            "after verification %d (flown %d)").format((simsSearch + simsVerify) / sn, simsSearch / sn, simsVerify / sn, pairsDone, pairsAll,
            100.0 * pairsDone / maxOf(1, pairsAll), deathRows[0], deathRows[1], deathRows[2], deathRows[3]))
        System.err.println("  other-branch search tries per (ship, branch) a snapshot by cluster size: " + listOf("1", "2-3", "4-6", "7+").indices.joinToString("  ") { k ->
            "%s: n %d tries %.2f clean %.2f".format(listOf("1", "2-3", "4-6", "7+")[k], altPairs[k], altTries[k].toDouble() / maxOf(1, altPairs[k]),
                altClean[k].toDouble() / maxOf(1, altPairs[k])) })
        System.err.println("  CAT ship-snapshots by cluster size (1 / 2-3 / 4-6 / 7+) and clusters a snapshot: " +
            listOf("ally radius", "fight 0 s", "fight 3 s", "fight 6 s", "this search's").indices.joinToString("; ") { k ->
                listOf("ally radius", "fight 0 s", "fight 3 s", "fight 6 s", "this search's")[k] + " " + sizeHist[k].joinToString("/") +
                    " %.2f".format(clustersPerSnap[k] / sn) })
        System.err.println(("flux tie-break $name: favoured branch moved on %d ship-snapshots; branch-switch verdicts decided %d " +
            "(kept %d); rule-move verdicts decided %d (kept %d)").format(tieAcc[0], tieAcc[1], tieAcc[2], tieAcc[3], tieAcc[4]))
        System.err.println("safe retarget $name: " + safeAcc.entries.joinToString(" ") { "${it.key} ${it.value}" })
        System.err.println("overkill diversion $name: " + divertAcc.entries.joinToString(" ") { "${it.key} ${it.value}" } +
            "; kept ones' doomed enemy dies %+.2f s later on average".format(divertSlip / maxOf(1, divertAcc["slipN"] ?: 0)))
        System.err.println("final unsaveable check $name: ship-snapshots unsaveable after the search $uMarked, re-checked $uChecked, cleared $uCleared")
        val dn = maxOf(1.0, dropAcc[0])
        System.err.println("bleed branches $name: %.0f ship-snapshots flying b / B; armor + hull lost by +10 s sim %.0f real %.0f abs %.0f; flux abs err +5 s %.3f; overloads within 10 s sim %.0f real %.0f"
            .format(dropAcc[0], dropAcc[1] / dn, dropAcc[2] / dn, dropAcc[3] / dn, dropAcc[4] / maxOf(1.0, dropAcc[7]), dropAcc[5], dropAcc[6]))
        System.err.println("overload tail $name: %.0f plan-sim CAT ship-snapshots overload past the horizon, mean tail %.1f s, mean cost %.0f"
            .format(ovlAcc[0], ovlAcc[1] / maxOf(1.0, ovlAcc[0]), ovlAcc[2] / maxOf(1.0, ovlAcc[0])))
        System.err.println("stability $name: $snaps snapshots, $unsettled not settled within $maxSims sims; sims to settle " +
            simsHist.entries.joinToString(" ") { "${it.key}:${it.value}" } + "; published retreat time changed > 0.5 s " +
            "$flips times over $shipSnaps ship-snapshots; plan: retreat now ${retreatNow}, within 2 s ${retreatSoon}")
        System.err.println("branches $name: ship-snapshots by branch count $branchCount; favoured switches $favoured, " +
            "confirmed by verification $confirmed; verification sims $verifySims; search + verify wall %.1f ms per snapshot (REPLAY_WORKERS=%s)"
                .format(wallNs / 1e6 / maxOf(1, snaps), System.getenv("REPLAY_WORKERS") ?: "1"))
        for (row in switchRows) System.err.println(row)
        for ((b, acc) in branchOvl) System.err.println("branch sims $name $b: %d ship-sims, overload predicted within 10 s %d (%.1f%%), real %d (%.1f%%), both %d"
            .format(acc[0], acc[1], 100.0 * acc[1] / maxOf(1, acc[0]), acc[2], 100.0 * acc[2] / maxOf(1, acc[0]), acc[3]))
        if (hit + miss + falseAlarm + quiet > 0) {
            val l = leads.sorted()
            System.err.println("trouble $name (first sim, advancing): real overloads within 10 s flagged $hit, missed $miss; " +
                "flagged without one $falseAlarm, quiet $quiet; median flag lead before the real overload " +
                (if (l.isEmpty()) "-" else "%.1f s".format(l[l.size / 2])))
        }
    }
}

/**
 * Cluster estimators compared, no sims (docs/v3-design.md §14 "Fight clusters"): per snapshot each estimator's
 * clusters of CAT ships, as the share of CAT ship-snapshots by cluster size (1 / 2-3 / 4-6 / 7+) and clusters a
 * snapshot: the ally radius ([Tuning.clusterRange]); fight clusters by any weapon's reach or the guns', at 0 / 1.5 / 3 s
 * of closing (cold: no previous plan's targets, the vanilla maneuver targets only).
 */
class ClusterSizes : Model {
    override val name = "clusters"
    private val labels = ArrayList<String>()
    private val hist = HashMap<String, IntArray>()
    private val per = HashMap<String, Double>()
    private var snaps = 0
    override fun run(s: Snapshot): Map<String, ShipForecast> {
        if (s.cat.isEmpty()) return emptyMap()
        snaps++
        val search = org.starficz.combataitweaks.plan.Search()
        val byId = s.ships.associateBy { it.id }
        val est = LinkedHashMap<String, Map<String, Int>>()
        est["ally"] = search.clusters(s, byId)
        for (guns in listOf(false, true)) for (t in listOf(0f, 1.5f, 3f))
            est["%s %.1fs".format(if (guns) "guns" else "any", t)] = search.fightClusters(s, byId, t, emptyMap(), guns)
        // the coupling graph: the ships a deviation reaches (coupled + itself) as the "size", and the
        // deviations one sim can hold (a greedy independent set in id order) as "clusters a snapshot"
        for (guns in listOf(false, true)) for (t in listOf(0f, 1.5f, 3f)) {
            val nb = search.couplings(search.fightSets(s, byId, t, emptyMap(), guns))
            val k = "%s %.1fs coupled".format(if (guns) "guns" else "any", t)
            if (k !in labels) labels += k
            val h = hist.getOrPut(k) { IntArray(4) }
            for ((_, o) in nb) { val n = o.size + 1; h[if (n <= 1) 0 else if (n <= 3) 1 else if (n <= 6) 2 else 3]++ }
            val pick = ArrayList<String>()
            for (id in nb.keys.sorted()) if (pick.none { it in nb[id]!! }) pick += id
            per[k] = (per[k] ?: 0.0) + pick.size
        }
        for ((k, c) in est) {
            if (k !in labels) labels += k
            val size = c.values.groupingBy { it }.eachCount()
            val h = hist.getOrPut(k) { IntArray(4) }
            for (id in c.keys) { val n = size[c[id]] ?: 1; h[if (n <= 1) 0 else if (n <= 3) 1 else if (n <= 6) 2 else 3]++ }
            per[k] = (per[k] ?: 0.0) + size.size
        }
        return emptyMap()
    }
    fun report() {
        for (k in labels) { val h = hist[k]!!; val n = maxOf(1, h.sum()).toDouble()
            System.err.println("clusters %-9s CAT ship-snapshots %d: size 1 %.1f%%, 2-3 %.1f%%, 4-6 %.1f%%, 7+ %.1f%%; clusters a snapshot %.2f"
                .format(k, h.sum(), 100 * h[0] / n, 100 * h[1] / n, 100 * h[2] / n, 100 * h[3] / n, per[k]!! / maxOf(1, snaps))) }
    }
}

/**
 * The sim-budget study (the user, 2026-11-19: "let's just assume we can get a lot of speed up. how much better if we do
 * more sims?"): the same snapshot's search at several sim budgets (models run in order, the [reference] last), each
 * lower budget's published plan per CAT ship against the reference's: the flown branch, the target rule, the
 * published retreat time (agreeing within the bracket's resolution, max([Tuning.retreatResolution], 25 % of the
 * earlier), or both never) and the unsaveable mark; and the regret, the reference search's own net value
 * ([org.starficz.combataitweaks.plan.Search.netAt]) of its choice less that of the lower budget's (branch at its
 * retreat time; a try the reference didn't sim: the reference's value of that branch at its own published time,
 * counted as approximate; a target rule can't be valued from the records, so rules count in agreement only).
 */
class BudgetStudy(private val reference: String) {
    private class Pick(val branch: org.starficz.combataitweaks.plan.Branch, val rule: org.starficz.combataitweaks.plan.TargetRule,
                       val retreat: Float, val unsaveable: Boolean)
    private class Acc {
        var n = 0; var branch = 0; var rule = 0; var retreat = 0; var unsave = 0; var approx = 0; var unknown = 0
        val regrets = ArrayList<Float>()
    }
    private var key = ""
    /** REPLAY_BUDGETDUMP=<file>: one line per lower-budget CAT ship-snapshot (model, agreements, regret) for pooling. */
    private val dump = System.getenv("REPLAY_BUDGETDUMP")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true)) }
    private val lows = LinkedHashMap<String, Map<String, Pick>>()
    private val acc = LinkedHashMap<String, Acc>()

    fun add(name: String, s: Snapshot, folder: String, search: org.starficz.combataitweaks.plan.Search) {
        val k = folder + "@" + s.time
        if (k != key) { key = k; lows.clear() }
        val pub = search.published()
        val picks = s.cat.associateWith { id ->
            Pick(search.chosenOf(id), search.ruleOf(id), pub[id] ?: NEVER, search.unsaveable(id)) }
        if (name != reference) { lows[name] = picks; return }
        for ((m, low) in lows) {
            val a = acc.getOrPut(m) { Acc() }
            for (id in s.cat) {
                val rf = picks[id] ?: continue; val lw = low[id] ?: continue
                a.n++
                if (rf.branch == lw.branch) a.branch++
                if (rf.rule == lw.rule) a.rule++
                if (rf.unsaveable == lw.unsaveable) a.unsave++
                val same = if (rf.retreat >= NEVER || lw.retreat >= NEVER) rf.retreat >= NEVER && lw.retreat >= NEVER
                    else abs(rf.retreat - lw.retreat) <= maxOf(Tuning.retreatResolution,
                        Tuning.retreatResolutionShare * minOf(rf.retreat, lw.retreat))
                if (same) a.retreat++
                var regret: Float? = 0f
                var approx = false
                if (!(rf.branch == lw.branch && same)) {
                    val vr = search.netAt(id, rf.branch, rf.retreat) ?: search.netOf(id, rf.branch)
                    var vl = search.netAt(id, lw.branch, lw.retreat)
                    if (vl == null) { vl = search.netOf(id, lw.branch); approx = vl != null }
                    regret = if (vr == null || vl == null || !vr.isFinite() || !vl.isFinite()) null else vr - vl
                }
                if (approx) a.approx++
                if (regret == null) a.unknown++ else a.regrets += regret
                dump?.println("%s %s %.2f %s %d %d %d %d %s %d".format(m, folder, s.time, id, if (rf.branch == lw.branch) 1 else 0,
                    if (rf.rule == lw.rule) 1 else 0, if (same) 1 else 0, if (rf.unsaveable == lw.unsaveable) 1 else 0,
                    regret?.let { "%.0f".format(it) } ?: "nan", if (approx) 1 else 0))
            }
        }
    }

    fun print() {
        dump?.close()
        for ((m, a) in acc) {
            val n = maxOf(1, a.n).toDouble()
            val r = a.regrets.sorted()
            fun q(p: Double) = if (r.isEmpty()) Float.NaN else r[minOf(r.size - 1, (p * r.size).toInt())]
            System.err.println(("budget study %s vs %s: %d CAT ship-snapshots; agree branch %.1f%% rule %.1f%% retreat %.1f%% unsaveable %.1f%%; " +
                "regret (reference's net) mean %.0f, p90 %.0f, p99 %.0f, max %.0f, > 0 %.1f%%, > 500 %.1f%%, < 0 %.1f%% (n %d, approximate %d, unknown %d)")
                .format(m, reference, a.n, 100 * a.branch / n, 100 * a.rule / n, 100 * a.retreat / n, 100 * a.unsave / n,
                    r.map { it.toDouble() }.average(), q(0.9), q(0.99), r.lastOrNull() ?: Float.NaN,
                    100.0 * r.count { it > 0f } / maxOf(1, r.size), 100.0 * r.count { it > 500f } / maxOf(1, r.size),
                    100.0 * r.count { it < 0f } / maxOf(1, r.size), r.size, a.approx, a.unknown))
        }
    }
}

/**
 * Writes the per-shot fire audit (docs/vanilla-ai/fire-gap-report.md) as CSVs into [dir]: ships, weapons, shots
 * (fired in the 1-10 s window, by shooter, weapon, target and 100-unit distance bin, with their fates) and per-second
 * fire and landing per shooter.
 */
class AuditWriter(dir: File) {
    private val made = dir.mkdirs()
    private val ships = File(dir, "ships.csv").printWriter()
    private val weapons = File(dir, "weapons.csv").printWriter()
    private val shots = File(dir, "shots.csv").printWriter()
    private val persec = File(dir, "persec.csv").printWriter()

    init {
        ships.println("folder,snap,id,owner,cat,hull,collR,hitR,maxRange,fighter")
        weapons.println("folder,snap,shooter,k,mode,kind,wclass,size,hardpoint,damage,range,speed,spread,pd,strike,missile,mirv,dem,ammo,maxAmmo,fluxCost,perSec,burst,cooldown,turnRate,arc")
        shots.println("folder,snap,shooter,k,target,dbin,n,fired,onTarget,expected,landed,landedShield,leadMiss,pdLost,expired,unresolved")
        persec.println("folder,snap,id,sec,fired,landed,untracked,fG,fR,fP,fD,flux,down,tgt,lM,lG,lEarly,lOn")
    }

    private fun f(v: Float) = if (v == 0f) "0" else "%.1f".format(v)

    fun write(folder: String, s: Snapshot, audit: FireAudit, results: Map<String, VanillaSim.Result>) {
        val snap = "%.2f".format(s.time)
        val inputs = s.fullInputs()
        for (sh in s.ships) {
            val d = inputs.defenses[sh.id]
            ships.println("$folder,$snap,${sh.id},${sh.owner},${if (sh.id in s.cat) 1 else 0},${sh.hullClass},${f(sh.collisionRadius)}," +
                "${f(d?.hitRadius ?: 0f)},${f(inputs.shooterById[sh.id]?.maxRange ?: 0f)},${if (sh.isFighter) 1 else 0}")
        }
        val windowFrom = (1f / DT).roundToInt(); val windowTo = (10f / DT).roundToInt() - 1
        // weapons
        for (sh in inputs.shooters) {
            val infos = s.vanilla[sh.shipId]?.weapons ?: emptyList()
            for ((k, w) in sh.weapons.withIndex()) {
                val info = infos.filter { abs(it.slotAngle - w.slotAngle) < 0.5f && abs(it.arc - w.arc) < 0.5f && abs(it.slotForward - w.mountX) < 1f }
                    .minByOrNull { abs(it.range - w.range) }
                val missile = when { w.missile == null -> "-"; w.mode == FireMode.GUIDED_MISSILE -> "G"; else -> "U" }
                weapons.println("$folder,$snap,${sh.shipId},$k,${w.mode},${w.kind},${w.weaponClass},${info?.size ?: "?"},${info?.isHardpoint ?: "?"}," +
                    "${f(w.damage)},${f(w.range)},${f(w.speed)},${f(w.spread)},${if (w.pd) 1 else 0},${if (w.strike) 1 else 0},$missile," +
                    "${w.missile?.mirv?.numShots ?: 0},${if (w.missile?.dem != null) 1 else 0},${w.ammo},${w.maxAmmo},${f(w.fluxCost)}," +
                    "${f(FireDiscipline.perSecond(w))},${w.burstSize},${f(w.cooldown)},${f(w.turnRate)},${f(w.arc)}")
            }
        }
        // shots fired in the window, aggregated
        class Agg { var n = 0; var fired = 0f; var on = 0f; var exp = 0f; var landed = 0f; var shield = 0f; var lead = 0f
            var pd = 0f; var expired = 0f; var unres = 0f }
        val agg = LinkedHashMap<String, Agg>()
        val kOf = HashMap<SimWeapon, Int>()
        for (sh in inputs.shooters) for ((k, w) in sh.weapons.withIndex()) kOf[w] = k
        // per shooter per second: fired by category (guided, unguided missile, projectile, PD projectile)
        val steps = s.params.steps
        val secs = (steps * DT).roundToInt()
        val cat = HashMap<String, Array<FloatArray>>()
        for (sh in audit.shots) {
            val sec = (sh.step * DT).toInt().coerceIn(0, secs - 1)
            val w = sh.weapon
            val c = when { w.mode == FireMode.GUIDED_MISSILE -> 0; w.missile != null -> 1; w.pd -> 3; else -> 2 }
            cat.getOrPut(sh.shooter) { Array(4) { FloatArray(secs) } }[c][sec] += sh.damage
            if (sh.step < windowFrom || sh.step > windowTo) continue
            val key = "${sh.shooter},${kOf[w] ?: -1},${sh.target},${(sh.dist / 100f).toInt()}"
            val a = agg.getOrPut(key) { Agg() }
            a.n++; a.fired += sh.damage
            if (sh.onTarget) { a.on += sh.damage; a.exp += if (w.mode == FireMode.GUIDED_MISSILE) sh.damage else sh.damage * sh.chance }
            a.landed += sh.landed; a.shield += sh.landedShield; a.lead += sh.leadMiss
            when (sh.fate) {
                FireAudit.Fate.PD -> a.pd += sh.lost
                FireAudit.Fate.EXPIRED -> a.expired += sh.lost
                FireAudit.Fate.NONE -> if (sh.onTarget) a.unres += sh.damage
                else -> {}
            }
        }
        for ((key, a) in agg) shots.println("$folder,$snap,$key,${a.n},${f(a.fired)},${f(a.on)},${f(a.exp)},${f(a.landed)},${f(a.shield)}," +
            "${f(a.lead)},${f(a.pd)},${f(a.expired)},${f(a.unres)}")
        // per second, per ship
        val perStep = (1f / DT).roundToInt()
        for ((id, r) in results) {
            val fl = audit.flux[id]; val dn = audit.down[id]; val un = audit.untracked[id]; val c = cat[id]
            val lm = audit.landedMissile[id]; val lg = audit.landedGun[id]; val le = audit.landedEarly[id]; val lo = audit.landedOn[id]
            if (r.fired == null && r.landed == null && fl == null) continue
            for (sec in 0 until secs) {
                var fired = 0f; var landed = 0f; var untr = 0f; var flux = 0f; var down = 0; var lM = 0f; var lG = 0f; var lE = 0f; var lO = 0f
                for (j in sec * perStep until minOf(steps, (sec + 1) * perStep)) {
                    fired += r.fired?.get(j) ?: 0f; landed += r.landed?.get(j) ?: 0f; untr += un?.get(j) ?: 0f
                    flux += fl?.get(j) ?: 0f; if (dn?.get(j) == true) down++
                    lM += lm?.get(j) ?: 0f; lG += lg?.get(j) ?: 0f; lE += le?.get(j) ?: 0f; lO += lo?.get(j) ?: 0f
                }
                val tgt = r.targets?.getOrNull(sec * perStep) ?: ""
                persec.println("$folder,$snap,$id,$sec,${f(fired)},${f(landed)},${f(untr)},${f(c?.get(0)?.get(sec) ?: 0f)}," +
                    "${f(c?.get(1)?.get(sec) ?: 0f)},${f(c?.get(2)?.get(sec) ?: 0f)},${f(c?.get(3)?.get(sec) ?: 0f)}," +
                    "${"%.3f".format(flux / perStep)},${"%.2f".format(down.toFloat() / perStep)},$tgt,${f(lM)},${f(lG)},${f(lE)},${f(lO)}")
            }
        }
    }

    fun close() { ships.close(); weapons.close(); shots.close(); persec.close() }
}

/** Reference: every ship keeps its velocity (no decisions at all). */
object Coast : Model {
    override val name = "coast"
    override fun run(s: Snapshot): Map<String, ShipForecast> = s.ships.filter { !it.isFighter && !it.isModule }.associate { sh ->
        val n = s.params.steps
        val x = FloatArray(n) { sh.x + sh.vx * (it + 1) * DT }
        val y = FloatArray(n) { sh.y + sh.vy * (it + 1) * DT }
        sh.id to ShipForecast(sh.owner, x, y)
    }
}

/** What happened: ship records and damage taken, from a trace folder's part files. */
class Reality(folder: File) {
    class Rec(val t: Float, val x: Float, val y: Float, val facing: Float, val flux: Float, val maxFlux: Float, val ovl: Boolean,
              val vent: Boolean, val owner: Int, val st: String?, val fighter: Boolean, val sys: Boolean = false,
              /** Hull points (the dealt audit's deaths). */
              val hp: Float = 0f,
              /** Shield on (ShieldAPI.isOn). */
              val sh: Boolean = false,
              /** Phased (ShipAPI.isPhased; traces since vv-capture, false before). */
              val ph: Boolean = false,
              /** Vanilla's attack module: state letter (S / F / W) + the plan's group index ("F2"); null: not recorded. */
              val ap: String? = null,
              /** Its recorded velocity (NaN: not in the trace). */
              val vx: Float = Float.NaN, val vy: Float = Float.NaN)

    val ships = HashMap<String, ArrayList<Rec>>()
    /** Per shooter: (time, projectile damage fired over the second before) per fire record. */
    val fireRec = HashMap<String, ArrayList<FloatArray>>()
    /** Per shooter: (time, raw landed on ships) per non-beam hit record (DEM payload beams aside too). */
    val landRec = HashMap<String, ArrayList<FloatArray>>()
    /** Per target: (time, raw) per hit record. */
    val hitRaw = HashMap<String, ArrayList<FloatArray>>()
    /** Per target: (time, hull lost, armor lost) per damage record, in time order. */
    val dmg = HashMap<String, ArrayList<FloatArray>>()
    /** Per target: every hit record, all deliveries (beams too): the dealt audit's raw shares. */
    class HitRec(val t: Float, val src: String?, val raw: Float, val del: String? = null, val shield: Boolean = false)
    val hitAll = HashMap<String, ArrayList<HitRec>>()
    /** In-game plan records: snapshot time -> ship id -> (px, py). */
    val plans = HashMap<Int, Map<String, Pair<FloatArray, FloatArray>>>()

    init {
        val parts = folder.listFiles { f -> f.name.startsWith("part_") && f.name.endsWith(".data") }!!.sortedBy { it.name }
        for (p in parts) p.forEachLine { line ->
            when {
                line.startsWith("{\"k\":\"ship\"") -> runCatching {
                    val o = JsonR(line).parseObj()
                    ships.getOrPut(o.s("id")) { ArrayList() } += Rec(o.f("t"), o.f("x"), o.f("y"), o.fOr("f", 0f), o.fOr("flux", 0f),
                        o.fOr("maxFlux", 1f), o.has("ovl") && o.b("ovl"), o.has("vent") && o.b("vent"), o.i("own"),
                        if (o.has("st")) o.sOrNull("st") else null, o.has("ftr") && o.map["ftr"] == true, o.has("sys") && o.map["sys"] == true,
                        o.fOr("hp", 0f), o.has("sh") && o.map["sh"] == true, o.map["ph"] == true, o.map["ap"] as? String,
                        o.fOr("vx", Float.NaN), o.fOr("vy", Float.NaN))
                }
                line.startsWith("{\"k\":\"dmg\"") -> runCatching {
                    val o = JsonR(line).parseObj()
                    dmg.getOrPut(o.s("tgt")) { ArrayList() } += floatArrayOf(o.f("t"), o.fOr("hl", 0f), o.fOr("ar", 0f), o.fOr("sh", 0f))
                }
                line.startsWith("{\"k\":\"hit\"") -> runCatching {
                    val o = JsonR(line).parseObj()
                    hitAll.getOrPut(o.s("tgt")) { ArrayList() } += HitRec(o.f("t"), o.sOrNull("src"), o.fOr("raw", 0f), o.sOrNull("del"), line.contains("\"shield\":true"))
                    // beams aside, DEM payload beams ("D") too: the sim's raw leaves every beam out, its DEM payloads
                    // included (2026-11-23: 90 % of the raw on a Pegasus under Hydra and Dragonfire fire was "D")
                    val del = o.sOrNull("del")
                    if (del != "B" && del != "D") {
                        hitRaw.getOrPut(o.s("tgt")) { ArrayList() } += floatArrayOf(o.f("t"), o.fOr("raw", 0f))
                        o.sOrNull("src")?.let { s -> landRec.getOrPut(s) { ArrayList() } += floatArrayOf(o.f("t"), o.fOr("raw", 0f)) }
                    }
                }
                line.startsWith("{\"k\":\"fire\"") -> runCatching {
                    val o = JsonR(line).parseObj()
                    fireRec.getOrPut(o.s("id")) { ArrayList() } += floatArrayOf(o.f("t"), o.fOr("proj", 0f))
                }
                line.startsWith("{\"k\":\"plan\"") -> runCatching {
                    val o = JsonR(line).parseObj()
                    val m = HashMap<String, Pair<FloatArray, FloatArray>>()
                    for (sh in o.objs("ships")) if (sh.has("px")) m[sh.s("id")] = sh.floats("px") to sh.floats("py")
                    plans[(o.f("snap") * 100f).roundToInt()] = m
                }
            }
        }
    }

    /** The record nearest [t] within 0.3 s. */
    fun at(id: String, t: Float): Rec? {
        val l = ships[id] ?: return null
        var lo = 0; var hi = l.size - 1
        while (lo < hi) { val mid = (lo + hi) / 2; if (l[mid].t < t) lo = mid + 1 else hi = mid }
        val cands = listOfNotNull(l.getOrNull(lo), l.getOrNull(lo - 1))
        return cands.minByOrNull { abs(it.t - t) }?.takeIf { abs(it.t - t) <= 0.3f }
    }

    /** [id]'s real path from [t0], per sim step (linear between records; held after the last), or null. */
    fun path(id: String, t0: Float, steps: Int): Timeline? {
        val l = ships[id] ?: return null
        if (l.isEmpty() || l.last().t < t0) return null
        val tl = Timeline(steps)
        var k = 0
        for (i in 0 until steps) {
            val t = t0 + (i + 1) * DT
            while (k + 1 < l.size && l[k + 1].t < t) k++
            val a = l[k]; val b = l.getOrElse(k + 1) { a }
            val h = b.t - a.t
            val f = if (h > 0f) ((t - a.t) / h).coerceIn(0f, 1f) else 0f
            if (h > 0f && !a.vx.isNaN() && !b.vx.isNaN() && !a.ph && !b.ph) {
                // cubic Hermite through both records with their recorded velocities as tangents: the differenced
                // velocity the sim reads (FireControl.velocityX, the oracle bodies) follows the trace's own, not a
                // chord that jumps at every record (2026-11-24: a target's velocity jumped 75 su/s in a step and the
                // attack module's lead point with it); phased records keep the chord (their velocity is in ship time)
                val f2 = f * f; val f3 = f2 * f
                val h00 = 2f * f3 - 3f * f2 + 1f; val h10 = f3 - 2f * f2 + f; val h01 = -2f * f3 + 3f * f2; val h11 = f3 - f2
                tl.x[i] = h00 * a.x + h10 * h * a.vx + h01 * b.x + h11 * h * b.vx
                tl.y[i] = h00 * a.y + h10 * h * a.vy + h01 * b.y + h11 * h * b.vy
            } else {
                tl.x[i] = a.x + (b.x - a.x) * f; tl.y[i] = a.y + (b.y - a.y) * f
            }
            tl.facing[i] = a.facing
        }
        return tl
    }

    /**
     * [id]'s real shield per sim step from [t0] (the last record at or before each step; records 0.25 s apart), for
     * the shield oracle (REPLAY_REALSHIELD); null without records covering the window.
     */
    fun shieldPath(id: String, t0: Float, steps: Int): BooleanArray? {
        val l = ships[id] ?: return null
        if (l.isEmpty() || l.last().t < t0 + steps * DT || l.first().t > t0) return null
        val out = BooleanArray(steps)
        var k = 0
        for (i in 0 until steps) {
            val t = t0 + i * DT
            while (k + 1 < l.size && l[k + 1].t <= t) k++
            out[i] = l[k].sh
        }
        return out
    }

    /** Hull and armor [id] lost in (t0, t1]. */
    fun lost(id: String, t0: Float, t1: Float): Pair<Float, Float> {
        var h = 0f; var a = 0f
        // older traces record damage to the dead ship (its death explosion, the wreck): only up to its last record
        val end = min(t1, (ships[id]?.lastOrNull()?.t ?: Float.MAX_VALUE) + 0.05f)
        for (d in dmg[id] ?: return 0f to 0f) if (d[0] > t0 && d[0] <= end) { h += d[1]; a += d[2] }
        return h to a
    }
}

/** Ships beyond this on both axes sit in a map corner: the tuning harness's parked tugs (PARK 9,000). */
const val PARKED = 8500f

/**
 * One table cell's sums. Every stat keeps both the means (sim vs real: is the sim off one way) and the mean absolute
 * error per ship-snapshot (|sim - real|: how wrong one forecast is; the user, 2026-11-18: "we really should be doing
 * average error for everything" — errors either way cancel in the means).
 */
class Acc {
    var n = 0; var pos = 0.0
    var nearN = 0; var nearBias = 0.0; var nearAbs = 0.0
    var fluxN = 0; var fluxBias = 0.0; var fluxAbs = 0.0
    var hullN = 0; var hullF = 0.0; var hullR = 0.0; var hullAbs = 0.0
    var armorN = 0; var armorF = 0.0; var armorR = 0.0; var armorAbs = 0.0
    /** New overloads (ships not overloaded at the snapshot): sim, real, and disagreements (one says yes, the other no). */
    var ovlN = 0; var ovlF = 0; var ovlR = 0; var ovlMiss = 0
    var rawN = 0; var rawF = 0.0; var rawR = 0.0; var rawAbs = 0.0
    var fireN = 0; var firedF = 0.0; var firedR = 0.0; var firedAbs = 0.0; var landF = 0.0; var landR = 0.0; var landAbs = 0.0
}

fun loadSnapshots(folder: File): List<Snapshot> {
    val files = folder.listFiles { f -> f.name.startsWith("snap_") && f.name.endsWith(".data") } ?: return emptyList()
    val groups = files.groupBy { it.name.split('_')[1] }
    return groups.toSortedMap().mapNotNull { (_, fs) ->
        var text = fs.sortedBy { it.name.substringAfterLast('_').substringBefore('.').toInt() }.joinToString("") { it.readText() }
        // REPLAY_NORETREAT=1: no ship may retreat (canRetreat false), as in battles with aiRetreatAllowed off (the
        // tuning harness's TuneBattle), which captures before 2026-11-23 recorded as canRetreat true
        if (System.getenv("REPLAY_NORETREAT") == "1") text = text.replace("\"canRetreat\":true", "\"canRetreat\":false")
        runCatching { Snapshot.decode(text) }.onFailure { System.err.println("skip ${fs.first().name}: $it") }.getOrNull()
    }
}

/** REPLAY_DIRECTLOG=<file>: the executor's sim log (launches fired / late / dropped, overrides) per snapshot, vanilla-direct. */
private val directLogOut = System.getenv("REPLAY_DIRECTLOG")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true)) }
private val objDump = System.getenv("REPLAY_OBJDUMP")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true)) }
private val dumpIds = System.getenv("REPLAY_SHIPDUMP_IDS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }

/**
 * REPLAY_SHIPDUMP: one ship-snapshot's +10 s numbers, sim and real (fired and landed over (t+1, t+10] as the fire
 * table counts them, flux level, hull and armor lost, raw landed on it, position error), as a JSON line: the per-ship
 * comparison against the sim's own noise (run it under several REPLAY_SALTs).
 */
/** REPLAY_SHIPDUMP's nearest-enemy distance at +2.5 / 5 / 7.5 / 10 s, sim (nS) and real (nR). */
private fun nearField(s: Snapshot, id: String, f: ShipForecast, real: Reality, fc: Map<String, ShipForecast>): String {
    val sb = StringBuilder(); val rb = StringBuilder()
    for (h in floatArrayOf(2.5f, 5f, 7.5f, 10f)) {
        val i = (h / DT).roundToInt() - 1
        val r1 = real.at(id, s.time + h)
        var nf = Float.MAX_VALUE; var nr = Float.MAX_VALUE
        if (r1 != null && i < f.x.size) for ((oid, o) in fc) {
            if (o.owner == f.owner || o.owner !in 0..1) continue
            val ro = real.at(oid, s.time + h) ?: continue
            if (ro.fighter || (abs(ro.x) > PARKED && abs(ro.y) > PARKED)) continue
            nf = minOf(nf, hypot(o.x[i] - f.x[i], o.y[i] - f.y[i])); nr = minOf(nr, hypot(ro.x - r1.x, ro.y - r1.y))
        }
        if (sb.isNotEmpty()) { sb.append(','); rb.append(',') }
        sb.append(if (nf == Float.MAX_VALUE) "-1" else nf.roundToInt().toString())
        rb.append(if (nr == Float.MAX_VALUE) "-1" else nr.roundToInt().toString())
    }
    // facing error, mean |sim - real| over (1, 10] s (degrees), when the forecast has facings
    var fe = 0f; var fn = 0
    val fa = f.facing
    if (fa != null) {
        var k = (1f / DT).roundToInt()
        while (k < minOf(fa.size, (10f / DT).roundToInt())) {
            real.at(id, s.time + (k + 1) * DT)?.let { q -> var d = abs(fa[k] - q.facing) % 360f; if (d > 180f) d = 360f - d; fe += d; fn++ }
            k += 5
        }
    }
    return ",\"nS\":[$sb],\"nR\":[$rb],\"fe\":${if (fn == 0) -1 else (fe / fn).roundToInt()}"
}

/** REPLAY_SHIPDUMP's attack-module plan every 0.5 s ("ap": "group:target" or "-"), when its module ran. */
private fun attackField(id: String): String {
    val mv = org.starficz.combataitweaks.sim.SimDebug.mvLog?.get(id)?.let { ",\"mv\":\"${String(it)}\"" } ?: ""
    val row = org.starficz.combataitweaks.sim.SimDebug.attackLog?.get(id) ?: return mv
    return ",\"ap\":[" + row.joinToString(",") { if (it == null) "null" else "\"$it\"" } + "]" + mv
}

private val rawByOn = System.getenv("REPLAY_RAWBY") == "1"

/** REPLAY_SHIPDUMP with REPLAY_RAWBY=1: raw landed on it per source (id prefix), [projectile, missile, beam], sim and real. */
private fun rawByField(id: String, f: ShipForecast, s: Snapshot, real: Reality, h: Float): String {
    if (!rawByOn) return ""
    fun j(m: Map<String, FloatArray>) = m.entries.filter { it.value.sum() > 0f }
        .joinToString(",") { (k, v) -> "\"${k.take(8)}\":[%.0f,%.0f,%.0f]".format(v[0], v[1], v[2]) }
    val rm = HashMap<String, FloatArray>()
    for (e in real.hitAll[id] ?: emptyList<Reality.HitRec>()) if (e.t > s.time && e.t <= s.time + h)
        rm.getOrPut(e.src ?: "-") { FloatArray(3) }[when (e.del) { "M" -> 1; "B" -> 2; else -> 0 }] += e.raw
    return ",\"sby\":{${j(f.rawByDel)}},\"rby\":{${j(rm)}}"
}

/** REPLAY_SHIPDUMP's phase fields of a phase ship: share of steps phased over (1, 10] s, and phased at +5 s. */
private fun phaseField(id: String): String {
    val log = org.starficz.combataitweaks.sim.SimDebug.phaseLog?.get(id) ?: return ""
    val from = (1f / DT).roundToInt(); val to = minOf(log.size, (10f / DT).roundToInt())
    var n = 0
    for (k in from until to) if (log[k]) n++
    val p5 = log.getOrNull((5f / DT).roundToInt() - 1) == true
    return ",\"ph\":%.2f,\"p5\":%d".format(n.toFloat() / maxOf(1, to - from), if (p5) 1 else 0)
}

/**
 * [id]'s real position at [t], linear between the records around it (records are 0.25 s apart: the nearest one
 * alone is up to 0.125 s off, ~7 su on a moving ship), or null without a record within 0.3 s.
 */
private fun Reality.xyAt(id: String, t: Float): FloatArray? {
    val l = ships[id] ?: return null
    var lo = 0; var hi = l.size - 1
    if (hi < 0) return null
    while (lo < hi) { val mid = (lo + hi) / 2; if (l[mid].t < t) lo = mid + 1 else hi = mid }
    val b = l[lo]; val a = l.getOrNull(lo - 1)
    if (a == null || b.t < t) return if (abs(b.t - t) <= 0.3f) floatArrayOf(b.x, b.y) else null
    if (t - a.t > 0.3f && b.t - t > 0.3f) return null
    val f = if (b.t > a.t) ((t - a.t) / (b.t - a.t)).coerceIn(0f, 1f) else 0f
    return floatArrayOf(a.x + (b.x - a.x) * f, a.y + (b.y - a.y) * f)
}

/** REPLAY_SHIPDUMP's horizons for the error-vs-horizon study ([horizonField]). */
private val DUMP_H = floatArrayOf(1f, 2.5f, 5f, 7.5f, 10f)

/**
 * REPLAY_SHIPDUMP's per-horizon fields at [DUMP_H], each cumulative over (t, t + h] (fired and landed from t, not
 * t + 1 as the +10 s fields): "H" + fired f, landed l, raw r, hull h, armor HP a (sim F / real R), flux level x, sim
 * and real position (px, py / qx, qy), nearest-enemy distance n; -1 (position: null) where the trace has no record.
 */
private fun horizonField(id: String, f: ShipForecast, s: Snapshot, real: Reality, fc: Map<String, ShipForecast>): String {
    val n = DUMP_H.size
    val a = Array(18) { FloatArray(n) { -1f } }
    for ((k, h) in DUMP_H.withIndex()) {
        val i = (h / DT).roundToInt() - 1
        if (i >= f.x.size) continue
        val t1 = s.time + h
        var ff = 0f; var lf = 0f
        if (f.fired != null) for (q in 0..i) { ff += f.fired[q]; lf += f.landed?.get(q) ?: 0f }
        var fr = 0f; var lr = 0f; var rr = 0f
        for (e in real.fireRec[id] ?: emptyList<FloatArray>()) if (e[0] > s.time && e[0] <= t1) fr += e[1]
        for (e in real.landRec[id] ?: emptyList<FloatArray>()) if (e[0] > s.time && e[0] <= t1) lr += e[1]
        for (e in real.hitRaw[id] ?: emptyList<FloatArray>()) if (e[0] > s.time && e[0] <= t1) rr += e[1]
        val (hl, al) = real.lost(id, s.time, t1)
        val r1 = real.at(id, t1)
        a[0][k] = ff; a[1][k] = fr; a[2][k] = lf; a[3][k] = lr
        a[4][k] = f.raw?.get(i) ?: -1f; a[5][k] = rr
        a[6][k] = f.hullLost?.get(i) ?: -1f; a[7][k] = hl
        a[8][k] = f.outcome?.armorHpLost?.getOrNull(i) ?: -1f; a[9][k] = al
        a[10][k] = f.flux?.let { it[i] / f.maxFlux } ?: -1f; a[11][k] = r1?.let { it.flux / maxOf(1f, it.maxFlux) } ?: -1f
        a[12][k] = f.x[i]; a[13][k] = f.y[i]
        val q1 = if (r1 != null) real.xyAt(id, t1) else null
        if (q1 != null) { a[14][k] = q1[0]; a[15][k] = q1[1] }
        var nf = Float.MAX_VALUE; var nr = Float.MAX_VALUE
        if (q1 != null) for ((oid, o) in fc) {
            if (o.owner == f.owner || o.owner !in 0..1) continue
            val ro = real.at(oid, t1) ?: continue
            if (ro.fighter || (abs(ro.x) > PARKED && abs(ro.y) > PARKED)) continue
            val qo = real.xyAt(oid, t1) ?: continue
            nf = minOf(nf, hypot(o.x[i] - f.x[i], o.y[i] - f.y[i])); nr = minOf(nr, hypot(qo[0] - q1[0], qo[1] - q1[1]))
        }
        a[16][k] = if (nf == Float.MAX_VALUE) -1f else nf; a[17][k] = if (nr == Float.MAX_VALUE) -1f else nr
    }
    val names = arrayOf("HfF", "HfR", "HlF", "HlR", "HrF", "HrR", "HhF", "HhR", "HaF", "HaR", "HxF", "HxR", "Hpx", "Hpy", "Hqx", "Hqy", "HnF", "HnR")
    val sb = StringBuilder()
    for ((j, nm) in names.withIndex()) {
        sb.append(",\"").append(nm).append("\":[")
        for (k in 0 until n) {
            if (k > 0) sb.append(',')
            val v = a[j][k]
            sb.append(if (j == 10 || j == 11) "%.3f".format(v) else if (j in 14..15 && a[14][k] == -1f && a[15][k] == -1f) "null" else "%.0f".format(v))
        }
        sb.append(']')
    }
    return sb.toString()
}

fun dumpShip(w: java.io.PrintWriter, model: String, folder: String, s: Snapshot, id: String, f: ShipForecast, r0: Reality.Rec, real: Reality,
             fc: Map<String, ShipForecast>) {
    if (dumpIds != null && dumpIds.none { id.startsWith(it) }) return
    val h = 10f
    val i = (h / DT).roundToInt() - 1
    if (i >= f.x.size) return
    val r1 = real.at(id, s.time + h) ?: return
    var fr = 0f; var lr = 0f; var rr = 0f
    for (e in real.fireRec[id] ?: emptyList<FloatArray>()) if (e[0] > s.time + 1f && e[0] <= s.time + h) fr += e[1]
    for (e in real.landRec[id] ?: emptyList<FloatArray>()) if (e[0] > s.time + 1f && e[0] <= s.time + h) lr += e[1]
    for (e in real.hitRaw[id] ?: emptyList<FloatArray>()) if (e[0] > s.time && e[0] <= s.time + h) rr += e[1]
    var ff = 0f; var lf = 0f
    if (f.fired != null) for (k in (1f / DT).roundToInt()..i) { ff += f.fired[k]; lf += f.landed?.get(k) ?: 0f }
    val (hl, al) = real.lost(id, s.time, s.time + h)
    // the defence side (2026-11-23, vv-damage): armor HP and shield flux taken, shield-up share, vent / overload start
    var shR = 0f
    for (d in real.dmg[id] ?: emptyList<FloatArray>()) if (d[0] > s.time && d[0] <= s.time + h && d.size > 3) shR += d[3]
    var upR = 0; var nR = 0; var ventR = -1f; var ovlR = -1f; var phN = 0; var phR = 0
    for (rec in real.ships[id] ?: emptyList<Reality.Rec>()) if (rec.t > s.time && rec.t <= s.time + h) {
        nR++; if (rec.sh) upR++
        // the trace's phase flag (vv-capture4 on), over (t+1, t+10] as the sim's "ph" counts it
        if (rec.t > s.time + 1f) { phN++; if (rec.ph) phR++ }
        if (rec.vent && ventR < 0f) ventR = rec.t - s.time
        if (rec.ovl && ovlR < 0f) ovlR = rec.t - s.time
    }
    // raw on it (every delivery): on the shield, and missing a raised shield (sim: outside the arc or still unfolding)
    var tR = 0f; var bR = 0f; var mR = 0f; var vR = 0f; var oR = 0f
    for (e in real.hitAll[id] ?: emptyList<Reality.HitRec>()) if (e.t > s.time && e.t <= s.time + h) {
        tR += e.raw
        if (e.shield) { bR += e.raw; continue }
        val rec = real.at(id, e.t)
        if (rec?.sh == true) mR += e.raw else if (rec?.vent == true) vR += e.raw else if (rec?.ovl == true) oR += e.raw
    }
    // the sim's raw past the shield by reason ([SimDebug.downRaw])
    val why = org.starficz.combataitweaks.sim.SimDebug.downRaw?.entries?.filter { it.key.startsWith("$id|") }
        ?.joinToString(",") { "\"${it.key.substringAfter('|')}\":%.0f".format(it.value[0]) } ?: ""
    val o = f.outcome
    val upF = if (o != null && o.shieldUp.size > i) (0..i).count { o.shieldUp[it] }.toFloat() / (i + 1) else -1f
    val extra = ",\"ahF\":%.0f,\"ahR\":%.0f,\"sfF\":%.0f,\"sfR\":%.0f,\"upF\":%.2f,\"upR\":%.2f,\"vF\":%.1f,\"vR\":%.1f,\"oF\":%.1f,\"oR\":%.1f".format(
        o?.armorHpLost?.getOrNull(i) ?: -1f, al, o?.shieldFlux?.getOrNull(i) ?: -1f, shR, upF, if (nR > 0) upR.toFloat() / nR else -1f,
        f.vents.firstOrNull() ?: -1f, ventR, o?.overloadStart ?: -1f, ovlR) +
        ",\"tF\":%.0f,\"tR\":%.0f,\"bF\":%.0f,\"bR\":%.0f,\"mF\":%.0f,\"mR\":%.0f".format(f.rawAll?.getOrNull(i) ?: -1f, tR,
            o?.let { it.rawShieldUp - it.rawArcMiss } ?: -1f, bR, o?.rawArcMiss ?: -1f, mR) +
        ",\"vRr\":%.0f,\"oRr\":%.0f,\"phR\":%.2f,\"why\":{$why}".format(vR, oR, if (phN > 0) phR.toFloat() / phN else -1f) +
        rawByField(id, f, s, real, h) + horizonField(id, f, s, real, fc)
    w.println("{\"m\":\"$model\",\"f\":\"$folder\",\"s\":%.2f,\"id\":\"$id\",\"own\":${f.owner},\"fF\":%.0f,\"fR\":%.0f,\"lF\":%.0f,\"lR\":%.0f,\"xF\":%.3f,\"xR\":%.3f,\"hF\":%.0f,\"hR\":%.0f,\"aF\":%.0f,\"aR\":%.0f,\"rF\":%.0f,\"rR\":%.0f,\"pos\":%.0f,\"x0\":%.3f,\"su\":[${f.sysStarts.filter { it >= 0f && it <= h }.joinToString(",") { "%.2f".format(it) }}]${phaseField(id)}${attackField(id)}${nearField(s, id, f, real, fc)}}".format(
        s.time, ff, fr, lf, lr, f.flux?.let { it[i] / f.maxFlux } ?: -1f, r1.flux / maxOf(1f, r1.maxFlux),
        f.hullLost?.get(i) ?: -1f, hl, f.armorLost?.get(i) ?: -1f, al, f.raw?.get(i) ?: -1f, rr,
        hypot(f.x[i] - r1.x, f.y[i] - r1.y), r0.flux / maxOf(1f, r0.maxFlux)).dropLast(1) + extra + "}")
}

// ======================================================================== v4 (plan2), M0 of docs/v4-design.md §12
// The tactical layer replayed on CAT captures (models "v4", "v4-cold") and its decisions measured against v3.5's
// ("v4-measure": regret, winner's curse, stability; docs/v4-design.md §11). Knobs: Tuning.v4*; env below.

/** The v4 models' worker pool (REPLAY_WORKERS, as V3Plan's: the caller's thread runs the first task). */
internal val v4Pool = (System.getenv("REPLAY_WORKERS")?.toIntOrNull() ?: 1).let { w ->
    if (w <= 1) null else java.util.concurrent.Executors.newFixedThreadPool(w - 1) { r -> Thread(r).apply { isDaemon = true } }
}

/** [ShipForecast]s from one sim's results (the main table's input). */
private fun v4Forecasts(r: Map<String, VanillaSim.Result>): Map<String, ShipForecast> = r.mapValues { (_, x) ->
    ShipForecast(x.owner, x.timeline.x, x.timeline.y, x.outcome?.flux, x.maxFlux, x.outcome?.hullLost,
        x.outcome?.armorLost, x.outcome?.overloadStart ?: -1f, x.raw, x.fired, x.landed, x.timeline.facing, x.sysStarts, x.outcome)
}

/**
 * v4's tactical layer on each snapshot ([org.starficz.combataitweaks.plan2.Tactical]); [carry]: warm start from the
 * previous snapshot's intents (reset when the snapshot time goes back: a new folder). The forecast is the published
 * intents' sim under the game's rolls.
 */
class V4Model(override val name: String, private val carry: Boolean) : Model {
    private val tac = org.starficz.combataitweaks.plan2.Tactical(v4Pool, carry = carry)
    private var lastTime = Float.MAX_VALUE
    override fun run(s: Snapshot): Map<String, ShipForecast> {
        if (s.vanilla.isEmpty() || s.cat.isEmpty()) return emptyMap()
        if (s.time < lastTime) tac.reset()
        lastTime = s.time
        val d = tac.run(s)
        return v4Forecasts(VanillaSim(s, VanillaSimParams(), catPolicy = d.options.policy(d.intents)).run())
    }
}

/** v3's published decision as v4 intents: what each CAT ship does in the next second (the frame AI's reading). */
fun v3Intents(search: Search, opts: org.starficz.combataitweaks.plan2.Options): Map<String, org.starficz.combataitweaks.plan2.Intent> {
    val pub = search.published()
    val sys = search.sysOrders()
    return opts.ships.keys.associateWith { id ->
        val back = search.unsaveable(id) || (pub[id] ?: NEVER) < Tuning.retreatBuffer
        val b = search.chosenOf(id)
        val flux = when {
            b == Branch.VENT -> org.starficz.combataitweaks.plan2.FluxUse.VENT
            b.bleed() > 0f -> org.starficz.combataitweaks.plan2.FluxUse.BLEED
            else -> org.starficz.combataitweaks.plan2.FluxUse.NORMAL
        }
        opts.normalize(id, org.starficz.combataitweaks.plan2.Intent(
            if (back) org.starficz.combataitweaks.plan2.Stance.BACK else org.starficz.combataitweaks.plan2.Stance.PRESS,
            search.targetOf(id), flux,
            if (sys[id]?.action == SysAction.USE) org.starficz.combataitweaks.plan2.SysUse.USE else org.starficz.combataitweaks.plan2.SysUse.HOLD))
    }
}

/**
 * The M0 measurement (docs/v4-design.md §11.1). Every snapshot: v4 (warm, as published in game) and v3plan12 (the
 * golden model: a cold 12-sim search, then verification) decide; their intents are kept for stability (flips of
 * stance / target between consecutive snapshots). Every REPLAY_V4_EVERY-th snapshot (default 2) also:
 * - a reference search: v4's machinery at REPLAY_V4_REF_SIMS sims (480), REPLAY_V4_REF_K salts (4, salts 201..) and
 *   REPLAY_V4_REF_PASS candidates a pass (20),
 *   started from the best on its own salts of the default, v4's and v3's intents;
 * - fresh salts (REPLAY_V4_FRESH, 6; salts 101..): the default (press the nearest), v4's start and published intents,
 *   v3's intents and the reference's, every CAT ship's value (plan2 Score.ship) summed per draw;
 * - v3's own frame: its plan sim under the game's rolls and under the fresh salts (its value curse, as v3plan12-resim).
 * One JSON line per snapshot to REPLAY_V4DUMP (pooled by a script), a summary on stderr at the end.
 */
class V4Measure : Model {
    override val name = "v4-measure"
    /** REPLAY_V4_MODEL=<json>: the rollout continuation's stand-in (tools/v4/fit_rollout.py); unset: M0's contingency alone. */
    private val model = System.getenv("REPLAY_V4_MODEL")?.takeIf { it.isNotBlank() }?.let { loadRolloutModel(File(it)) }
    /** REPLAY_V4_TERMINAL=<json>: the learned terminal value (tools/v4/futures.py); unset: none. */
    private val terminal = System.getenv("REPLAY_V4_TERMINAL")?.takeIf { it.isNotBlank() }?.let { loadTerminalModel(File(it)) }
    /** REPLAY_V4_CARRY=0: v4 published cold (no warm start from the last snapshot's intents); default warm. */
    private val tac = org.starficz.combataitweaks.plan2.Tactical(v4Pool, carry = System.getenv("REPLAY_V4_CARRY") != "0", model = model, terminal = terminal,
        // REPLAY_V4_SALTBASE=<n>: v4's planning salts n..n+k-1 (default 1): the decision noise floor under other salts
        saltBase = System.getenv("REPLAY_V4_SALTBASE")?.toIntOrNull() ?: 1)
        .also { t -> t.prepare = { o -> o.controller = controller; m2.prepare(o, true) } }
    /** REPLAY_V4_COLD_LABELS=1: also a cold v4 search per snapshot (no warm start) for the stand-in's label "yC". */
    private val coldTac = if (System.getenv("REPLAY_V4_COLD_LABELS") == "1")
        org.starficz.combataitweaks.plan2.Tactical(v4Pool, carry = false, model = model, terminal = terminal)
            .also { t -> t.prepare = { o -> o.controller = controller; m2.prepare(o, false) } } else null
    /** REPLAY_V4_LABEL_ONLY=1: only v4 (and the reference every REPLAY_V4_EVERY-th snapshot) and the feature dump. */
    private val labelOnly = System.getenv("REPLAY_V4_LABEL_ONLY") == "1"
    /** REPLAY_V4_BACKDIAG=<file> (label-only runs): why v4 backs off ([V4BackDiag]), every REPLAY_V4_EVERY-th snapshot. */
    private val backDiag = System.getenv("REPLAY_V4_BACKDIAG")?.takeIf { it.isNotBlank() }?.let {
        V4BackDiag(v4Pool, java.io.PrintWriter(java.io.FileWriter(it, true), true), (101 until 101 + (System.getenv("REPLAY_V4_FRESH")?.toIntOrNull() ?: 6)).toList()) }
    /** REPLAY_V4_ASCAT=<owner>: plan a vanilla-vs-vanilla capture as if that side's ships were CAT's. */
    private val asCat = System.getenv("REPLAY_V4_ASCAT")?.toIntOrNull()
    /** REPLAY_V4FEAT=<file>: one JSON line per CAT ship-snapshot: the stand-in's features at t = 0 and the labels. */
    private val feat = System.getenv("REPLAY_V4FEAT")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true), true) }
    private val every = System.getenv("REPLAY_V4_EVERY")?.toIntOrNull() ?: 2
    private val refSims = System.getenv("REPLAY_V4_REF_SIMS")?.toIntOrNull() ?: 480
    private val refK = System.getenv("REPLAY_V4_REF_K")?.toIntOrNull() ?: 4
    private val refPass = System.getenv("REPLAY_V4_REF_PASS")?.toIntOrNull() ?: 20
    private val fresh = (101 until 101 + (System.getenv("REPLAY_V4_FRESH")?.toIntOrNull() ?: 6)).toList()
    private val dump = System.getenv("REPLAY_V4DUMP")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true), true) }
    /** REPLAY_V4_CTRL=<name>: the low-level controller every v4 sim flies CAT ships by (cat, the default; mimic: the offline stand-in). */
    private val controller = org.starficz.combataitweaks.plan.Controllers.byName(System.getenv("REPLAY_V4_CTRL"))
    /** REPLAY_V4_FLEET=1: the fleet layer's M2 structure ([V4Fleet]): feedback, history, walls, reassigned goals. */
    private val m2 = V4Fleet(System.getenv("REPLAY_V4_FLEET") == "1", System.getenv("REPLAY_V4_CALIB") == "1",
        System.getenv("REPLAY_V4_CTRLLOG")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true), true) })
    private var lastTime = Float.MAX_VALUE
    private var n = 0
    private var prev: Pair<Map<String, String>, Map<String, String>>? = null
    /** Per model ("v4", "v3"): stance flips, target flips, ship pairs compared. */
    private val flips = HashMap<String, IntArray>()
    /**
     * Per measured snapshot: regret v4 / v3, curse v4 value / gain, curse v3 own frame, fresh gains v4 / v3 / ref over
     * the default; fresh values v4, v3 (own frame), v3 (intent frame), ref, default.
     */
    private val rows = ArrayList<DoubleArray>()
    private val verdicts = java.util.TreeMap<String, Int>()
    /** Per model ("v4", "v3"): ship-snapshots pressing, holding range, backing off; venting, bleeding; system used. */
    private val stances = HashMap<String, IntArray>()

    /** [s] with [owner]'s ships (no fighters or modules) as CAT's. */
    private fun remap(s: Snapshot, owner: Int): Snapshot = Snapshot(s.time, s.ships, s.params, s.targetingRadius, s.ownTargetRadius,
        s.inputs, s.ships.filter { it.owner == owner && !it.isFighter && !it.isModule && s.fullInputs().defenses.containsKey(it.id) }
            .mapTo(LinkedHashSet()) { it.id }, s.extraDefenses, s.extraPointDefense, s.settings, s.vanilla, s.mapHalfW, s.mapHalfH,
        s.obstacles, s.avoid0, s.avoid1, s.aitSettings)

    override fun run(s0: Snapshot): Map<String, ShipForecast> {
        val s = if (asCat != null && s0.cat.isEmpty()) remap(s0, asCat) else s0
        if (s.vanilla.isEmpty() || s.cat.isEmpty()) return emptyMap()
        if (s.time < lastTime) { tac.reset(); prev = null; n = 0; m2.reset() }
        lastTime = s.time
        val d4 = tac.run(s)
        m2.after(s, d4)
        for (t in d4.tried) verdicts.merge(t.cand.part.name + " " + t.verdict.name, 1, Int::plus)
        val opts = d4.options
        if (labelOnly) {
            backDiag?.let { if (n++ % every == 0) it.run(s, opts, d4); return emptyMap() }
            val dr = if (n++ % every == 0) refSearch(s, opts, listOf(opts.ships.keys.associateWith { opts.normalize(it, null) }, d4.intents)) else null
            features(s, opts, d4, dr)
            return emptyMap()
        }
        val p3 = VanillaSimParams()
        val search = Search(p3, true, v4Pool)
        val ns = search.run(s, 12)
        search.verify(s, ns + 1)
        val i3 = v3Intents(search, opts)
        stability(opts, d4.intents, i3)
        for ((m, im) in listOf("v4" to d4.intents, "v3" to i3)) {
            val a = stances.getOrPut(m) { IntArray(6) }
            for (i in im.values) {
                a[i.stance.ordinal]++
                if (i.flux == org.starficz.combataitweaks.plan2.FluxUse.VENT) a[3]++
                if (i.flux == org.starficz.combataitweaks.plan2.FluxUse.BLEED) a[4]++
                if (i.sys == org.starficz.combataitweaks.plan2.SysUse.USE) a[5]++
            }
        }
        if (n++ % every == 0) measure(s, opts, d4, search, p3, i3)
        else features(s, opts, d4, null)
        return emptyMap()
    }

    private fun eff(opts: org.starficz.combataitweaks.plan2.Options, m: Map<String, org.starficz.combataitweaks.plan2.Intent>) =
        m.mapValues { (id, i) -> i.stance.code + "|" + (i.target ?: opts.ships[id]?.nearest ?: "-") }

    private fun stability(opts: org.starficz.combataitweaks.plan2.Options, i4: Map<String, org.starficz.combataitweaks.plan2.Intent>,
                          i3: Map<String, org.starficz.combataitweaks.plan2.Intent>) {
        val now = eff(opts, i4) to eff(opts, i3)
        prev?.let { (p4, p3) ->
            for ((m, a, b) in listOf(Triple("v4", p4, now.first), Triple("v3", p3, now.second))) {
                val acc = flips.getOrPut(m) { IntArray(3) }
                for ((id, x) in b) {
                    val y = a[id] ?: continue
                    acc[2]++
                    if (x.substringBefore('|') != y.substringBefore('|')) acc[0]++
                    if (x.substringAfter('|') != y.substringAfter('|')) acc[1]++
                }
            }
        }
        prev = now
    }

    private fun refSearch(s: Snapshot, opts: org.starficz.combataitweaks.plan2.Options,
                          seeds: List<Map<String, org.starficz.combataitweaks.plan2.Intent>>): org.starficz.combataitweaks.plan2.Decision {
        val ref = org.starficz.combataitweaks.plan2.Tactical(v4Pool, sims = refSims, k = refK, saltBase = 201, passCands = refPass, carry = false, model = model, terminal = terminal)
        ref.prepare = { o -> o.controller = controller; m2.prepare(o, false) }
        val sv = ref.rollout.draws(opts, seeds.flatMap { m -> ref.salts.map { m to it } })
        val seedScore = seeds.indices.map { j -> org.starficz.combataitweaks.plan2.Score.score(DoubleArray(refK) { sv[j * refK + it].value(opts.ships.keys) }) }
        return ref.run(s, seeds[seedScore.indices.maxBy { seedScore[it] }])
    }

    private fun v3Own(s: Snapshot, opts: org.starficz.combataitweaks.plan2.Options, search: Search, p3: VanillaSimParams): Pair<Double, Double> {
        val own = s.ships.firstOrNull { it.id in s.cat }?.owner ?: 0
        fun value(r: Map<String, VanillaSim.Result>) = opts.ships.keys.sumOf { org.starficz.combataitweaks.plan2.Score.ship(it, r).value.toDouble() } +
            (terminal?.value(org.starficz.combataitweaks.plan2.TerminalFeatures.vector(org.starficz.combataitweaks.plan2.TerminalFeatures.ships(s, r), own)) ?: 0.0)
        val own0 = value(search.planSim(s).results)
        val ownF = fresh.map { k -> p3.rollSalt = k; try { value(search.planSim(s).results) } finally { p3.rollSalt = 0 } }.average()
        return own0 to ownF
    }

    private fun measure(s: Snapshot, opts: org.starficz.combataitweaks.plan2.Options, d4: org.starficz.combataitweaks.plan2.Decision,
                        search: Search, p3: VanillaSimParams, i3: Map<String, org.starficz.combataitweaks.plan2.Intent>) {
        val def = opts.ships.keys.associateWith { opts.normalize(it, null) }
        val dr = refSearch(s, opts, listOf(def, d4.intents, i3))
        val sets = listOf(def, d4.start, d4.intents, i3, dr.intents)
        val fd = tac.rollout.draws(opts, sets.flatMap { m -> fresh.map { m to it } })
        val kf = fresh.size
        val v = Array(sets.size) { j -> DoubleArray(kf) { fd[j * kf + it].value(opts.ships.keys) } }
        fun mean(a: DoubleArray) = org.starficz.combataitweaks.plan2.Score.mean(a)
        // REPLAY_V4DEBUG=<time>: that snapshot's per-ship values, start and published, planning and fresh salts
        System.getenv("REPLAY_V4DEBUG")?.toFloatOrNull()?.takeIf { kotlin.math.abs(it - s.time) < 0.05f }?.let {
            for ((nm, m) in listOf("start" to d4.start, "v4" to d4.intents)) for (salt in tac.salts + fresh) {
                val dr0 = tac.rollout.draw(opts, m, salt)
                System.err.println("v4debug %.2f %s salt %d: ".format(s.time, nm, salt) + dr0.ships.entries.sortedBy { it.key }
                    .joinToString(" ") { (id, x) -> id.take(6) + (if (x.died) "D" else "") + (if (x.overloaded) "O" else "") + "=%.0f".format(x.value) })
            }
            for (t in d4.tried) System.err.println("v4debug tried ${t.cand.id.take(6)} ${t.cand.intent.code()} cl ${t.cluster} gain %.0f ${t.verdict}".format(t.gain))
        }
        val (v3own0, v3ownF) = v3Own(s, opts, search, p3)
        // Q4's cross-check: v4's and v3's decisions under v3's retreat-time continuation (approximated: v3's published
        // retreat times for ships not backing off, no sim vents or forecasts), so both frames hold both decisions
        val pub3 = search.published()
        val xd = tac.rollout.draws(opts, listOf(d4.intents, i3).flatMap { m -> fresh.map { m to it } }) { m -> v3Cont(opts, m, pub3) }
        val x4 = DoubleArray(kf) { xd[it].value(opts.ships.keys) }; val x3 = DoubleArray(kf) { xd[kf + it].value(opts.ships.keys) }
        // CAT deaths per fresh draw (the M1 "no new deaths" check): per set, then v4 / v3 under v3's continuation
        fun deaths(d: List<org.starficz.combataitweaks.plan2.Draw>, j: Int) = (0 until kf).sumOf { d[j * kf + it].ships.values.count { x -> x.died } }.toDouble() / kf
        val dth = (sets.indices.map { deaths(fd, it) } + listOf(deaths(xd, 0), deaths(xd, 1))).joinToString(",") { "%.3f".format(it) }
        features(s, opts, d4, dr)
        val f4 = d4.forecastValue(); val fg4 = d4.forecastGain()
        rows += doubleArrayOf(mean(v[4]) - mean(v[2]), mean(v[4]) - mean(v[3]), f4 - mean(v[2]),
            fg4 - (mean(v[2]) - mean(v[1])), v3own0 - v3ownF, mean(v[2]) - mean(v[0]), mean(v[3]) - mean(v[0]), mean(v[4]) - mean(v[0]),
            mean(v[2]), v3ownF, mean(v[3]), mean(v[4]), mean(v[0]), mean(x4), mean(x3))
        val changed4 = d4.intents.count { (id, i) -> i != def[id] }
        val changed3 = i3.count { (id, i) -> i != def[id] }
        val agree = d4.intents.count { (id, i) -> i == i3[id] }
        dump?.println(("{\"t\":%.2f,\"cat\":%d,\"cl\":%d,\"sims4\":%d,\"pass4\":%d,\"simsRef\":%d,\"ch4\":%d,\"ch3\":%d,\"agree\":%d," +
            "\"fDef\":[%s],\"fStart\":[%s],\"f4\":[%s],\"f3\":[%s],\"fRef\":[%s],\"fc4\":%.1f,\"fg4\":%.1f,\"v3own0\":%.1f,\"v3ownF\":%.1f," +
            "\"x4\":%.1f,\"x3\":%.1f,\"i4\":\"%s\",\"i3\":\"%s\",\"iRef\":\"%s\",\"dth\":[%s]%s}").format(s.time, opts.ships.size, opts.members.size, d4.sims, d4.passes, dr.sims,
            changed4, changed3, agree, *v.map { a -> a.joinToString(",") { "%.1f".format(it) } }.toTypedArray(), f4, fg4, v3own0, v3ownF,
            mean(x4), mean(x3), codes(d4.intents), codes(i3), codes(dr.intents), dth, m2.json()))
    }

    /** [m] flown with v3's continuation, approximated: a ship not backing off retreats at v3's published time [pub3]. */
    private fun v3Cont(opts: org.starficz.combataitweaks.plan2.Options, m: Map<String, org.starficz.combataitweaks.plan2.Intent>,
                       pub3: Map<String, Float>): CatPolicy {
        val retreat = HashMap<String, Float>(); val bleed = HashMap<String, Float>(); val vent = HashSet<String>()
        val sys = HashMap<String, SysOrder>(); val pin = HashMap<String, String>()
        for ((id, o) in opts.ships) {
            val i = m[id] ?: continue
            retreat[id] = if (i.stance == org.starficz.combataitweaks.plan2.Stance.BACK) 0f else pub3[id] ?: NEVER
            if (i.flux == org.starficz.combataitweaks.plan2.FluxUse.BLEED) bleed[id] = V4Tuning.v4Bleed
            if (i.flux == org.starficz.combataitweaks.plan2.FluxUse.VENT) vent += id
            if (o.canUseSys) sys[id] = SysOrder(if (i.sys == org.starficz.combataitweaks.plan2.SysUse.USE) SysAction.USE else SysAction.HOLD, opts.snap.time)
            i.target?.let { pin[id] = it }
        }
        val hooks = object : CatIntents {
            override fun pinned(id: String) = pin[id]
            override fun standoff(id: String) = 0f
            override fun hullFloor(id: String) = Float.NaN
        }
        return CatPolicy(retreatAt = retreat, bleed = bleed, ventNow = vent, sysOrders = sys, intents = hooks, controller = opts.controller,
            window = V4Tuning.v4Window)
    }

    /**
     * The stand-in's training rows (REPLAY_V4FEAT): per CAT ship its features at t = 0 in the start intents' sim (its
     * stance, target and state before this decision), the candidates, its options, the labels (v4's published intent;
     * the reference's when [dr]), and the stance the published intents' sim flies at +2 / +4 s (the consistency check).
     */
    private fun features(s: Snapshot, opts: org.starficz.combataitweaks.plan2.Options, d4: org.starficz.combataitweaks.plan2.Decision,
                         dr: org.starficz.combataitweaks.plan2.Decision?) {
        val w = feat ?: return
        val dc = coldTac?.run(s)
        val logS = org.starficz.combataitweaks.plan2.RolloutLog(); val logP = org.starficz.combataitweaks.plan2.RolloutLog()
        val r0 = listOf(d4.start to logS, d4.intents to logP).map { (m, log) -> { VanillaSim(s, VanillaSimParams(), catPolicy = opts.policy(m, log)).run() } }
        r0.forEach { it() }
        val agentIds = s.ships.filter { !it.isFighter && !it.isModule }.map { it.id }
        for ((id, o) in opts.ships) {
            val st = logS.first[id] ?: continue
            val start = d4.start[id] ?: continue
            val since = opts.since[id] ?: 0f
            val x = org.starficz.combataitweaks.plan2.RolloutFeatures.base(st, start.stance.ordinal, since)
            val cid = (0 until st.nCands).map { agentIds[st.cIdx[it]] }
            val near = (0 until st.nCands).firstOrNull { st.cNear[it] }?.let { cid[it] }
            fun lab(i: org.starficz.combataitweaks.plan2.Intent?): String {
                if (i == null) return "null"
                val t = cid.indexOf(i.target ?: near ?: o.nearest)
                return "[%d,%d,%d,%d]".format(i.stance.ordinal, i.flux.ordinal, if (i.sys == org.starficz.combataitweaks.plan2.SysUse.USE) 1 else 0, t)
            }
            val c = (0 until st.nCands).joinToString(",") { k -> "[" + org.starficz.combataitweaks.plan2.RolloutFeatures.cand(st, k).joinToString(",") { "%.4f".format(it) } + "]" }
            val pa = logP.stanceAt[id]
            w.println(("{\"t\":%.2f,\"id\":\"%s\",\"x\":[%s],\"c\":[%s],\"m\":[%d,%d,%d,%d],\"y4\":%s,\"yR\":%s,\"yC\":%s,\"p2\":%d,\"p4\":%d}").format(
                s.time, id, x.joinToString(",") { "%.4f".format(it) }, c,
                if (o.canBleed) 1 else 0, if (o.canVent) 1 else 0, if (o.canUseSys) 1 else 0, if (o.standoff(start.target) != null) 1 else 0,
                lab(d4.intents[id]), lab(dr?.intents?.get(id)), lab(dc?.intents?.get(id)), pa?.get(0) ?: -1, pa?.get(1) ?: -1))
        }
    }

    private fun codes(m: Map<String, org.starficz.combataitweaks.plan2.Intent>) =
        m.entries.sortedBy { it.key }.joinToString(" ") { it.key.take(6) + "=" + it.value.code() }

    fun report() {
        fun ms(k: Int): String {
            val x = rows.map { it[k] }
            if (x.isEmpty()) return "-"
            val m = x.average()
            val se = if (x.size > 1) kotlin.math.sqrt(x.sumOf { (it - m) * (it - m) } / (x.size - 1) / x.size) else 0.0
            return "%.0f +- %.0f".format(m, se)
        }
        System.err.println("v4-measure: ${rows.size} measured snapshots; mean +- SE over snapshots (fleet value, plan2 Score units)")
        System.err.println("  regret (ref - model, fresh salts): v4 ${ms(0)}  v3plan12 ${ms(1)}")
        System.err.println("  curse: v4 value (forecast - fresh) ${ms(2)}, v4 gain (forecast gain - fresh gain) ${ms(3)}, v3 own frame (plan sim - fresh re-sims) ${ms(4)}")
        System.err.println("  fresh gain over the default (press nearest): v4 ${ms(5)}  v3 ${ms(6)}  ref ${ms(7)}")
        System.err.println("  fresh value: v4 ${ms(8)}  v3 own frame ${ms(9)}  v3 intent frame ${ms(10)}  ref ${ms(11)}  default ${ms(12)}")
        System.err.println("  v3's continuation (approx.): v4 decision ${ms(13)}  v3 decision ${ms(14)}")
        for ((m, a) in stances) System.err.println("  intents $m: press %d hold %d back %d, vent %d bleed %d, system %d".format(a[0], a[1], a[2], a[3], a[4], a[5]))
        for ((m, a) in flips) System.err.println("  stability $m: stance flips %d, target flips %d over %d ship-snapshot pairs (%.1f%% / %.1f%%)"
            .format(a[0], a[1], a[2], 100.0 * a[0] / maxOf(1, a[2]), 100.0 * a[1] / maxOf(1, a[2])))
        System.err.println("  v4 candidates by part and verdict: " + verdicts.entries.joinToString(", ") { "${it.key} ${it.value}" })
        m2.report()
    }
}

/**
 * The terminal value's training states (REPLAY_V4STATE=<file>, tools/v4/futures.py): per snapshot and side, the
 * [org.starficz.combataitweaks.plan2.TerminalFeatures] with that side as "own"; no sims.
 */
class V4State : Model {
    override val name = "v4-state"
    private val out = System.getenv("REPLAY_V4STATE")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true), true) }
    override fun run(s: Snapshot): Map<String, ShipForecast> {
        val w = out ?: return emptyMap()
        val ships = org.starficz.combataitweaks.plan2.TerminalFeatures.ships(s)
        val catOwner = s.ships.firstOrNull { it.id in s.cat }?.owner ?: -1
        val ids = s.ships.filter { !it.isFighter && !it.isModule && it.owner in 0..1 }
        val worth = ids.mapNotNull { sh -> s.fullInputs().defenses[sh.id]?.let { "\"${sh.id}\":[${sh.owner},%.1f,%.1f]".format(it.worth, it.maxHull) } }
        for (own in 0..1) {
            val x = org.starficz.combataitweaks.plan2.TerminalFeatures.vector(ships, own)
            w.println("{\"t\":%.2f,\"own\":%d,\"cat\":%d,\"x\":[%s],\"ships\":{%s}}".format(s.time, own, catOwner,
                x.joinToString(",") { "%.5f".format(it) }, worth.joinToString(",")))
        }
        return emptyMap()
    }
}

/** The v4 models (appended to main's list). */
fun v4Models(): List<Model> = listOf(V4Model("v4", true), V4Model("v4-cold", false), V4Measure(), V4State(), V4LiveCheck(), ForkCheck(), PlanCheck(), ForkBench())
// ======================================================================== end v4 (plan2)

val HORIZONS = floatArrayOf(2.5f, 5f, 7.5f, 10f, 15f, 20f)

/** REPLAY_DECIDE=<file>: the vanilla-decide model's decision lines ([org.starficz.combataitweaks.sim.DecisionLog]). */
private val decideOut = System.getenv("REPLAY_DECIDE")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true)) }

private fun decideBegin() {
    if (decideOut == null) return
    org.starficz.combataitweaks.sim.DecisionLog.until = System.getenv("REPLAY_DECIDE_UNTIL")?.toFloatOrNull() ?: 3f
    org.starficz.combataitweaks.sim.DecisionLog.out = StringBuilder()
}

private fun decideEnd(folder: String, time: Float) {
    val sb = org.starficz.combataitweaks.sim.DecisionLog.out ?: return
    org.starficz.combataitweaks.sim.DecisionLog.out = null
    val w = decideOut ?: return
    val pre = "{\"f\":\"$folder\",\"s\":$time,"
    for (line in sb.lineSequence()) if (line.length > 1) w.println(pre + line.substring(1))
    w.flush()
}

fun main(args: Array<String>) {
    // the closed-loop battle harness (BattleMain.kt): its own loop over each folder's battle-start snapshot
    if (System.getenv("REPLAY_MODELS") == "battle") { battleMain(args); return }
    // the executor's offline checks (DirectCheck.kt): thrust angles, facing, fire per stance, launches on captured states
    if (System.getenv("REPLAY_MODELS") == "direct-check") { directCheckMain(args); return }
    // the tactical oracle (OracleMain.kt): labels and its E5 study
    if (System.getenv("REPLAY_MODELS") == "oracle") { oracleMain(args); return }
    // the diagnostics the replay's dumps read (detail arrays, shield audit): off in the game
    org.starficz.combataitweaks.sim.SimDebug.diagnostics = true
    // REPLAY_PERTURB=<su> (+ REPLAY_PERTURB_SEED=<k>): the chaos test, every ship nudged that far at the start (SimDebug.perturb)
    org.starficz.combataitweaks.sim.SimDebug.perturbSu = System.getenv("REPLAY_PERTURB")?.toFloatOrNull() ?: 0f
    org.starficz.combataitweaks.sim.SimDebug.perturbSeed = System.getenv("REPLAY_PERTURB_SEED")?.toIntOrNull() ?: 0
    // REPLAY_ORACLE_UNTIL=<s>: v-oracle-all's vanilla ships fly their real paths that long, then their own rules
    System.getenv("REPLAY_ORACLE_UNTIL")?.toFloatOrNull()?.let { org.starficz.combataitweaks.sim.SimDebug.oracleSteps = (it / DT).roundToInt() }
    // the sim-budget study (BudgetStudy): the cluster search at 12 / 24 / 48 / 96 sims, the last the reference
    val budget = BudgetStudy("v3plan96s")
    // v3.5: the arms of retired switches went with them (docs/vanilla-ai/retired-switches.md, docs/v3-design.md §14);
    // these models stay
    val salt = System.getenv("REPLAY_SALT")?.toIntOrNull() ?: 0
    val rolls = System.getenv("REPLAY_ROLLS") == "1"
    val allModels = listOf<Model>(Coast, ClusterSizes(),
        // the vanilla-mimic sim with CAT ships advancing on their closest enemy; the oracles fly the CAT ships
        // (v-oracle) or every ship (v-oracle-all) on their real paths, to tell motion error from damage error
        // REPLAY_SALT=<k>: the vanilla models under roll salt k ([VanillaSimParams.rollSalt]): an independent draw of
        // the sim's own noise, the noise floor of a per-ship comparison; REPLAY_ROLLS=1: real rolls ([VanillaSimParams.realRolls])
        Vanilla(VanillaSimParams(rollSalt = salt, realRolls = rolls)),
        Vanilla(VanillaSimParams(rollSalt = salt, realRolls = rolls), name = "v-oracle", oracle = true),
        Vanilla(VanillaSimParams(rollSalt = salt, realRolls = rolls), name = "v-oracle-all", oracleAll = true),
        // the decision diff (DecisionLog, .devtools/decide): the vanilla sim with every vanilla ship's decisions in the
        // first seconds logged to REPLAY_DECIDE=<file> (REPLAY_DECIDE_UNTIL=<s>, default 3)
        Vanilla(VanillaSimParams(rollSalt = salt, realRolls = rolls), name = "vanilla-decide"),
        // the same with every ship on its real path (v-oracle-all's): decisions on real positions all along
        Vanilla(VanillaSimParams(rollSalt = salt, realRolls = rolls), name = "vanilla-decide-oracle", oracleAll = true),
        // the planner (v3plan12: the golden replays' model, tools/golden), and without the safety margin
        V3Plan(), V3Plan("v3plan12", maxSims = 12), V3Plan("v3plan-nomargin", useMargin = false),
        // re-sims of the published plan under other roll salts: the winner's-curse check
        V3Plan("v3plan12-resim", maxSims = 12, resims = 3),
        // the sim-budget study (BudgetStudy), shipped settings, the reference last
        V3Plan("v3plan12s", maxSims = 12, study = budget), V3Plan("v3plan24s", maxSims = 24, study = budget),
        V3Plan("v3plan48s", maxSims = 48, study = budget), V3Plan("v3plan96s", maxSims = 96, study = budget)) + v4Models() +
        // the executor's parity model, only when asked for by name (REPLAY_MODELS)
        (if (System.getenv("REPLAY_MODELS")?.split(',')?.any { it.trim() == "vanilla-direct" } == true)
            listOf(Vanilla(VanillaSimParams(rollSalt = salt, realRolls = rolls), name = "vanilla-direct", direct = true)) else emptyList())
    // REPLAY_MODELS=name,name runs only those models
    val only = System.getenv("REPLAY_MODELS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
    val models = if (only == null) allModels else allModels.filter { it.name in only }
    // REPLAY_AUDIT=<dir>: the per-shot fire audit of the v-oracle-all model as CSVs there (REPLAY_AUDIT_MODEL to pick another)
    val replayTune = (System.getenv("REPLAY_TUNE") ?: "").trim().split(Regex("\\s+")).mapNotNull { pr ->
        pr.substringAfter('=', "").toFloatOrNull()?.let { pr.substringBefore('=') to it } }
    val auditWriter = System.getenv("REPLAY_AUDIT")?.takeIf { it.isNotBlank() }?.let { AuditWriter(File(it)) }
    if (auditWriter != null) {
        val am = System.getenv("REPLAY_AUDIT_MODEL") ?: "v-oracle-all"
        for (m in models) if (m is Vanilla && m.name == am) m.auditOut = auditWriter
    }
    // model -> group -> horizon index -> sums
    val table = HashMap<String, HashMap<String, Array<Acc>>>()
    var snaps = 0
    // time inside each model's run (CPU of this thread, and wall), reported on stderr so stdout stays comparable
    val cpu = java.lang.management.ManagementFactory.getThreadMXBean()
    val runCpu = HashMap<String, Long>(); val runWall = HashMap<String, Long>()
    var replayChecked = 0; var replayMaxErr = 0f
    val worstN = System.getenv("REPLAY_WORST")?.toIntOrNull() ?: 0
    val worstModel = System.getenv("REPLAY_WORST_MODEL") ?: "v3plan"
    val worst = ArrayList<Array<Any>>()
    // REPLAY_WORST_GROUP=<group prefix> (default CAT), REPLAY_WORST_HULL=1: rank by hull lost by +10 s instead
    val worstGroup = System.getenv("REPLAY_WORST_GROUP") ?: "CAT"
    val worstHull = System.getenv("REPLAY_WORST_HULL") == "1"
    val fireBy = HashMap<String, DoubleArray>(); val fireHull = HashMap<String, String>()
    val sysBy = java.util.TreeMap<String, DoubleArray>()
    val threatIds = java.util.IdentityHashMap<Any, Map<String, String>>()
    val closing = java.util.TreeMap<String, DoubleArray>()
    // REPLAY_SHIPDUMP=<file> (+ REPLAY_SHIPDUMP_IDS=<prefix>,...): one line per ship-snapshot at +10 s (dumpShip)
    val shipDump = System.getenv("REPLAY_SHIPDUMP")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true)) }
    if (shipDump != null) { org.starficz.combataitweaks.sim.SimDebug.detailAll = true; org.starficz.combataitweaks.sim.SimDebug.downRaw = HashMap() }
    val ovlDump = System.getenv("REPLAY_OVLDUMP")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true)) }
    val posDump = System.getenv("REPLAY_POSDUMP")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true)) }
    // REPLAY_FROM=<s>: skip snapshots taken before this game time (the deploy fly-in, controls locked)
    val from = System.getenv("REPLAY_FROM")?.toFloatOrNull() ?: 0f
    // REPLAY_TO=<s>: stop after this game time
    val until = System.getenv("REPLAY_TO")?.toFloatOrNull() ?: Float.MAX_VALUE
    for (arg in args) {
        val folder = File(arg)
        val snapshots = loadSnapshots(folder)
        if (snapshots.isEmpty()) { System.err.println("no snapshots in $arg"); continue }
        val real = Reality(folder)
        for (m in models) if (m is Vanilla) { m.reality = real; m.folder = folder.name }
        for (m in models) if (m is V3Plan) { m.reality = real; m.folder = folder.name }
        for (s in snapshots) {
            if (s.time < from) continue
            if (s.time > until) break
            snaps++
            // REPLAY_DEBUG_SHIP=<id prefix> (+ REPLAY_DEBUG_SNAP=<time>): that ship's weapon states during the sims of
            // that snapshot (SimDebug)
            val dbgSnap = System.getenv("REPLAY_DEBUG_SNAP")?.toFloatOrNull()
            org.starficz.combataitweaks.sim.SimDebug.ship = System.getenv("REPLAY_DEBUG_SHIP")
                ?.takeIf { dbgSnap == null || kotlin.math.abs(s.time - dbgSnap) < 0.05f }
            if (org.starficz.combataitweaks.sim.SimDebug.ship != null) println("debug snapshot %.2f".format(s.time))
            org.starficz.combataitweaks.sim.SimDebug.downRaw?.clear()
            if (shipDump != null) org.starficz.combataitweaks.sim.SimDebug.phaseLog = HashMap()
            if (shipDump != null) org.starficz.combataitweaks.sim.SimDebug.attackLog = HashMap()
            if (shipDump != null) org.starficz.combataitweaks.sim.SimDebug.mvLog = HashMap()
            // the snapshot's game ran under its own tuning: every model's sims run under it (VanillaSim.run applied it
            // per sim until the dev split; an older snapshot without settings keeps the last one's, as it did)
            if (s.settings.isNotEmpty()) Tuning.apply(s.settings)
            // REPLAY_TUNE="key=value ...": overrides over the snapshot's own tuning (a knob the capture recorded)
            for ((k, v) in replayTune) Tuning.set(k, v)
            val forecasts = models.associate { m ->
                val c0 = cpu.currentThreadCpuTime; val w0 = System.nanoTime()
                if (m.name.startsWith("vanilla-decide")) decideBegin()
                val r = m.run(s)
                if (m.name.startsWith("vanilla-decide")) decideEnd(folder.name, s.time)
                runCpu[m.name] = (runCpu[m.name] ?: 0L) + (cpu.currentThreadCpuTime - c0)
                runWall[m.name] = (runWall[m.name] ?: 0L) + (System.nanoTime() - w0)
                m.name to r
            }
            // REPLAY_PAIR=<shooter prefix>,<target prefix>: the two ships' sim distance and flux every 0.5 s against
            // the real ones, per model (a debugging aid for one exchange of fire)
            System.getenv("REPLAY_PAIR")?.split(',')?.takeIf { it.size == 2 }?.let { (pa, pb) ->
                val ia = s.ships.firstOrNull { it.id.startsWith(pa) }?.id
                val ib = s.ships.firstOrNull { it.id.startsWith(pb) }?.id
                if (ia != null && ib != null) for ((mname, fc) in forecasts) {
                    val fa = fc[ia] ?: continue; val fb = fc[ib] ?: continue
                    println("pair $mname snap %.2f: t | sim dist, real dist | sim flux A, real | sim flux B, real | A's facing off the bearing to B, sim / real".format(s.time))
                    var k = 9
                    while (k < fa.x.size) {
                        val t = s.time + (k + 1) * DT
                        val ra = real.at(ia, t); val rb = real.at(ib, t)
                        val sd = hypot(fa.x[k] - fb.x[k], fa.y[k] - fb.y[k])
                        val rd = if (ra != null && rb != null) hypot(ra.x - rb.x, ra.y - rb.y) else Float.NaN
                        fun lv(f: ShipForecast) = f.flux?.get(k)?.let { it / f.maxFlux } ?: Float.NaN
                        fun off(fx: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
                            var d = (Math.toDegrees(kotlin.math.atan2((by - ay).toDouble(), (bx - ax).toDouble())).toFloat() - fx) % 360f
                            if (d > 180f) d -= 360f; if (d < -180f) d += 360f; return d
                        }
                        val so = fa.facing?.let { off(it[k], fa.x[k], fa.y[k], fb.x[k], fb.y[k]) } ?: Float.NaN
                        val ro = if (ra != null && rb != null) off(ra.facing, ra.x, ra.y, rb.x, rb.y) else Float.NaN
                        // each ship's position error, and how far its error lies along the line to the other (+: closer)
                        fun err(fx: Float, fy: Float, r: Reality.Rec?, ox: Float, oy: Float): String {
                            if (r == null) return "   ?    ?"
                            val ex = fx - r.x; val ey = fy - r.y
                            val lx = ox - r.x; val ly = oy - r.y; val ll = kotlin.math.max(1f, hypot(lx, ly))
                            return "%4.0f %+5.0f".format(hypot(ex, ey), (ex * lx + ey * ly) / ll)
                        }
                        val ea = err(fa.x[k], fa.y[k], ra, rb?.x ?: 0f, rb?.y ?: 0f)
                        val eb = err(fb.x[k], fb.y[k], rb, ra?.x ?: 0f, ra?.y ?: 0f)
                        println("  %.1f | %5.0f %5.0f | %.2f %.2f | %.2f %.2f | %4.0f %4.0f | err A %s  B %s".format(t, sd, rd, lv(fa),
                            ra?.let { it.flux / it.maxFlux } ?: Float.NaN, lv(fb), rb?.let { it.flux / it.maxFlux } ?: Float.NaN, so, ro, ea, eb))
                        k += 10
                    }
                }
            }
            // REPLAY_OVLDUMP=<file>: per CAT ship-snapshot, the sim's flux accounting per second (level, hard, shield up,
            // shield flux, own fire, upkeep, raw landed, position) for offline joins against the trace
            ovlDump?.let { w ->
                for ((mname, fc) in forecasts) for (id in s.cat) {
                    val f = fc[id] ?: continue
                    val o = f.outcome ?: continue
                    if (o.shieldUp.isEmpty()) continue
                    val per = (1f / DT).roundToInt()
                    fun sec(a: FloatArray, scale: Float = 1f) = (1..10).joinToString(",") { k -> "%.3f".format(a[minOf(a.size - 1, k * per - 1)] / scale) }
                    val up = (1..10).joinToString(",") { k -> "%.2f".format((((k - 1) * per) until minOf(o.steps, k * per)).count { o.shieldUp[it] }.toFloat() / per) }
                    val xy = (1..10).joinToString(",") { k -> val i = minOf(f.x.size - 1, k * per - 1); "%.0f,%.0f".format(f.x[i], f.y[i]) }
                    w.println("{\"m\":\"$mname\",\"f\":\"${folder.name}\",\"s\":%.2f,\"id\":\"$id\",\"ov\":%.2f,\"mx\":%.0f,\"fx\":[${sec(o.flux, f.maxFlux)}],\"hx\":[${sec(o.hardFlux, f.maxFlux)}],\"up\":[$up],\"sf\":[${sec(o.shieldFlux)}],\"ff\":[${sec(o.fireFlux)}],\"uk\":[${sec(o.upkeepFlux)}],\"raw\":[${f.raw?.let { sec(it) } ?: ""}],\"hl\":[${sec(o.hullLost)}],\"xy\":[$xy]}"
                        .format(s.time, o.overloadStart, f.maxFlux))
                }
                w.flush()
            }
            // REPLAY_POSDUMP=<file>: per model x non-fighter ship x snapshot, sim and real position (and facing) every second to +10 s
            // (null when the trace lacks it), for per-ship position-error rankings offline
            posDump?.let { w ->
                val per = (1f / DT).roundToInt()
                for ((mname, fc) in forecasts) for ((id, f) in fc) {
                    val r0 = real.at(id, s.time) ?: continue
                    if (r0.fighter || (abs(r0.x) > PARKED && abs(r0.y) > PARKED)) continue
                    val pts = (0..10).joinToString(",") { k ->
                        val i = minOf(f.x.size - 1, maxOf(0, k * per - 1)); val r = real.at(id, s.time + k)
                        val sx = if (k == 0) r0.x else f.x[i]; val sy = if (k == 0) r0.y else f.y[i]
                        val sf = if (k == 0) r0.facing else f.facing?.get(i) ?: Float.NaN
                        if (r == null) "[%.0f,%.0f,null,null,%.0f,null]".format(sx, sy, sf) else "[%.0f,%.0f,%.0f,%.0f,%.0f,%.0f]".format(sx, sy, r.x, r.y, sf, r.facing)
                    }
                    val cls = s.ships.firstOrNull { it.id == id }?.hullClass?.name ?: "?"
                    val tg = f.targets?.let { ts -> (0..10).joinToString(",") { k -> ts.getOrNull(maxOf(0, k * per - 1))?.let { "\"${it.take(8)}\"" } ?: "null" } } ?: ""
                    w.println("{\"m\":\"$mname\",\"f\":\"${folder.name}\",\"s\":%.2f,\"id\":\"$id\",\"o\":${f.owner},\"c\":\"$cls\",\"p\":[$pts],\"t\":[$tg]}".format(s.time))
                }
                w.flush()
            }
            // the pipeline check: the replayed current forecast against the game's own plan record of this batch
            val cur0 = forecasts["current"]
            if (cur0 != null) real.plans[(s.time * 100f).roundToInt()]?.let { plan ->
                val cur = cur0
                for ((id, xy) in plan) {
                    val f = cur[id] ?: continue
                    for (k in xy.first.indices) {
                        val i = (k + 1) * 5 - 1
                        if (i >= f.x.size) break
                        replayMaxErr = maxOf(replayMaxErr, hypot(f.x[i] - xy.first[k], f.y[i] - xy.second[k]))
                    }
                }
                replayChecked++
            }
            for ((mname, fc) in forecasts) {
                for ((id, f) in fc) {
                    val r0 = real.at(id, s.time) ?: continue
                    if (r0.fighter) continue
                    // the tuning harness's parked tugs (TuneBattleDriver pins them at (+-PARK, +-PARK) every frame; the sim
                    // doesn't, so they drift ~130 su/s): not part of any battle, left out of every score (n54b: 71 % of
                    // the vanilla closing bias)
                    if (abs(r0.x) > PARKED && abs(r0.y) > PARKED) continue
                    // CAT: the ships CAT flies (the snapshot's own set); other owner-0 ships (phase hulls, dummies)
                    // are flown by vanilla's AI in the game and by the vanilla rules in the sim
                    val group = if (id in s.cat) "CAT " + (r0.st ?: "?") else if (f.owner == 0) "own-vanilla" else "vanilla"
                    val cells = table.getOrPut(mname) { HashMap() }.getOrPut(group) { Array(HORIZONS.size) { Acc() } }
                    shipDump?.let { w -> dumpShip(w, mname, folder.name, s, id, f, r0, real, fc) }
                    val all = table[mname]!!.getOrPut("CAT all") { Array(HORIZONS.size) { Acc() } }
                    for ((hi, h) in HORIZONS.withIndex()) {
                        val i = (h / DT).roundToInt() - 1
                        if (i >= f.x.size) continue
                        val r1 = real.at(id, s.time + h) ?: continue
                        // closing: the sim's position error along the line to the nearest REAL enemy at t + h (+: the sim
                        // ship is that much closer to it), by side, hull class and personality
                        if (kotlin.math.abs(h - 10f) < 0.01f || kotlin.math.abs(h - 5f) < 0.01f) {
                            var best: Reality.Rec? = null; var bd = Float.MAX_VALUE
                            for (oid in fc.keys) {
                                val o = fc[oid]!!; if (o.owner == f.owner || o.owner !in 0..1) continue
                                val ro = real.at(oid, s.time + h) ?: continue
                                if (ro.fighter || (abs(ro.x) > PARKED && abs(ro.y) > PARKED)) continue
                                val dd = hypot(ro.x - r1.x, ro.y - r1.y); if (dd < bd) { bd = dd; best = ro }
                            }
                            best?.let { e ->
                                val lx = e.x - r1.x; val ly = e.y - r1.y; val ll = kotlin.math.max(1f, hypot(lx, ly))
                                val along = ((f.x[i] - r1.x) * lx + (f.y[i] - r1.y) * ly) / ll
                                val cls = s.ships.firstOrNull { it.id == id }?.hullClass?.name ?: "?"
                                val who = if (id in s.cat) "CAT" else if (f.owner == 0) "own-vanilla" else "vanilla " + (s.vanilla[id]?.personality ?: "?")
                                val key = "$mname|${h.toInt()}|$who $cls"
                                val acc = closing.getOrPut(key) { DoubleArray(3) }
                                acc[0] += along.toDouble(); acc[1] += kotlin.math.abs(along).toDouble(); acc[2] += 1.0
                            }
                        }
                        for (c in if (!group.startsWith("CAT")) listOf(cells[hi]) else listOf(cells[hi], all[hi])) {
                            c.n++
                            c.pos += hypot(f.x[i] - r1.x, f.y[i] - r1.y)
                            // nearest enemy, forecast vs real
                            var nf = Float.MAX_VALUE; var nr = Float.MAX_VALUE
                            for ((oid, o) in fc) {
                                if (o.owner == f.owner || o.owner !in 0..1) continue
                                val ro = real.at(oid, s.time + h) ?: continue
                                if (ro.fighter || (abs(ro.x) > PARKED && abs(ro.y) > PARKED)) continue
                                nf = minOf(nf, hypot(o.x[i] - f.x[i], o.y[i] - f.y[i]))
                                nr = minOf(nr, hypot(ro.x - r1.x, ro.y - r1.y))
                            }
                            if (nf < Float.MAX_VALUE) { c.nearN++; c.nearBias += nf - nr; c.nearAbs += abs(nf - nr) }
                            f.flux?.let { fl ->
                                val ff = fl[i] / f.maxFlux; val fr = r1.flux / maxOf(r1.maxFlux, 1f)
                                c.fluxN++; c.fluxBias += ff - fr; c.fluxAbs += abs(ff - fr)
                            }
                            f.hullLost?.let { hl ->
                                val (h1, _) = real.lost(id, s.time, s.time + h)
                                c.hullN++; c.hullF += hl[i]; c.hullR += h1; c.hullAbs += abs(hl[i] - h1)
                                f.armorLost?.let { al ->
                                    val a1 = real.lost(id, s.time, s.time + h).second
                                    c.armorN++; c.armorF += al[i]; c.armorR += a1; c.armorAbs += abs(al[i] - a1)
                                }
                                if (worstN > 0 && worstHull && group.startsWith(worstGroup) && kotlin.math.abs(h - 10f) < 0.01f && mname == worstModel)
                                    worst += arrayOf<Any>(folder.name.substringBefore('-'), s.time, id, hl[i], h1, 0f, 0f)
                            }
                            f.raw?.let { rw ->
                                var rr = 0f
                                for (e in real.hitRaw[id] ?: emptyList<FloatArray>()) if (e[0] > s.time && e[0] <= s.time + h) rr += e[1]
                                c.rawN++; c.rawF += rw[i]; c.rawR += rr; c.rawAbs += abs(rw[i] - rr)
                                // REPLAY_WORST=<n>: the n CAT ship-snapshots whose raw landed by +5 s is most over-predicted
                                if (worstN > 0 && !worstHull && group.startsWith(worstGroup) && kotlin.math.abs(h - 5f) < 0.01f && mname == worstModel)
                                    worst += arrayOf<Any>(folder.name.substringBefore('-'), s.time, id, rw[i], rr, nf, nr)
                            }
                            if (f.fired != null) {
                                var fr = 0f; var lr = 0f
                                // fire records sum the second before them: those inside (t, t + h]
                                for (e in real.fireRec[id] ?: emptyList<FloatArray>()) if (e[0] > s.time + 1f && e[0] <= s.time + h) fr += e[1]
                                for (e in real.landRec[id] ?: emptyList<FloatArray>()) if (e[0] > s.time + 1f && e[0] <= s.time + h) lr += e[1]
                                val from = (1f / DT).roundToInt()
                                var ff = 0f; var lf = 0f
                                for (k in from..i) { ff += f.fired[k]; lf += f.landed?.get(k) ?: 0f }
                                c.fireN++; c.firedF += ff; c.firedR += fr; c.landF += lf; c.landR += lr
                                c.firedAbs += abs(ff - fr); c.landAbs += abs(lf - lr)
                                // per shooter at +10 s: what it fired in the sim and really, and how often (REPLAY_FIREBY).
                                // Once per ship-snapshot: a CAT ship's loop also visits the "all" cell, which used to count
                                // its fire and system uses twice in these totals
                                if (kotlin.math.abs(h - 10f) < 0.01f && c === cells[hi]) {
                                    // system uses in (0, 10]: the sim's vs the real off -> on switches
                                    val sysId = s.ships.firstOrNull { it.id == id }?.system?.id?.takeIf { it.isNotEmpty() }
                                        ?: threatIds.getOrPut(s) { s.fullInputs().shooters.associate { sh -> sh.shipId to (sh.systemThreat?.id ?: sh.system?.id?.takeIf { it.isNotEmpty() } ?: "") } }[id]
                                    if (!sysId.isNullOrEmpty()) {
                                        val recs = real.ships[id]!!
                                        var ru = 0; var prev: Boolean? = null
                                        for (q in recs) {
                                            if (q.t <= s.time) { prev = q.sys; continue }
                                            if (q.t > s.time + h) break
                                            if (q.sys && prev == false) ru++
                                            prev = q.sys
                                        }
                                        // from t = 0: a sim use on the first step is a use (the real side counts switches
                                        // after the snapshot; n54b: the drone strike's step-0 uses were dropped)
                                        val su = f.sysStarts.count { it >= 0f && it <= h }
                                        val acc = sysBy.getOrPut("$mname|$sysId own ${f.owner}${if (id in s.cat) " CAT" else ""}") { DoubleArray(4) }
                                        acc[0] += su.toDouble(); acc[1] += ru.toDouble(); acc[2] += 1.0; acc[3] += abs(su - ru).toDouble()
                                    }
                                    val k = "$mname|$id"
                                    val acc = fireBy.getOrPut(k) { DoubleArray(5) }
                                    acc[0] += ff.toDouble(); acc[1] += fr.toDouble(); acc[2] += 1.0; acc[3] += (r0.flux / kotlin.math.max(1f, r0.maxFlux)).toDouble()
                                    acc[4] += abs(ff - fr).toDouble()
                                    fireHull[id] = (s.ships.firstOrNull { it.id == id }?.hullClass?.name ?: "?") + " own " + f.owner
                                }
                            }
                            // new overloads only: a ship already overloaded at the snapshot counts on neither side
                            // (the sim's overloadStart is a new overload; it used to count in reality)
                            if (!r0.ovl) {
                                val so = f.overloadStart in 0f..h
                                val ro = real.ships[id]!!.any { it.ovl && it.t > s.time && it.t <= s.time + h }
                                c.ovlN++
                                if (so) c.ovlF++
                                if (ro) c.ovlR++
                                if (so != ro) c.ovlMiss++
                            }
                        }
                    }
                }
            }
        }
    }
    auditWriter?.close()
    ovlDump?.close()
    posDump?.close()
    shipDump?.close()
    for (m in models) if (m is V3Plan) m.report()
    for (m in models) if (m is V4Measure) m.report()
    for (m in models) if (m is V4LiveCheck) m.report()
    for (m in models) if (m is ForkCheck) m.report()
    for (m in models) if (m is PlanCheck) m.report()
    for (m in models) if (m is ForkBench) m.report()
    budget.print()
    for (m in models) if (m is ClusterSizes) m.report()
    if (closing.isNotEmpty()) {
        println("closing: the sim's position error along the line to the nearest real enemy (+ = closer), mean / mean abs, n")
        for ((k, v) in closing) println("  %-44s %+6.0f / %5.0f  n %5.0f".format(k, v[0] / v[2], v[1] / v[2], v[2]))
    }
    // per shooter: mean fired over (t+1, t+10] in the sim vs really, the excess summed over its snapshots, largest first
    if (fireBy.isNotEmpty()) for (mname in fireBy.keys.map { it.substringBefore('|') }.distinct()) {
        val rows = fireBy.filterKeys { it.startsWith("$mname|") }.map { (k, v) -> k.substringAfter('|') to v }
        val totF = rows.sumOf { it.second[0] }; val totR = rows.sumOf { it.second[1] }
        val totA = rows.sumOf { it.second[4] }; val totN = rows.sumOf { it.second[2] }
        println("fire by shooter $mname (+10 s window): sim %.0f vs real %.0f total; mean abs error %.0f per ship-snapshot; largest excess first".format(totF, totR, totA / maxOf(1.0, totN)))
        for ((id, v) in rows.sortedByDescending { it.second[0] - it.second[1] }.take(20)) println("  %s %-18s n %4.0f  sim %6.0f real %6.0f per snapshot  abs err %6.0f  excess %7.0f  flux@snap %.2f".format(
            id.take(8), fireHull[id] ?: "?", v[2], v[0] / v[2], v[1] / v[2], v[4] / v[2], v[0] - v[1], v[3] / v[2]))
    }
    if (sysBy.isNotEmpty()) {
        println("system uses within 10 s per ship-snapshot: sim vs real, mean abs error (model|system own side)")
        for ((k, v) in sysBy) println("  %-44s sim %5.2f real %5.2f  n %5.0f  abs %5.2f".format(k, v[0] / v[2], v[1] / v[2], v[2], v[3] / v[2]))
    }
    if (worstN > 0) {
        println(if (worstHull) "worst over-predicted hull lost by +10 s ($worstModel, $worstGroup): folder, snapshot, ship, sim, real"
            else "worst over-predicted raw landed by +5 s ($worstModel, $worstGroup): folder, snapshot, ship, sim, real, sim nearest enemy, real")
        for (w in worst.sortedByDescending { (it[3] as Float) - (it[4] as Float) }.take(worstN))
            println("  %s %.2f %s %.0f %.0f %.0f %.0f".format(w[0], w[1], (w[2] as String).take(8), w[3], w[4], w[5], w[6]))
    }
    for (m in models) runCpu[m.name]?.let { c ->
        System.err.println("timing %s: %d ms cpu, %d ms wall in run, %.2f ms cpu per snapshot".format(
            m.name, c / 1_000_000, (runWall[m.name] ?: 0L) / 1_000_000, c / 1e6 / maxOf(1, snaps)))
    }
    println("$snaps snapshots; replay check on $replayChecked: max position difference from the game's own plan record %.1f".format(replayMaxErr))
    for ((mname, groups) in table.toSortedMap()) {
        println()
        println("== model $mname")
        for ((g, cells) in groups.toSortedMap()) {
            println("  $g")
            for ((hi, h) in HORIZONS.withIndex()) {
                val c = cells[hi]
                if (c.n == 0) continue
                val sb = StringBuilder("    +%4.1fs n=%5d pos err %5.0f".format(h, c.n, c.pos / c.n))
                if (c.nearN > 0) sb.append(" | nearest enemy bias %+5.0f abs %4.0f".format(c.nearBias / c.nearN, c.nearAbs / c.nearN))
                if (c.fluxN > 0) sb.append(" | flux bias %+.2f abs %.2f".format(c.fluxBias / c.fluxN, c.fluxAbs / c.fluxN))
                if (c.hullN > 0) sb.append(" | hull lost f %5.0f r %5.0f abs %5.0f".format(c.hullF / c.hullN, c.hullR / c.hullN, c.hullAbs / c.hullN))
                if (c.armorN > 0) sb.append(" | armor lost f %5.0f r %5.0f abs %5.0f".format(c.armorF / c.armorN, c.armorR / c.armorN, c.armorAbs / c.armorN))
                if (c.rawN > 0) sb.append(" | raw landed f %6.0f r %6.0f abs %6.0f".format(c.rawF / c.rawN, c.rawR / c.rawN, c.rawAbs / c.rawN))
                if (c.fireN > 0) sb.append(" | as shooter: fired f %6.0f r %6.0f abs %6.0f, landed f %6.0f r %6.0f abs %6.0f".format(
                    c.firedF / c.fireN, c.firedR / c.fireN, c.firedAbs / c.fireN, c.landF / c.fireN, c.landR / c.fireN, c.landAbs / c.fireN))
                val on = maxOf(1, c.ovlN)
                sb.append(" | new overload by then f %4.1f%% r %4.1f%% wrong %4.1f%%".format(100.0 * c.ovlF / on, 100.0 * c.ovlR / on, 100.0 * c.ovlMiss / on))
                println(sb)
            }
        }
    }
}
