package org.starficz.combataitweaks.sim.weapons

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*

// Per-shot point defense (2026-11-25): PD weapons fire real projectiles and beam ticks at missiles, and missiles die of
// what actually meets them. Replaces the expected-damage model (PdFire.hitChance, its damage landing after the closest
// approach's time) in the vanilla sim; the older expected path stays for callers without a shot list (fighters' PD,
// tests, the CAT planner's single-target sims).

/**
 * The point-defense projectiles in flight and this step's PD beam ticks ([ShotField.pd]). A projectile flies straight
 * from where and when it was fired (BallisticProjectile) until it meets a hostile missile ([PdSweep]) or its range
 * ends; a flak shell ([fuse] > 0) bursts within its fuse range of one, or at its range's end (ProximityFuseAI.advance:
 * `isFading()` explodes it). Beam ticks are rays cast once in the step they are fired.
 */
class PdShots internal constructor() {
    var n = 0
    var x = FloatArray(16); var y = FloatArray(16)
    var vx = FloatArray(16); var vy = FloatArray(16)
    var t0 = FloatArray(16); var tEnd = FloatArray(16)
    var damage = FloatArray(16); var armorDmg = FloatArray(16)
    var kind = IntArray(16); var owner = IntArray(16); var src = IntArray(16)
    /** Proximity fuse range and explosion radius (0: a plain shot). */
    var fuse = FloatArray(16); var blast = FloatArray(16)
    /**
     * When it starts to fade (its range's end; [tEnd] is then the fade's end): a fading ray's damage falls as
     * (1 - fade)^2 (MovingRay.advance: launchPower x (1 - f)^2, RC7; the PD guns' shots are BALLISTIC_AS_BEAM rays).
     */
    var fadeAt = FloatArray(16)
    /** Its weapon's id (the audit's killer). */
    var who = arrayOfNulls<String>(16)
    /**
     * Its collision segment's length behind its point, along its flight ([PdGeom.sweptContact]; 0: a point). A
     * MovingRay (BALLISTIC_AS_BEAM: the vulcan's, the machine guns') collides as the segment from its tail to its head
     * (MovingRay.java: rayExtender's from / to), the tail held at the muzzle until the ray is maxPulseLength long
     * (max(length, 1.5 frames of flight)); a BallisticProjectile as its bounds segment, max(min(0.75 length, 2.5 width),
     * 3 frames at 30 fps) behind its point (BallisticProjectile.java:95-106, RC7). Either way no longer than it has flown.
     */
    var tail = FloatArray(16)

    /** The PD weapons firing here (their pending candidates resolve before each sweep). */
    val fires = ArrayList<PdFire>()

    /** The run's flares: PD candidates and targets like missiles ([FlareField], [stepFlares]). */
    val flares = FlareField()

    /** Damage type -> armor mult (the field's: [ShotField.armorMult]). */
    var armorMult: FloatArray = DamageRules().armorMult

    fun add(x0: Float, y0: Float, vx0: Float, vy0: Float, from: Float, until: Float, dmg: Float, k: Int,
            own: Int, source: Int, fuseRange: Float, blastRadius: Float, weapon: String?, fadeFrom: Float = until,
            tailLength: Float = 0f) {
        if (until <= from) return
        if (n == x.size) grow()
        val j = n++
        x[j] = x0; y[j] = y0; vx[j] = vx0; vy[j] = vy0; t0[j] = from; tEnd[j] = until; fadeAt[j] = min(fadeFrom, until)
        damage[j] = dmg; armorDmg[j] = dmg * armorMult[k]; kind[j] = k; owner[j] = own; src[j] = source
        fuse[j] = fuseRange; blast[j] = blastRadius; who[j] = weapon; tail[j] = tailLength
    }

