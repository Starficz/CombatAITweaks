package org.starficz.combataitweaks.oracle

// Offline only. The draft-3 search's per-decision log (brief B scope 10): one JSON line per fight decision, gzip like
// the O2 labels (OracleOut.kt):
//   {"k":"dec","t":time,"fight":n,"ships":[ids],"enemies":[ids],"cfg":describe,
//    "assign":{"cands":[{"l":label,"tg":{ship:enemy},"steps":[[ship,enemy,value,gap],...]}...],"chosen":label},
//    "release":[{"id":ship,"danger":x,"end":won|lost|tie|budget,"gain":g,"se":s,"salts":n,"kept":0|1}...],
//    "lines":[{"id":ship,"released":0|1,"ranks":[...],"root":[dir names in order],"allowed":[...],"veto":{dir:why},
//              "races":[[node,rank,end,gain,se,salts,sims],...]}...],
//    "bandits":[{"id":ship,"node":d,"ch":channel,"best":arm,"arms":[[arm,n,salts,mean,adv,advSe,gain,gainSe],...]}...],
//    "probes":[{"id":ship,"dirs":[[dir,mean,gain,se,salts,deathShare,vetoed,why],...]}...],
//    "value":[mean,se,salts],
//    "passes":[{"n":pass,"dirty":[items dirty at its start],"changes":[accepted changes]},...],"stop":converged|budget|passes,
//    "diag":{"sims":n,"cpu":{"fork":s,"sim":s,"value":s,"book":s},"stops":[[what,end,margin,se,salts,state],...]}}
// Every race's stop (clear winner, clearly worse, tie, or the budget out with the winner uncertain: margin ± SE, the
// channel and the state type) is in "diag.stops", always on. Salvo tests are their own lines ([SalvoLog]).

import java.io.Writer
import kotlin.math.roundToLong

/** One race's stop, for the budget study (brief B "stop reasons at every real decision"). */
internal class Stop(val what: String, val end: RaceEnd, val margin: Double, val se: Double, val salts: Int, val state: String)

/** One bandit node's summary: its channel, best arm and arms (from [OBandit]). */
internal class BanditLog(val ship: String, val node: Int, val channel: String, val best: String, val arms: List<ArmRow>) {
    class ArmRow(val arm: String, val n: Int, val salts: Int, val mean: Double, val adv: Double, val advSe: Double, val gain: Double, val gainSe: Double)
}

/** One ship's line. */
internal class LineLog(val ship: String, val released: Boolean, val ranks: IntArray, val rootOrder: IntArray, val allowed: IntArray,
                       val vetoes: Map<Int, Veto>, val races: List<LineRace>)

/** One release test. */
internal class ReleaseLog(val ship: String, val danger: Double, val end: RaceEnd, val gain: Double, val se: Double, val salts: Int, val kept: Boolean)

/** One ship's probe results. */
internal class ProbeLog(val ship: String, val results: List<Probes.Result>)

/** CPU split of a decision, nanoseconds. */
internal class CpuSplit(var fork: Long = 0L, var sim: Long = 0L, var value: Long = 0L, var book: Long = 0L)

