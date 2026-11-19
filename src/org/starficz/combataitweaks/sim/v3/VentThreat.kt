package org.starficz.combataitweaks.sim.v3

// Pure: no game API (the frame AI reads the missiles and fighters; the unit tests check the rules).

import org.starficz.combataitweaks.sim.DamageKind
import kotlin.math.max
import kotlin.math.min

/**
 * The greedy-vent veto's threat (docs/v3-design.md §14, after n60): what hostile missiles in flight and fighters attacking
 * the ship would put on its armor during a vent (the vent + the shield's unfold + a margin), in armor-hit damage
 * (raw x the game's armor multiplier for the damage type). The frame AI vetoes the vent when it exceeds
 * [threshold]. A venting ship fires nothing, its own PD included, so nothing is taken off for it.
 *
 * Counted:
 * - a missile that can still reach the ship within its remaining flight time, and either is guided at the ship or (no
 *   guidance target) has a straight path passing within the ship's radius + [PATH_MARGIN]; a missile guided at
 *   another ship is not; x [MISSILE_LAND] (misses and allied PD; n60: 26-40 % of rockets, SRMs, bombs and locusts
 *   aimed at shielded ships with their PD up landed, 73-100 % of pilums and breaches);
 * - a fighter whose ship target is the ship and that can reach its weapon range within the window: its loaded
 *   payload (ammo weapons, not anti-fighter or PD ones: bombs, rockets, torpedoes) in full (n59: 20 of 20 hoplon
 *   annihilator rockets landed), and its guns' dps x the window x [GUN_SHARE].
 */
object VentThreat {
    /** Share of a missile's damage counted: some miss or are shot down by allies' PD. */
    const val MISSILE_LAND = 0.5f
    /** Share of a fighter gun's dps x the window counted: strafing runs keep it on target part of the time. */
    const val GUN_SHARE = 0.5f
    /** The veto's threshold: the larger of ARMOR_K x the armor rating and HULL_K x the max hull. */
    const val ARMOR_K = 2f
    const val HULL_K = 0.1f
    /** An unguided missile's straight path counts as a hit within the ship's radius + this. */
    const val PATH_MARGIN = 50f
    /** Seconds a missile flies on past its max flight time (its fade). */
    const val FADE = 0.5f

    /** The game's armor damage multiplier for a damage type. */
    fun armorMult(kind: DamageKind): Float = when (kind) {
        DamageKind.HIGH_EXPLOSIVE -> 2f
        DamageKind.KINETIC -> 0.5f
        DamageKind.FRAGMENTATION -> 0.25f
        DamageKind.ENERGY, DamageKind.OTHER -> 1f
    }

    /** Seconds of [window] a missile can still fly (its remaining flight time + [FADE]; no max flight time: all). */
    fun horizon(window: Float, flightTime: Float, maxFlightTime: Float): Float =
        if (maxFlightTime > 0f) min(window, max(0f, maxFlightTime - flightTime) + FADE) else window

    /**
     * Whether a hostile missile lands on the ship within [horizon] s. [dx], [dy]: missile minus ship position; [rvx],
     * [rvy]: missile minus ship velocity; [radius]: the ship's (+ margin). [targetsShip]: its guidance target is the
     * ship; [guidedElsewhere]: it has another guidance target.
     */
    fun missileLands(dx: Float, dy: Float, rvx: Float, rvy: Float, maxSpeed: Float, horizon: Float, radius: Float,
                     targetsShip: Boolean, guidedElsewhere: Boolean): Boolean {
        val reach = maxSpeed * horizon + radius
        if (dx * dx + dy * dy > reach * reach) return false
        if (targetsShip) return true
        if (guidedElsewhere) return false
        val v2 = rvx * rvx + rvy * rvy
        val t = if (v2 < 1f) 0f else (-(dx * rvx + dy * rvy) / v2).coerceIn(0f, horizon)
        val cx = dx + rvx * t; val cy = dy + rvy * t
        val r = radius + PATH_MARGIN
        return cx * cx + cy * cy <= r * r
    }

    /** A landing missile's counted armor-hit damage. */
    fun missileDamage(damage: Float, kind: DamageKind): Float = damage * armorMult(kind) * MISSILE_LAND

    /** Whether a fighter [dist] away (centres) can bring its weapons ([weaponRange]) to the ship within [window] s. */
    fun fighterInReach(dist: Float, radius: Float, maxSpeed: Float, window: Float, weaponRange: Float): Boolean =
        dist - radius <= maxSpeed * window + weaponRange

    /** A fighter's loaded payload weapon: [ammo] shots of [damagePerShot]. */
    fun payloadDamage(ammo: Int, damagePerShot: Float, kind: DamageKind): Float =
        max(0, ammo) * damagePerShot * armorMult(kind)

    /** A fighter's gun over the window. */
    fun gunDamage(dps: Float, kind: DamageKind, window: Float): Float = dps * window * GUN_SHARE * armorMult(kind)

    /** Counted damage over which the vent is vetoed. */
    fun threshold(armorRating: Float, maxHull: Float): Float = max(ARMOR_K * armorRating, HULL_K * maxHull)
}