    private fun grow() {
        val c = x.size * 2
        x = x.copyOf(c); y = y.copyOf(c); vx = vx.copyOf(c); vy = vy.copyOf(c); t0 = t0.copyOf(c); tEnd = tEnd.copyOf(c)
        damage = damage.copyOf(c); armorDmg = armorDmg.copyOf(c); kind = kind.copyOf(c); owner = owner.copyOf(c)
        src = src.copyOf(c); fuse = fuse.copyOf(c); blast = blast.copyOf(c); who = who.copyOf(c); fadeAt = fadeAt.copyOf(c)
        tail = tail.copyOf(c)
    }

    /** Shot [j]'s damage if it hits at time [t]: full until it fades, then (1 - fade)^2. */
    fun damageAt(j: Int, t: Float): Float {
        val f0 = fadeAt[j]; val f1 = tEnd[j]
        if (t <= f0 || f1 <= f0) return damage[j]
        val f = ((t - f0) / (f1 - f0)).coerceIn(0f, 1f)
        return damage[j] * (1f - f) * (1f - f)
    }

    /** Drops the shots ended by [now] (order not kept). */
    fun compact(now: Float) {
        var k = 0
        while (k < n) {
            if (tEnd[k] > now) { k++; continue }
            val l = n - 1
            if (k != l) {
                x[k] = x[l]; y[k] = y[l]; vx[k] = vx[l]; vy[k] = vy[l]; t0[k] = t0[l]; tEnd[k] = tEnd[l]
                damage[k] = damage[l]; armorDmg[k] = armorDmg[l]; kind[k] = kind[l]; owner[k] = owner[l]; src[k] = src[l]
                fuse[k] = fuse[l]; blast[k] = blast[l]; who[k] = who[l]; fadeAt[k] = fadeAt[l]; tail[k] = tail[l]
            }
            who[l] = null
            n = l
        }
    }

    // the beam ticks fired since the last sweep: origin, unit direction, length, damage, owner, weapon, and when (the
    // missiles are taken where they were then)
    var nb = 0
    var bx = FloatArray(8); var by = FloatArray(8); var bux = FloatArray(8); var buy = FloatArray(8)
    var blen = FloatArray(8); var bdmg = FloatArray(8); var bown = IntArray(8); var bt = FloatArray(8)
    var bwho = arrayOfNulls<String>(8)

    fun addBeam(ox: Float, oy: Float, ux: Float, uy: Float, len: Float, dmg: Float, own: Int, weapon: String?, time: Float) {
        if (dmg <= 0f || len <= 0f) return
        if (nb == bx.size) {
            val c = nb * 2
            bx = bx.copyOf(c); by = by.copyOf(c); bux = bux.copyOf(c); buy = buy.copyOf(c); blen = blen.copyOf(c)
            bdmg = bdmg.copyOf(c); bown = bown.copyOf(c); bt = bt.copyOf(c); bwho = bwho.copyOf(c)
        }
        bx[nb] = ox; by[nb] = oy; bux[nb] = ux; buy[nb] = uy; blen[nb] = len; bdmg[nb] = dmg; bown[nb] = own; bt[nb] = time
        bwho[nb] = weapon
        nb++
    }

    fun clear() { n = 0; nb = 0; java.util.Arrays.fill(who, null); java.util.Arrays.fill(bwho, null); flares.clear() }
}

/**
 * The live missiles a step's PD fire can meet ([MissileSim.pdTargets]): position and velocity at the step's end, the
 * collision shape (its circle and, with a known sprite, vanilla's triangle bounds), owner, hitpoints not yet spoken
 * for, and where it lives (its sim and index there).
 */
internal class PdTargets {
    var n = 0
    var x = FloatArray(32); var y = FloatArray(32); var vx = FloatArray(32); var vy = FloatArray(32)
    var cos = FloatArray(32); var sin = FloatArray(32)
    var r = FloatArray(32); var hl = FloatArray(32); var hw = FloatArray(32)
    var owner = IntArray(32); var hp = FloatArray(32)
    var sim = arrayOfNulls<MissileSim>(32); var k = IntArray(32)
    val grid = SpatialGrid(128f, 64)
    /** The fastest of them (su/s): how far back from the step's end the grid must look. */
    var maxV = 0f