internal class DecisionLog(
    val time: Float, val fight: Int, val ships: List<String>, val enemies: List<String>, val cfg: String,
    /** Candidates with their targets as (ship id -> enemy id) and steps as ids. */
    val cands: List<Pair<Assignment, Pair<List<String>, List<String>>>>, val chosen: String,
    val releases: List<ReleaseLog>, val lines: List<LineLog>, val bandits: List<BanditLog>, val probes: List<ProbeLog>,
    val value: Paired, val sims: Int, val cpu: CpuSplit, val stops: List<Stop>,
    /** The passes: each one's dirty items at its start and its accepted changes; the fight's stop (converged / budget / passes). */
    val passes: List<PassLog> = emptyList(), val stop: String = "",
) {
    fun json(): String {
        val sb = StringBuilder(4096)
        sb.append("{\"k\":\"dec\",\"t\":").append(time).append(",\"fight\":").append(fight)
            .append(",\"ships\":").append(SearchLog.ids(ships)).append(",\"enemies\":").append(SearchLog.ids(enemies))
            .append(",\"cfg\":").append(SearchLog.q(cfg))
        sb.append(",\"assign\":{\"cands\":[")
        cands.forEachIndexed { k, (a, ids) ->
            if (k > 0) sb.append(',')
            val (sIds, eIds) = ids
            sb.append("{\"l\":").append(SearchLog.q(a.label)).append(",\"tg\":{")
            a.target.indices.joinTo(sb, ",") { i -> SearchLog.q(sIds[i]) + ":" + SearchLog.q(eIds.getOrElse(a.target[i]) { "-" }) }
            sb.append("},\"steps\":[")
            a.steps.joinTo(sb, ",") { s -> "[" + SearchLog.q(sIds[s.ship]) + "," + SearchLog.q(eIds.getOrElse(s.enemy) { "-" }) + "," +
                SearchLog.r(s.value, 1) + "," + SearchLog.r(s.gap, 1) + "]" }
            sb.append("]}")
        }
        sb.append("],\"chosen\":").append(SearchLog.q(chosen)).append("}")
        sb.append(",\"release\":[")
        releases.joinTo(sb, ",") { r -> "{\"id\":" + SearchLog.q(r.ship) + ",\"danger\":" + SearchLog.r(r.danger, 4) + ",\"end\":\"" + r.end.key +
            "\",\"gain\":" + SearchLog.r(r.gain, 4) + ",\"se\":" + SearchLog.r(r.se, 4) + ",\"salts\":" + r.salts + ",\"kept\":" + (if (r.kept) 1 else 0) + "}" }
        sb.append("],\"lines\":[")
        lines.joinTo(sb, ",") { l -> lineJson(l) }
        sb.append("],\"bandits\":[")
        bandits.joinTo(sb, ",") { b -> "{\"id\":" + SearchLog.q(b.ship) + ",\"node\":" + b.node + ",\"ch\":" + SearchLog.q(b.channel) + ",\"best\":" +
            SearchLog.q(b.best) + ",\"arms\":[" + b.arms.joinToString(",") { a -> "[" + SearchLog.q(a.arm) + "," + a.n + "," + a.salts + "," +
            SearchLog.r(a.mean, 4) + "," + SearchLog.r(a.adv, 4) + "," + SearchLog.r(a.advSe, 4) + "," + SearchLog.r(a.gain, 4) + "," +
            SearchLog.r(a.gainSe, 4) + "]" } + "]}" }
        sb.append("],\"probes\":[")
        probes.joinTo(sb, ",") { p -> "{\"id\":" + SearchLog.q(p.ship) + ",\"dirs\":[" + p.results.joinToString(",") { r -> "[\"" + Dir.NAMES[r.dir] +
            "\"," + SearchLog.r(r.mean, 4) + "," + SearchLog.r(r.gain, 4) + "," + SearchLog.r(r.se, 4) + "," + r.salts + "," +
            SearchLog.r(r.deathShare, 2) + "," + (if (r.vetoed) 1 else 0) + ",\"" + r.why + "\"]" } + "]}" }
        sb.append("],\"value\":[").append(SearchLog.r(value.mean, 4)).append(",").append(SearchLog.r(value.se, 4)).append(",").append(value.n).append("]")
        sb.append(",\"passes\":[")
        passes.joinTo(sb, ",") { p -> "{\"n\":" + p.pass + ",\"dirty\":" + SearchLog.ids(p.dirty) + ",\"changes\":" + SearchLog.ids(p.changes) + "}" }
        sb.append("],\"stop\":").append(SearchLog.q(stop))
        sb.append(",\"diag\":{\"sims\":").append(sims).append(",\"cpu\":{\"fork\":").append(SearchLog.r(cpu.fork / 1e9, 3))
            .append(",\"sim\":").append(SearchLog.r(cpu.sim / 1e9, 3)).append(",\"value\":").append(SearchLog.r(cpu.value / 1e9, 3))
            .append(",\"book\":").append(SearchLog.r(cpu.book / 1e9, 3)).append("},\"stops\":[")
        stops.joinTo(sb, ",") { s -> "[" + SearchLog.q(s.what) + ",\"" + s.end.key + "\"," + SearchLog.r(s.margin, 4) + "," + SearchLog.r(s.se, 4) +
            "," + s.salts + "," + SearchLog.q(s.state) + "]" }
        sb.append("]}}")
        return sb.toString()
    }

    private fun lineJson(l: LineLog): String {
        val sb = StringBuilder(256)
        sb.append("{\"id\":").append(SearchLog.q(l.ship)).append(",\"released\":").append(if (l.released) 1 else 0)
            .append(",\"ranks\":").append(l.ranks.joinToString(",", "[", "]"))
            .append(",\"root\":").append(l.rootOrder.joinToString(",", "[", "]") { "\"" + Dir.NAMES[it] + "\"" })
            .append(",\"allowed\":").append(l.allowed.joinToString(",", "[", "]") { "\"" + Dir.NAMES[it] + "\"" })
            .append(",\"veto\":{").append(l.vetoes.entries.filter { it.value != Veto.NONE }.sortedBy { it.key }
                .joinToString(",") { "\"" + Dir.NAMES[it.key] + "\":\"" + it.value.key + "\"" }).append("}")
            .append(",\"races\":[").append(l.races.joinToString(",") { r -> "[" + r.node + "," + r.rank + ",\"" + r.end.key + "\"," +
                SearchLog.r(r.gain, 4) + "," + SearchLog.r(r.se, 4) + "," + r.salts + "," + r.sims + "]" }).append("]}")
        return sb.toString()
    }
}

