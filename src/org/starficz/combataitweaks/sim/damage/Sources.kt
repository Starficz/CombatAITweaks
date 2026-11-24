package org.starficz.combataitweaks.sim.damage

import kotlin.math.max
import kotlin.math.roundToInt
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.WeaponClass
import org.starficz.combataitweaks.sim.weapons.FluxGate

/**
 * A shooter's stats and listeners that act on its hits at the target, looked up per hit by [Hit.sourceId] (only for
 * shooters that have one: [of] is null otherwise, so most hits pay one failed map lookup at most):
 * - damage to shields / hull / weapons / engines and the hit-strength bonus (Ship.java:4552-4557, 4613-4617,
 *   4666-4672; B.java:302-307, RC7);
 * - the damage-dealt listeners that depend on where the shot started and the shooter's live flux: Energy Weapon
 *   Mastery (EWMDamageDealtMod) and Ranged Specialization (RangedSpecDamageDealtMod), RC7 API. Their percent goes on
 *   the damage's modifier, which scales damage, EMP and hit strength alike (combat/E/F.java computeDamageDealt /
 *   computeFluxDealt, getDamage).
 */
class SourceMods private constructor(shooter: SimShooter) {
    val toShields = shooter.toShieldsMult
    val toHull = shooter.toHullMult
    val toWeapons = shooter.toWeaponsMult
    val toEngines = shooter.toEnginesMult
    val strength: Bonus? = shooter.hitStrengthBonus
    private val energyBonus = shooter.energyBonus
    private val energyMin = shooter.energyBonusMinLevel
    private val ranged = shooter.rangedSpec
    private val dealtMods = energyBonus > 0f || ranged
    /**
     * Energy Weapon Mastery counts energy weapons only and a hit carries only its damage kind: the share of the
     * shooter's sustained damage of each kind (index kind, + [KINDS] for missiles) that its energy weapons deal (1 for
     * a ship whose energy weapons alone deal energy damage, the usual case).
     */
    private val energyShare = FloatArray(2 * KINDS).also { share ->
        if (energyBonus <= 0f) return@also
        val all = FloatArray(2 * KINDS)
        for (w in shooter.weapons) {
            val k = w.kind.ordinal + if (w.missile != null) KINDS else 0
            val d = max(w.sustainedDps, 1e-3f)
            all[k] += d
            if (w.weaponClass == WeaponClass.ENERGY) share[k] += d
        }
        for (k in share.indices) share[k] = if (all[k] > 0f) share[k] / all[k] else 0f
    }

    /** Its live flux (Energy Weapon Mastery reads the flux level at impact); the vanilla sim sets it, null: as captured. */
    @JvmField var gate: FluxGate? = null
    private val capturedLevel = shooter.flux / max(1f, shooter.maxFlux)

    /**
     * The damage-dealt listeners' multiplier for [hit] on a target at ([tx], [ty]): the distance flown is from where it
     * started ([Hit.fromX]: the mount when fired) to the target's [radius] (its hit circle: where shots land).
     */
    fun dealt(hit: Hit, tx: Float, ty: Float, radius: Float): Float {
        if (!dealtMods) return 1f
        val dx = tx - hit.fromX; val dy = ty - hit.fromY
        val dist = max(0f, kotlin.math.sqrt(dx * dx + dy * dy) - radius)
        var percent = 0f
        val missile = hit.delivery == Delivery.MISSILE
        if (ranged && !missile) {
            // (int) Math.round(30 x f), f = (dist - 800) / 800 in 0..1
            val f = ((dist - RS_MIN) / (RS_MAX - RS_MIN)).coerceIn(0f, 1f)
            percent += (RS_PERCENT * f).roundToInt().toFloat()
        }
        if (energyBonus > 0f) {
            val share = energyShare[hit.kind.ordinal + if (missile) KINDS else 0]
            if (share > 0f) {
                val level = gate?.level() ?: capturedLevel
                val mag = if (level <= energyMin) 0f else energyBonus * (level - energyMin) / max(1e-3f, 1f - energyMin)
                val f = when {
                    dist > EWM_MAX -> 0f
                    dist > EWM_MIN -> 1f - (dist - EWM_MIN) / (EWM_MAX - EWM_MIN)
                    else -> 1f
                }
                percent += 100f * mag * f * share
            }
        }
        return 1f + percent / 100f
    }

    companion object {
        private val KINDS = DamageKind.entries.size
        // RangedSpecialization.MIN_RANGE / MAX_RANGE / MAX_CHANCE_PERCENT; EnergyWeaponMastery.MIN_RANGE / MAX_RANGE (RC7)
        private const val RS_MIN = 800f
        private const val RS_MAX = 1600f
        private const val RS_PERCENT = 30f
        private const val EWM_MIN = 600f
        private const val EWM_MAX = 1000f

        /** [shooter]'s mods, or null when every one is neutral. */
        fun of(shooter: SimShooter): SourceMods? {
            val neutral = shooter.toShieldsMult == 1f && shooter.toHullMult == 1f && shooter.toWeaponsMult == 1f &&
                shooter.toEnginesMult == 1f && shooter.hitStrengthBonus == null && shooter.energyBonus <= 0f && !shooter.rangedSpec
            return if (neutral) null else SourceMods(shooter)
        }

        /**
         * [hit]'s raw damage as the trace's hit records count it (TraceRecorder's DamageTakenModifier reads
         * DamageAPI.getDamage()): Ship.applyDamage runs the damage-dealt listeners (Energy Weapon Mastery, Ranged
         * Specialization: [dealt]) and then the damage-taken listeners before applyDamageInner, and only
         * applyDamageInner puts on the shooter's damage-vs-hull-size bonus (Ship.java:4302-4313, 4422-4450, RC7). The
         * sim's hits carry that bonus from the shot ([FireControl], target class [targetClass]) and its dealt listeners
         * only at the target ([DefenseResolver]): the replay's landed / raw audit takes the one off and puts the other on.
         * (MIRV warheads and snapshot shots carry no bonus in the sim: those from a shooter with one count low here.)
         */
        fun traceRaw(hit: Hit, shooter: SimShooter?, targetClass: HullClass?, mods: SourceMods?, tx: Float, ty: Float,
                     radius: Float, shieldUp: Boolean = false): Float {
            var d = hit.damage
            if (shooter != null && targetClass != null) {
                val vs = shooter.damageVsSize.getOrElse(targetClass.ordinal) { 1f }
                if (vs > 0f) d /= vs
            }
            // a Squall's +150 on a shield hit is in the trace's raw (a damage-dealt listener sets it, [Hit.shieldBonus]);
            // the target's shield being up stands in for the shield taking it
            if (shieldUp) d += hit.shieldBonus
            if (mods != null) d *= mods.dealt(hit, tx, ty, radius)
            return d
        }

        /** The mods of every shooter that has some, by ship id; null when none has any. */
        fun map(shooters: List<SimShooter>): HashMap<String, SourceMods>? {
            var out: HashMap<String, SourceMods>? = null
            for (s in shooters) {
                val m = of(s) ?: continue
                if (out == null) out = HashMap()
                out[s.shipId] = m
            }
            return out
        }
    }
}