    fun add(px: Float, py: Float, pvx: Float, pvy: Float, facing: Float, radius: Float, halfL: Float, halfW: Float,
            own: Int, hpLeft: Float, s: MissileSim?, idx: Int) {
        if (n == x.size) {
            val c = n * 2
            x = x.copyOf(c); y = y.copyOf(c); vx = vx.copyOf(c); vy = vy.copyOf(c); cos = cos.copyOf(c); sin = sin.copyOf(c)
            r = r.copyOf(c); hl = hl.copyOf(c); hw = hw.copyOf(c); owner = owner.copyOf(c); hp = hp.copyOf(c)
            sim = sim.copyOf(c); k = k.copyOf(c)
        }
        val a = facing * DEG_TO_RAD
        x[n] = px; y[n] = py; vx[n] = pvx; vy[n] = pvy; cos[n] = kotlin.math.cos(a); sin[n] = kotlin.math.sin(a)
        r[n] = radius; hl[n] = halfL; hw[n] = halfW; owner[n] = own; hp[n] = hpLeft; sim[n] = s; k[n] = idx
        grid.add(n, px, py, PdGeom.reach(radius, halfL, halfW))
        val v = sqrt(pvx * pvx + pvy * pvy)
        if (v > maxV) maxV = v
        n++
    }

    /** A live flare ([FlareField] index [idx]): a circle, its sim null. */
    fun addFlare(px: Float, py: Float, pvx: Float, pvy: Float, radius: Float, own: Int, hpLeft: Float, idx: Int) {
        add(px, py, pvx, pvy, 0f, radius, 0f, 0f, own, hpLeft, null, idx)
    }

    fun clear() { n = 0; maxV = 0f; grid.clear(); java.util.Arrays.fill(sim, null) }
}

/**
 * A shot's collision segment behind its point ([PdShots.tail]). The weapons whose .proj spawns BALLISTIC_AS_BEAM (a
 * MovingRay; the .wpn projectileSpecId -> its .proj spawnType, RC7) collide from the ray's tail to its
 * head: maxPulseLength = max(length, 1.5 frames of flight at 60 fps) (MovingRay's constructor); every other
 * projectile as its bounds segment, max(min(0.75 length, 2.5 width), speed x 3 / 30) behind its point
 * (BallisticProjectile.java:95-106). The captured spawn type ([SimWeapon.spawnType]) decides: BEAM / BALLISTIC_AS_BEAM a
 * ray, any other plain projectile type (BALLISTIC, PLASMA) its bounds (loading/specs/_c130.java:36-49, RC7); unknown
 * (older snapshots, ""): by [RAY_WEAPONS], vanilla's ray weapons by id.
 */
object ShotTail {
    val RAY_WEAPONS = setOf("amblaster", "autopulse", "cryoblaster", "cryoflux", "disintegrator", "gauss", "gigacannon",
        "heavy_mass_driver", "heavyblaster", "heavymg", "hveldriver", "ioncannon", "ioncannon_fighter", "ionpulser",
        "irpulse", "irpulse_fighter", "kineticblaster", "light_mass_driver", "lightdualmg", "lightmg", "miningblaster",
        "minipulser", "mjolnir", "neoferric_quadcoil", "pseudoparticle_jet", "pulselaser", "railgun", "rift_lightning",
        "shredder", "tpc", "voidblaster", "vpdriver", "vulcan")

    /** Whether a shot of [spawnType] (else, unknown, of weapon [weaponId]) is a MovingRay. */
    fun isRay(weaponId: String?, spawnType: String?): Boolean = when (spawnType) {
        "BEAM", "BALLISTIC_AS_BEAM" -> true
        "BALLISTIC", "PLASMA" -> false
        else -> weaponId != null && weaponId in RAY_WEAPONS
    }

