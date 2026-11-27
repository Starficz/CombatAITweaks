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
// REPLAY_ORACLE_VALUE=team: "mean"... are the team value's and "team"/"teamGain" the loss-weighted value's.
// REPLAY_ORACLE_VALUE=lanchester: "mean"... are the Lanchester value's (nats), "team"/"teamGain" the team value's, and
// two more at the end of each arm: the loss-weighted value's mean and paired gain over the best ([...,dropped,net,netGain]);
// its mean, advantage, gain and their SEs to 4 decimals (the others to 1, SEs to 2).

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

    private fun r4(v: Double) = if (v.isNaN() || v.isInfinite()) "null" else ((v * 1e4).roundToLong() / 1e4).toString()

    private fun arm(sp: ShipSpace, g: OGroup, x: ArmLabel): String = "[" + q(g.channels.indices.joinToString("|") { name(sp, g.channels[it], x.codes[it]) }) +
        "," + x.n + "," + x.salts + "," + objective(x) + "," +
        r1(x.team) + "," + r1(x.teamGain) + "," + (if (x.alive) 1 else 0) + "," + x.dropped +
        (if (x.third) "," + r1(x.net) + "," + r1(x.netGain) else "") + "]"

    /** The objective's mean, advantage (SE), gain (SE): damage units to 0.1 (SE 0.01); the Lanchester value's nats to 1e-4. */
    private fun objective(x: ArmLabel): String =
        if (x.third) r4(x.mean) + "," + r4(x.adv) + "," + r4(x.advSe) + "," + r4(x.gain) + "," + r4(x.gainSe)
        else r1(x.mean) + "," + r1(x.adv) + "," + r2(x.advSe) + "," + r1(x.gain) + "," + r2(x.gainSe)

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

    fun gzip(file: java.io.File): Writer = java.io.OutputStreamWriter(java.util.zip.GZIPOutputStream(java.io.FileOutputStream(file, true)), Charsets.UTF_8)
}
