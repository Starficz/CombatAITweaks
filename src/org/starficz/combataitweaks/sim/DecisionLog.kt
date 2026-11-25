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
}

/** The decision state of every vanilla ship now, as sample kind "S" (step loop, every [DecisionLog.every] steps). */
internal fun VanillaSim.decisionSample(i: Int, time: Float, guns: List<VanillaSim.Gun>) {
    val sb = DecisionLog.out ?: return
    if (i % DecisionLog.every != 0 || time > DecisionLog.until) return
    for (a in agents) {
        if (a.cat || a.info == null || !alive(a)) continue
        decisionLine(sb, a, time, "S", guns.firstOrNull { it.id == a.id })
    }
}

/** A module evaluation of [a] just ran ([kind]: pick, vent, repick, slow): its state after it. */
internal fun VanillaSim.decisionEvent(a: Agent, time: Float, kind: String) {
    val sb = DecisionLog.out ?: return
    if (a.cat || a.info == null || time > DecisionLog.until) return
    decisionLine(sb, a, time, kind, null)
}

private fun VanillaSim.decisionLine(sb: StringBuilder, a: Agent, time: Float, kind: String, g: VanillaSim.Gun?) {
    val st = a.stepper
    val mv = when (a.mv) {
        MV_RETREAT -> "r"; MV_ESCORT -> "e"; MV_MOVE -> "m"
        else -> if (a.target < 0 && a.ftgt < 0) "-" else if (a.inPursuit) "P" else "s"
    }
    // (a fighter by its id, as the real log names it: "ftr" never matched, so every kept fighter target read as a switch)
    val tg = if (a.target >= 0) agents[a.target].id else if (a.ftgt >= 0) fighterList[a.ftgt].id else ""
    sb.append("{\"id\":\"").append(a.id).append("\",\"t\":").append(Math.round(time * 100f) / 100f)
        .append(",\"k\":\"").append(kind).append("\",\"mv\":\"").append(mv).append("\",\"tg\":\"").append(tg).append('"')
    fun b(k: String, v: Boolean) { sb.append(",\"").append(k).append("\":").append(if (v) 1 else 0) }
    fun f(k: String, v: Float) { sb.append(",\"").append(k).append("\":").append(Math.round(v * 100f) / 100f) }
    b("bo", a.backingOff); b("B", time < a.backOffFlagUntil); b("P", a.pursuing)
    b("vt", st?.venting == true); b("ov", (st?.overloadLeft ?: 0f) > 0f); b("sh", st?.shieldUp == true); b("ph", a.phased)
    sb.append(",\"ns\":").append(a.sysStarts.size).append(",\"sd\":").append(a.sideCentroid).append(",\"so\":").append(a.orbitSide)
    b("dg", a.inDanger); b("cr", a.crowded)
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
