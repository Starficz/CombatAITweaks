package org.starficz.combataitweaks.replay

import java.io.File
import kotlin.math.roundToInt
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.oracle.BanditConfig
import org.starficz.combataitweaks.oracle.MIMIC_POLICY
import org.starficz.combataitweaks.oracle.MimicActuator
import org.starficz.combataitweaks.oracle.OChannel
import org.starficz.combataitweaks.oracle.OCode
import org.starficz.combataitweaks.oracle.OGroup
import org.starficz.combataitweaks.oracle.Oracle
import org.starficz.combataitweaks.oracle.OracleConfig
import org.starficz.combataitweaks.oracle.OracleDecision
import org.starficz.combataitweaks.oracle.OracleOut
import org.starficz.combataitweaks.oracle.OracleSpace
import org.starficz.combataitweaks.oracle.OracleState
import org.starficz.combataitweaks.oracle.SimFork
import org.starficz.combataitweaks.oracle.SnapRoot
import org.starficz.combataitweaks.oracle.SpeedConfig
import org.starficz.combataitweaks.oracle.WorldRoot
import org.starficz.combataitweaks.plan2.FluxUse
import org.starficz.combataitweaks.plan2.Intent
import org.starficz.combataitweaks.plan2.ModelJson
import org.starficz.combataitweaks.plan2.Stance
import org.starficz.combataitweaks.plan2.SysUse
import org.starficz.combataitweaks.plan2.Tactical
import org.starficz.combataitweaks.plan2.TerminalModel
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.Snapshot

/**
 * REPLAY_MODELS=oracle: the tactical oracle (tools/oracle Oracle.kt, docs/oracle-design.md §5-§6) on each trace folder.
 * REPLAY_ORACLE_MODE:
 * - label (default): every REPLAY_ORACLE_EVERY s (2) of snapshots from REPLAY_FROM on, one fleet decision; labels
 *   (OracleOut's format) to REPLAY_ORACLE_OUT (gzip, appended);
 * - study: REPLAY_ORACLE_N engaged states (10) evenly over the battle; per state the E5 measurements: two searches on
 *   disjoint salts (A 10000.., B 20000..) with decisions at every budget of REPLAY_ORACLE_BUDGETS; the world flown 1
 *   interval under A's decision at REPLAY_ORACLE_SC_SIMS (from salt 0, the capture's rolls) and two fresh searches there
 *   (30000.., 40000..); v4's cold decision; the oracle's, v4's and the default joint actions evaluated paired under
 *   REPLAY_ORACLE_EVAL salts (32, 50000..). Lines to REPLAY_ORACLE_OUT;
 * - target: the continuation's own targeting over REPLAY_ORACLE_TSPAN s (60) from each study state (CSV to
 *   REPLAY_ORACLE_OUT);
 * - bench: sim costs at the first study state (stderr).
 * Search knobs: REPLAY_ORACLE_SIMS (2000), _WAVE (16), _DEPTH (3), _INTERVAL (1.5), _HORIZON (10), _GROUPS
 * ("st,tg,fx,sy"), _K0 (2), _WIDEN (0.5), _MINSALTS (8), _Z (3), _UCB (1), _TARGETS (6); REPLAY_ORACLE_ASCAT=<owner>:
 * a vanilla-vs-vanilla capture with that side as CAT's (default 0 when the capture has no CAT ships); REPLAY_WORKERS:
 * threads; REPLAY_ORACLE_VALUE=team: the symmetric team value as the search's objective (default v4's loss-weighted
 * value); REPLAY_V4_TERMINAL: the terminal model (default the shipped one; "none": no terminal value).
 */
