package org.starficz.combataitweaks.sim.vanilla

import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSim.Agent

/**
 * Vanilla's own target for each CAT ship in the sim: the target its shadow BasicShipAI faces and its guns mostly work on
 * (the live frame AI leaves the facing to vanilla, FrameAI.kt Drive.toward). CAT's target still drives the steering.
 *
 * The real ship's vanilla target differs from CAT's 27-39 % of CAT ship-time; 72 % of its landed damage goes to
 * vanilla's target, 18 % to CAT's (base5 traces). The sim faced and fired CAT's target and over-forecast kills (the
 * dig-kills study, 2026-11-20: seeding from the captured target and re-picking with vanilla's pick every 3 s matched
 * the real facing stats and cut the kill over-forecast 621 -> 590).
 *
 * Seeded from the snapshot's captured maneuver target (a live enemy); re-picked with the sim's vanilla target pick
 * ([pickTarget]: the cluster picker, then the fallbacks) every [Tuning.shadowRepick] seconds, and at once when it dies.
 */
internal class ShadowTarget(private val sim: VanillaSim) {
    private val agents = sim.agents
    private val target = IntArray(agents.size) { k ->
        val a = agents[k]
        if (!a.cat) -1 else a.ship.maneuverTargetId?.let { id ->
            agents.indexOfFirst { it.id == id && it.owner != a.owner && it.owner in 0..1 }
        } ?: -1
    }
    private val next = FloatArray(agents.size)

    /** [a]'s vanilla target at [time] (an agent index), else [fallback] (CAT's target) when it has none. */
    fun of(a: Agent, time: Float, fallback: Int): Int {
        val k = a.index
        val cur = target[k]
        val dead = cur < 0 || !sim.alive(agents[cur])
        if (a.info != null && (time >= next[k] || dead)) {
            next[k] = time + Tuning.shadowRepick
            // the first call at t = 0 keeps the captured target (vanilla picked it a moment ago)
            if (time > 0f || dead) {
                val keep = a.target; val keepBad = a.badTarget; val keepPicked = a.picked; val keepF = a.ftgt
                a.picked = true; a.target = if (dead) -1 else cur; a.ftgt = -1
                sim.pickTarget(a, time)
                val p = a.target
                a.target = keep; a.badTarget = keepBad; a.picked = keepPicked; a.ftgt = keepF
                if (p >= 0 && sim.alive(agents[p])) target[k] = p
            }
        }
        val v = target[k]
        return if (v >= 0 && sim.alive(agents[v])) v else fallback
    }
}
