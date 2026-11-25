package org.starficz.combataitweaks.replay

import java.io.File
import org.starficz.combataitweaks.config.V4Tuning
import org.starficz.combataitweaks.plan.SysAction
import org.starficz.combataitweaks.plan2.Intent
import org.starficz.combataitweaks.plan2.ModelJson
import org.starficz.combataitweaks.plan2.Tactical
import org.starficz.combataitweaks.plan2.V4Live
import org.starficz.combataitweaks.sim.motion.Pursuit
import org.starficz.combataitweaks.sim.model.Snapshot

/**
 * The in-game v4 path's offline check (model "v4-live"; docs/v4-design.md §12): on each captured snapshot, the game's
 * code path ([V4Live] with its models read by the game's reader, [ModelJson], from REPLAY_V4_MODEL / REPLAY_V4_TERMINAL)
 * decides and publishes, and [V4Measure]'s own v4 (a [Tactical] warm, salts 1..K, models through V4Models.kt's
 * offline reader) decides on the same snapshot. Checks per snapshot:
 * - models: the two readers' arrays bit-identical (once);
 * - intents: the same published intents, sims and planning draws;
 * - orders: each ship's live orders against the sim's reading of the same intents ([org.starficz.combataitweaks.plan2.Options.policy]):
 *   retreat, bleed, vent, system, target (pinned, else the nearest), range (approach + stand-off).
 * Wall time of each live decision (REPLAY_WORKERS threads: the game's Tuning.workers). One line per snapshot to stderr
 * ("v4live"), the totals at the end ([report]). REPLAY_V4LIVE_NOREF=1: the live path alone (timing runs).
 */
class V4LiveCheck : Model {
    override val name = "v4-live"
    private var lastTime = Float.MAX_VALUE
    private val noRef = System.getenv("REPLAY_V4LIVE_NOREF") == "1"
    private val mFile = System.getenv("REPLAY_V4_MODEL")?.takeIf { it.isNotBlank() }?.let { File(it) }
    private val tFile = System.getenv("REPLAY_V4_TERMINAL")?.takeIf { it.isNotBlank() }?.let { File(it) }
    private val state by lazy {
        val mf = mFile ?: error("v4-live needs REPLAY_V4_MODEL and REPLAY_V4_TERMINAL")
        val tf = tFile ?: error("v4-live needs REPLAY_V4_TERMINAL")
        val offM = loadRolloutModel(mf); val offT = loadTerminalModel(tf)
        val gm = ModelJson.rollout(mf.readText(), mf.name); val gt = ModelJson.terminal(tf.readText(), tf.name)
        val same = offM.mean.contentEquals(gm.mean) && offM.std.contentEquals(gm.std) && offM.stanceB.contentEquals(gm.stanceB) &&
            offM.fluxB.contentEquals(gm.fluxB) && offM.sysW.contentEquals(gm.sysW) && offM.sysB == gm.sysB &&
            offM.cMean.contentEquals(gm.cMean) && offM.cStd.contentEquals(gm.cStd) && offM.candW.contentEquals(gm.candW) &&
            offM.stanceW.size == gm.stanceW.size && offM.stanceW.indices.all { offM.stanceW[it].contentEquals(gm.stanceW[it]) } &&
            offM.fluxW.size == gm.fluxW.size && offM.fluxW.indices.all { offM.fluxW[it].contentEquals(gm.fluxW[it]) } &&
            offT.mean.contentEquals(gt.mean) && offT.std.contentEquals(gt.std) && offT.w.contentEquals(gt.w) && offT.b == gt.b && offT.scale == gt.scale
        System.err.println("v4live models: game reader " + (if (same) "IDENTICAL" else "DIFFERENT") + " to the offline reader")
        modelsSame = same
        // V4Measure's tac (Replay.kt): carry, salts from 1, the offline models; the live one: the game's defaults
        Pair(Tactical(v4Pool, model = offM, terminal = offT).also { it.switchModel = replaySwitchModel },
            V4Live(Tactical(v4Pool, model = gm, terminal = gt, carry = !cold).also { it.switchModel = replaySwitchModel }, every = 0f))
    }
    private var modelsSame = false

