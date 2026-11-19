package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI
import com.fs.starfarer.api.combat.listeners.DamageListener

/**
 * Each ship's damage taken (hull + armor + shield), kept for the last ~12 s: vanilla's ship statistics
 * (obf combat/entities/oooO.java) feed AI rules with the last 10 s of it (the drone strike's "+3 when the target is at
 * high flux and lost 20 % of its hull's worth in 10 s"). A ship's listener is attached the first time it is asked for;
 * until then (and for its first window) its history reads short.
 */
object DamageHistory {
    private class Ring { val t = FloatArray(512); val d = FloatArray(512); var head = 0; var n = 0 }
    private val rings = java.util.WeakHashMap<ShipAPI, Ring>()

    private fun now() = Global.getCombatEngine()?.getTotalElapsedTime(false) ?: 0f

    /** Damage taken over the last [window] engine seconds (-1: not tracked before this call). */
    @Synchronized
    fun recent(ship: ShipAPI, window: Float = 10f): Float {
        val r = rings[ship] ?: run { attach(ship); return -1f }
        val from = now() - window
        var sum = 0f
        for (k in 0 until r.n) {
            val i = ((r.head - 1 - k) % r.t.size + r.t.size) % r.t.size
            if (r.t[i] < from) break
            sum += r.d[i]
        }
        return sum
    }

    private fun attach(ship: ShipAPI) {
        val r = Ring()
        rings[ship] = r
        ship.addListener(DamageListener { _, target, res: ApplyDamageResultAPI ->
            if (target !== ship) return@DamageListener
            val d = res.damageToHull + res.totalDamageToArmor + res.damageToShields
            if (d > 0f) synchronized(this) {
                r.t[r.head] = now(); r.d[r.head] = d
                r.head = (r.head + 1) % r.t.size
                if (r.n < r.t.size) r.n++
            }
        })
    }
}
