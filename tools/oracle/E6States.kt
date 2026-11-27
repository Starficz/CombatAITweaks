package org.starficz.combataitweaks.oracle

// Offline only (oracle-speed). Mid-battle oracle states from an E6 battle's decision log (REPLAY_BATTLE_LOG of the
// "oracle" arm, exact forecast: no noise or bias): the world rebuilt as OracleBattle builds it and flown under the
// logged decisions (each held one decision interval by the mimic actuator, as the battle flew them), so at every logged
// decision time the world is the battle's own state then. The caller searches there (and can check its decision
// against the logged one: the same search on the same state gives the same action).

import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.Snapshot

internal object E6States {
    /** The log's decisions: step -> (ship id prefix, action names: stance, target id or "-", flux, system). */
    fun parse(dec: File): Map<Int, List<Pair<String, List<String>>>> {
        val out = HashMap<Int, MutableList<Pair<String, List<String>>>>()
        for (l in dec.readLines()) {
            if (!l.startsWith("d ")) continue
            val p = l.split(' ', limit = 4)
            val step = (p[1].toFloat() / DT).roundToInt()
            val rest = p[3]
            val arr = rest.substring(rest.indexOf('[') + 1, rest.indexOf(']')).split(',').map { it.trim().removeSurrounding("\"") }
            out.getOrPut(step) { ArrayList() } += p[2] to arr
        }
        return out
    }

    /** [names] as action codes for [a] in [sim] (OracleOut.name's inverse). */
    fun codes(sim: VanillaSim, names: List<String>): IntArray = intArrayOf(OCode.STANCE.indexOf(names[0]),
        if (names[1] == "-") -1 else sim.agents.indexOfFirst { it.id == names[1] }, OCode.FLUX.indexOf(names[2]), OCode.SYS.indexOf(names[3]))
        .also { c -> require(c.all { it >= -1 } && c[0] >= 0 && c[2] >= 0 && c[3] >= 0) { "E6 log: bad action $names" } }

    /**
     * The battle from [snap0] (world salt [salt], decisions every [every] s, [maxTime] s cap) flown under [dec]'s
     * decisions; at each decision step in [at] (steps) [f] gets the world (at that step, before its decisions are
     * applied), its snapshot and the logged actions (agent -> codes). Returns the step the battle ended.
     */
    fun replay(snap0: Snapshot, salt: Int, dec: File, every: Float, maxTime: Float, at: Set<Int>,
               f: (VanillaSim.Run, Snapshot, Map<Int, IntArray>, Int) -> Unit): Int {
        val log = parse(dec)
        val steps = max(1, (maxTime / DT).roundToInt())
        val worldSnap = Battle.worldSnapshot(snap0, steps, snap0.cat, dropParked = true)
        val world = SimFork.start(worldSnap, VanillaSimParams(rollSalt = salt), MIMIC_POLICY)
        val sim = world.sim
        SimFork.shared(worldSnap)
        val ev = max(1, (every / DT).roundToInt())
        while (world.next < steps) {
            val i = world.next
            if (i % 20 == 0 && Battle.over(sim) != null) return i
            if (i % ev == 0) {
                val acts = LinkedHashMap<Int, IntArray>()
                for ((id8, names) in log[i].orEmpty()) {
                    val a = sim.agents.filter { it.id.take(8) == id8 && it.id in snap0.cat }.singleOrNull() ?: error("E6 log: ship $id8 at step $i")
                    acts[a.index] = codes(sim, names)
                }
                if (i in at) f(world, worldSnap, acts, i)
                for ((k, act) in acts) MimicActuator.apply(world, sim.agents[k], act, i, i + ev)
            }
            world.stepTo(i + 1)
        }
        return steps
    }
}
