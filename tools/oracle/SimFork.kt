package org.starficz.combataitweaks.oracle

// Offline only. Forking a running VanillaSim (docs/oracle-design.md §9.1): a deep copy of the sim and its run in
// progress ([VanillaSim.Run]), sharing the snapshot's graph (read-only to every sim). The fork continues bit-identical
// to the original under the same roll salt ([e1]), or under a new one from the fork step on.

import java.util.Collections
import java.util.IdentityHashMap
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.Snapshot

internal object SimFork {
    /** Each snapshot's graph (a fork shares it), found once per snapshot. */
    private val sharedBy = Collections.synchronizedMap(IdentityHashMap<Snapshot, Set<Any>>())

    fun shared(snap: Snapshot): Set<Any> = sharedBy.getOrPut(snap) { DeepCopy.reachable(snap) }

    /** A run of a new sim of [snap], set up and at step 0. */
    fun start(snap: Snapshot, params: VanillaSimParams = VanillaSimParams(), policy: CatPolicy = CatPolicy()): VanillaSim.Run =
        VanillaSim(snap, params, catPolicy = policy).Run()

    /** Objects the last fork on this thread copied (its cost report). */
    val lastCopied = ThreadLocal.withInitial { 0 }

    /**
     * A deep copy of [run] (its sim with it) at its current step; [salt]: the copy's rolls from now on under that roll
     * salt ([VanillaSimParams.rollSalt]; rolls already drawn, as the per-ship phases and seeds set at the start, stay).
     */
    fun fork(run: VanillaSim.Run, salt: Int? = null): VanillaSim.Run {
        val dc = DeepCopy(shared(run.sim.snap))
        val r = dc.copy(run)
        lastCopied.set(dc.copied)
        if (salt != null) r.sim.params.rollSalt = salt
        return r
    }

    /** Differences between two runs' results (empty: bit-identical), at most [max]. */
    fun diffResults(a: Map<String, VanillaSim.Result>, b: Map<String, VanillaSim.Result>, max: Int = 10): List<String> {
        val out = ArrayList<String>()
        if (a.keys != b.keys) out += "ids differ: ${a.keys - b.keys} / ${b.keys - a.keys}"
        for (id in a.keys.sorted()) {
            val x = a[id] ?: continue; val y = b[id] ?: continue
            for (d in GraphCompare(max).diff(x, y)) { out += "$id: $d"; if (out.size >= max) return out }
        }
        return out
    }

    /** Differences between two runs' whole state graphs (empty: equal), at most [max]. */
    fun diffState(a: VanillaSim.Run, b: VanillaSim.Run, max: Int = 10): List<String> = GraphCompare(max).diff(a, b)

    /** What [e1] found for one fork step. */
    class E1(val at: Int, val results: List<String>, val state: List<String>, val reference: List<String>,
             val copied: Int, val forkMs: Double, val fighters: Int, val missilesLive: Int, val shotsLive: Int) {
        val ok get() = results.isEmpty() && state.isEmpty() && reference.isEmpty()
    }

    /**
     * The fork's proof (E1): for each step of [at], a run to that step is forked; both go on to the horizon's end and
     * must give the same results and the same whole state, and the original the same results as a run never forked.
     */
    fun e1(snap: Snapshot, params: () -> VanillaSimParams, policy: () -> CatPolicy, at: List<Int>): List<E1> {
        val ref = start(snap, params(), policy())
        ref.stepTo(ref.sim.steps)
        val refRes = ref.results()
        return at.map { k ->
            val a = start(snap, params(), policy())
            a.stepTo(k)
            val t0 = System.nanoTime()
            val b = fork(a)
            val ms = (System.nanoTime() - t0) / 1e6
            val copied = lastCopied.get()
            val fighters = a.liveFighters(); val missiles = a.liveMissiles(); val shots = a.liveShots()
            a.stepTo(a.sim.steps); b.stepTo(b.sim.steps)
            val ra = a.results(); val rb = b.results()
            E1(k, diffResults(ra, rb), diffState(a, b), diffResults(refRes, ra), copied, ms, fighters, missiles, shots)
        }
    }
}

/** Live fighters, missiles and shots in flight of a run now (the proof's coverage). */
internal fun VanillaSim.Run.liveFighters(): Int = sim.fighterList.count { !it.dead }
internal fun VanillaSim.Run.liveMissiles(): Int {
    var n = 0
    for (ms in sim.catMissileSims) ms.forEachLive { _, _, _, _, _, _, _, _, _, _, _, _, _, _, _ -> n++ }
    return n
}
internal fun VanillaSim.Run.liveShots(): Int = sim.shotField.capXY.size
