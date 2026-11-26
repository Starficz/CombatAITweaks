package org.starficz.combataitweaks.oracle

// Offline only. A planner's forecast that is wrong the way the game's is (the battle harness, switches off by
// default): noise on each planning draw (what a snapshot can't pin down: pose, hidden AI timers and sides) and bias
// (the world runs on a slightly different model than the planner: damage landing and engines scaled).

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.motion.EngineLimits

/**
 * Noise on a planning draw: per ship (not fighters) Gaussian jitter of position ([pos] su per axis), velocity ([vel]
 * su/s per axis) and facing ([face] deg); vanilla's hidden state re-drawn: its strafe side flipped with probability
 * [side], its maneuver timer jittered by [timer] s. Every draw its own: seeded by the decision step, the draw's salt
 * and [seed].
 */
internal class FcNoise(val pos: Float = 0f, val vel: Float = 0f, val face: Float = 0f, val side: Float = 0f, val timer: Float = 0f,
                       /** Weapon timers: a cooling weapon's time left jittered by [cool] x its cooldown; turrets by [aim] deg. */
                       val cool: Float = 0f, val aim: Float = 0f) {
    val on: Boolean get() = pos > 0f || vel > 0f || face > 0f || side > 0f || timer > 0f || cool > 0f || aim > 0f
    override fun toString() = "pos %.0f vel %.0f face %.1f side %.2f timer %.2f cool %.2f aim %.1f".format(pos, vel, face, side, timer, cool, aim)

    fun apply(run: VanillaSim.Run, seed: Long) {
        if (!on) return
        val sim = run.sim
        val rng = java.util.Random(seed)
        for (a in sim.agents) {
            if (!sim.alive(a)) continue
            val b = a.body
            val gx = rng.nextGaussian().toFloat(); val gy = rng.nextGaussian().toFloat()
            val hx = rng.nextGaussian().toFloat(); val hy = rng.nextGaussian().toFloat()
            val gf = rng.nextGaussian().toFloat(); val us = rng.nextFloat(); val gt = rng.nextGaussian().toFloat()
            b.x += pos * gx; b.y += pos * gy; b.vx += vel * hx; b.vy += vel * hy
            b.facing = org.starficz.combataitweaks.sim.normalizeAngle(b.facing + face * gf)
            if (!a.cat) {
                if (side > 0f && us < side && a.orbitSide != 0) a.orbitSide = -a.orbitSide
                if (timer > 0f && a.maneuverLeft > 0f) a.maneuverLeft = maxOf(0f, a.maneuverLeft + timer * gt)
            }
        }
        if (cool > 0f || aim > 0f) {
            @Suppress("UNCHECKED_CAST") val guns = Fields.get(run, "guns") as List<VanillaSim.Gun>
            for (g in guns) {
                val ws = g.shooter.weapons
                @Suppress("UNCHECKED_CAST") val states = Fields.get(Fields.get(g.volley, "gunnery")!!, "states") as Array<Any>
                for ((k, s) in states.withIndex()) {
                    val gc = rng.nextGaussian().toFloat(); val ga = rng.nextGaussian().toFloat()
                    if (cool > 0f && Fields.get(s, "phase") == org.starficz.combataitweaks.sim.model.WeaponPhase.COOLDOWN)
                        Fields.setFloat(s, "timeLeft", maxOf(0f, Fields.float(s, "timeLeft") + cool * ws[k].cooldown * gc))
                    if (aim > 0f) Fields.setFloat(s, "angle", Fields.float(s, "angle") + aim * ga)
                }
            }
        }
    }

    companion object {
        fun parse(s: String?): FcNoise {
            if (s.isNullOrBlank()) return FcNoise()
            val m = s.split(',').associate { it.substringBefore('=').trim() to it.substringAfter('=').trim().toFloat() }
            return FcNoise(m["pos"] ?: 0f, m["vel"] ?: 0f, m["face"] ?: 0f, m["side"] ?: 0f, m["timer"] ?: 0f, m["cool"] ?: 0f, m["aim"] ?: 0f)
        }
    }
}

/**
 * Bias: the world's model off the planner's by [damage] (a scale on all damage landing on every ship, both sides:
 * VanillaSimParams.takenScale) and [engine] (a scale on every ship's speed, acceleration and turning).
 */
internal class FcBias(val damage: Float = 1f, val engine: Float = 1f) {
    val on: Boolean get() = damage != 1f || engine != 1f
    override fun toString() = "damage %.3f engine %.3f".format(damage, engine)

    /** The world's model: [run]'s ships and params scaled (once, at the start). */
    fun toWorld(run: VanillaSim.Run) {
        if (damage != 1f) run.sim.params.takenScale = floatArrayOf(damage, damage)
        if (engine != 1f) scaleEngines(run, engine)
    }

    /** A planning fork of the world back on the planner's model (the world's scales undone). */
    fun toPlanner(run: VanillaSim.Run) {
        if (damage != 1f) run.sim.params.takenScale = null
        if (engine != 1f) scaleEngines(run, 1f / engine)
    }