    /**
     * The segment length of weapon [weaponId]'s shots at [speed] with its projectile [length] and [width] (0: unknown);
     * [spawnType] its captured spawn type ("": unknown).
     */
    fun of(weaponId: String?, speed: Float, length: Float, width: Float, spawnType: String? = null): Float {
        if (speed <= 0f) return 0f
        return if (isRay(weaponId, spawnType)) max(length, 1.5f * speed / 60f)
        else max(min(0.75f * length, 2.5f * width), speed * 3f / 30f)
    }
}

/** Pure collision geometry of per-shot point defense. */
object PdGeom {
    /**
     * Vanilla's missile bounds without a bounds spec (translation of obfuscated code: entities/Missile.java:286-299,
     * RC7): a triangle scaled to the collision radius R, 1.5 R h / max(w, h) long along its facing and 1.5 R w / max
     * wide (half that for minelayer_mine_heavy), base forward at +L/2, apex at -L/2. out = [half length, half width];
     * an unknown sprite: 0, 0 (its circle).
     */
    fun bounds(radius: Float, spriteW: Float, spriteH: Float, heavyMine: Boolean, out: FloatArray) {
        if (spriteW <= 0f || spriteH <= 0f) { out[0] = 0f; out[1] = 0f; return }
        val s = radius / max(spriteW, spriteH)
        out[0] = 0.75f * s * spriteH
        out[1] = 0.75f * s * spriteW * (if (heavyMine) 0.5f else 1f)
    }

    /** The farthest a shape reaches from its centre: the circle, or the triangle's farthest vertex. */
    fun reach(radius: Float, halfL: Float, halfW: Float): Float =
        if (halfL <= 0f) radius else sqrt(halfL * halfL + halfW * halfW)

    /**
     * The first time in [0, [dt]] a point at ([px], [py]) relative to a missile's centre, moving at ([qx], [qy])
     * relative to it, meets the missile: its triangle (facing ([c], [s]), half length [hl], half width [hw]) or, with
     * [hl] 0, its circle of [radius]. -1: it doesn't. (Vanilla tests a projectile's segment each frame against the
     * collision circle, then the bounds.)
     */
    fun contact(px: Float, py: Float, qx: Float, qy: Float, dt: Float, c: Float, s: Float, radius: Float, hl: Float, hw: Float): Float {
        // the circle first (the triangle lies inside its reach)
        val rr = reach(radius, hl, hw)
        val q2 = qx * qx + qy * qy
        val c0 = px * px + py * py - rr * rr
        var enter = 0f
        if (c0 > 0f) {
            if (q2 < 1e-9f) return -1f
            val b = px * qx + py * qy
            if (b >= 0f) return -1f
            val disc = b * b - q2 * c0
            if (disc < 0f) return -1f
            enter = (-b - sqrt(disc)) / q2
            if (enter > dt) return -1f
        }
        if (hl <= 0f) return enter
        // in the triangle's frame (x along its facing)
        val ax = px * c + py * s; val ay = -px * s + py * c
        val bx = ax + (qx * c + qy * s) * dt; val by = ay + (-qx * s + qy * c) * dt
        if (inTriangle(ax, ay, hl, hw)) return 0f
        var best = 2f
        best = min(best, segCross(ax, ay, bx, by, hl, hw, hl, -hw))
        best = min(best, segCross(ax, ay, bx, by, hl, hw, -hl, 0f))
        best = min(best, segCross(ax, ay, bx, by, hl, -hw, -hl, 0f))
        return if (best <= 1f) best * dt else -1f
    }

