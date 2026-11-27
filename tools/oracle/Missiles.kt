package org.starficz.combataitweaks.oracle

// Offline only, pure. Missiles: a schedule, debt, and coordinated time-on-target salvos (docs/oracle-design.md §4.3b;
// brief B scope 9):
// - per ship and weapon: usable ammo = ammo left + regeneration x the expected rest of the battle; fire time = how long
//   it could fire every time its cooldown is ready before running dry; schedule = usable salvos spread over the rest of
//   the battle; debt = salvos fired ahead of it, banked = salvos behind it; a regenerating weapon at full ammo counts
//   as banked;
// - expected rest of the battle: the current focus assignment's slowest kill time, capped at the battle cap less the
//   time elapsed;
// - the salvo test every [SearchConfig.salvoEvery] s, with and without a time-on-target salvo, per candidate target
//   (at most [SearchConfig.salvoTargets] focus targets): who fires (ships whose missiles reach it, firing keeping each
//   weapon within [SearchConfig.debtLimit] salvos of debt), the launch offsets (all arrive together), corrected from
//   the sim's flight times when arrivals spread more than [SearchConfig.totSpread] s;
// - fire on a spike (the gain above the mean + [SearchConfig.spikeSd] SD of the last [SearchConfig.spikeWindow]
//   tests' gains) or when banked missiles pile up and the gain is positive;
// - every test logged, fired or not ([SalvoLog]).

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** One missile weapon's static data and ammo now. */
internal class MissileWeapon(
    /** Ship agent and the weapon's index in its shooter. */
    val ship: Int, val weapon: Int,
    val ammo: Int, val maxAmmo: Int,
    /** Ammo regenerated per second (0: none). */
    val regen: Float,
    /** Ammo one salvo (a burst) uses. */
    val burst: Int,
    /** Seconds from one salvo to the next when it fires every time it is ready (charge-up + burst + cooldown). */
    val refire: Float,
    /** Damage one salvo delivers (the bank rule's "missile damage"). */
    val salvoDamage: Float,
    /** Its missile's flight: launch speed, top speed, acceleration, and the range it reaches (su). */
    val launchSpeed: Float, val maxSpeed: Float, val accel: Float, val range: Float,
    /** Its slot id (the executor's MissileLaunch.slotId) and its ship's id. */
    val slotId: String = "", val shipId: String = "",
)

internal object MissileMath {
    /** Expected rest of the battle (§4.3b): the slowest kill time, capped at [cap] - [elapsed], at least 0. */
    fun rest(slowestKill: Double, elapsed: Float, cap: Float): Double = max(0.0, min(slowestKill, (cap - elapsed).toDouble()))

    /** Ammo left plus regeneration over [rest] s. */
    fun usable(w: MissileWeapon, rest: Double): Double = w.ammo + w.regen * rest

    /** Salvos the usable ammo makes. */
    fun salvos(w: MissileWeapon, rest: Double): Double = usable(w, rest) / max(1, w.burst)

    /** Fire time: seconds it could fire every time it is ready before running dry. */
    fun fireTime(w: MissileWeapon, rest: Double): Double = salvos(w, rest) * w.refire

    /** The schedule's salvo rate, per second (usable salvos over the rest of the battle; 0 with no rest left). */
    fun rate(w: MissileWeapon, rest: Double): Double = if (rest <= 0.0) 0.0 else salvos(w, rest) / rest

    /** A regenerating weapon at full ammo (regeneration it can't store is wasted: banked). */
    fun full(w: MissileWeapon): Boolean = w.regen > 0f && w.maxAmmo > 0 && w.ammo >= w.maxAmmo

    /**
     * Seconds for a missile to cover [dist] su: from its launch speed up to its top speed at its acceleration, then at
     * top speed (straight flight; corrected from the sim's flight times).
     */
    fun flightTime(w: MissileWeapon, dist: Float): Float {
        val v0 = max(1f, w.launchSpeed); val v1 = max(v0, w.maxSpeed)
        if (w.accel <= 0f || v1 <= v0) return dist / v0
        val tAcc = (v1 - v0) / w.accel
        val dAcc = (v0 + v1) * 0.5f * tAcc
        if (dist <= dAcc) {
            // dist = v0 t + a t^2 / 2
            val a = w.accel
            return ((-v0 + sqrt(v0 * v0 + 2f * a * dist)) / a)
        }
        return tAcc + (dist - dAcc) / v1
    }