internal object SearchLog {
    fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    fun ids(xs: List<String>) = xs.joinToString(",", "[", "]") { q(it) }

    /** [v] to [d] decimals; null for NaN or infinite. */
    fun r(v: Double, d: Int): String {
        if (v.isNaN() || v.isInfinite()) return "null"
        var p = 1.0; repeat(d) { p *= 10.0 }
        return ((v * p).roundToLong() / p).toString()
    }

    fun write(w: Writer, line: String) { w.write(line); w.write("\n") }
}

/**
 * The training labels (decision O1): the O2 label line per (state, ship) plus the new fields. One JSON line each:
 *   {"k":"label","t":time,"cl":fight,"sims":n,"id":ship,"a":[move,target,cover,fire,flux,system],
 *    "plan":[[rank,cover,fire,flux,system] per later node],"ranks":[...],"released":0|1,
 *    "line":[[node,rank,end,gain,se,salts,sims],...],"ch":[{"n":node,"c":channel,"cur":value,"arms":[[value,end,gain,se,salts],...]},...]}
 */
internal object SearchLabels {
    fun lines(t: Float, s: FightSetup, p: FightProc, actions: Map<String, org.starficz.combataitweaks.plan.DirectAction>, sims: Int): List<String> =
        s.ids.indices.map { k ->
            val id = s.ids[k]; val sp = p.plan.ships[k]; val x = actions[id]
            val sb = StringBuilder(512)
            sb.append("{\"k\":\"label\",\"t\":").append(t).append(",\"cl\":").append(s.index).append(",\"sims\":").append(sims)
                .append(",\"id\":").append(SearchLog.q(id)).append(",\"a\":")
            if (x == null) sb.append("null") else sb.append("[\"").append(x.move.name).append("\",").append(SearchLog.q(x.target ?: "-")).append(",\"")
                .append(x.cover.name).append("\",\"").append(x.fire.name).append("\",\"").append(x.flux.name).append("\",").append(if (x.system) 1 else 0).append("]")
            sb.append(",\"plan\":[")
            (1 until sp.nodes).joinTo(sb, ",") { d -> "[" + sp.ranks[d] + ",\"" + sp.cover[d].name + "\",\"" + sp.fire[d].name + "\",\"" + sp.flux[d].name + "\"," +
                (if (sp.sys[d]) 1 else 0) + "]" }
            sb.append("],\"ranks\":").append(sp.ranks.joinToString(",", "[", "]")).append(",\"released\":").append(if (sp.released) 1 else 0)
            sb.append(",\"line\":[")
            p.lineRaces[k].joinTo(sb, ",") { r -> "[" + r.node + "," + r.rank + ",\"" + r.end.key + "\"," + SearchLog.r(r.gain, 4) + "," + SearchLog.r(r.se, 4) + "," +
                r.salts + "," + r.sims + "]" }
            sb.append("],\"ch\":[")
            p.chanRaces.filter { it.ship == k }.joinTo(sb, ",") { c -> "{\"n\":" + c.node + ",\"c\":\"" + c.chan.key + "\",\"cur\":\"" + c.chan.name(c.current) +
                "\",\"arms\":[" + c.alts.indices.joinToString(",") { j -> "[\"" + c.chan.name(c.alts[j]) + "\",\"" + c.ends[j].key + "\"," +
                SearchLog.r(c.gains[j].mean, 4) + "," + SearchLog.r(c.gains[j].se, 4) + "," + c.gains[j].n + "]" } + "]}" }
            sb.append("]}")
            sb.toString()
        }
}