    /**
     * [contact] for a shot that collides as a segment [len] long trailing its point along the unit ([ux], [uy]) (its
     * flight direction): the first time in [0, [dt]] the segment, moving at ([qx], [qy]) relative to the missile, meets
     * its triangle or circle; -1: it doesn't. In the missile's frame the segment sweeps a parallelogram, which also
     * covers missiles crossing behind the point (a fast missile crossing a vulcan ray's 30 su). The time is found by
     * bisection on the swept share (to dt / 64).
     */
    fun sweptContact(px: Float, py: Float, qx: Float, qy: Float, dt: Float, ux: Float, uy: Float, len: Float,
                     c: Float, s: Float, radius: Float, hl: Float, hw: Float): Float {
        if (len < 0.5f) return contact(px, py, qx, qy, dt, c, s, radius, hl, hw)
        // quick reject: the swept region's box against the reach circle's
        val rr = reach(radius, hl, hw)
        val ex = px + qx * dt; val ey = py + qy * dt
        val minX = min(px, ex) - max(0f, ux * len); val maxX = max(px, ex) - min(0f, ux * len)
        val minY = min(py, ey) - max(0f, uy * len); val maxY = max(py, ey) - min(0f, uy * len)
        if (minX > rr || maxX < -rr || minY > rr || maxY < -rr) return -1f
        val lx = ux * len; val ly = uy * len
        if (!sweptMeets(px, py, qx * dt, qy * dt, lx, ly, c, s, radius, hl, hw)) return -1f
        if (sweptMeets(px, py, 0f, 0f, lx, ly, c, s, radius, hl, hw)) return 0f
        var lo = 0f; var hi = 1f
        repeat(6) {
            val m = 0.5f * (lo + hi)
            if (sweptMeets(px, py, qx * dt * m, qy * dt * m, lx, ly, c, s, radius, hl, hw)) hi = m else lo = m
        }
        return hi * dt
    }

    /**
     * Whether the parallelogram P, P + Q, P + Q - U, P - U (relative to the missile's centre) meets the missile: its
     * triangle (facing ([c], [s]), [hl], [hw]; separating axes) or, with [hl] 0, its circle of [radius].
     */
    internal fun sweptMeets(px: Float, py: Float, qx: Float, qy: Float, ux: Float, uy: Float, c: Float, s: Float,
                            radius: Float, hl: Float, hw: Float): Boolean {
        val qL = qx * qx + qy * qy; val uL = ux * ux + uy * uy
        if (hl <= 0f) {
            // the circle: the origin inside, or within its radius of an edge
            if (qL > 1e-9f && uL > 1e-9f) {
                val d1 = cross(qx, qy, -px, -py); val d2 = cross(-ux, -uy, -(px + qx), -(py + qy))
                val d3 = cross(-qx, -qy, -(px + qx - ux), -(py + qy - uy)); val d4 = cross(ux, uy, -(px - ux), -(py - uy))
                if ((d1 >= 0f && d2 >= 0f && d3 >= 0f && d4 >= 0f) || (d1 <= 0f && d2 <= 0f && d3 <= 0f && d4 <= 0f)) return true
            }
            val r2 = radius * radius
            return segDist2(px, py, px + qx, py + qy) <= r2 || segDist2(px, py, px - ux, py - uy) <= r2 ||
                segDist2(px + qx, py + qy, px + qx - ux, py + qy - uy) <= r2 ||
                segDist2(px - ux, py - uy, px + qx - ux, py + qy - uy) <= r2
        }
        // into the triangle's frame (x along its facing)
        val ax = px * c + py * s; val ay = -px * s + py * c
        val bqx = qx * c + qy * s; val bqy = -qx * s + qy * c
        val bux = ux * c + uy * s; val buy = -ux * s + uy * c
        val x0 = ax; val y0 = ay; val x1 = ax + bqx; val y1 = ay + bqy
        val x2 = ax + bqx - bux; val y2 = ay + bqy - buy; val x3 = ax - bux; val y3 = ay - buy
        // the triangle's edge normals, then the parallelogram's
        if (separates(1f, 0f, x0, y0, x1, y1, x2, y2, x3, y3, hl, hw)) return false
        if (separates(hw, 2f * hl, x0, y0, x1, y1, x2, y2, x3, y3, hl, hw)) return false
        if (separates(-hw, 2f * hl, x0, y0, x1, y1, x2, y2, x3, y3, hl, hw)) return false
        if (qL > 1e-9f && separates(-bqy, bqx, x0, y0, x1, y1, x2, y2, x3, y3, hl, hw)) return false
        if (uL > 1e-9f && separates(-buy, bux, x0, y0, x1, y1, x2, y2, x3, y3, hl, hw)) return false
        return true
    }