    private fun scaleEngines(run: VanillaSim.Run, s: Float) {
        fun sc(l: EngineLimits) = EngineLimits(l.maxSpeed * s, l.acceleration * s, l.deceleration * s, l.strafeFactor,
            l.turnAcceleration * s, l.maxTurnRate * s)
        for (a in run.sim.agents) { a.cruiseLim = sc(a.cruiseLim); a.boostedLim = sc(a.boostedLim); a.baseLim = sc(a.baseLim); a.lim = sc(a.lim) }
    }

    companion object {
        fun parse(s: String?): FcBias {
            if (s.isNullOrBlank()) return FcBias()
            val m = s.split(',').associate { it.substringBefore('=').trim() to it.substringAfter('=').trim().toFloat() }
            return FcBias(m["damage"] ?: 1f, m["engine"] ?: 1f)
        }
    }
}

/**
 * The forecast's divergence from the world, measured as the decay study measures the sim against the game
 * (scratchpad/vv-decay/hz.py): per ship-snapshot (every non-fighter ship alive at the sample), at +1 / 2.5 / 5 / 7.5 /
 * 10 s, the mean absolute difference of fired, landed (cumulative from the sample), hull and armor HP lost, flux level
 * and position. Forecast = a planning fork with noise and the planner's model; reality = the world's own continuation.
 */
internal class Divergence {
    val horizons = floatArrayOf(1f, 2.5f, 5f, 7.5f, 10f)
    val fields = listOf("position", "fired", "landed", "hull", "armor", "flux")
    val sum = Array(fields.size) { DoubleArray(horizons.size) }
    val n = Array(fields.size) { IntArray(horizons.size) }

    fun add(fc: Map<String, VanillaSim.Result>, real: Map<String, VanillaSim.Result>, ids: Collection<String>) {
        for (id in ids) {
            val a = fc[id] ?: continue; val b = real[id] ?: continue
            for ((k, h) in horizons.withIndex()) {
                val i = (h / DT).roundToInt() - 1
                if (i >= a.timeline.steps || i >= b.timeline.steps) continue
                fun put(f: Int, v: Double) { sum[f][k] += v; n[f][k]++ }
                put(0, hypot((a.timeline.x[i] - b.timeline.x[i]).toDouble(), (a.timeline.y[i] - b.timeline.y[i]).toDouble()))
                val af = a.fired; val bf = b.fired
                if (af != null && bf != null) {
                    var fa = 0f; var fb = 0f; var la = 0f; var lb = 0f
                    for (q in 0..i) { fa += af[q]; fb += bf[q]; la += a.landed?.get(q) ?: 0f; lb += b.landed?.get(q) ?: 0f }
                    put(1, abs(fa - fb).toDouble()); put(2, abs(la - lb).toDouble())
                }
                val oa = a.outcome; val ob = b.outcome
                if (oa != null && ob != null) {
                    put(3, abs(oa.hullLost[i] - ob.hullLost[i]).toDouble())
                    put(4, abs(oa.armorHpLost[i] - ob.armorHpLost[i]).toDouble())
                    put(5, abs(oa.flux[i] / a.maxFlux - ob.flux[i] / b.maxFlux).toDouble())
                }
            }
        }
    }

    fun merge(o: Divergence) { for (f in fields.indices) for (k in horizons.indices) { sum[f][k] += o.sum[f][k]; n[f][k] += o.n[f][k] } }
    fun mean(f: Int, k: Int) = if (n[f][k] == 0) Double.NaN else sum[f][k] / n[f][k]
    fun line(tag: String) = "DIVERGENCE $tag n=${n[0][0]} " + fields.indices.joinToString(" ") { f ->
        fields[f] + "=" + horizons.indices.joinToString(",") { k -> "%.4g".format(mean(f, k)) } }

    companion object {
        /**
         * One world's divergence: the mimic world of [world] (already at step 0, the world's model on) sampled every
         * [every] steps; at each sample both forks run [horizon] steps.
         */
        fun measure(world: VanillaSim.Run, noise: FcNoise, bias: FcBias, worldSalt: Int, plannerSalt: Int, every: Int, horizon: Int,
                    steps: Int, seed: Long): Divergence {
            val d = Divergence()
            val sim = world.sim
            while (world.next + horizon <= steps && Battle.over(sim) == null) {
                val i = world.next
                if (i > 0 && i % every == 0) {
                    val ids = sim.agents.filter { sim.alive(it) }.map { it.id }
                    val real = PlanFork.start(world, CatPolicy(), worldSalt).results(horizon)
                    val fc = PlanFork.start(world, CatPolicy(), plannerSalt) { r -> bias.toPlanner(r); noise.apply(r, seed * 1_000_003L + i) }.results(horizon)
                    d.add(fc, real, ids)
                }
                world.stepTo(i + 1)
            }
            return d
        }
    }
}
