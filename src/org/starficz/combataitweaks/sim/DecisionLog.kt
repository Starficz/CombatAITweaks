package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.vanilla.MV_ESCORT
import org.starficz.combataitweaks.sim.vanilla.MV_MOVE
import org.starficz.combataitweaks.sim.vanilla.MV_RETREAT

// Pure. A debugging aid for the detached runner's decision diff (tools/replay vanilla-decide): every vanilla ship's
// decisions in the first seconds of a sim run, sampled every few steps and at each module evaluation, read only (no
// state is changed, nothing is rolled). Off (null) in the game and in every other run.

object DecisionLog {
    /** The lines of the current run (one JSON object per vanilla ship per sample or event); null: off. Thread-confined. */
    @JvmField var out: StringBuilder? = null
    /** Sample every this many steps (5: 0.25 s, the trace's ship record rate). */
    @JvmField var every = 5
    /** Stop sampling after this many seconds of the run. */
    @JvmField var until = 3f
    /** Also every threat evaluation's entries (kind "the"; REPLAY_DECIDE_THREATS=1): for the entry-by-entry diff. */
    @JvmField var threats = System.getenv("REPLAY_DECIDE_THREATS") == "1"
}

/**
 * [a]'s threat evaluation just ran: every enemy entry it computed (ship within 10,000: id, weight, in-reach weight,
 * reach, passive, hit; fighter within 3,000: id, weight, passive), as the real log's `the` records list them.
 */
internal fun VanillaSim.decisionThreats(a: Agent, time: Float, vs: org.starficz.combataitweaks.sim.vanilla.VsState) {
    val sb = DecisionLog.out ?: return
    if (!DecisionLog.threats || a.cat || !a.aiOn || time > DecisionLog.until) return
    fun r(v: Float) = Math.round(v * 1000f) / 1000f
    sb.append("{\"id\":\"").append(a.id).append("\",\"t\":").append(Math.round(time * 100f) / 100f).append(",\"k\":\"the\",\"e\":[")
    var first = true
    for (e in agents) {
        if (!vs.computed[e.index]) continue
        if (!first) sb.append(','); first = false
        sb.append("[\"").append(e.id).append("\",").append(r(vs.w[e.index])).append(',').append(r(vs.inReach[e.index]))
            .append(',').append(r(vs.reach[e.index])).append(',').append(if (vs.passive[e.index]) 1 else 0)
            .append(',').append(r(vs.hit[e.index])).append(",0,").append(r(dist(a, e))).append(']')
    }
    for (fk in fighterList.indices) {
        if (fk >= vs.fComputed.size || !vs.fComputed[fk]) continue
        if (!first) sb.append(','); first = false
        val f = fighterList[fk]
        sb.append("[\"").append(f.id).append("\",").append(r(vs.fw[fk])).append(",0,").append(r(vs.fReach[fk])).append(',')
            .append(if (vs.fPassive[fk]) 1 else 0).append(",0,1,").append(r(length(f.body.x - a.body.x, f.body.y - a.body.y))).append(']')
    }
    sb.append("]}\n")
}

/** The decision state of every vanilla ship now, as sample kind "S" (step loop, every [DecisionLog.every] steps). */
internal fun VanillaSim.decisionSample(i: Int, time: Float, guns: List<VanillaSim.Gun>) {
    val sb = DecisionLog.out ?: return
    if (i % DecisionLog.every != 0 || time > DecisionLog.until) return
    for (a in agents) {
        if (a.cat || !a.aiOn || !alive(a)) continue
        decisionLine(sb, a, time, "S", guns.firstOrNull { it.id == a.id })
    }
}

/** A module evaluation of [a] just ran ([kind]: pick, vent, repick, slow): its state after it. */
internal fun VanillaSim.decisionEvent(a: Agent, time: Float, kind: String) {
    val sb = DecisionLog.out ?: return
    if (a.cat || !a.aiOn || time > DecisionLog.until) return
    decisionLine(sb, a, time, kind, null)
}

private fun VanillaSim.decisionLine(sb: StringBuilder, a: Agent, time: Float, kind: String, g: VanillaSim.Gun?) {
    val st = a.stepper
    val mv = when (a.mv) {
        MV_RETREAT -> "r"; MV_ESCORT -> "e"; MV_MOVE -> "m"
        else -> if (a.target < 0 && a.ftgt < 0) "-" else if (a.inPursuit) "P" else "s"
    }
    // (a fighter by its id, as the real log names it: "ftr" never matched, so every kept fighter target read as a switch)
    // BasicShipAI.target (the logged `tg`), not the strafe's re-picked one
    val ac = if (a.aiTarget == -9) org.starficz.combataitweaks.sim.vanilla.tgtCode(a) else a.aiTarget
    val tg = if (ac >= 0) agents[ac].id else if (ac < -1) fighterList[-2 - ac].id else ""
    sb.append("{\"id\":\"").append(a.id).append("\",\"t\":").append(Math.round(time * 100f) / 100f)
        .append(",\"k\":\"").append(kind).append("\",\"mv\":\"").append(mv).append("\",\"tg\":\"").append(tg).append('"')
    fun b(k: String, v: Boolean) { sb.append(",\"").append(k).append("\":").append(if (v) 1 else 0) }
    fun f(k: String, v: Float) { sb.append(",\"").append(k).append("\":").append(Math.round(v * 100f) / 100f) }
    b("bo", a.backingOff); b("B", time < a.backOffFlagUntil); b("P", a.pursuing)
    b("vt", st?.venting == true); b("ov", (st?.overloadLeft ?: 0f) > 0f); b("sh", st?.shieldUp == true); b("ph", a.phased)
    sb.append(",\"ns\":").append(a.sysStarts.size).append(",\"sd\":").append(a.sideCentroid).append(",\"so\":").append(a.orbitSide)
        .append(",\"cm\":").append(a.cmdMask)
    b("dg", a.inDanger); b("cr", a.crowded)
    // HAS_INCOMING_DAMAGE: the ship's own eval's (I) and the shield eval's (Is)
    a.vs?.let { b("I", it.hasIncoming); b("Is", it.hasIncomingShield) }
    f("fx", a.flux()); f("hf", a.hard()); f("rg", a.range); f("th", a.threat); f("hT", a.highT)
    if (a.target >= 0) f("d", dist(a, agents[a.target]))
    if (g != null) {
        b("F", g.volley.noFlux)
        val at = g.atk
        val ap = if (at.group < 0 || at.group >= at.groups.size || at.groups[at.group].isEmpty()) "-"
            else "F" + g.shooter.weapons[at.groups[at.group][0]].group
        sb.append(",\"ap\":\"").append(ap).append('"')
        if (at.group >= 0 && g.planAgent >= 0) sb.append(",\"at\":\"").append(agents[g.planAgent].id).append('"')
    }
    sb.append("}\n")
}
