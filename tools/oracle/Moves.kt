package org.starficz.combataitweaks.oracle

// Offline only, pure. Movement options at one decision point (docs/oracle-design.md §4.1, §5.4.2-6; brief B scope 3-6):
// - order: by how directly a direction closes on the assigned target (the cosine between its world direction and the
//   bearing to the target): straight at it, the forward diagonals, sideways;
// - an attacking ship has the closing or sideways directions (cosine >= 0, at most [SearchConfig.attackDirs]: decision
//   M1); a released ship all 8: those first,
//   then its back-off directions ordered toward the nearest enemy outside its fight, else away from the dps-weighted
//   centre of the threat;
// - vetoes: a direction is dropped if, within the step, its straight-line path collides with a ship or an obstacle,
//   or enters an ally's line of fire (the segment from the ally to its target, padded by the ship's radius, within the
//   ally's weapon reach); every test padded by [SearchConfig.vetoPad] (decision M2); enemies, the target included, count.

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Why a direction was vetoed at a node (none: allowed). */
internal enum class Veto(val key: String) { NONE("-"), SHIP("ship"), OBSTACLE("obst"), FIRE_LINE("fire"), PROBE("probe") }

internal object Moves {
    private fun rad(d: Float) = Math.toRadians(d.toDouble())

    /** World angle (degrees) of direction [code] for [a]. */
    fun world(a: ShipView, code: Int): Float = a.facing + Dir.rel(code)

    /** How directly [code] closes on the point (tx, ty): the cosine of its world direction against the bearing. */
    fun closing(a: ShipView, code: Int, tx: Float, ty: Float): Double {
        val b = atan2((ty - a.y).toDouble(), (tx - a.x).toDouble())
        return cos(rad(world(a, code)) - b)
    }

    /**
     * All 8 directions by [closing] on [t], most closing first; ties by the agreement with the current velocity
     * (§5.5's "near the ship's current motion first"), then by code.
     */
    fun closingOrder(a: ShipView, t: ShipView): IntArray {
        val sp = hypot(a.vx, a.vy)
        fun withMotion(c: Int): Double = if (sp < 1f) 0.0 else {
            val w = rad(world(a, c)); (cos(w) * a.vx + sin(w) * a.vy) / sp }
        return (0 until Dir.N).sortedWith(compareBy<Int>({ -round6(closing(a, it, t.x, t.y)) }, { -round6(withMotion(it)) }, { it }))
            .toIntArray()
    }

    private fun round6(x: Double) = Math.round(x * 1e6) / 1e6

    /** An attacking ship's directions in order: the closing or sideways ones (cosine >= 0), at most [n] (decision M1). */
    fun attackOrder(a: ShipView, t: ShipView, n: Int): IntArray {
        val o = closingOrder(a, t).filter { round6(closing(a, it, t.x, t.y)) >= 0.0 }
        return o.take(min(n, Dir.N)).toIntArray()
    }

    /**
     * A released ship's directions in order (§5.4.4, §5.4.6): its [n] attack directions, then the others ordered by
     * [backOffPoint] (toward it, most first).
     */
    fun releasedOrder(v: SearchView, a: ShipView, t: ShipView, n: Int, fight: Fight): IntArray {
        val atk = attackOrder(a, t, n)
        val (px, py) = backOffPoint(v, a, fight)
        val rest = (0 until Dir.N).filter { it !in atk }
            .sortedWith(compareBy<Int>({ -round6(closing(a, it, px, py)) }, { it }))
        return atk + rest.toIntArray()
    }

    /**
     * Where a released ship backs off toward (§5.4.6): the nearest live enemy outside its fight (decision M3); with none, the point opposite the dps-weighted centre of its
     * fight's enemies (one unit away from the ship, the direction is all that counts).
     */
    fun backOffPoint(v: SearchView, a: ShipView, fight: Fight): Pair<Float, Float> {
        val outside = v.enemies(a).filter { it.agent !in fight.enemies }
        outside.minByOrNull { SearchView.gap(a, it) }?.let { return it.x to it.y }
        var w = 0.0; var cx = 0.0; var cy = 0.0
        for (e in fight.enemies) {
            if (!v.has(e)) continue
            val s = v.ship(e); if (!s.alive) continue
            val k = max(1e-3, s.dps.toDouble()); w += k; cx += k * s.x; cy += k * s.y
        }
        if (w <= 0.0) return (a.x - cos(rad(a.facing)).toFloat()) to (a.y - sin(rad(a.facing)).toFloat())
        val dx = a.x - cx / w; val dy = a.y - cy / w
        val d = max(1e-6, hypot(dx, dy))
        return (a.x + (dx / d).toFloat()) to (a.y + (dy / d).toFloat())
    }