fun oracleMain(args: Array<String>) {
    org.starficz.combataitweaks.sim.SimDebug.diagnostics = false
    val mode = System.getenv("REPLAY_ORACLE_MODE") ?: "label"
    val cfg = oracleConfig()
    val term = oracleTerminal()
    val out = System.getenv("REPLAY_ORACLE_OUT")?.takeIf { it.isNotBlank() }?.let { File(it) }
    System.err.println("oracle $mode: ${cfg.describe()} terminal ${term?.name ?: "none"} workers ${System.getenv("REPLAY_WORKERS") ?: "1"}")
    val oracle = Oracle(cfg, v4Pool, term)
    for (arg in args) {
        val folder = File(arg)
        val snaps = loadSnapshots(folder).map { catSide(it) }
        if (snaps.isEmpty()) { System.err.println("no snapshots in $arg"); continue }
        snaps.first().settings.takeIf { it.isNotEmpty() }?.let { Tuning.apply(it) }
        val tag = folder.name.substringBefore('-')
        when (mode) {
            "label" -> label(oracle, cfg, snaps, tag, out)
            "study" -> study(oracle, cfg, snaps, tag, out)
            "target" -> targeting(cfg, snaps, tag, out)
            "bench" -> bench(cfg, snaps)
            "e6" -> e6(oracle, cfg, snaps, folder, out)
            else -> error("REPLAY_ORACLE_MODE $mode")
        }
    }
    oracleDiagOut?.close()
}

/** REPLAY_ORACLE_DIAG=<file>: the search's per-decision diagnostics (OracleOut.diag lines, gzip, appended); null: off. */
internal val oracleDiagOut: java.io.Writer? by lazy { System.getenv("REPLAY_ORACLE_DIAG")?.takeIf { it.isNotBlank() }?.let { OracleOut.gzip(File(it)) } }

private fun writeDiag(tag: String, time: Float, run: String, d: OracleDecision) {
    val w = oracleDiagOut ?: return
    synchronized(w) { OracleOut.diag(w, tag, time, run, d); w.flush() }
}

/**
 * e6 mode: mid-battle states of an E6 oracle battle (exact forecast) rebuilt from its decision log
 * (REPLAY_ORACLE_E6DEC; world salt REPLAY_SALT as the battle's, value REPLAY_ORACLE_VALUE as its): at each battle time of
 * REPLAY_ORACLE_E6AT (s, comma list; rounded to the 1.5 s decisions) the A search (the battle's own planning salts,
 * OracleBattle.SALTS: its final decision must be the logged one, "E6-CHECK") and a B search (20000..) at the budgets of
 * REPLAY_ORACLE_BUDGETS; labels to REPLAY_ORACLE_OUT, diagnostics to REPLAY_ORACLE_DIAG.
 */
private fun e6(oracle: Oracle, cfg: OracleConfig, snaps: List<Snapshot>, folder: File, out: File?) {
    val dec = File(System.getenv("REPLAY_ORACLE_E6DEC") ?: error("REPLAY_ORACLE_E6DEC"))
    val every = 1.5f
    val ev = (every / DT).roundToInt()
    val at = (System.getenv("REPLAY_ORACLE_E6AT") ?: "30,90,150,240").split(',').map { ((it.trim().toFloat() / every).roundToInt() * ev) }.toSet()
    val budgets = (System.getenv("REPLAY_ORACLE_BUDGETS") ?: "256,512,1008,2000").split(',').map { it.trim().toInt() }.toIntArray()
    val salt = worldSalt(System.getenv("REPLAY_SALT")?.toIntOrNull() ?: 0)
    val s0 = snaps.minByOrNull { it.time }!!
    val tag = "e6-" + dec.name.removeSuffix(".dec")
    val w = out?.let { OracleOut.gzip(it) }
    val end = org.starficz.combataitweaks.oracle.E6States.replay(s0, salt, dec, every, 600f, at) { world, ws, logged, i ->
        val t0 = System.nanoTime()
        val root = WorldRoot(world, ws)
        val a = oracle.decide(root, org.starficz.combataitweaks.oracle.OracleBattle.SALTS, budgets)
        val b = oracle.decide(root, 20_000, budgets)
        val mine = a.last().action()
        val same = logged.count { (k, act) -> mine[k]?.contentEquals(act) == true }
        println("E6-CHECK %s t=%.1f same %d/%d (decided %d)".format(tag, i * DT, same, logged.size, mine.size))
        w?.let { x -> for (d in a) OracleOut.write(x, tag, i * DT, "A", d); for (d in b) OracleOut.write(x, tag, i * DT, "B", d); x.flush() }
        writeDiag(tag, i * DT, "A", a.last()); writeDiag(tag, i * DT, "B", b.last())
        System.err.println("e6 %s t=%.1f ships %d clusters %d sims %d/%d wall %.0fs cpuA %.0fs".format(tag, i * DT, a.last().ships.size,
            a.last().state.clusters, a.last().sims, b.last().sims, (System.nanoTime() - t0) / 1e9, a.last().cpuNs / 1e9))
    }
    w?.close()
    println("ORACLE-E6 $tag done end %.1f".format(end * DT))
}

