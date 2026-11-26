package org.starficz.combataitweaks.oracle

// Offline only. A v4 decision's own timeline (the battle harness's REPLAY_BATTLE_TIMELINE): what the published
// intents' planning draws flew, per CAT ship, at every decision point (every RETARGET_STEPS steps, 0.5 s) of the
// horizon: stance as flown (the stand-in's choices and the contingency's back-off included), target, stand-off, bleed,
// and the vent and system starts in each bin; the K draws combined. The world then flies a late plan from its age.

import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.RETARGET_STEPS
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.model.DT

/** One ship's plan in one bin: stance (0 press, 1 hold, 2 back), target id (null: none), stand-off, bleed on, vent and system starts. */
internal class ShipBin(val stance: Int, val target: String?, val standoff: Float, val bleed: Boolean, val vent: Boolean, val sys: Boolean) {
    fun code() = "phb"[stance] + (if (bleed) "B" else "") + (if (vent) "V" else "") + (if (sys) "S" else "") + ":" + (target?.take(8) ?: "-") +
        (if (stance == 1) "@%.0f".format(standoff) else "")
}

/** A decision's timeline: per CAT ship, its bins from the decision's snapshot (step [decStep]). */
internal class PlanTimeline(val decStep: Int, val ships: Map<String, Array<ShipBin>>) {
    val bins: Int get() = ships.values.firstOrNull()?.size ?: 0
}

internal object PlanTimelines {
    const val BIN = RETARGET_STEPS

    /** One draw's bins per ship ([ids]); null where the ship is dead in that bin. */
    private fun draw(world: VanillaSim.Run, policy: CatPolicy, salt: Int, horizon: Int, ids: Collection<String>,
                     prep: ((VanillaSim.Run, Int) -> Unit)?): Pair<Map<String, Array<ShipBin?>>, Map<String, VanillaSim.Result>> {
        val pr = PlanFork.start(world, policy, salt, prep?.let { f -> { r: VanillaSim.Run -> f(r, salt) } })
        val r = pr.run
        val sim = r.sim
        val nb = horizon / BIN
        val agents = sim.agents.filter { it.id in ids }
        val out = agents.associate { it.id to arrayOfNulls<ShipBin>(nb) }
        for (b in 0 until nb) {
            val i = pr.i0 + b * BIN
            if (i >= sim.steps) break
            val vents = agents.map { it.vents.size }; val sys = agents.map { it.sysStarts.size }
            // the bin's first step: its decision point (the stand-in decides at its start)
            r.stepTo(i + 1)
            val time = i * DT
            val st = r.steer
            val sample = agents.map { a ->
                if (!sim.alive(a)) null else Triple(st.flownStance(a, time), st.targetId(a), st.standoffNow(a)) to
                    (st.bleedUntilNow(a, r.catBleed[a.index]) > time)
            }
            r.stepTo(minOf(sim.steps, i + BIN))
            for ((k, a) in agents.withIndex()) {
                val s = sample[k] ?: continue
                out[a.id]!![b] = ShipBin(s.first.first, s.first.second, s.first.third, s.second,
                    a.vents.size > vents[k], a.sysStarts.size > sys[k])
            }
        }
        return out to pr.results(horizon)
    }

    /**
     * The timeline of [policy] (a decision's published intents) from [world] now, its K draws under [salts] (the
     * decision's planning salts: the same sims as its own draws) combined per bin: stance by majority (no majority:
     * the first draw's), target by majority (ties: the first draw's), the stand-off of the first draw flying that
     * stance, bleed, vent and system when at least K/2 + 1 draws did it. Also the draws' results.
     */
    fun record(world: VanillaSim.Run, policy: CatPolicy, salts: List<Int>, horizon: Int, ids: Collection<String>,
               prep: ((VanillaSim.Run, Int) -> Unit)? = null): Pair<PlanTimeline, List<Map<String, VanillaSim.Result>>> {
        val draws = salts.map { draw(world, policy, it, horizon, ids, prep) }
        val nb = horizon / BIN
        val need = salts.size / 2 + 1
        val ships = HashMap<String, Array<ShipBin>>()
        for (id in ids) {
            val bins = ArrayList<ShipBin>()
            var last: ShipBin? = null
            for (b in 0 until nb) {
                val ds = draws.mapNotNull { it.first[id]?.get(b) }
                if (ds.isEmpty()) { last?.let { bins += ShipBin(it.stance, it.target, it.standoff, false, false, false) }; continue }
                val stance = ds.groupingBy { it.stance }.eachCount().let { c -> c.entries.filter { it.value * 2 > ds.size }.map { it.key }.firstOrNull() }
                    ?: ds[0].stance
                val tc = ds.groupingBy { it.target }.eachCount()
                val top = tc.values.max()
                val target = if (tc[ds[0].target] == top) ds[0].target else tc.entries.first { it.value == top }.key
                val standoff = ds.firstOrNull { it.stance == stance }?.standoff ?: 0f
                val bin = ShipBin(stance, target, standoff, ds.count { it.bleed } >= need, ds.count { it.vent } >= need, ds.count { it.sys } >= need)
                bins += bin; last = bin
            }
            if (bins.size == nb) ships[id] = bins.toTypedArray()
        }
        return PlanTimeline(world.next, ships) to draws.map { it.second }
    }
}
