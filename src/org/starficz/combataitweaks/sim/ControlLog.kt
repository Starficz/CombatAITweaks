package org.starficz.combataitweaks.sim

// Pure. The learner's per-frame records from the sim (docs/v4-design.md §8.1 pipeline step 1; plan ControlRecord):
// every combat ship's state features, its intent and the commands it flew, every STEER_STEPS steps. Off unless the
// run's CatPolicy carries a log (the replay's REPLAY_V4_CTRLLOG); reads only, changes nothing in the run.

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.ControlFeatures
import org.starficz.combataitweaks.plan.ControlRecord
import org.starficz.combataitweaks.plan.STEER_STEPS
import org.starficz.combataitweaks.plan.Thrust
import org.starficz.combataitweaks.sim.model.DT

/** Raw history slots per ship (one per logged step: the last second at [STEER_STEPS] = 0.25 s). */
private const val RAW_SLOTS = 4

internal class ControlLogger(private val sim: VanillaSim, private val policy: CatPolicy, private val sink: (ControlRecord) -> Unit) {
    private val n = sim.agents.size
    private val vx0 = FloatArray(n); private val vy0 = FloatArray(n); private val f0 = FloatArray(n)
    private val sys0 = IntArray(n); private val vent0 = BooleanArray(n)
    private val raw = FloatArray(n * RAW_SLOTS)
    private val tmp = FloatArray(2)

    /** The state before step [i]'s decisions and movement. */
    fun before(i: Int) {
        if (i % STEER_STEPS != 0) return
        for (a in sim.agents) {
            val k = a.index
            vx0[k] = a.body.vx; vy0[k] = a.body.vy; f0[k] = a.body.facing
            sys0[k] = a.sysStarts.size; vent0[k] = a.venting()
        }
    }

    /** After step [i]'s movement: one record per live ship with an AI (CAT's or the mimic's). */
    fun after(i: Int, time: Float, steer: VanillaSim.CatSteering) {
        if (i % STEER_STEPS != 0) return
        val slot = (i / STEER_STEPS) % RAW_SLOTS
        for (a in sim.agents) {
            val k = a.index
            val old = raw[k * RAW_SLOTS + slot]
            raw[k * RAW_SLOTS + slot] = a.rawAllSum
            if (!sim.alive(a) || (a.info == null && !a.cat) || a.owner !in 0..1) continue
            sink(record(a, time, steer, if (i >= RAW_SLOTS * STEER_STEPS) a.rawAllSum - old else a.rawAllSum))
        }
    }

    private fun record(a: VanillaSim.Agent, time: Float, steer: VanillaSim.CatSteering, rawLast: Float): ControlRecord {
        val k = a.index
        val steered = steer.steers(a)
        val catShip = a.id in sim.snap.cat
        val tgt = if (steered) steer.targetIndex(a) else a.target
        val stance = when {
            steered -> if (steer.mode(a, time) == org.starficz.combataitweaks.plan.SteerMode.RETREAT) 2 else 0
            else -> if (a.backingOff) 2 else 0
        }
        val l = a.lim
        val thrust = Thrust.choose(vx0[k], vy0[k], f0[k], a.body.vx, a.body.vy, l.acceleration, l.deceleration, l.maxSpeed,
            l.strafeFactor, DT, tmp)
        val rot = shortestRotation(f0[k], a.body.facing)
        val turn = if (abs(rot) < 1e-3f) 0 else if (rot > 0f) 1 else -1
        val st = a.stepper
        return ControlRecord(sim.snap.time, a.id, time, if (steered) policy.controller.name else if (catShip) "mimic" else "vanilla",
            stance, tgt.takeIf { it >= 0 }?.let { sim.agents[it].id }, if (catShip) fluxIntent(a.id) else 0,
            catShip && policy.sysOrder(a.id)?.action == org.starficz.combataitweaks.plan.SysAction.USE,
            features(a, tgt, time, rawLast), thrust, turn, st?.shieldUp == true, a.venting() && !vent0[k], a.sysStarts.size > sys0[k])
    }

    private fun fluxIntent(id: String) = if (policy.ventsNow(id)) 2 else if (policy.bleed(id) > 0f) 1 else 0

    /** [ControlFeatures.NAMES], in order. */
    private fun features(a: VanillaSim.Agent, tgt: Int, time: Float, rawLast: Float): FloatArray {
        val x = FloatArray(ControlFeatures.NAMES.size)
        val d = a.def
        val st = a.stepper
        val maxHull = max(1f, d?.maxHull ?: 1f)
        val fr = Math.toRadians(a.body.facing.toDouble())
        val fx = cos(fr).toFloat(); val fy = sin(fr).toFloat()
        x[0] = a.flux(); x[1] = a.hard(); x[2] = (st?.hull ?: d?.hull ?: maxHull) / maxHull
        x[3] = hypot(a.body.vx, a.body.vy) / max(1f, a.lim.maxSpeed)
        x[4] = (a.body.vx * fx + a.body.vy * fy) / max(1f, a.lim.maxSpeed)
        x[5] = (-a.body.vx * fy + a.body.vy * fx) / max(1f, a.lim.maxSpeed)
        x[6] = if (st?.shieldUp == true) 1f else 0f; x[7] = if (a.venting()) 1f else 0f
        x[8] = if (a.overloadLeft() > 0f) 1f else 0f; x[9] = if (a.mob?.ready() == true) 1f else 0f
        x[10] = time
        val reach = max(1f, a.ship.gunReach)
        if (tgt >= 0) {
            val t = sim.agents[tgt]
            val dx = t.body.x - a.body.x; val dy = t.body.y - a.body.y
            val dist = max(1f, hypot(dx, dy))
            x[11] = (dist - t.ship.collisionRadius - a.ship.collisionRadius) / reach
            x[12] = (dx * fx + dy * fy) / dist; x[13] = (-dx * fy + dy * fx) / dist
            val tr = Math.toRadians(t.body.facing.toDouble())
            x[14] = (-dx * cos(tr).toFloat() - dy * sin(tr).toFloat()) / dist
            x[15] = t.flux()
            x[16] = (t.stepper?.hull ?: t.def?.hull ?: 1f) / max(1f, t.def?.maxHull ?: 1f)
            x[17] = -((t.body.vx - a.body.vx) * dx + (t.body.vy - a.body.vy) * dy) / dist / max(1f, a.lim.maxSpeed)
        }
        var near = Float.MAX_VALUE; var inReach = 0
        for (e in sim.agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !sim.alive(e)) continue
            val g = hypot(e.body.x - a.body.x, e.body.y - a.body.y) - e.ship.collisionRadius - a.ship.collisionRadius
            near = minOf(near, g / max(1f, e.ship.gunReach))
            if (g <= e.ship.weaponReach) inReach++
        }
        x[18] = if (near == Float.MAX_VALUE) -1f else near; x[19] = inReach.toFloat(); x[20] = rawLast / maxHull
        val fc = policy.incoming(a.id)
        for ((j, w) in floatArrayOf(1f, 2f, 4f).withIndex()) x[21 + j] = when (fc?.fireIn(time, w)) { true -> 1f; false -> 0f; null -> -1f }
        return x
    }
}
