package org.starficz.combataitweaks.plan2

// Pure: no game API. v4's tactical layer in the game (docs/v4-design.md §6, §12): the live planner (planner Planner)
// runs [V4Live.decide] on the search thread and [V4Live.orders] on the planner thread for every snapshot; the replay's
// "v4-live" check runs both on one thread, on captured snapshots.

import kotlin.math.max
import kotlin.math.roundToInt
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.config.V4Tuning
import org.starficz.combataitweaks.plan.SysAction
import org.starficz.combataitweaks.plan.SysOrder
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.motion.Pursuit
import org.starficz.combataitweaks.sim.model.Snapshot

/**
 * One CAT ship's orders on a snapshot, read from its held intent as the sim flies the intent's first window
 * ([Options.policy]): [target] (the intent's, else the nearest enemy now), [range] (its approach range on that target
 * plus the hold stance's stand-off), [back] (the back-off stance: retreat), [bleed] (seconds the shield stays down from
 * this snapshot), [vent] (vent now), [sys] (the mobility system order, issued once per decision), [incoming] (the
 * decision's forecast raw landing on it per bin from this snapshot).
 */
class LiveShip(val intent: Intent, val target: String, val range: Float, val back: Boolean, val bleed: Float,
               val vent: Boolean, val sys: SysOrder, val incoming: FloatArray?,
               /**
                * A timed back-off's retreat time as the frame AI reads it (game time; NEVER: none): the decision's
                * snapshot time + [Intent.backAt] + [Tuning.retreatBuffer], since the frame AI retreats once the
                * published time is within the buffer (FrameAI.move) and the sim retreats at exactly backAt.
                */
               val retreatAt: Float = org.starficz.combataitweaks.sim.model.NEVER)

/** Every CAT ship's [LiveShip] on one snapshot; [fresh]: the first publication of its decision (made at [decisionTime]). */
class LiveOrders(val snapTime: Float, val decisionTime: Float, val fresh: Boolean, val ships: Map<String, LiveShip>)

/**
 * v4 in the game: a [Tactical] search every [every] game seconds at most, its published intents held in between.
 * [decide] and [orders] may run on two threads (one each): the held decision is swapped whole.
 */
class V4Live(val tac: Tactical, private val every: Float = V4Tuning.v4Every) {
    /** A decision as held: its intents, snapshot time, the hold stance's stand-offs and the first draw's raw per ship. */
    private class Held(val intents: Map<String, Intent>, val time: Float, val standoff: Map<String, Float>,
                       val raw: Map<String, FloatArray>)

    @Volatile private var held: Held? = null
    /** Decisions made, and the last one's sims. */
    @Volatile var decisions = 0
        private set
    @Volatile var lastSims = 0
        private set

    // the planner thread's own: which decision it last published, and the snapshot time it first did
    private var pubHeld: Held? = null
    private var pubFirst = 0f

    /** [h] is of another battle or round than [snap]: time went back, or none of its ships is CAT's in [snap]. */
    private fun stale(h: Held, snap: Snapshot) = snap.time < h.time || h.intents.keys.none { it in snap.cat }

    /** A search is due on [snap]: none yet, a new battle or round ([stale]), or [every] s since the last one's snapshot. */
    fun due(snap: Snapshot): Boolean {
        val h = held ?: return true
        return stale(h, snap) || snap.time - h.time >= every - 1e-4f
    }

    /** The tactical search on [snap] (the search thread); its intents are held from now on. A new battle or round starts cold. */
    fun decide(snap: Snapshot): Decision {
        held?.let { if (stale(it, snap)) tac.reset() }
        val d = tac.run(snap)
        val stand = HashMap<String, Float>()
        for ((id, i) in d.intents) if (i.stance == Stance.HOLD) d.options.ships[id]?.standoff(i.target)?.let { stand[id] = it }
        held = Held(HashMap(d.intents), snap.time, stand, d.finalDraws.firstOrNull()?.raw ?: emptyMap())
        lastSims = d.sims
        decisions++
        return d
    }

    /**
     * The held intents as orders on [snap] (the planner thread); null before the first decision. [bin]: seconds per
     * incoming bin, [nBins] of them.
     */
    fun orders(snap: Snapshot, bin: Float, nBins: Int): LiveOrders? {
        val h = held ?: return null
        if (stale(h, snap)) return null
        val fresh = h !== pubHeld
        if (fresh) { pubHeld = h; pubFirst = snap.time }
        val age = snap.time - pubFirst
        val opts = Options.build(snap)
        val byId = snap.ships.associateBy { it.id }
        val per = (bin / DT).toInt().coerceAtLeast(1)
        val shift = max(0, ((snap.time - h.time) / DT).roundToInt())
        val out = HashMap<String, LiveShip>()
        for ((id, o) in opts.ships) {
            val me = byId[id] ?: continue
            val was = h.intents[id] ?: Intent()
            // a target no longer alive: its nearest, pressing (the stand-off was for that target)
            val alive = was.target?.takeIf { it in o.enemies }
            val i = if (was.target != null && alive == null) was.copy(target = null, stance = if (was.stance == Stance.HOLD) Stance.PRESS else was.stance) else was
            val target = i.target ?: o.nearest ?: continue
            val tgt = byId[target] ?: continue
            val standoff = if (i.stance == Stance.HOLD) h.standoff[id] ?: 0f else 0f
            val range = Pursuit.approachDistance(me, tgt.collisionRadius) + standoff
            val bleed = if (i.flux == FluxUse.BLEED) max(0f, V4Tuning.v4Bleed - age) else 0f
            val vent = i.flux == FluxUse.VENT && age <= Tuning.maxVentAge
            val sys = SysOrder(if (i.sys == SysUse.USE) SysAction.USE else SysAction.HOLD, pubFirst)
            val retreatAt = if (i.stance != Stance.BACK && i.backAt > 0f) h.time + i.backAt + Tuning.retreatBuffer
                else org.starficz.combataitweaks.sim.model.NEVER
            out[id] = LiveShip(i, target, range, i.stance == Stance.BACK, bleed, vent, sys,
                h.raw[id]?.let { incomingBins(it, shift, per, nBins) }, retreatAt)
        }
        return LiveOrders(snap.time, h.time, fresh, out)
    }

    companion object {
        /**
         * Raw landing per bin of [per] steps from step [shift] on, from a cumulative per-step raw (VanillaSim.Result.rawAll),
         * as the v3 planner bins its orders' forecast; bins past the run's end are 0.
         */
        fun incomingBins(raw: FloatArray, shift: Int, per: Int, nBins: Int): FloatArray {
            val bins = FloatArray(nBins)
            for (k in 0 until nBins) {
                val end = minOf(raw.size - 1, shift + (k + 1) * per - 1)
                val start = shift + k * per - 1
                if (end < 0 || start >= raw.size - 1) break
                bins[k] = raw[end] - (if (start >= 0) raw[start] else 0f)
            }
            return bins
        }
    }
}