internal fun oracleConfig(): OracleConfig {
    fun f(k: String, d: Float) = System.getenv("REPLAY_ORACLE_$k")?.toFloatOrNull() ?: d
    fun i(k: String, d: Int) = System.getenv("REPLAY_ORACLE_$k")?.toIntOrNull() ?: d
    OracleSpace.maxTargets = i("TARGETS", 6)
    // oracle-speed switches: REPLAY_ORACLE_STOP="eps,z,minSims" (the stopping rule), _FREEZE=1, _PREFDEF=1, _REVIVE=1
    val stop = System.getenv("REPLAY_ORACLE_STOP")?.takeIf { it.isNotBlank() }?.split(',')?.map { it.trim() }
    val speed = SpeedConfig(stop?.getOrNull(0)?.toDouble() ?: -1.0, stop?.getOrNull(1)?.toDouble() ?: 2.0, stop?.getOrNull(2)?.toInt() ?: 0,
        System.getenv("REPLAY_ORACLE_FREEZE") == "1", System.getenv("REPLAY_ORACLE_PREFDEF") == "1")
    return OracleConfig(i("DEPTH", 3), f("INTERVAL", 1.5f), f("HORIZON", 10f), i("SIMS", 2000), i("WAVE", 16),
        BanditConfig(i("K0", 2), f("WIDEN", 0.5f), i("MINSALTS", 8), f("Z", 3f), f("UCB", 1f), System.getenv("REPLAY_ORACLE_REVIVE") == "1"),
        OGroup.parse(System.getenv("REPLAY_ORACLE_GROUPS")),
        team = System.getenv("REPLAY_ORACLE_VALUE") == "team", diag = !System.getenv("REPLAY_ORACLE_DIAG").isNullOrBlank(), speed = speed)
}

internal fun oracleTerminal(): TerminalModel? {
    val p = System.getenv("REPLAY_V4_TERMINAL")
    if (p == "none") return null
    val f = p?.takeIf { it.isNotBlank() }?.let { File(it) } ?: File(System.getProperty("user.dir"), "data/config/combataitweaks/v4/terminal.json")
    return ModelJson.terminal(f.readText(), f.name)
}

/** A capture without CAT ships: REPLAY_ORACLE_ASCAT's side (default 0) as CAT's. */
private fun catSide(s: Snapshot): Snapshot {
    if (s.cat.isNotEmpty()) return s
    return OracleSpace.asCat(s, System.getenv("REPLAY_ORACLE_ASCAT")?.toIntOrNull() ?: 0)
}