    // --- the in-game back-off study (2026-11-25, scratchpad v4-debug) ---
    /** REPLAY_V4LIVE_DUMP=<file>: per snapshot the published and start intents, and the game's held intents at t and t + 2 s. */
    private val dumpW = System.getenv("REPLAY_V4LIVE_DUMP")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true), true) }
    /** REPLAY_V4LIVE_REPEAT=<n>: n warm searches per snapshot (the game's denser decision chain on a frozen state). */
    private val repeat = System.getenv("REPLAY_V4LIVE_REPEAT")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
    /** REPLAY_V4LIVE_COLD=1: the live path's search cold (carry false). */
    private val cold = System.getenv("REPLAY_V4LIVE_COLD") == "1"
    /** REPLAY_V4LIVE_TRACE=<trace folder>: the game's own v4 intents (the CAT ship records' "v4" token), for the dump and seeding. */
    private val game by lazy { System.getenv("REPLAY_V4LIVE_TRACE")?.takeIf { it.isNotBlank() }?.let { GameIntents(File(it)) } }
    /** REPLAY_V4LIVE_SEEDGAME=1: each search starts from the game's held intents at the snapshot (not the replay's own chain). */
    private val seedGame = System.getenv("REPLAY_V4LIVE_SEEDGAME") == "1"
    /**
     * REPLAY_V4LIVE_FORECAST=pub|game: the model's forecast (the main table, REPLAY_SHIPDUMP / POSDUMP): a salt-0 sim
     * of the published intents, or of the game's held intents at the snapshot (what the game flew next); unset: none.
     * With "game" and REPLAY_V4LIVE_NOSEARCH=1 no search runs.
     */
    private val forecast = System.getenv("REPLAY_V4LIVE_FORECAST")?.takeIf { it.isNotBlank() }
    private val noSearch = System.getenv("REPLAY_V4LIVE_NOSEARCH") == "1"
    // totals: snapshots, intents equal, draws equal, ship-snapshots, orders mismatches, intents differing (ship-snapshots)
    private val tot = IntArray(6)
    private val ms = ArrayList<Float>()
    private val sims = ArrayList<Int>()

    override fun run(s: Snapshot): Map<String, ShipForecast> {
        if (s.vanilla.isEmpty() || s.cat.isEmpty()) return emptyMap()
        val (ref, live) = state
        if (s.time < lastTime) { ref.reset(); live.tac.reset() }
        lastTime = s.time
        val g0 = game?.at(s, s.time); val g2 = game?.at(s, s.time + 2f)
        if (noSearch && forecast == "game") {
            val opts = org.starficz.combataitweaks.plan2.Options.build(s)
            opts.model = live.tac.model; opts.terminal = live.tac.terminal; opts.switchModel = live.tac.switchModel
            val gi = opts.ships.keys.associateWith { opts.normalize(it, g0?.get(it)) }
            dumpW?.println(liveLine(s, gi, gi, g0, g2, 0))
            return v4ForecastsOf(org.starficz.combataitweaks.sim.VanillaSim(s, org.starficz.combataitweaks.sim.VanillaSimParams(), catPolicy = opts.policy(gi)).run())
        }
        val t0 = System.nanoTime()
        var d = if (seedGame && g0 != null) live.tac.run(s, g0) else live.decide(s)
        for (r in 1 until repeat) d = live.tac.run(s)
        ms += (System.nanoTime() - t0) / 1e6f
        sims += d.sims
        dumpW?.println(liveLine(s, d.intents, d.start, g0, g2, d.sims))
        if (noRef) {
            System.err.println("v4live %.2f cat %d sims %d ms %.0f".format(s.time, d.options.ships.size, d.sims, ms.last()))
            val fi = when (forecast) { "pub" -> d.intents; "game" -> d.options.ships.keys.associateWith { d.options.normalize(it, g0?.get(it)) }; else -> null }
                ?: return emptyMap()
            return v4ForecastsOf(org.starficz.combataitweaks.sim.VanillaSim(s, org.starficz.combataitweaks.sim.VanillaSimParams(), catPolicy = d.options.policy(fi)).run())
        }
        val lo = live.orders(s, org.starficz.combataitweaks.plan.CatShield.INCOMING_BIN, 16)!!
        val dr = ref.run(s)
        tot[0]++
        val eq = d.intents == dr.intents
        if (eq) tot[1]++
        if (d.draws.contentEquals(dr.draws) && d.startDraws.contentEquals(dr.startDraws) && d.sims == dr.sims) tot[2]++
        tot[5] += d.intents.keys.union(dr.intents.keys).count { d.intents[it] != dr.intents[it] }
        // the orders against the sim's reading of the same intents (fresh: age 0)
        val opts = d.options
        val pol = opts.policy(d.intents)
        val byId = s.ships.associateBy { it.id }
        var bad = 0
        val why = ArrayList<String>()
        for ((id, o) in opts.ships) {
            tot[3]++
            val x = lo.ships[id]
            val i = d.intents[id] ?: Intent()
            val tgt = i.target ?: o.nearest
            if (x == null) { if (tgt != null) { bad++; why += "$id missing" }; continue }
            val stand = pol.intents?.standoff(id) ?: 0f
            val range = Pursuit.approachDistance(byId[id]!!, byId[x.target]!!.collisionRadius) + stand
            val sysP = pol.sysOrder(id)?.action ?: SysAction.HOLD
            val checks = listOf(
                "back" to (x.back == (pol.retreatAt(id) <= 0f)),
                "bleed" to (x.bleed == pol.bleed(id)),
                "vent" to (x.vent == pol.ventsNow(id)),
                "sys" to (x.sys.action == sysP),
                "target" to (x.target == (pol.intents?.pinned(id) ?: o.nearest)),
                "range" to (x.range == range),
                "intent" to (x.intent == i))
            val fails = checks.filter { !it.second }.map { it.first }
            if (fails.isNotEmpty()) { bad++; why += id.take(6) + ":" + fails.joinToString("/") }
        }
        tot[4] += bad
        System.err.println("v4live %.2f cat %d intents %s draws %s sims %d ms %.0f orders-bad %d %s".format(s.time, opts.ships.size,
            if (eq) "same" else "DIFF", if (d.draws.contentEquals(dr.draws)) "same" else "DIFF", d.sims, ms.last(), bad, why.joinToString(" ")))
        return emptyMap()
    }

    private fun codes(m: Map<String, Intent>?) = m?.entries?.sortedBy { it.key }?.joinToString(",") { "\"" + it.key.take(8) + "\":\"" + it.value.code() + "\"" } ?: ""

    private fun liveLine(s: Snapshot, pub: Map<String, Intent>, start: Map<String, Intent>, g0: Map<String, Intent>?, g2: Map<String, Intent>?, sims: Int) =
        "{\"t\":%.2f,\"n\":%d,\"sims\":%d,\"pub\":{%s},\"start\":{%s},\"g0\":{%s},\"g2\":{%s}}".format(s.time, pub.size, sims,
            codes(pub), codes(start), codes(g0), codes(g2))

    fun report() {
        if (ms.isEmpty()) return
        val sorted = ms.sorted()
        fun q(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
        System.err.println(("v4-live: %d snapshots; models %s; intents same %d, draws same %d; ship-snapshots %d, intents differing %d, " +
            "orders mismatches %d; live decision wall ms mean %.0f p50 %.0f p90 %.0f max %.0f; sims mean %.1f (v4Sims %.0f, workers %s)").format(
            tot[0], if (modelsSame) "identical" else "DIFFERENT", tot[1], tot[2], tot[3], tot[5], tot[4], ms.average(), q(0.5), q(0.9),
            sorted.last(), sims.average(), V4Tuning.v4Sims, System.getenv("REPLAY_WORKERS") ?: "1"))
    }
}

