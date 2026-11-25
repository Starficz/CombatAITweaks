package org.starficz.combataitweaks.sim.systems

import kotlin.math.max
import kotlin.math.min
/*
 * Ship systems on the shared clock (plan §11b). A system's profile (capture/SystemProfiles) says what it does to its
 * ship's stats; the capture turns that into factors on each weapon ([WeaponBoost]) and the system's timing
 * ([ShooterSystem]). The sim only switches the factors on and off.
 */

/** Weapon types as the ship's stats split them. */
enum class WeaponClass { BALLISTIC, ENERGY, MISSILE, OTHER }

/**
 * A system AI's first evaluation after a snapshot, in seconds: vanilla's AIs run an IntervalTracker(min, max) since the
 * ship deployed (ai/system, RC7: W, ifsuper, A, E, R... 0.25-0.5 s; F 0.5-1 s; Q 1.5-2.5 s), so at a snapshot the
 * time to its next firing is the residual life of a U(min, max) interval: density P(I > r) / E[I], uniform to [min]
 * then falling to 0 at [max]. [u] (0..1, a roll per ship and snapshot) through that distribution's inverse. capture14's
 * logged AI evaluations: the first one 0.19 s (median) and 0.37 s (p90) after the snapshot for the 0.25-0.5 s trackers,
 * 0.36 / 0.73 s for F's; the sim took 0.25 x a per-ship constant (0-0.25 s, the same at every snapshot).
 */
fun trackerFirstEval(u: Float, min: Float, max: Float): Float {
    val g = u.coerceIn(0f, 1f) * 0.5f * (min + max)
    if (g <= min || max <= min) return g
    val span = max - min
    return max - kotlin.math.sqrt(max(0f, span * span - 2f * span * (g - min)))
}

/** Vanilla's setting `minRefireDelay`: a fire rate above 1 never makes a weapon delay shorter. */
const val MIN_REFIRE_DELAY = 0.05f

/**
 * A weapon delay [raw] at fire rate [rof] (translation of obfuscated code: the weapon trackers run the weapon's clock
 * at the fire rate; above 1, a delay that would end up under [MIN_REFIRE_DELAY] is only sped up to it, and one already
 * under it not at all).
 */
fun refireDelay(raw: Float, rof: Float): Float =
    if (rof <= 1f) raw / rof.coerceAtLeast(0.01f) else max(raw / rof, min(raw, MIN_REFIRE_DELAY))

/**
 * What the shooter's system does to one weapon while the system is on: factors on the weapon's values with the
 * system off. Fire rate shortens the cooldown, and for projectile weapons the charge-up and the delay between burst
 * shots too ([refireDelay]).
 */
class WeaponBoost(
    val rof: Float = 1f,
    val damage: Float = 1f,
    val flux: Float = 1f,
    val range: Float = 1f,
) {
    /** Whether the system makes this weapon any stronger (only then does it trigger a worst-case use). */
    val strengthens: Boolean get() = rof > 1.001f || damage > 1.001f || flux < 0.999f || range > 1.001f
}

/**
 * When a shooter's ship system can be on. Times are engine seconds after the snapshot. A use already on at the
 * snapshot counts at full strength over its whole on-time left; a new one by its ramps ([SystemClock]).
 */
class ShooterSystem(
    /** Seconds of the effect still to come at the snapshot (charge-up, active and charge-down left); 0 = off. */
    val onLeft: Float,
    /** The charge-down part of [onLeft] and [onTime]: left out when the ship's own fire counts it (see [SystemClock]). */
    val chargeDown: Float,
    /** On-time of a new use: charge-up + active + charge-down; Float.MAX_VALUE for toggles. */
    val onTime: Float,
    /** Seconds from the end of the effect until it can be used again. */
    val cooldown: Float,
    /** Seconds until it can be activated: cooldown, the current use or a reload; Float.MAX_VALUE = never. */
    val readyIn: Float,
    /** Uses left now; Int.MAX_VALUE for systems without charges. */
    val charges: Int = Int.MAX_VALUE,
    val maxCharges: Int = Int.MAX_VALUE,
    /** Charges regained per second, and progress (0..1) toward the next one. */
    val regen: Float = 0f,
    val regenProgress: Float = 0f,
    /** The system's spec id (blank: older snapshots) and its charge-up (engine seconds; 0 unknown). */
    val id: String = "",
    val chargeUp: Float = 0f,
    /** Vanilla's AI type of the system ("" unknown) and its spec's weapon types (WeaponTypes bits; -1 unknown). */
    val aiType: String = "",
    val weaponTypes: Int = -1,
)

/**
 * One branch's run of a [ShooterSystem].
 * @param autoUse used again whenever it is ready and its AI wants it (the vanilla sim: every ship). Without it only a
 * use already on at the snapshot counts, without its charge-down (the protected ship's and its side's own fire:
 * vanilla decides those, so the sim doesn't count on them).
 *
 * A new use's effect counts at full strength from the middle of its charge-up to the middle of its charge-down: the
 * same integrated effect as the stats scripts' linear ramps (AmmoFeedStats rate of fire 1 + level, HighEnergyFocusStats
 * +50 % x level; the sim used to count the whole on-time, +8 % for the ammo feeder). The use itself (busy, cooldown)
 * spans the whole on-time.
 */
class SystemClock(private val sys: ShooterSystem, private val autoUse: Boolean) {
    private var onFrom = 0f
    private var onUntil = if (autoUse) sys.onLeft else max(0f, sys.onLeft - sys.chargeDown)
    /** The current use's end (charge-down included): no new use before it. */
    private var usedUntil = sys.onLeft
    private var readyAt = sys.readyIn
    private var charges = if (sys.charges == Int.MAX_VALUE) Float.MAX_VALUE else sys.charges + sys.regenProgress
    private var lastTime = 0f
    /** Uses started in this run ([tryUse]): the replay's system-use count. */
    var uses = 0
        private set

    fun isOn(time: Float): Boolean = time >= onFrom && time < onUntil

    /** Seconds since the current use began (while on; a use on at the snapshot began before 0). */
    fun sinceUse(time: Float): Float = if (sys.onTime == Float.MAX_VALUE) Float.MAX_VALUE else time - (onUntil - sys.onTime)

    /** Its last charge of several (vanilla's weapon-boost AI keeps it, R.java:129). */
    fun lastCharge(time: Float): Boolean {
        regenTo(time)
        return charges != Float.MAX_VALUE && sys.maxCharges > 1 && charges < 2f
    }

    /** Uses it at [time] if it can be used then (not while a use runs); true when its effect is on at [time]. */
    fun tryUse(time: Float): Boolean {
        if (time < usedUntil) return isOn(time)
        if (!autoUse || time < readyAt) return false
        regenTo(time)
        if (charges < 1f) return false
        if (charges != Float.MAX_VALUE) charges -= 1f
        uses++
        val toggle = sys.onTime == Float.MAX_VALUE
        onFrom = time + 0.5f * sys.chargeUp
        onUntil = if (toggle) Float.MAX_VALUE else time + sys.onTime - 0.5f * sys.chargeDown
        usedUntil = if (toggle) Float.MAX_VALUE else time + sys.onTime
        readyAt = if (toggle) Float.MAX_VALUE else usedUntil + sys.cooldown
        return isOn(time)
    }

    private fun regenTo(time: Float) {
        if (charges != Float.MAX_VALUE && sys.regen > 0f) {
            charges = min(sys.maxCharges.toFloat(), charges + sys.regen * (time - lastTime))
        }
        lastTime = time
    }
}