private fun label(oracle: Oracle, cfg: OracleConfig, snaps: List<Snapshot>, tag: String, out: File?) {
    val every = System.getenv("REPLAY_ORACLE_EVERY")?.toFloatOrNull() ?: 2f
    val from = System.getenv("REPLAY_FROM")?.toFloatOrNull() ?: 0f
    val w = out?.let { OracleOut.gzip(it) }
    var next = from; var n = 0; var cpu = 0L
    for (s in snaps) {
        if (s.time < next || s.vanilla.isEmpty()) continue
        next = s.time + every - 0.01f
        val d = oracle.decide(SnapRoot(s, cfg.h), 10_000).last()
        n++; cpu += d.cpuNs
        w?.let { OracleOut.write(it, tag, s.time, "L", d) }
        System.err.println("label %s t=%.1f ships %d clusters %d sims %d cpu %.1fs wall %.1fs".format(tag, s.time, d.ships.size, d.state.clusters,
            d.sims, d.cpuNs / 1e9, d.wallNs / 1e9))
    }
    w?.close()
    println("ORACLE-LABEL $tag decisions $n cpu %.0fs".format(cpu / 1e9))
}

/** [n] engaged states (some cluster with an enemy in its fight), evenly over the battle from 15 s after its start. */
internal fun studyStates(snaps: List<Snapshot>, n: Int, cfg: OracleConfig): List<Snapshot> {
    val t0 = snaps.first().time + 15f
    val ok = snaps.filter { s -> s.time >= t0 && s.vanilla.isNotEmpty() &&
        OracleSpace.build(SnapRoot(s, cfg.h).probe(), s.cat).clusterEnemies.any { it.isNotEmpty() } }
    if (ok.size <= n) return ok
    return (0 until n).map { k -> ok[((k + 0.5) * ok.size / n).toInt()] }
}

private fun study(oracle: Oracle, cfg: OracleConfig, snaps: List<Snapshot>, tag: String, out: File?) {
    val n = System.getenv("REPLAY_ORACLE_N")?.toIntOrNull() ?: 10
    val budgets = (System.getenv("REPLAY_ORACLE_BUDGETS") ?: "250,500,1000,2000,4000").split(',').map { it.trim().toInt() }.toIntArray()
    val scBudgets = (System.getenv("REPLAY_ORACLE_SC_SIMS") ?: "500,1000,2000").split(',').map { it.trim().toInt() }.toIntArray()
    val evalN = System.getenv("REPLAY_ORACLE_EVAL")?.toIntOrNull() ?: 32
    val v4 = Tactical(v4Pool, carry = false, model = v4Rollout(), terminal = oracleTerminal())
    val w = out?.let { OracleOut.gzip(it) }
    for (s in studyStates(snaps, n, cfg)) {
        val t0 = System.nanoTime()
        val root = SnapRoot(s, cfg.h)
        val a = oracle.decide(root, 10_000, budgets)
        val b = oracle.decide(root, 20_000, budgets)
        w?.let { x -> for (d in a) OracleOut.write(x, tag, s.time, "A", d); for (d in b) OracleOut.write(x, tag, s.time, "B", d); x.flush() }
        writeDiag(tag, s.time, "A", a.last()); writeDiag(tag, s.time, "B", b.last())
        // REPLAY_ORACLE_ONLY_AB=1: the budget study alone (no self-consistency, no v4, no evaluation)
        if (System.getenv("REPLAY_ORACLE_ONLY_AB") == "1") { System.err.println("study %s t=%.1f AB wall %.0fs".format(tag, s.time, (System.nanoTime() - t0) / 1e9)); continue }
        // (b) self-consistency: the world flown one interval under A's decision at each self-consistency budget, fresh searches there
        for (sb in scBudgets) {
            val dA = a.firstOrNull { it.sims >= sb } ?: a.last()
            val (f1, f2) = afterInterval(oracle, cfg, s, dA, sb)
            w?.let { x -> OracleOut.write(x, tag, s.time, "F$sb", f1); OracleOut.write(x, tag, s.time, "G$sb", f2) }
        }
        // (c) v4's cold decision; the oracle's (A at its top budget), v4's and the default joint actions evaluated paired
        val d4 = v4.run(s)
        val st = a.last().state
        val v4a = v4Action(st, d4.intents)
        val salts = (50_000 until 50_000 + evalN).toList()
        val ev = listOf("oracle" to a.last().action(), "v4" to v4a, "default" to emptyMap())
            .map { (k, act) -> k to oracle.evaluate(root, st, act, salts) }
        w?.let { x -> x.write(evalLine(tag, s.time, st, v4a, ev)); x.write("\n"); x.flush() }
        System.err.println("study %s t=%.1f ships %d clusters %d wall %.0fs cpuA %.0fs".format(tag, s.time, st.ships.size, st.clusters,
            (System.nanoTime() - t0) / 1e9, a.last().cpuNs / 1e9))
    }
    w?.close()
    println("ORACLE-STUDY $tag done")
}