    /** Launch offsets (seconds after the salvo's start) so that missiles with [flight] times all arrive together. */
    fun offsets(flight: FloatArray): FloatArray { val m = flight.maxOrNull() ?: 0f; return FloatArray(flight.size) { m - flight[it] } }

    /** Arrival times of launches at [offsets] with measured flight times [measured] (NaN: none). */
    fun arrivals(offsets: FloatArray, measured: FloatArray): FloatArray = FloatArray(offsets.size) { offsets[it] + measured[it] }

    /** Spread of [arr]'s finite arrival times (0 with fewer than 2). */
    fun spread(arr: FloatArray): Float { val f = arr.filter { it.isFinite() }; return if (f.size < 2) 0f else f.max() - f.min() }

    /**
     * Offsets corrected from the sim's own flight times ([measured]; NaN keeps the estimate) when the arrivals spread
     * more than [maxSpread] s; else [offsets] unchanged.
     */
    fun corrected(offsets: FloatArray, estimated: FloatArray, measured: FloatArray, maxSpread: Float): FloatArray {
        if (spread(arrivals(offsets, measured)) <= maxSpread) return offsets
        return offsets(FloatArray(estimated.size) { if (measured[it].isFinite()) measured[it] else estimated[it] })
    }
}

/**
 * The schedule's books: per weapon its balance in salvos (positive: banked, behind schedule; negative: debt, ahead of
 * it). Each update accrues the schedule's rate over the time passed; each salvo fired takes one off (decision S1;
 * accrual from the battle's start).
 */
internal class MissileLedger(private val debtLimit: Double) {
    private val bal = HashMap<Long, Double>()
    private fun key(ship: Int, weapon: Int) = ship.toLong() shl 32 or (weapon.toLong() and 0xffffffffL)

    fun balance(w: MissileWeapon): Double = bal[key(w.ship, w.weapon)] ?: 0.0

    /** [dt] s passed with [rest] s of battle expected: the schedule's salvos accrue. */
    fun accrue(w: MissileWeapon, dt: Double, rest: Double) { val k = key(w.ship, w.weapon); bal[k] = (bal[k] ?: 0.0) + MissileMath.rate(w, rest) * dt }

    fun fired(w: MissileWeapon, salvos: Int = 1) { val k = key(w.ship, w.weapon); bal[k] = (bal[k] ?: 0.0) - salvos }

    /** Salvos banked (a full regenerating weapon at least 1). */
    fun banked(w: MissileWeapon): Double = max(max(0.0, balance(w)), if (MissileMath.full(w)) 1.0 else 0.0)

    fun debt(w: MissileWeapon): Double = max(0.0, -balance(w))

    /** Firing one more salvo keeps it within the debt limit (and it has ammo for one). */
    fun mayFire(w: MissileWeapon): Boolean = w.ammo >= max(1, w.burst) && balance(w) - 1.0 >= -debtLimit - 1e-9
}

/** The fire decision of one salvo test. */
internal enum class SalvoCall(val key: String) { SPIKE("spike"), BANK("bank"), NO("no") }

internal object SalvoRule {
    /**
     * Who fires on a target (§4.3b): every weapon whose missiles reach it ([dist] by ship agent: the distance its
     * missiles must fly) and that may fire within the debt limit; launch offsets so all arrive together.
     */
    fun salvo(weapons: List<MissileWeapon>, dist: (Int) -> Float, ledger: MissileLedger): Pair<List<MissileWeapon>, FloatArray> {
        val w = weapons.filter { it.range >= dist(it.ship) && ledger.mayFire(it) }
        val flight = FloatArray(w.size) { MissileMath.flightTime(w[it], dist(w[it].ship)) }
        return w to MissileMath.offsets(flight)
    }

