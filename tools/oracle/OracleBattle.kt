package org.starficz.combataitweaks.oracle

// Offline only. The battle harness's "oracle" arm (docs/oracle-design.md §9.2, E6 later): the CAT side flown by the
// vanilla mimic, every [Battle.Config.every] s the tactical oracle decides on the world now (its samples planning forks
// of the world, [WorldRoot]) and its root joint action is flown until the next decision ([MimicActuator]).

import java.io.PrintWriter
import kotlin.math.max
import kotlin.math.roundToInt
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.Snapshot

internal object OracleBattle {
    /** Planning salts of every decision (disjoint from the world's: 0, 1000 + k). */
    const val SALTS = 10_000

    fun run(snap0: Snapshot, cfg: Battle.Config, log: PrintWriter?): Battle.Summary {
        val oracle = cfg.oracle ?: error("battle arm oracle: no oracle")
        val mx = java.lang.management.ManagementFactory.getThreadMXBean()
        val cpu0 = mx.currentThreadCpuTime
        val wall0 = System.nanoTime()
        val steps = max(1, (cfg.maxTime / DT).roundToInt())
        val side = if (cfg.side >= 0) cfg.side else snap0.ships.firstOrNull { it.id in snap0.cat }?.owner ?: 0
        val worldSnap = Battle.worldSnapshot(snap0, steps, snap0.cat, dropParked = true)
        val world = SimFork.start(worldSnap, VanillaSimParams(rollSalt = cfg.salt), MIMIC_POLICY)
        val sim = world.sim
        SimFork.shared(worldSnap)
        // the forecast's own error (Battle's: the world's bias, each planning fork's bias and noise seeded by the world's
        // salt, the sample's salt and the decision step: every sample of a wave meets the same noise); none by default
        cfg.bias.toWorld(world)
        val err = cfg.noise.on || cfg.bias.on
        val prep: ((org.starficz.combataitweaks.sim.VanillaSim.Run, Int) -> Unit)? = if (!err) null else { r, salt ->
            cfg.bias.toPlanner(r); cfg.noise.apply(r, (cfg.salt * 7919L + salt) * 1_000_003L + r.next) }
        val every = max(1, (cfg.every / DT).roundToInt())
        val ownIdx = sim.agents.filter { it.owner == side }.map { it.index }
        val backNow = HashMap<Int, Boolean>()
        val bins = java.util.TreeMap<Int, IntArray>()
        var decisions = 0; var backN = 0; var shipN = 0; var flownN = 0; var endStep = steps; var oracleCpu = 0L; var sims = 0L
        while (world.next < steps) {
            val i = world.next
            if (i % 20 == 0 && Battle.over(sim) != null) { endStep = i; break }
            if (i % every == 0) {
                val d = oracle.decide(WorldRoot(world, worldSnap, prep), SALTS).last()
                decisions++; oracleCpu += d.cpuNs; sims += d.sims
                backNow.clear()
                for (s in d.ships) {
                    val a = sim.agents[s.space.agent]
                    MimicActuator.apply(world, a, s.action, i, i + every)
                    backNow[a.index] = s.action[OChannel.STANCE.ordinal] == OCode.BACK
                    log?.println("d %.2f %s %s %d".format(i * DT, a.id.take(8), OracleOut.action(s.space, s.action), if (backNow[a.index]!!) 1 else 0))
                }
                for (k in ownIdx) {
                    val a = sim.agents[k]
                    if (!sim.alive(a)) continue
                    val back = backNow[k] ?: a.backingOff
                    shipN++; if (back) backN++
                    // flown: vanilla's own back-off as the mimic flies it (BACK's flag, or its own rules under OWN)
                    if (a.backingOff) flownN++
                    bins.getOrPut(((i * DT) / 30f).toInt() * 30) { IntArray(2) }.let { it[0]++; if (back) it[1]++ }
                }
            }
            world.stepTo(i + 1)
        }
        if (world.next >= steps) endStep = steps
        val loser = Battle.over(sim)
        val winner = when (loser) { null -> "none"; side -> "enemy"; else -> "player" }
        val res = world.results()
        val cpu = (mx.currentThreadCpuTime - cpu0) / 1e9
        return Battle.Summary(endStep * DT, winner, Battle.sideEnd(sim, res, side, endStep - 1), Battle.sideEnd(sim, res, 1 - side, endStep - 1),
            decisions, if (shipN > 0) backN.toFloat() / shipN else 0f, bins.map { (t, c) -> t to c[1].toFloat() / max(1, c[0]) }, cpu).also { s ->
            s.wallS = (System.nanoTime() - wall0) / 1e9
            s.extra = " flownBack=%.3f oracle: sims=%d cpu=%.0fs %s%s".format(if (shipN > 0) flownN.toFloat() / shipN else 0f, sims, oracleCpu / 1e9, oracle.cfg.describe(),
                if (err) " noise[${cfg.noise}] bias[${cfg.bias}]" else "")
        }
    }
}