    private fun cross(ax: Float, ay: Float, bx: Float, by: Float): Float = ax * by - ay * bx

    /** The squared distance from the origin to the segment (ax, ay)-(bx, by). */
    private fun segDist2(ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay
        val l2 = dx * dx + dy * dy
        val t = if (l2 < 1e-9f) 0f else (-(ax * dx + ay * dy) / l2).coerceIn(0f, 1f)
        val x = ax + dx * t; val y = ay + dy * t
        return x * x + y * y
    }

    /** Whether axis ([nx], [ny]) separates the 4 points from the triangle (hl, hw), (hl, -hw), (-hl, 0). */
    private fun separates(nx: Float, ny: Float, x0: Float, y0: Float, x1: Float, y1: Float, x2: Float, y2: Float,
                          x3: Float, y3: Float, hl: Float, hw: Float): Boolean {
        val t0 = nx * hl + ny * hw; val t1 = nx * hl - ny * hw; val t2 = -nx * hl
        val tMin = min(t0, min(t1, t2)); val tMax = max(t0, max(t1, t2))
        val p0 = nx * x0 + ny * y0; val p1 = nx * x1 + ny * y1; val p2 = nx * x2 + ny * y2; val p3 = nx * x3 + ny * y3
        val pMin = min(min(p0, p1), min(p2, p3)); val pMax = max(max(p0, p1), max(p2, p3))
        return pMax < tMin || pMin > tMax
    }

    /** Whether (x, y) lies in the triangle (hl, hw), (hl, -hw), (-hl, 0). */
    fun inTriangle(x: Float, y: Float, hl: Float, hw: Float): Boolean {
        if (x > hl || x < -hl) return false
        // the half width at x: hw at the base, 0 at the apex
        val half = hw * (x + hl) / (2f * hl)
        return abs(y) <= half
    }

    /** Where along (ax, ay)-(bx, by) (0..1) it crosses the segment (cx, cy)-(dx, dy); 2: it doesn't. */
    private fun segCross(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float, dx: Float, dy: Float): Float {
        val rx = bx - ax; val ry = by - ay
        val sx = dx - cx; val sy = dy - cy
        val den = rx * sy - ry * sx
        if (abs(den) < 1e-9f) return 2f
        val t = ((cx - ax) * sy - (cy - ay) * sx) / den
        val u = ((cx - ax) * ry - (cy - ay) * rx) / den
        return if (t in 0f..1f && u in 0f..1f) t else 2f
    }

    /**
     * How far along a ray from ([ox], [oy]) in the unit direction ([ux], [uy]), up to [len], it first meets a missile
     * at ([mx], [my]) (facing ([c], [s]), shape as [contact]); -1: it doesn't. A beam is the ray.
     */
    fun rayContact(ox: Float, oy: Float, ux: Float, uy: Float, len: Float, mx: Float, my: Float, c: Float, s: Float,
                   radius: Float, hl: Float, hw: Float): Float {
        // the ray as a point moving from the origin at (ux, uy) x len over one unit of time, relative to the missile
        val t = contact(ox - mx, oy - my, ux * len, uy * len, 1f, c, s, radius, hl, hw)
        return if (t < 0f) -1f else t * len
    }

    /**
     * The closest a point at ([px], [py]) moving at ([qx], [qy]) (relative to a missile's centre) comes within [dt]:
     * out = [time, distance].
     */
    fun closest(px: Float, py: Float, qx: Float, qy: Float, dt: Float, out: FloatArray) {
        val q2 = qx * qx + qy * qy
        val t = if (q2 < 1e-9f) 0f else (-(px * qx + py * qy) / q2).coerceIn(0f, dt)
        val ex = px + qx * t; val ey = py + qy * t
        out[0] = t; out[1] = sqrt(ex * ex + ey * ey)
    }