/** The world from [s] (the capture's rolls) flown one interval under [d]'s joint action, then two fresh searches of [sims]. */
private fun afterInterval(oracle: Oracle, cfg: OracleConfig, s: Snapshot, d: OracleDecision, sims: Int): Pair<OracleDecision, OracleDecision> {
    val ws = OracleSpace.withSteps(s, cfg.h + cfg.iv + 20)
    val world = VanillaSim(ws, VanillaSimParams(rollSalt = 0), catPolicy = MIMIC_POLICY).Run()
    for ((agent, act) in d.action()) MimicActuator.apply(world, world.sim.agents[agent], act, 0, cfg.iv)
    world.stepTo(cfg.iv)
    val root = WorldRoot(world, ws)
    return oracle.decide(root, 30_000, intArrayOf(sims)).last() to oracle.decide(root, 40_000, intArrayOf(sims)).last()
}

private fun v4Rollout() = run {
    val p = System.getenv("REPLAY_V4_MODEL")
    val f = p?.takeIf { it.isNotBlank() }?.let { File(it) } ?: File(System.getProperty("user.dir"), "data/config/combataitweaks/v4/rollout-r1.json")
    ModelJson.rollout(f.readText(), f.name)
}

/** v4's intents as oracle actions: press -> PRESS, hold -> OWN (no hold under the mimic), back -> BACK; its target (else the nearest). */
internal fun v4Action(st: OracleState, intents: Map<String, Intent>): Map<Int, IntArray> = st.ships.associate { sp ->
    val i = intents[sp.id] ?: Intent()
    val tg = i.target?.let { id -> st.ids.indexOf(id) }?.takeIf { it >= 0 } ?: sp.nearest
    sp.agent to intArrayOf(
        when (i.stance) { Stance.PRESS -> OCode.PRESS; Stance.HOLD -> OCode.OWN; Stance.BACK -> OCode.BACK },
        tg,
        when (i.flux) { FluxUse.NORMAL -> OCode.NORMAL; FluxUse.BLEED -> OCode.BLEED; FluxUse.VENT -> OCode.VENT },
        if (i.sys == SysUse.USE) OCode.USE else OCode.OWN)
}

private fun evalLine(tag: String, time: Float, st: OracleState, v4a: Map<Int, IntArray>, ev: List<Pair<String, List<DoubleArray>>>): String {
    val sb = StringBuilder()
    sb.append("{\"f\":\"").append(tag).append("\",\"t\":").append(time).append(",\"run\":\"E\",\"clusters\":").append(st.clusters)
    sb.append(",\"ships\":[")
    st.ships.joinTo(sb, ",") { sp ->
        val a = v4a[sp.agent]!!
        "{\"id\":\"${sp.id}\",\"cl\":${sp.cluster},\"cur\":\"${sp.targetIds[sp.current] ?: "-"}\",\"near\":\"${sp.targetIds[sp.nearest] ?: "-"}\"," +
            "\"back\":${if (sp.backing) 1 else 0},\"v4\":[\"${OCode.STANCE[a[0]]}\",\"${if (a[1] >= 0) st.ids[a[1]] else "-"}\",\"${OCode.FLUX[a[2]]}\",\"${OCode.SYS[a[3]]}\"]}"
    }
    sb.append("],\"ev\":{")
    ev.joinTo(sb, ",") { (k, rows) -> "\"$k\":" + rows.joinToString(",", "[", "]") { r -> r.joinToString(",", "[", "]") { "%.1f".format(it) } } }
    sb.append("}}")
    return sb.toString()
}