    /**
     * [a]'s straight-line path under direction [code] for [seconds]: its facing held, thrust along the true 45-degree
     * direction (the executor's PWM) at the most the engines give that way (Motion.maxAccelToward's split: forward or
     * back, and strafe, each at its limit), speed held to its top speed; positions every [dt] s (index 0: now).
     */
    fun path(a: ShipView, code: Int, seconds: Float, dt: Float): Array<FloatArray> {
        val n = max(1, Math.round(seconds / dt))
        val w = rad(world(a, code))
        val ux = cos(w).toFloat(); val uy = sin(w).toFloat()
        val rel = rad(Dir.rel(code))
        val fw = cos(rel).toFloat(); val lt = sin(rel).toFloat()
        val byF = if (kotlin.math.abs(fw) > 1e-4f) (if (fw > 0f) a.accel else a.decel) / kotlin.math.abs(fw) else Float.MAX_VALUE
        val byL = if (kotlin.math.abs(lt) > 1e-4f) a.accel * a.strafe / kotlin.math.abs(lt) else Float.MAX_VALUE
        val acc = min(byF, byL)
        val ax = ux * acc; val ay = uy * acc
        val xs = FloatArray(n + 1); val ys = FloatArray(n + 1)
        var x = a.x; var y = a.y; var vx = a.vx; var vy = a.vy
        xs[0] = x; ys[0] = y
        val h = seconds / n
        for (k in 1..n) {
            vx += ax * h; vy += ay * h
            val sp = hypot(vx, vy)
            if (sp > a.maxSpeed && sp > 0f) { vx *= a.maxSpeed / sp; vy *= a.maxSpeed / sp }
            x += vx * h; y += vy * h
            xs[k] = x; ys[k] = y
        }
        return arrayOf(xs, ys)
    }

    /**
     * The veto on [code] for [a] over a step of [seconds] ([dt] sample spacing), every other ship and obstacle on its
     * straight line at its velocity; allies' targets from [targetOf] (agent -> its target agent, -1 none).
     */
    fun veto(v: SearchView, a: ShipView, code: Int, seconds: Float, dt: Float, pad: Float, targetOf: (ShipView) -> Int): Veto {
        val p = path(a, code, seconds, dt)
        val n = p[0].size - 1
        val h = seconds / n
        for (o in v.ships) {
            if (o.agent == a.agent || !o.alive) continue
            for (k in 1..n) {
                val t = k * h
                if (hypot(p[0][k] - (o.x + o.vx * t), p[1][k] - (o.y + o.vy * t)) < a.radius + o.radius + pad) return Veto.SHIP
            }
        }
        for (o in v.obstacles) for (k in 1..n) {
            val t = k * h
            if (hypot(p[0][k] - (o.x + o.vx * t), p[1][k] - (o.y + o.vy * t)) < a.radius + o.r + pad) return Veto.OBSTACLE
        }
        for (al in v.allies(a)) {
            val tg = targetOf(al)
            if (tg < 0 || !v.has(tg)) continue
            val e = v.ship(tg)
            if (!e.alive || e.owner == al.owner) continue
            // already in this ally's line now: not an entry (decision M4)
            if (inLine(al, e, 0f, p[0][0], p[1][0], a.radius + pad)) continue
            for (k in 1..n) if (inLine(al, e, k * h, p[0][k], p[1][k], a.radius + pad)) return Veto.FIRE_LINE
        }
        return Veto.NONE
    }

    /**
     * (px, py) within [pad] of [al]'s line of fire on [e] at time [t] (both on their straight lines): the segment from
     * the ally toward its target, as far as the target or the ally's weapon reach (from its surface), whichever is nearer.
     */
    fun inLine(al: ShipView, e: ShipView, t: Float, px: Float, py: Float, pad: Float): Boolean {
        val ax = al.x + al.vx * t; val ay = al.y + al.vy * t
        val ex = e.x + e.vx * t; val ey = e.y + e.vy * t
        val dx = ex - ax; val dy = ey - ay
        val len = hypot(dx, dy)
        if (len < 1e-3f) return false
        val reach = min(len, al.gunReach + al.radius)
        val ux = dx / len; val uy = dy / len
        val along = (px - ax) * ux + (py - ay) * uy
        if (along < 0f || along > reach) return false
        val across = -(px - ax) * uy + (py - ay) * ux
        return kotlin.math.abs(across) < pad
    }

    /**
     * The allowed directions of [order] (in order) and every direction's veto. If every one is vetoed, all of [order]
     * stay allowed and the result says so, for the log (decision M5).
     */
    class Allowed(val order: IntArray, val allowed: IntArray, val vetoes: Array<Veto>, val allVetoed: Boolean)

    fun allowed(v: SearchView, a: ShipView, order: IntArray, seconds: Float, dt: Float, pad: Float, targetOf: (ShipView) -> Int,
                extra: (Int) -> Veto = { Veto.NONE }): Allowed {
        val vetoes = Array(Dir.N) { Veto.NONE }
        for (c in order) { val x = extra(c); vetoes[c] = if (x != Veto.NONE) x else veto(v, a, c, seconds, dt, pad, targetOf) }
        val ok = order.filter { vetoes[it] == Veto.NONE }.toIntArray()
        return if (ok.isEmpty()) Allowed(order, order.copyOf(), vetoes, true) else Allowed(order, ok, vetoes, false)
    }
}