    /**
     * A flak burst's damage to a missile whose bounds are [dist] from its centre (DamagingExplosionSpec as
     * ProximityFuseAI.updateDamage sets it: max = the shell's damage within the core radius, min = half at the edge of
     * [radius]; between them a linear falloff), 0 beyond [radius].
     */
    fun blastDamage(dist: Float, core: Float, radius: Float, damage: Float): Float = when {
        dist > radius -> 0f
        dist <= core || radius <= core -> damage
        else -> damage * (1f - 0.5f * (dist - core) / (radius - core))
    }
}

/**
 * Each step of the vanilla sim, after every missile has flown it: the PD projectiles in flight move along their
 * path over the step and the first hostile missile each meets takes its damage (the collision matrix: PROJECTILE vs
 * MISSILE_FF / MISSILE_NO_FF, hostile only, combat/E/A.java:53-68, RC7; segment against the circle, then the
 * bounds); a flak shell bursts within its fuse range of the nearest one (ProximityFuseAI.advance) or at its range's
 * end, its blast taking every hostile missile within its radius; each beam tick takes the first hostile missile on
 * its ray. Missiles fly straight within the step ([PdTargets] holds them at its end, with their velocity). The damage
 * lands from the missile's next step ([MissileSim.pdHit]), so it dies there, as it would within the frame it was hit.
 */
