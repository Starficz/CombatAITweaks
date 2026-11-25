package org.starficz.combataitweaks.sim.weapons

import java.util.IdentityHashMap
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*

/**
 * The detached runner's per-shot fire audit (docs/vanilla-ai/fire-gap-report.md): what each shot of a [VanillaSim]
 * run was, and what became of it (landed, missed the lead point, shot down, expired, still flying). Pure
 * instrumentation: only the runner creates one; the game never does, and every hook is a no-op without it.
 */
class FireAudit {
    /** BLOCKED: a missile that ran into another ship on its way (v3.5 4c). FLARE: lured by flares, or ran into one. */
    enum class Fate { NONE, LANDED, LEAD_MISS, PD, EXPIRED, BLOCKED, FLARE }

    /** One shot (or one launched missile, MIRV warheads included) at [target]. */
    class Shot(
        val shooter: String, val weapon: SimWeapon, val target: String, val step: Int,
        /** Damage counted as fired (FireControl.firedBy's count). */
        val damage: Float,
        /** Mount to target centre when fired. */
        val dist: Float,
        /** Aimed and in range; a projectile off target produces nothing. */
        val onTarget: Boolean,
        /** The spread-cone hit chance applied to the hit's damage (1 for missiles). */
        val chance: Float,
    ) {
        var landed = 0f
        var landedShield = 0f
        var leadMiss = 0f
        var fate = Fate.NONE
        /** Missiles: damage of warheads or payload ticks shot down / expired. */
        var lost = 0f
    }

    val shots = ArrayList<Shot>()
    private val byHit = IdentityHashMap<Hit, Shot>()
    private val byMissile = IdentityHashMap<InFlightMissile, Shot>()
    private val byShot = IdentityHashMap<InFlightShot, Shot>()

    /** Landed hits that came from no recorded shot (systems, missiles in flight at the snapshot), by source and step. */
    val untracked = HashMap<String, FloatArray>()
    /** Per agent per step: flux level and whether it was overloaded or venting (sim state). */
    val flux = HashMap<String, FloatArray>()
    val down = HashMap<String, BooleanArray>()

    internal fun shot(w: SimWeapon, shooter: SimShooter, target: String, i: Int, damage: Float, dist: Float,
                      onTarget: Boolean, chance: Float, hit: Hit?, missile: InFlightMissile?) {
        val s = Shot(shooter.shipId, w, target, i, damage, dist, onTarget, chance)
        shots += s
        if (hit != null) byHit[hit] = s
        if (missile != null) byMissile[missile] = s
    }

    internal fun missileHit(m: InFlightMissile, hit: Hit) { byMissile[m]?.let { byHit[hit] = it } }
    internal fun missileChild(parent: InFlightMissile, child: InFlightMissile) { byMissile[parent]?.let { byMissile[child] = it } }
    internal fun missileSubShot(parent: InFlightMissile, shot: InFlightShot) { byMissile[parent]?.let { byShot[shot] = it } }
    internal fun subShotHit(shot: InFlightShot, hit: Hit) { byShot[shot]?.let { byHit[hit] = it } }

    /** Per missile shot down by point defense: the weapon id whose shot or beam tick finished it. */
    val killer = IdentityHashMap<InFlightMissile, String>()
    internal fun missileKiller(m: InFlightMissile, weaponId: String) { killer.putIfAbsent(m, weaponId) }

    internal fun missileEnd(m: InFlightMissile, fate: Fate) {
        val s = byMissile[m] ?: return
        s.lost += m.damage
        if (s.fate == Fate.NONE) s.fate = fate
    }

    internal fun leadMiss(h: Hit) {
        val s = byHit.remove(h) ?: return
        s.leadMiss += h.damage
        if (s.fate == Fate.NONE) s.fate = Fate.LEAD_MISS
    }

    internal fun landed(h: Hit, i: Int, steps: Int, shieldUp: Boolean, target: String) {
        landedOn.getOrPut(target) { FloatArray(steps) }[i] += h.damage
        val s = byHit.remove(h)
        if (s == null) {
            untracked.getOrPut(h.sourceId) { FloatArray(steps) }[i] += h.damage
            return
        }
        s.landed += h.damage
        if (shieldUp) s.landedShield += h.damage
        s.fate = Fate.LANDED
        // when it landed, missiles apart from guns
        (if (s.weapon.missile != null) landedMissile else landedGun).getOrPut(s.shooter) { FloatArray(steps) }[i] += h.damage
        if (s.step < earlyBefore) landedEarly.getOrPut(s.shooter) { FloatArray(steps) }[i] += h.damage
    }

    /** Shots fired before this step count as early ([landedEarly]): the runner's window starts 1 s in. */
    var earlyBefore = 20
    /** Landed damage by the step it landed, per shooter, from shots fired before [earlyBefore]. */
    val landedEarly = HashMap<String, FloatArray>()
    /** All non-beam damage landed on each target by step (recorded shots or not). */
    val landedOn = HashMap<String, FloatArray>()

    /** Landed damage by the step it landed, per shooter: from missile weapons, and from guns. */
    val landedMissile = HashMap<String, FloatArray>()
    val landedGun = HashMap<String, FloatArray>()
}
