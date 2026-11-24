package org.starficz.combataitweaks.sim.weapons

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.starficz.combataitweaks.sim.DEG_TO_RAD

/**
 * Vanilla's collision bounds of a missile without explicit bounds (entities/Missile.java:286-299, RC7): a triangle
 * scaled to the collision radius R by its sprite (w, h): k = R / (max(w, h) / 2), length L = 0.75 k h along its facing,
 * width W = 0.75 k w; corners (L/2, +-W/2) at the nose and (-L/2, 0) at the tail. A shot or beam hits it where it
 * crosses this triangle, not R: head-on a Harpoon is about +-5.5 su wide, not +-16. (The heavy minelayer mine's width
 * is halved there too; its spec id isn't captured.)
 */
object MissileBounds {
    /** Whether a missile with sprite (sw, sh) has the triangle ([sw]/[sh] 0: not captured, its circle stands). */
    fun known(sw: Float, sh: Float): Boolean = sw > 0f && sh > 0f

    /**
     * out[0], out[1] = the least and greatest offset of the triangle of a missile of [radius] and sprite (sw, sh),
     * facing [facingDeg], along the unit vector (nx, ny), measured from its centre; widened by [pad] each side.
     */
    fun across(radius: Float, sw: Float, sh: Float, facingDeg: Float, nx: Float, ny: Float, pad: Float, out: FloatArray) {
        val k = radius / (max(sw, sh) * 0.5f)
        val hw = sw * 0.75f * k * 0.5f; val hl = sh * 0.75f * k * 0.5f
        val a = facingDeg * DEG_TO_RAD
        val c = cos(a); val s = sin(a)
        // the facing and its left normal along n
        val f = c * nx + s * ny; val l = -s * nx + c * ny
        val p1 = hl * f + hw * l; val p2 = hl * f - hw * l; val p3 = -hl * f
        out[0] = min(p1, min(p2, p3)) - pad; out[1] = max(p1, max(p2, p3)) + pad
    }

    /**
     * A projectile's bounds (BallisticProjectile.java:95-106, RC7): a segment along its facing (fx, fy) from [halfW]
     * ahead to [len] behind its position (len at least 3 frames of its flight, speed x 0.1 s, so it never skips a
     * missile), and a crossbar +-[halfW] (its width / 4) at the nose. out[0], out[1] = their least and greatest offset
     * along the unit (nx, ny). Swept across the relative path, the trailing segment widens the band a shot hits in
     * wherever its facing isn't along that path (a missile crossing it).
     */
    fun shotSpan(nx: Float, ny: Float, fx: Float, fy: Float, len: Float, halfW: Float, out: FloatArray) {
        val along = fx * nx + fy * ny
        val across = kotlin.math.abs(-fy * nx + fx * ny) * halfW
        val nose = halfW * along; val tail = -len * along
        out[0] = min(nose - across, tail); out[1] = max(nose + across, tail)
    }

    /**
     * The band of a shot's offsets from its aim line that hit a missile whose centre is [en] off it along the line's
     * normal: the missile's triangle [tri] less the shot's span [shot] (both along that normal); into out (may be [shot]).
     */
    fun band(en: Float, tri: FloatArray, shot: FloatArray, out: FloatArray) {
        val lo = en + tri[0] - shot[1]; val hi = en + tri[1] - shot[0]
        out[0] = lo; out[1] = hi
    }

    /**
     * The share of a shot's offsets, uniform in [-spreadR, spreadR] across its line (a point when spreadR < 1), that
     * lands in [lo, hi].
     */
    fun share(lo: Float, hi: Float, spreadR: Float): Float =
        if (spreadR < 1f) (if (lo <= 0f && hi >= 0f) 1f else 0f)
        else max(0f, min(hi, spreadR) - max(lo, -spreadR)) / (2f * spreadR)
}