internal class PdSweep(
    private val sims: Array<MissileSim>,
    private val shots: PdShots,
    private val fires: Array<PdFire>,
) {
    private val tg = PdTargets()
    private val bounds = FloatArray(2)
    private val cl = FloatArray(2)

    fun step(i: Int) {
        // candidates still pending fire first (a side none of whose PD saw a missile this step resolves here)
        for (f in fires) f.resolveBeforeStep(i)
        if (shots.n == 0 && shots.nb == 0) return
        tg.clear()
        for (s in sims) if (s.hasLive()) s.pdTargets(tg, bounds)
        val te = (i + 1) * DT
        if (shots.flares.n > 0) shots.flares.pdTargets(tg, te)
        if (tg.n > 0) {
            val ts = i * DT
            for (j in 0 until shots.n) projectile(j, ts, te, i)
            for (b in 0 until shots.nb) beam(b, te, i)
        }
        java.util.Arrays.fill(shots.bwho, 0, shots.nb, null)
        shots.nb = 0
    }

    private fun projectile(j: Int, ts: Float, te: Float, i: Int) {
        val sh = shots
        val a = max(sh.t0[j], ts); val b = min(sh.tEnd[j], te)
        if (b <= a) return
        val vx = sh.vx[j]; val vy = sh.vy[j]
        val sx = sh.x[j] + vx * (a - sh.t0[j]); val sy = sh.y[j] + vy * (a - sh.t0[j])
        val ex = sx + vx * (b - a); val ey = sy + vy * (b - a)
        val own = sh.owner[j]; val fuse = sh.fuse[j]; val dt = b - a
        // its collision segment behind its point at the step's end (no longer than it has flown), along its flight
        val spd = sqrt(vx * vx + vy * vy)
        val len = if (sh.tail[j] <= 0f || spd < 1e-3f) 0f else min(sh.tail[j], spd * (b - sh.t0[j]))
        val ux = if (len <= 0f) 0f else vx / spd; val uy = if (len <= 0f) 0f else vy / spd
        var best = Float.MAX_VALUE; var bestM = -1; var fused = false
        tg.grid.forEachNear(min(sx, ex), min(sy, ey), max(sx, ex), max(sy, ey), fuse + len + tg.maxV * (te - a)) { m ->
            if (tg.owner[m] != own && tg.hp[m] > 0f) {
                // the missile at time a, flying straight to where it is at the step's end
                val back = te - a
                val px = sx - (tg.x[m] - tg.vx[m] * back); val py = sy - (tg.y[m] - tg.vy[m] * back)
                val qx = vx - tg.vx[m]; val qy = vy - tg.vy[m]
                val tc = if (len <= 0f) PdGeom.contact(px, py, qx, qy, dt, tg.cos[m], tg.sin[m], tg.r[m], tg.hl[m], tg.hw[m])
                    else PdGeom.sweptContact(px, py, qx, qy, dt, ux, uy, len, tg.cos[m], tg.sin[m], tg.r[m], tg.hl[m], tg.hw[m])
                if (tc >= 0f && tc < best) { best = tc; bestM = m; fused = false }
                if (fuse > 0f) {
                    PdGeom.closest(px, py, qx, qy, dt, cl)
                    if (cl[1] <= fuse + PdGeom.reach(tg.r[m], tg.hl[m], tg.hw[m]) && cl[0] < best) { best = cl[0]; bestM = m; fused = true }
                }
            }
        }
        if (bestM >= 0) {
            val dmg = sh.damageAt(j, a + best)
            sh.tEnd[j] = a + best
            if (fused) burst(j, sx + vx * best, sy + vy * best, te - (a + best), i)
            else hit(bestM, dmg, sh.who[j], i)
        } else if (fuse > 0f && sh.tEnd[j] <= te) {
            // a flak shell at its range's end bursts where it is (ProximityFuseAI: isFading explodes it)
            burst(j, ex, ey, te - b, i)
        }
    }

    /** Flak shell [j] bursts at (x, y), [back] s before the step's end. */
    private fun burst(j: Int, x: Float, y: Float, back: Float, i: Int) {
        val sh = shots
        val radius = max(sh.blast[j], sh.fuse[j]); val own = sh.owner[j]
        tg.grid.forEachNear(x, y, x, y, radius + tg.maxV * back) { m ->
            if (tg.owner[m] != own && tg.hp[m] > 0f) {
                val dx = tg.x[m] - tg.vx[m] * back - x; val dy = tg.y[m] - tg.vy[m] * back - y
                val dist = max(0f, sqrt(dx * dx + dy * dy) - PdGeom.reach(tg.r[m], tg.hl[m], tg.hw[m]))
                val d = PdGeom.blastDamage(dist, sh.fuse[j], radius, sh.damage[j])
                if (d > 0f) hit(m, d, sh.who[j], i)
            }
        }
    }

    private fun beam(b: Int, te: Float, i: Int) {
        val sh = shots
        val ox = sh.bx[b]; val oy = sh.by[b]; val ux = sh.bux[b]; val uy = sh.buy[b]; val len = sh.blen[b]
        val back = te - sh.bt[b]
        val fx = ox + ux * len; val fy = oy + uy * len
        val own = sh.bown[b]
        var best = Float.MAX_VALUE; var bestM = -1
        tg.grid.forEachNear(min(ox, fx), min(oy, fy), max(ox, fx), max(oy, fy), tg.maxV * back) { m ->
            if (tg.owner[m] != own && tg.hp[m] > 0f) {
                val d = PdGeom.rayContact(ox, oy, ux, uy, len, tg.x[m] - tg.vx[m] * back, tg.y[m] - tg.vy[m] * back,
                    tg.cos[m], tg.sin[m], tg.r[m], tg.hl[m], tg.hw[m])
                if (d >= 0f && d < best) { best = d; bestM = m }
            }
        }
        if (bestM >= 0) hit(bestM, sh.bdmg[b], sh.bwho[b], i)
    }

    private fun hit(m: Int, d: Float, who: String?, i: Int) {
        val s = tg.sim[m]
        if (s != null) s.pdHit(tg.k[m], i + 1, d, who) else shots.flares.hit(tg.k[m], d)
        tg.hp[m] -= d
    }
}