/** The continuation's own targeting (§6.2 check): every CAT ship's target, nearest enemy and distances every 0.25 s. */
private fun targeting(cfg: OracleConfig, snaps: List<Snapshot>, tag: String, out: File?) {
    val span = System.getenv("REPLAY_ORACLE_TSPAN")?.toFloatOrNull() ?: 60f
    val n = System.getenv("REPLAY_ORACLE_N")?.toIntOrNull() ?: 10
    val w = out?.let { OracleOut.gzip(it) } ?: return
    for (s in studyStates(snaps, n, cfg)) {
        val steps = (span / DT).toInt()
        val run = VanillaSim(OracleSpace.withSteps(s, steps), VanillaSimParams(rollSalt = 0), catPolicy = MIMIC_POLICY).Run()
        val sim = run.sim
        val cat = sim.agents.filter { it.id in s.cat }
        var i = 0
        while (i < steps) {
            run.stepTo(i)
            for (a in cat) {
                if (!sim.alive(a)) continue
                val near = sim.agents.filter { e -> e.owner != a.owner && e.owner in 0..1 && sim.alive(e) }
                    .minByOrNull { e -> Math.hypot((e.body.x - a.body.x).toDouble(), (e.body.y - a.body.y).toDouble()) }
                val t = a.target
                fun d(e: VanillaSim.Agent?) = if (e == null) -1.0 else Math.hypot((e.body.x - a.body.x).toDouble(), (e.body.y - a.body.y).toDouble())
                val tg = if (t >= 0) sim.agents[t] else null
                w.write("%s,%.1f,%.2f,%s,%s,%s,%s,%.0f,%.0f,%d\n".format(tag, s.time, i * DT, a.id, a.ship.hullClass.name,
                    tg?.id ?: (if (a.ftgt >= 0) "F" else "-"), near?.id ?: "-", d(tg), d(near), if (a.backingOff) 1 else 0))
            }
            i += 5
        }
    }
    w.close()
    println("ORACLE-TARGET $tag done")
}

/** Sim costs at the first study state: setup, the prefix of one interval, a whole sample, and a fork at one interval. */
private fun bench(cfg: OracleConfig, snaps: List<Snapshot>) {
    val s = studyStates(snaps, 1, cfg).firstOrNull() ?: return
    val root = SnapRoot(s, cfg.h)
    val mx = java.lang.management.ManagementFactory.getThreadMXBean()
    fun ms(f: () -> Unit): Double { val c = mx.currentThreadCpuTime; f(); return (mx.currentThreadCpuTime - c) / 1e6 }
    val rows = ArrayList<DoubleArray>()
    for (k in 0 until 12) {
        var run: VanillaSim.Run? = null
        val setup = ms { run = root.start(100 + k).run }
        val prefix = ms { run!!.stepTo(cfg.iv) }
        val fork = ms { SimFork.fork(run!!, 200 + k) }
        val rest = ms { run!!.stepTo(cfg.h); run!!.results() }
        if (k >= 2) rows += doubleArrayOf(setup, prefix, fork, rest)
    }
    val m = DoubleArray(4) { c -> rows.sumOf { it[c] } / rows.size }
    println("ORACLE-BENCH t=%.1f ships %d: setup %.1f ms, first interval %.1f ms, fork at the interval %.1f ms, the rest to %.0f s %.1f ms (CPU)".format(
        s.time, s.ships.size, m[0], m[1], m[2], cfg.horizon, m[3]))
}

@Suppress("unused") private val keepOracleImports = listOf(OChannel.STANCE)
