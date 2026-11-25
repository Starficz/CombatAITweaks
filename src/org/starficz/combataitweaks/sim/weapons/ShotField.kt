package org.starficz.combataitweaks.sim.weapons

import kotlin.math.max
import org.starficz.combataitweaks.sim.model.*

// Pure. Every projectile in flight on the field, whoever fired it and at whom (vanilla's AI grid holds them all; its
// incoming-damage estimator, combat/ai/C.java:420-517 RC7, scans every one within 2,500 of a ship, shots aimed at other
// ships included). The sim's gunfire otherwise exists only as hits queued on the ship it was aimed at.

/**
 * The field's projectiles in flight ([FireControl.shoot]'s and [FireControl.systemHit]'s shots, MIRV projectile
 * warheads), each on a straight line from where and when it was fired (vanilla's BallisticProjectile flies straight)
 * until it ends: at its impact when it was put on its target, else at its range. Missiles stay in their [MissileSim]s
 * (live, guided) and the snapshot's projectiles in the step loop's list ([capXY] / [capInfo], moved and removed there):
 * the scan reads those in place.
 *
 * Bucketed by armor damage (damage x the kind's armor mult; log2 bands, [band]): vanilla's scan skips a projectile
 * whose armor damage is at most a quarter of the ship's hull and at most 5 % of its max hull unless it came from a
 * missile (C.java:503-507), so a ship's scan walks only the bands above its threshold. That prunes the small-arms
 * fire that is most of the field; a spatial grid would not (C's reach is 2,500 su: most of a battle).
 */
internal class ShotField {
    /** One damage band's shots (structure of arrays; compacted each step). */
    internal class Band {
        var n = 0
        var x = FloatArray(16); var y = FloatArray(16)
        var vx = FloatArray(16); var vy = FloatArray(16)
        /** When it was fired at (x, y), and when it ends (impact or range). */
        var t0 = FloatArray(16); var tEnd = FloatArray(16)
        var damage = FloatArray(16); var emp = FloatArray(16)
        /** damage x the kind's armor mult (the size test's figure). */
        var armorDmg = FloatArray(16)
        var kind = IntArray(16); var owner = IntArray(16)
        /** Its source: an agent index, [FIGHTER_SRC] or [UNKNOWN_SRC]. */
        var src = IntArray(16)
        /** [FROM_MISSILE] / [NO_FF] bits. */
        var flags = IntArray(16)

        fun add(): Int {
            if (n == x.size) grow()
            return n++
        }

        private fun grow() {
            val c = x.size * 2
            x = x.copyOf(c); y = y.copyOf(c); vx = vx.copyOf(c); vy = vy.copyOf(c); t0 = t0.copyOf(c); tEnd = tEnd.copyOf(c)
            damage = damage.copyOf(c); emp = emp.copyOf(c); armorDmg = armorDmg.copyOf(c); kind = kind.copyOf(c)
            owner = owner.copyOf(c); src = src.copyOf(c); flags = flags.copyOf(c)
        }

        /** Drops the shots ended by [now] (order not kept). */
        fun compact(now: Float) {
            var k = 0
            while (k < n) {
                if (tEnd[k] > now) { k++; continue }
                val l = n - 1
                if (k != l) {
                    x[k] = x[l]; y[k] = y[l]; vx[k] = vx[l]; vy[k] = vy[l]; t0[k] = t0[l]; tEnd[k] = tEnd[l]
                    damage[k] = damage[l]; emp[k] = emp[l]; armorDmg[k] = armorDmg[l]; kind[k] = kind[l]
                    owner[k] = owner[l]; src[k] = src[l]; flags[k] = flags[l]
                }
                n = l
            }
        }
    }

    /** Bands 0..[TOP] by log2 of the armor damage ([band]), and [ALWAYS]: shots from missiles (no size test). */
    val bands = Array(ALWAYS + 1) { Band() }

    /** Point defense's projectiles in flight and beam ticks ([PdShots]; per-shot PD). */
    val pd = PdShots()

    /** The snapshot's projectiles in flight: (x, y, time left) and their capture, moved and removed by the step loop. */
    val capXY = ArrayList<FloatArray>()
    val capInfo = ArrayList<InFlightShot>()

    /** Ship id -> agent index, or [FIGHTER_SRC] for a fighter's (set by the sim before the first shot). */
    val srcIndex = HashMap<String, Int>()

    var armorMult: FloatArray = DamageRules().armorMult

    private var lastSrcId: String? = null
    private var lastSrcVal: Int = UNKNOWN_SRC

    fun srcOf(id: String): Int {
        if (id === lastSrcId) return lastSrcVal
        val v = srcIndex[id] ?: UNKNOWN_SRC
        lastSrcId = id
        lastSrcVal = v
        return v
    }

    /** A new run: no shots; the snapshot's projectiles go into [capXY] / [capInfo]. */
    fun capture(shots: List<InFlightShot>) {
        for (b in bands) b.n = 0
        pd.clear()
        pd.armorMult = armorMult
        srcIndex.clear()
        lastSrcId = null
        lastSrcVal = UNKNOWN_SRC
        capXY.clear(); capInfo.clear()
        for (s in shots) { capXY += floatArrayOf(s.x, s.y, s.timeLeft); capInfo += s }
    }

    /**
     * A projectile fired at time [t0] from ([x], [y]) at velocity ([vx], [vy]), in flight until [tEnd]; [flags]:
     * [FROM_MISSILE] (a missile's projectile warhead), [NO_FF] (its collision class spares its own side: a fighter's).
     */
    fun add(x: Float, y: Float, vx: Float, vy: Float, t0: Float, tEnd: Float, owner: Int, src: Int, damage: Float,
            emp: Float, kind: DamageKind, flags: Int) {
        if (tEnd <= t0) return
        val ad = damage * armorMult[kind.ordinal]
        val b = bands[if (flags and FROM_MISSILE != 0) ALWAYS else band(ad)]
        val k = b.add()
        b.x[k] = x; b.y[k] = y; b.vx[k] = vx; b.vy[k] = vy; b.t0[k] = t0; b.tEnd[k] = tEnd
        b.damage[k] = damage; b.emp[k] = emp; b.armorDmg[k] = ad; b.kind[k] = kind.ordinal
        b.owner[k] = owner; b.src[k] = src; b.flags[k] = flags
    }

    /** Drops the shots ended by [now] (each step). */
    fun compact(now: Float) { for (b in bands) if (b.n > 0) b.compact(now); if (pd.n > 0) pd.compact(now) }

    fun size(): Int { var s = pd.n; for (b in bands) s += b.n; return s }

    companion object {
        const val FROM_MISSILE = 1
        const val NO_FF = 2
        const val FIGHTER_SRC = -2
        const val UNKNOWN_SRC = -1
        /** The highest log2 band (2,048 armor damage and up). */
        const val TOP = 11
        const val ALWAYS = TOP + 1

        /** The band of a shot of armor damage [ad]: floor(log2), 0 below 2, [TOP] from 2^TOP. */
        fun band(ad: Float): Int {
            if (!(ad >= 2f)) return 0
            val e = java.lang.Math.getExponent(ad)
            return if (e >= TOP) TOP else e
        }

        /** Whether band [b] can hold a shot over [threshold] (its upper bound, 2^(b+1), is above it). */
        fun bandAbove(b: Int, threshold: Float): Boolean = b >= TOP || (1 shl (b + 1)).toFloat() > threshold

        /** A shot's flight time to its range (speed 0: none). */
        fun rangeLife(range: Float, speed: Float): Float = if (speed > 0f) max(0f, range) / speed else 0f
    }
}
