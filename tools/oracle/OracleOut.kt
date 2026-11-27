package org.starficz.combataitweaks.oracle

// Offline only. The oracle's labels on disk (docs/oracle-design.md §5.7): one JSON line per (state, ship, budget), gzip.
//   {"f":folder,"t":snapshot time,"run":tag,"sims":n,"cpu":CPU s of the fleet decision,"id":ship,"cl":cluster,
//    "a":[stance,target,flux,system],            the final joint action (names; target: enemy id, "-" its own pick)
//    "plan":[[...],[...]],                        the planned action at each later decision point along the chosen branch
//    "g":[{"k":"st","n":[{"d":depth,"v":visits,"b":best arm,"arms":[[value,n,salts,mean,adv,advSe,gain,gainSe,team,teamGain,alive,dropped],...]}, ...]}, ...]}
// Per group, "n" holds the root node, then the node under each chosen arm (the branch's later decision points). Per arm:
// its value (channel names, "|" between a group's channels), visits, salts, mean value, paired advantage over the node
// (and its standard error), paired gain over the node's best (and its standard error), mean team value, paired team gain
// over the best, live (1) or dropped by the race (0), and the node's visits when it was dropped (-1).

import java.io.Writer
import kotlin.math.roundToLong

internal object OracleOut {
    fun name(sp: ShipSpace, ch: Int, code: Int): String = when (OChannel.entries[ch]) {
        OChannel.STANCE -> OCode.STANCE.getOrElse(code) { "?" }
        OChannel.TARGET -> if (code < 0) "-" else sp.targetIds[code] ?: "#$code"
        OChannel.FLUX -> OCode.FLUX.getOrElse(code) { "?" }
        OChannel.SYS -> OCode.SYS.getOrElse(code) { "?" }
    }

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    private fun r1(v: Double) = if (v.isNaN() || v.isInfinite()) "null" else ((v * 10.0).roundToLong() / 10.0).toString()
    private fun r2(v: Double) = if (v.isNaN() || v.isInfinite()) "null" else ((v * 100.0).roundToLong() / 100.0).toString()

    fun action(sp: ShipSpace, a: IntArray): String = a.indices.joinToString(",", "[", "]") { q(name(sp, it, a[it])) }

    private fun arm(sp: ShipSpace, g: OGroup, x: ArmLabel): String = "[" + q(g.channels.indices.joinToString("|") { name(sp, g.channels[it], x.codes[it]) }) +
        "," + x.n + "," + x.salts + "," + r1(x.mean) + "," + r1(x.adv) + "," + r2(x.advSe) + "," + r1(x.gain) + "," + r2(x.gainSe) + "," +
        r1(x.team) + "," + r1(x.teamGain) + "," + (if (x.alive) 1 else 0) + "," + x.dropped + "]"

    fun ship(sb: StringBuilder, folder: String, time: Float, tag: String, d: OracleDecision, s: ShipLabel) {
        val sp = s.space
        sb.append("{\"f\":").append(q(folder)).append(",\"t\":").append(time).append(",\"run\":").append(q(tag))
            .append(",\"sims\":").append(d.sims).append(",\"cpu\":").append(r2(d.cpuNs / 1e9)).append(",\"id\":").append(q(sp.id))
            .append(",\"cl\":").append(sp.cluster).append(",\"a\":").append(action(sp, s.action))
            .append(",\"plan\":").append(s.plan.joinToString(",", "[", "]") { p -> if (p.any { it == -9 }) "null" else action(sp, p) })
            .append(",\"g\":[")
        for ((gi, gl) in s.groups.withIndex()) {
            if (gi > 0) sb.append(',')
            sb.append("{\"k\":").append(q(gl.group.key)).append(",\"n\":[")
            for ((ni, n) in gl.nodes.withIndex()) {
                if (ni > 0) sb.append(',')
                sb.append("{\"d\":").append(n.depth).append(",\"v\":").append(n.visits).append(",\"b\":").append(n.best).append(",\"arms\":[")
                n.arms.joinTo(sb, ",") { arm(sp, gl.group, it) }
                sb.append("]}")
            }
            sb.append("]}")
        }
        sb.append("]}")
    }