/**
 * The game's v4 intents from a trace folder: per CAT ship record (own 0) the "v4 <stance><flux><sys>:<target8>" token
 * the frame AI's search field carries (Planner.planV4). [at]: each CAT ship's first record in [t, t + 0.35] s.
 */
class GameIntents(folder: File) {
    private class Rec(val t: Float, val code: String)
    private val byShip = HashMap<String, ArrayList<Rec>>()
    private val pat = Regex("v4 ([phb])(@[0-9.]+)?([nbv])([hu]):(\\S+)")
    private val v3Re = Regex("\"v3\":\"([^\"]*)\"")
    private val idRe = Regex("\"id\":\"([^\"]+)\"")
    private val tRe = Regex("\"t\":([0-9.]+)")
    init {
        val files = folder.listFiles { f -> f.name.startsWith("part_") && f.name.endsWith(".data") }?.sortedBy { it.name } ?: emptyList()
        for (f in files) f.forEachLine { line ->
            if (!line.startsWith("{\"k\":\"ship\"") || !line.contains("\"own\":0,")) return@forEachLine
            val v3 = v3Re.find(line)?.groupValues?.get(1) ?: return@forEachLine
            val m = pat.find(v3) ?: return@forEachLine
            val id = idRe.find(line)?.groupValues?.get(1) ?: return@forEachLine
            val t = tRe.find(line)?.groupValues?.get(1)?.toFloatOrNull() ?: return@forEachLine
            byShip.getOrPut(id) { ArrayList() } += Rec(t, m.groupValues[1] + m.groupValues[3] + m.groupValues[4] + ":" + m.groupValues[5])
        }
        for (l in byShip.values) l.sortBy { it.t }
    }
    fun at(s: Snapshot, t: Float): Map<String, Intent>? {
        val out = HashMap<String, Intent>()
        for (id in s.cat) {
            val r = byShip[id]?.firstOrNull { it.t >= t - 0.01f && it.t <= t + 0.35f } ?: continue
            val c = r.code
            val stance = org.starficz.combataitweaks.plan2.Stance.entries.first { it.code == c.substring(0, 1) }
            val flux = org.starficz.combataitweaks.plan2.FluxUse.entries.first { it.code == c.substring(1, 2) }
            val sys = org.starficz.combataitweaks.plan2.SysUse.entries.first { it.code == c.substring(2, 3) }
            val tp = c.substringAfter(':')
            val target = if (tp == "-") null else s.ships.firstOrNull { it.id.startsWith(tp) && it.owner != 0 }?.id
            out[id] = Intent(stance, target, flux, sys)
        }
        return out.takeIf { it.isNotEmpty() }
    }
}