    /**
     * The bank rule's counts over the fleet's missile [weapons]: ships with at least 1 salvo banked on some weapon, the
     * salvo damage of those ships' banked weapons (decision S3: "ships holding a third of the fleet's missile
     * damage" as their banked weapons' salvo damage over every weapon's), and the fleet's.
     */
    fun bank(weapons: List<MissileWeapon>, ledger: MissileLedger): Triple<Int, Double, Double> {
        val banked = weapons.filter { ledger.banked(it) >= 1.0 }
        return Triple(banked.map { it.ship }.distinct().size, banked.sumOf { it.salvoDamage.toDouble() }, weapons.sumOf { it.salvoDamage.toDouble() })
    }

    /** Mean and SD of [history]'s last [window] gains (NaN SD with fewer than 2). */
    fun baseline(history: List<Double>, window: Int): Pair<Double, Double> {
        val h = history.takeLast(window)
        if (h.isEmpty()) return Double.NaN to Double.NaN
        val m = h.average()
        val sd = if (h.size < 2) Double.NaN else sqrt(h.sumOf { (it - m) * (it - m) } / (h.size - 1))
        return m to sd
    }

    /**
     * The call on [gain]: a spike over the baseline of [history] (decision S2: one entry per test, that test's best
     * target's gain, fleet-wide; with fewer than [window] tests the baseline is over what there is, none with fewer than 2), else banked missiles piling up and the gain
     * positive: [bankedShips] (ships with at least 1 salvo banked) at least [minShips], or their missile damage
     * [bankedDamage] at least [share] of the fleet's [fleetDamage].
     */
    fun call(gain: Double, history: List<Double>, window: Int, sd: Double, bankedShips: Int, minShips: Int,
             bankedDamage: Double, fleetDamage: Double, share: Double): SalvoCall {
        val (m, s) = baseline(history, window)
        if (!s.isNaN() && gain > m + sd * s) return SalvoCall.SPIKE
        val piled = bankedShips >= minShips || (fleetDamage > 0.0 && bankedDamage >= share * fleetDamage)
        if (piled && gain > 0.0) return SalvoCall.BANK
        return SalvoCall.NO
    }
}

/** One salvo test's log line (§4.3b's tuning log), fired or not. */
internal class SalvoLog(
    val time: Float, val fight: Int, val target: String,
    /** Participating ships and weapons: id, weapon index, debt, banked, planned launch offset (s). */
    val ships: List<SalvoShip>,
    val gain: Double, val gainSe: Double, val salts: Int,
    val baseMean: Double, val baseSd: Double,
    val call: SalvoCall, val fired: Boolean,
    /** Fired salvos: the measured arrival spread (s) and the realised Lanchester change over the next 10 s vs the forecast; NaN until known. */
    val spread: Float = Float.NaN, val realised: Double = Double.NaN,
) {
    class SalvoShip(val id: String, val weapon: Int, val debt: Double, val banked: Double, val offset: Float)

    fun json(): String {
        val sb = StringBuilder(256)
        sb.append("{\"k\":\"salvo\",\"t\":").append(time).append(",\"fight\":").append(fight).append(",\"tg\":").append(SearchLog.q(target))
            .append(",\"ships\":[")
        ships.joinTo(sb, ",") { "[" + SearchLog.q(it.id) + "," + it.weapon + "," + SearchLog.r(it.debt, 2) + "," + SearchLog.r(it.banked, 2) + "," +
            SearchLog.r(it.offset.toDouble(), 2) + "]" }
        sb.append("],\"gain\":").append(SearchLog.r(gain, 4)).append(",\"se\":").append(SearchLog.r(gainSe, 4)).append(",\"salts\":").append(salts)
            .append(",\"base\":[").append(SearchLog.r(baseMean, 4)).append(",").append(SearchLog.r(baseSd, 4)).append("]")
            .append(",\"call\":\"").append(call.key).append("\",\"fired\":").append(if (fired) 1 else 0)
            .append(",\"spread\":").append(SearchLog.r(spread.toDouble(), 2)).append(",\"real\":").append(SearchLog.r(realised, 4)).append("}")
        return sb.toString()
    }
}