    /** Every ship of [d] as one line each. */
    fun write(w: Writer, folder: String, time: Float, tag: String, d: OracleDecision) {
        val sb = StringBuilder(4096)
        for (s in d.ships) { sb.setLength(0); ship(sb, folder, time, tag, d, s); w.write(sb.toString()); w.write("\n") }
    }

    /**
     * The decision's diagnostics (oracle-speed, OracleDiag) as one JSON line: {"f","t","run","sims","cpu" (sample thread
     * CPU s),"proc" (process CPU s),"gc" (GC s),"wall","stop" (budget | settled),"waves","ph":{phase: wall s summed over
     * threads, "n": samples},"bk":{bookkeeping: wall s},"sw": samples' wall s,"ships":[{"id","cl","g":[{"k","arms":[names],
     * "size","added","alive","dropped","rev","frz" (sims when frozen, -1),"deep" (nodes below),"deepV","n":[visits per arm],
     * "drop":[visits at the drop per arm],"b":label best,"tr":[per wave [best, live, explored, [[arm, gain on best, se, salts],...]]]}]}]}
     */
    fun diag(w: Writer, folder: String, time: Float, tag: String, d: OracleDecision) {
        val x = d.diag ?: return
        val sb = StringBuilder(1 shl 16)
        fun s(ns: Long) = r2(ns / 1e9)
        sb.append("{\"f\":").append(q(folder)).append(",\"t\":").append(time).append(",\"run\":").append(q(tag))
            .append(",\"sims\":").append(d.sims).append(",\"cpu\":").append(s(d.cpuNs)).append(",\"proc\":").append(s(x.procCpu))
            .append(",\"gc\":").append(r2(x.gcMs / 1e3)).append(",\"wall\":").append(s(x.wall)).append(",\"stop\":").append(q(x.stopped))
            .append(",\"waves\":").append(x.waves).append(",\"clusters\":").append(d.state.clusters).append(",\"ph\":{")
        OracleDiag.PHASES.forEachIndexed { i, n -> sb.append(q(n)).append(':').append(s(x.phases[i])).append(',') }
        sb.append("\"n\":").append(x.phases[OracleDiag.PHASES.size]).append("},\"bk\":{")
        sb.append(OracleDiag.BOOK.indices.joinToString(",") { q(OracleDiag.BOOK[it]) + ":" + s(x.book[it]) }).append("},\"sw\":").append(s(x.sampleWall))
        sb.append(",\"ships\":[")
        val byShip = x.nodes.groupBy { it.ship }
        for ((si, sl) in d.ships.withIndex()) {
            if (si > 0) sb.append(',')
            val sp = sl.space
            sb.append("{\"id\":").append(q(sp.id)).append(",\"cl\":").append(sp.cluster).append(",\"g\":[")
            byShip[si].orEmpty().forEachIndexed { k, n ->
                if (k > 0) sb.append(',')
                val gl = sl.groups[n.group]
                val names = gl.nodes[0].arms.map { a -> gl.group.channels.indices.joinToString("|") { name(sp, gl.group.channels[it], a.codes[it]) } }
                sb.append("{\"k\":").append(q(gl.group.key)).append(",\"arms\":").append(names.joinToString(",", "[", "]") { q(it) })
                    .append(",\"size\":").append(n.size).append(",\"added\":").append(n.added).append(",\"alive\":").append(n.alive)
                    .append(",\"dropped\":").append(n.dropped).append(",\"rev\":").append(n.revived).append(",\"frz\":").append(n.frozenAt)
                    .append(",\"deep\":").append(n.deepNodes).append(",\"deepV\":").append(n.deepVisits)
                    .append(",\"n\":").append(n.n.joinToString(",", "[", "]")).append(",\"drop\":").append(n.droppedAt.joinToString(",", "[", "]"))
                    .append(",\"b\":").append(gl.nodes[0].best).append(",\"tr\":[").append(n.trace).append("]}")
            }
            sb.append("]}")
        }
        sb.append("]}\n")
        w.write(sb.toString())
    }

    fun gzip(file: java.io.File): Writer = java.io.OutputStreamWriter(java.util.zip.GZIPOutputStream(java.io.FileOutputStream(file, true)), Charsets.UTF_8)
}
