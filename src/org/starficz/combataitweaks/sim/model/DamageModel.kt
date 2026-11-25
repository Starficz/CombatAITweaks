package org.starficz.combataitweaks.sim.model

import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.systems.*

/*
 * Data for the damage half of the simulation (plan §6). Everything is captured once per batch on the main thread and
 * immutable afterwards. Times are seconds after the snapshot; angles are degrees, 0 = +x, counter-clockwise;
 * ship-local coordinates have the ship facing +x.
 */

/** Mirrors the game's DamageType; the multipliers live in [DamageRules] because mods can change them. */
enum class DamageKind { KINETIC, HIGH_EXPLOSIVE, FRAGMENTATION, ENERGY, OTHER }

/** How a hit arrives: vanilla's damage-taken stats differ for beams, missiles and other projectiles. */
enum class Delivery { PROJECTILE, BEAM, MISSILE }

/** A stat bonus as vanilla's StatBonus computes it: (x + x * percent / 100 + flat) * mult. */
class Bonus(val percent: Float = 0f, val flat: Float = 0f, val mult: Float = 1f) {
    fun apply(x: Float): Float = (x + x * percent / 100f + flat) * mult

    companion object { val NONE = Bonus() }
}

/** Game-wide damage rules, read from settings and the DamageType enum. */
class DamageRules(
    /** Indexed by [DamageKind.ordinal]. */
    val shieldMult: FloatArray = floatArrayOf(2f, 0.5f, 0.25f, 1f, 1f),
    val armorMult: FloatArray = floatArrayOf(0.5f, 2f, 0.25f, 1f, 1f),
    val hullMult: FloatArray = floatArrayOf(1f, 1f, 1f, 1f, 1f),
    /** Beam hit strength = DPS x this (setting `dpsToHitStrengthMult`). */
    val dpsToHitStrengthMult: Float = 0.5f,
)

/**
 * One hit on the protected ship, before the protected ship's own defences.
 * The shooter's damage bonuses (weapon type, beam, vs this hull size) are already applied.
 */
class Hit(
    var time: Float,
    /** Damage of this hit; for beams, the damage of one tick. */
    var damage: Float,
    /** Hit strength against armor; for beams the beam's DPS (the armor rule applies `dpsToHitStrengthMult`). */
    var hitStrength: Float,
    var emp: Float,
    var kind: DamageKind,
    var delivery: Delivery,
    /** Beam damage on shields is soft flux unless the weapon forces hard flux. */
    var softFlux: Boolean,
    /** From an ammo-limited weapon that waits for the shield to drop instead of firing into it. */
    var conservative: Boolean,
    /** World point the hit comes from: the shooter, or where the projectile was just before impact. */
    var fromX: Float,
    var fromY: Float,
    /** Shooter ship id, or "in flight" for shots already fired. */
    var sourceId: String,
) {
    /**
     * Extra base damage when a shield takes it: the Squall's 150 (SquallOnFireEffect.modifyDamageDealt, RC7: a shield
     * hit by a missile of the weapon gets base + 150). Set by the missile sim; 0 otherwise.
     */
    var shieldBonus = 0f

    internal fun set(
        time: Float, damage: Float, hitStrength: Float, emp: Float, kind: DamageKind, delivery: Delivery,
        softFlux: Boolean, conservative: Boolean, fromX: Float, fromY: Float, sourceId: String,
    ): Hit {
        this.time = time; this.damage = damage; this.hitStrength = hitStrength; this.emp = emp; this.kind = kind
        this.delivery = delivery; this.softFlux = softFlux; this.conservative = conservative
        this.fromX = fromX; this.fromY = fromY; this.sourceId = sourceId; this.shieldBonus = 0f
        return this
    }
}

/**
 * Reusable [Hit]s and float arrays for one worker thread's branch: what a damage run needs only while it runs
 * (garbage otherwise: enemy beams alone make ten hits a second per beam per branch; threat rankings, firing flux,
 * missile tracking and armor grid copies were most of the rest). The caller resets it when the last run's scratch
 * is no longer read: everything obtained since is then handed out again. Only for runs whose hits nobody keeps
 * ([DamageResult.hits] is empty then); outcomes never come from here.
 */
class Scratch {
    private val pool = ArrayList<Hit>(1024)
    private var used = 0
    /** Arrays by size (a slab each: the steps, and each armor grid's cell count); few sizes, so a linear lookup. */
    private class Slab(val size: Int) {
        val arrays = ArrayList<FloatArray>(64)
        var used = 0
    }
    private var slabs = arrayOfNulls<Slab>(8)
    private var slabCount = 0

    fun reset() {
        used = 0
        for (k in 0 until slabCount) slabs[k]!!.used = 0
    }

    /** A float array of [size] filled with [fill], valid until the next [reset]. */
    fun floats(size: Int, fill: Float = 0f): FloatArray {
        val slab = slab(size)
        val a: FloatArray
        if (slab.used < slab.arrays.size) {
            a = slab.arrays[slab.used]
            java.util.Arrays.fill(a, fill)
        } else {
            a = FloatArray(size)
            if (fill != 0f) java.util.Arrays.fill(a, fill)
            slab.arrays += a
        }
        slab.used++
        return a
    }

    private fun slab(size: Int): Slab {
        for (k in 0 until slabCount) if (slabs[k]!!.size == size) return slabs[k]!!
        if (slabCount == slabs.size) slabs = slabs.copyOf(slabCount * 2)
        return Slab(size).also { slabs[slabCount++] = it }
    }

    internal fun obtain(
        time: Float, damage: Float, hitStrength: Float, emp: Float, kind: DamageKind, delivery: Delivery,
        softFlux: Boolean, conservative: Boolean, fromX: Float, fromY: Float, sourceId: String,
    ): Hit {
        if (used < pool.size) {
            return pool[used++].set(time, damage, hitStrength, emp, kind, delivery, softFlux, conservative, fromX, fromY, sourceId)
        }
        val h = Hit(time, damage, hitStrength, emp, kind, delivery, softFlux, conservative, fromX, fromY, sourceId)
        pool += h
        used++
        return h
    }

    companion object {
        private val local = ThreadLocal.withInitial { Scratch() }

        /** This thread's pool. */
        fun local(): Scratch = local.get()
    }
}

/** A hit from [this] pool, or a new one without a pool. */
internal fun Scratch?.hit(
    time: Float, damage: Float, hitStrength: Float, emp: Float, kind: DamageKind, delivery: Delivery,
    softFlux: Boolean, conservative: Boolean, fromX: Float, fromY: Float, sourceId: String,
): Hit = this?.obtain(time, damage, hitStrength, emp, kind, delivery, softFlux, conservative, fromX, fromY, sourceId)
    ?: Hit(time, damage, hitStrength, emp, kind, delivery, softFlux, conservative, fromX, fromY, sourceId)

// ---------------------------------------------------------------------------------------------------------- weapons

enum class FireMode { PROJECTILE, BEAM, BURST_BEAM, GUIDED_MISSILE }

enum class WeaponPhase { READY, CHARGING, FIRING, COOLDOWN }

/** A missile's flight model (in flight, or the one a launcher fires). */
class MissileInfo(
    val maxSpeed: Float,
    val acceleration: Float,
    val maxTurnRate: Float,
    val turnAcceleration: Float,
    val launchSpeed: Float,
    /** Powered flight time; after it the missile coasts for [flameoutTime]. */
    val maxFlightTime: Float,
    val flameoutTime: Float,
    val fadeTime: Float,
    val armingTime: Float,
    val noCollisionWhileFading: Boolean,
    val reduceDamageWhileFading: Boolean,
    val isMine: Boolean = false,
    val mineRange: Float = 0f,
    val mirv: MirvInfo? = null,
    val dem: DemInfo? = null,
    /** Hitpoints (the missile's hull spec) and collision radius, for point defense; 0 hitpoints = unknown. */
    val hitpoints: Float = 0f,
    val radius: Float = 15f,
    /** The spec's missile type (MISSILE, ROCKET, HEATSEEKER, MIRV...): which vanilla missile AI flies it; blank unknown. */
    val aiType: String = "",
    /** After flameout its collision class isn't NONE (it can still hit), and its dud chance then (Missile.java:242, :466, :604). */
    val flameoutCollides: Boolean = true,
    val dudChance: Float = 0f,
    /** Proximity-fuse mines (GuidedProximityFuseAI): trigger range and delay; 0 unknown (the old drift-and-touch rule). */
    val mineTrigger: Float = 0f,
    val mineDelay: Float = 0f,
    /**
     * Extra base damage on shield hits (vanilla's SquallOnFireEffect.modifyDamageDealt: +150 on a Squall's shield hits;
     * n=vv-capture7 Squall raw 100 on hull, 250 on shields); 0 none.
     */
    val shieldBonus: Float = 0f,
    /**
     * The missile's sprite size (width, height): vanilla collides a missile without bounds as a triangle scaled to its
     * collision radius, 1.5 R h / max(w, h) long and 1.5 R w / max(w, h) wide (entities/Missile.java:286-299), so
     * head-on a Harpoon is about +-5.5 su wide, not +-16; 0: unknown (older snapshots).
     */
    val spriteW: Float = 0f,
    val spriteH: Float = 0f,
    /**
     * Its missile hull's id (MissileSpecAPI.getHullSpec().getHullId()): vanilla halves the triangle's width for
     * minelayer_mine_heavy (entities/Missile.java:291-293, RC7); "" unknown (older snapshots).
     */
    val hullId: String = "",
) {
    /** Precomputed once from immutable spec fields (perf: avoids String hashing in hot missile scans). */
    @JvmField val isGuided: Boolean = when (aiType) {
        "MISSILE", "MISSILE_TWO_STAGE_SECOND_UNGUIDED", "HEATSEEKER", "CIRCLE_TARGET", "MIRV" -> true
        "" -> isMine || maxTurnRate > 0f
        else -> isMine
    }
    @JvmField val isTwoStage: Boolean = aiType == "MISSILE_TWO_STAGE_SECOND_UNGUIDED"
    @JvmField val isRocket: Boolean = aiType == "ROCKET"
    @JvmField val isAgile: Boolean = aiType == "HEATSEEKER" ||
        (maxTurnRate >= 180f && acceleration >= maxSpeed && maxSpeed >= 100f)
    @JvmField val hasMirvDem: Boolean = mirv?.sub?.missile?.dem != null

    /** This flight model at another max speed (a launcher's missiles under its ship's missile speed bonus). */
    fun withMaxSpeed(v: Float) = MissileInfo(v, acceleration, maxTurnRate, turnAcceleration, launchSpeed, maxFlightTime,
        flameoutTime, fadeTime, armingTime, noCollisionWhileFading, reduceDamageWhileFading, isMine, mineRange, mirv, dem,
        hitpoints, radius, aiType, flameoutCollides, dudChance, mineTrigger, mineDelay, shieldBonus, spriteW, spriteH, hullId)

    /** This flight model under the launcher ship's missile stats (Missile.java:237-301), recursively on MIRV submunitions. */
    fun withBoost(
        speed: Bonus,
        health: Bonus,
        accel: Bonus = Bonus.NONE,
        turnRate: Bonus = Bonus.NONE,
        turnAccel: Bonus = Bonus.NONE,
        range: Bonus = Bonus.NONE,
    ): MissileInfo {
        val m = mirv?.let { mv ->
            val subM = mv.sub.missile
            val newSubM = subM?.withBoost(speed, Bonus.NONE, accel, turnRate, turnAccel, range)
            val newSub = if (newSubM === subM) mv.sub else SubmunitionInfo(mv.sub.damage, mv.sub.emp, mv.sub.kind, newSubM, mv.sub.speed)
            val newMirvHp = if (mv.hitpoints > 0f && health !== Bonus.NONE) health.apply(mv.hitpoints) else mv.hitpoints
            if (newSub === mv.sub && newMirvHp == mv.hitpoints) mv
            else MirvInfo(mv.splitRange, mv.minTimeToSplit, mv.numShots, mv.arc, mv.arcOffset, mv.spreadSpeed,
                mv.evenSpread, newSub, mv.projectileRange, mv.splitRangeRange, mv.spreadSpeedRange,
                mv.spreadInaccuracy, mv.canSplitEarly, newMirvHp)
        }
        val newSpeed = if (!isMine && speed !== Bonus.NONE) speed.apply(maxSpeed) else maxSpeed
        val newAcc = if (!isMine && accel !== Bonus.NONE) accel.apply(acceleration) else acceleration
        val newTurn = if (!isMine && turnRate !== Bonus.NONE) turnRate.apply(maxTurnRate) else maxTurnRate
        val newTurnAcc = if (!isMine && turnAccel !== Bonus.NONE) turnAccel.apply(turnAcceleration) else turnAcceleration
        val newFlight = if (!isMine && range !== Bonus.NONE) {
            maxFlightTime * (1f + range.percent / 100f) * range.mult + range.flat / kotlin.math.max(1f, newSpeed)
        } else maxFlightTime
        val newHp = if (hitpoints > 0f && health !== Bonus.NONE) health.apply(hitpoints) else hitpoints
        return MissileInfo(newSpeed, newAcc, newTurn, newTurnAcc, launchSpeed, newFlight,
            flameoutTime, fadeTime, armingTime, noCollisionWhileFading, reduceDamageWhileFading, isMine, mineRange,
            m, dem, newHp, radius, aiType, flameoutCollides, dudChance, mineTrigger, mineDelay, shieldBonus, spriteW, spriteH, hullId)
    }
}

/** A MIRV's split rules (vanilla MirvAI) and what it splits into. Random ranges are replaced by their midpoints. */
class MirvInfo(
    val splitRange: Float,
    val minTimeToSplit: Float,
    val numShots: Int,
    val arc: Float,
    val arcOffset: Float,
    val spreadSpeed: Float,
    val evenSpread: Boolean,
    val sub: SubmunitionInfo,
    /** Projectile submunitions' max range (MirvAI projectileRange, default 300); 0 unknown (older snapshots). */
    val projectileRange: Float = 0f,
    /** MirvAI's per-missile rolls: split range + range x rand (splitRange above is the midpoint), spread speed range, spread inaccuracy, early split. */
    val splitRangeRange: Float = 0f,
    val spreadSpeedRange: Float = 0f,
    val spreadInaccuracy: Float = 0f,
    val canSplitEarly: Boolean = false,
    /** MirvAI behaviorSpec.hitpoints for spawned submunitions; 0 unknown (older snapshots). */
    val hitpoints: Float = 0f,
)

class SubmunitionInfo(
    val damage: Float,
    val emp: Float,
    val kind: DamageKind,
    /** Guided submunitions (missiles) home in; others fly straight at [speed] along their spread angle. */
    val missile: MissileInfo?,
    val speed: Float,
)

/** A DEM's parameters (DEMScript). For DEMs in flight these are the values it rolled; for launchers the midpoints. */
class DemInfo(
    val minDelay: Float,
    val triggerDistance: Float,
    val preferredMin: Float,
    val preferredMax: Float,
    val turnRateBoost: Float,
    val targetingArc: Float,
    val targetingTime: Float,
    val firingTime: Float,
    val allowedDriftFraction: Float,
    /** Payload: a beam ([payloadDamage] per second, see [payloadDuration]) or a burst of projectiles. */
    val payloadIsBeam: Boolean,
    val payloadDamage: Float,
    val payloadEmp: Float,
    val payloadKind: DamageKind,
    val payloadSoftFlux: Boolean,
    /**
     * Beam payloads, at full power: seconds after firing starts until the damage begins, and how long it lasts. A burst
     * beam ramps up and down (damage follows brightness squared, so each ramp is worth a third of its length): it
     * starts 2/3 into its charge-up and lasts its burst + a third of both ramps.
     */
    val payloadStart: Float = 0f,
    val payloadDuration: Float = firingTime,
    /** The payload weapon's range, from the DEM to the target's edge. */
    val payloadRange: Float = Float.MAX_VALUE,
    /**
     * Vanilla removes the drone, and so the payload, when the missile dies while firing (DEMScript's cleanup), unless
     * the DEM is bomb-pumped (the missile is gone at once, the drone fires on): then false.
     */
    val payloadCutWithMissile: Boolean = true,
    /**
     * DEMScript's trigger angle (degrees; 0: none): once the DEM, seen from its target, is this far from where it was
     * spawned, the minimum delay is skipped (DEMScript.java:232-245). Hydra warheads: 30-60, so they start their run
     * ~1.5 s after the split in the game, not after the 5 s minimum delay (n56, agents/missiles56).
     */
    val triggerAngle: Float = 0f,
    /** Launchers: DEMScript's roll ranges (half-widths) of minDelay, triggerDistance, preferredMin, preferredMax, targetingTime; empty: rolled already. */
    val rollHalf: FloatArray = FloatArray(0),
    /**
     * The drone's targeting laser during SIGNAL (DEMScript.java:334-336, only when its range and the targeting time are
     * above 0): damage per second of one beam, the number of beams (fire offsets) and its range; 0: none / unknown.
     */
    val laserDps: Float = 0f,
    val laserBeams: Int = 0,
    val laserRange: Float = 0f,
    /**
     * The drone's weapons' specs (behaviorSpec `payloadWeaponId` / `targetingLaserId`, WeaponSpecAPI; DEMScript mounts
     * them on the `dem_drone`): mount size 1 small, 2 medium, 3 large (0 unknown: older snapshots, or no such weapon)
     * and AI hints by name (WeaponAPI.AIHints: DANGEROUS, STRIKE, PD, ANTI_FTR...). The threat evaluator weighs each
     * drone weapon by its size (1 / 2 / 4) and adds 4 x (hull size - 1) for STRIKE or DANGEROUS (_c57.java:610-630, RC7).
     */
    val payloadSize: Int = 0,
    val payloadHints: List<String> = emptyList(),
    val laserSize: Int = 0,
    val laserHints: List<String> = emptyList(),
)

enum class DemState { WAIT, TURN_TO_TARGET, SIGNAL, FIRE, DONE }

/** One weapon of a shooter. Values are live (rate-of-fire, range and damage bonuses applied). */
class SimWeapon(
    val mountX: Float,
    val mountY: Float,
    /** Slot centre angle and arc, ship-local. */
    val slotAngle: Float,
    val arc: Float,
    /**
     * Degrees per second (ship time) while charging, firing or cooling down ([org.starficz.combataitweaks.sim.weapons.TurretRate]);
     * older snapshots: the live tracker rate, mostly the idle one.
     */
    val turnRate: Float,
    /** Current aim, ship-local. */
    val angle: Float,
    /** Range the AI fires at (fade range included for projectiles). */
    val range: Float,
    val mode: FireMode,
    /** Per shot; per second for beams and burst beams. */
    val damage: Float,
    val emp: Float,
    val kind: DamageKind,
    val softFlux: Boolean,
    val chargeUp: Float,
    val burstSize: Int,
    val burstDelay: Float,
    /** Burst beams: how long a burst lasts. */
    val burstDuration: Float,
    /** Time after a burst before the next can start. */
    val cooldown: Float,
    /** Flux per burst; per second for continuous beams. */
    val fluxCost: Float,
    val phase: WeaponPhase,
    val phaseTimeLeft: Float,
    val shotsLeftInBurst: Int,
    val disabledFor: Float,
    /** Shots left; -1 = unlimited. */
    val ammo: Int,
    val maxAmmo: Int,
    val ammoPerSecond: Float,
    val reloadSize: Float,
    /** Projectile or beam speed. */
    val speed: Float,
    /** Full spread cone, degrees. */
    val spread: Float,
    val conservative: Boolean,
    /** Guided missiles fire at anything in range, whatever their launcher's arc (DO_NOT_AIM). */
    val noAim: Boolean,
    /** The missile it fires: guided ones are flown by the missile simulation, unguided ones (rockets, torpedoes)
     *  fly straight like projectiles but still hit as missiles. */
    val missile: MissileInfo?,
    /** Sustained DPS, for ranking threats (omni shield facing). */
    val sustainedDps: Float,
    /** Autofire (plan §13.1): `STRIKE` weapons skip frigates unless also `USE_VS_FRIGATES`. */
    val strike: Boolean = false,
    val vsFrigates: Boolean = false,
    val weaponClass: WeaponClass = WeaponClass.OTHER,
    /**
     * What the shooter's system does to it while on ([SimShooter.system]); null when nothing. The values above are
     * with the system off.
     */
    val boost: WeaponBoost? = null,
    /**
     * A PD weapon (PD or PD_ONLY, not PD_ALSO or STRIKE): vanilla's autofire gives it to missiles first
     * (docs/vanilla-ai/gunnery.md §5); the vanilla sim holds it off ships while a hostile missile is in its range.
     */
    val pd: Boolean = false,
    /** Mount size (1 small, 2 medium, 3 large; 0 unknown: older snapshots) and hardpoint: the attack module's weights. */
    val size: Int = 0,
    val hardpoint: Boolean = false,
    /**
     * Missiles: 0 aimable, 1 not (DO_NOT_AIM or GUIDED_POOR: vanilla never autofires such a group, missile-fire.md §1,
     * only its attack module does), 2 unknown (older snapshots: a guided launcher with over 20 rounds counts as not).
     */
    val aimHint: Int = 2,
    /** Its weapon group's index on the ship (-1: unknown, older snapshots): vanilla's autofire discipline is per group. */
    val group: Int = -1,
    /**
     * Vanilla's friendly-fire hold applies to it (gunnery.md §6): its projectile collision class isn't one the hold
     * leaves out ([org.starficz.combataitweaks.sim.weapons.CollisionRules.holdsForAllies], from the weapon's spec;
     * before 2026-11-20 learned from the first live shot seen, PROJECTILE_FF / MISSILE_FF only); true in older
     * snapshots.
     */
    val friendlyFire: Boolean = true,
    /**
     * Vanilla's USE_LESS_VS_SHIELDS hint (IR Autolance, Voidblaster, Mining Blaster...): autofire holds it on a shield
     * that covers the mount unless its regenerating ammo is over 75 % and then waits for a full magazine
     * (P.java:131-160, :559-575).
     */
    val lessVsShields: Boolean = false,
    /** Its slot's id ("": older snapshots): ties it to its component health in [SimDefense.compSlot]. */
    val slotId: String = "",
    /**
     * The weapon's spec id ("": older snapshots): the attack module's "one weapon type" group test compares these
     * (AttackAIModule.java:861, var17), which sizes a limited-ammo missile group's volley.
     */
    val weaponId: String = "",
    /**
     * Vanilla's ANTI_FTR, DANGEROUS and BOMB hints and the spec's fires_one_burst tag: the threat evaluator's weights and
     * filters (_c57.java:628-807), the incoming-ordnance scan's (C.java:785, :931-934).
     */
    val antiFighter: Boolean = false,
    val dangerous: Boolean = false,
    val bomb: Boolean = false,
    val firesOneBurst: Boolean = false,
    /**
     * Vanilla's AI hints the attack module reads and its group's fire mode, as [WeaponHint] bits; -1: not captured
     * (older snapshots: [hintBits] infers what the other fields tell).
     */
    val hints: Int = -1,
    /** Its spec's autofire accuracy bonus (vanilla's lead inaccuracy is reduced by it, OO0O.java:3117). */
    val accBonus: Float = 0f,
    /** Continuous beams: the charge-down (brightness 1 -> 0 after release); 0 unknown (older snapshots: none). */
    val chargeDown: Float = 0f,
    /** Projectile fade range (fade time x speed; 0 none: beams, fadeless shots); -1 unknown (older snapshots). */
    val fadeRange: Float = -1f,
    /** Spread tracker (trackers/J.java): floor, growth per shot, decay per second (recoil stats and hardpoint applied), and now; -1 unknown. */
    val minSpread: Float = -1f,
    val spreadBuildup: Float = 0f,
    val spreadDecay: Float = 0f,
    val spreadNow: Float = -1f,
    /** Burst beams, raw: charge-up, charge-down and burst (the fields above fold the ramps in); 0 unknown. */
    val rampUp: Float = 0f,
    val rampDown: Float = 0f,
    val beamBurst: Float = 0f,
    /** DO_NOT_CONSERVE and NO_MANUAL_FIRE hints. */
    val doNotConserve: Boolean = false,
    val noManualFire: Boolean = false,
    /**
     * Missile weapons: its missiles hit allies they meet (MISSILE_FF, HITS_SHIPS_AND_ASTEROIDS...:
     * [org.starficz.combataitweaks.sim.weapons.CollisionRules.hitsAllies], from the weapon's spec); false unknown.
     */
    val missileFf: Boolean = false,
    /**
     * Its ordnance point cost on this ship (WeaponSpecAPI.getOrdnancePointCost with the captain's and the variant's
     * stats; vanilla's fast missile racks AI weighs its missiles by it); -1 unknown (older snapshots: by mount size).
     */
    val op: Float = -1f,
    /** The weapon spec's max ammo (without the ship's bonuses: forge vats' reloadBaseAmmoAmountOnly); -1 unknown. */
    val baseAmmo: Int = -1,
    /** Degrees per second while idle (a turret's 5x boost, [org.starficz.combataitweaks.sim.weapons.TurretRate]); 0: [turnRate] (older snapshots). */
    val idleTurnRate: Float = 0f,
    /** Weapon autofire plugin is AI Tweaks' `AutofireAI`. */
    val aitAutofire: Boolean = false,
    /**
     * How far its ammo reload is toward the next [reloadSize] chunk at the snapshot, 0..1 (AmmoTrackerAPI
     * getReloadProgress, trackers/_c88.java:51); 0 in older snapshots. n=vv-capture8: a Pilum (0.1/s, CONSERVE_1 holds
     * it at 3) reloading from 0 reached 4 only after the 10 s window, where the real one fired as soon as it did.
     */
    val reloadProgress: Float = 0f,
    /**
     * Its barrels' angle offsets, degrees, in firing order (the spec's hardpoint, turret or hidden list by its slot):
     * vanilla fires each barrel at the weapon's angle + that barrel's offset (O0oO.java:300-337, _c76.java:98-106, RC7),
     * e.g. Annihilator [-7, 7, 0, -3.5, 3.5]; empty: none or older snapshots.
     */
    val angleOffsets: FloatArray = FloatArray(0),
    /**
     * Its projectile's width and length (ProjectileSpecAPI.getWidth / getLength, the .proj file): a shot collides as a
     * segment from width/4 ahead to max(min(0.75 length, 2.5 width), 3 frames of flight) behind its point, with a
     * +-width/4 crossbar at the nose (BallisticProjectile.java:95-106, RC7); 0: not a plain projectile (beams,
     * missiles), or older snapshots.
     */
    val projWidth: Float = 0f,
    val projLength: Float = 0f,
    /**
     * The spec's barrel mode (ProjectileWeaponSpec.getBarrelModeString, loading/specs/while.java:60-62, RC7: LINKED,
     * ALTERNATING, ALTERNATING_BURST, ...) and the barrel its next shot leaves from (O0oO's one int field, O0oO.java:103,
     * :300-337: LINKED fires every barrel at once, ALTERNATING steps after each shot, ALTERNATING_BURST after each
     * burst); "" and -1: unknown (beams, older snapshots, or the capture is off).
     */
    val barrelMode: String = "",
    val barrelIndex: Int = -1,
    /**
     * Its projectile's proximity fuse (the .proj behaviorSpec PROXIMITY_FUSE, ProjectileSpecAPI.getBehaviorJSON: flak_shot
     * range 35, the dual flak's 15): the fuse range it detonates within, and its explosion's radius
     * (explosionSpec.radius); 0: no fuse (beams, missiles, plain shots), or older snapshots.
     */
    val fuseRange: Float = 0f,
    val fuseRadius: Float = 0f,
    /**
     * The weapon spec's own flux per damage, unmodified by skills or hullmods (WeaponSpecAPI.getDerivedStats().getFluxPerDam();
     * the attack AI's flux vote reads this, AttackAIModule.java:2294, RC7). -1: older snapshots.
     */
    val specFluxPerDam: Float = -1f,
    /**
     * Seconds (this ship's time, as [phaseTimeLeft]) to the next shot of the projectile burst under way at the snapshot
     * ([burstNextShot]): getCooldownRemaining reads 0 mid-burst (projectile weapon, ship/A/O0oO.java:1005-1014, RC7),
     * so it comes from the fire tracker's timer. -1: not in a burst, a beam, older snapshots, or the capture is off.
     */
    val burstNextShot: Float = -1f,
    /**
     * Its projectile spec's spawn type (ProjectileSpecAPI.getSpawnType: BALLISTIC_AS_BEAM / BEAM spawn a MovingRay,
     * BALLISTIC a BallisticProjectile, PLASMA a plasma shot; loading/specs/_c130.java:36-49, RC7); "": not a plain
     * projectile (beam weapons, missiles), or older snapshots ([org.starficz.combataitweaks.sim.weapons.ShotTail]).
     */
    val spawnType: String = "",
) {
    /** [hints], or for older snapshots what the other fields tell (unaimable missiles, non-conserving launchers). */
    val hintBits: Int = if (hints >= 0) hints else
        (if (aimHint == 1) (if (noAim) WeaponHint.DO_NOT_AIM else WeaponHint.GUIDED_POOR) else 0) or
            (if (ammo >= 0 && ammoPerSecond < 0.2f && !conservative) WeaponHint.DO_NOT_CONSERVE else 0)

    fun hint(bit: Int): Boolean = hintBits and bit != 0
}

/**
 * Bits of [SimWeapon.hints]: vanilla's weapon AI hints (WeaponAPI.AIHints) the attack module reads
 * (AttackAIModule.java, RC7), and [ALTERNATING], the weapon's group firing in alternating mode.
 */
object WeaponHint {
    const val DO_NOT_AIM = 1
    const val GUIDED_POOR = 1 shl 1
    const val DO_NOT_CONSERVE = 1 shl 2
    const val CONSERVE_1 = 1 shl 3
    const val CONSERVE_2 = 1 shl 4
    const val CONSERVE_3 = 1 shl 5
    const val CONSERVE_4 = 1 shl 6
    const val CONSERVE_5 = 1 shl 7
    const val CONSERVE_ALL = 1 shl 8
    const val CONSERVE_FOR_ANTI_ARMOR = 1 shl 9
    const val HEATSEEKER = 1 shl 10
    const val ANTI_FTR = 1 shl 11
    const val IMPORTANT = 1 shl 12
    const val NO_MANUAL_FIRE = 1 shl 13
    const val FIRE_WHEN_INEFFICIENT = 1 shl 14
    const val BOMB = 1 shl 15
    /** RANGE_FROM_SHIP_RADIUS or RANGE_FROM_TARGETING_OVAL: range measured from the ship's centre less its radius. */
    const val RANGE_FROM_SHIP = 1 shl 16
    /** Its weapon group fires alternating (WeaponGroupType.ALTERNATING), not linked. */
    const val ALTERNATING = 1 shl 17
    const val PD_ALSO = 1 shl 18
    /** MISSILE_SPREAD: the missile AI spreads a salvo's aim points across the target (Squall). */
    const val MISSILE_SPREAD = 1 shl 19
}

/** A ship or fighter that can shoot, with its flux budget (plan §5.6). */
class SimShooter(
    val shipId: String,
    val owner: Int,
    val flux: Float,
    val hardFlux: Float,
    val maxFlux: Float,
    val dissipation: Float,
    val timeMult: Float,
    /** Seconds (engine time) until it can fire again: venting or overloaded. */
    val silenceTime: Float,
    /** Damage multiplier against each [HullClass] (vanilla's damageToFrigates and so on), by ordinal. */
    val damageVsSize: FloatArray,
    val weapons: List<SimWeapon>,
    /** Its ship system, when the system's AI hints say it deals damage. */
    val systemThreat: SystemThreat? = null,
    /** Its ship system's timing, when the system boosts some of its weapons ([SimWeapon.boost]). */
    val system: ShooterSystem? = null,
    /**
     * Its stats that act on its hits at the target (all 1 / none in older snapshots): damage to shields (elite Field
     * Modulation), to hull (elite Damage Control), to weapons and engines (Target Analysis), and its hit-strength
     * bonus against armor (elite Impact Mitigation). Ship.java:4552-4557, 4613-4617, 4666-4672 and B.java:302-307, RC7.
     */
    val toShieldsMult: Float = 1f,
    val toHullMult: Float = 1f,
    val toWeaponsMult: Float = 1f,
    val toEnginesMult: Float = 1f,
    val hitStrengthBonus: Bonus? = null,
    /**
     * Energy Weapon Mastery's listener (EWMDamageDealtMod): energy weapons deal up to [energyBonus] more at full flux
     * (from [energyBonusMinLevel]), the full bonus within 600 of where the shot started, none past 1,000; 0: none.
     */
    val energyBonus: Float = 0f,
    val energyBonusMinLevel: Float = 0f,
    /** Ranged Specialization's listener: projectiles and beams (not missiles) +0..30 % from 800 to 1,600 flown. */
    val rangedSpec: Boolean = false,
    /** The ship's missile max speed bonus (MutableShipStatsAPI.getMissileMaxSpeedBonus), on [MissileInfo.maxSpeed]. */
    val missileSpeed: Bonus = Bonus.NONE,
    /** Ship.getAimAccuracy() (2 - the autofire aim accuracy stat, 1..2): autofire's lead inaccuracy; 0 unknown. */
    val aimAccuracy: Float = 0f,
    /** pd_best_target_leading (Integrated Point Defense AI): its PD weapons lead perfectly (private.java:226-233). */
    val pdBestLeading: Boolean = false,
    /**
     * Its attack module's lockouts at the snapshot: seconds left per weapon group (by [SimWeapon.group], 0: free);
     * empty: not captured (older snapshots, other mods' AIs), every group free.
     */
    val attackLocks: FloatArray = FloatArray(0),
    /** Bitmask of weapon group indices 0..30 currently autofiring at capture (-1: unknown, all default on). */
    val autofireOn: Int = -1,
    /** Prior flux-level samples (~0.5 s apart, oldest first) leading up to the snapshot. */
    val fluxHistory: FloatArray = FloatArray(0),
    /** The ship's missile hitpoints bonus (MutableShipStatsAPI.getMissileHealthBonus), on missile/MIRV HP. */
    val missileHealth: Bonus = Bonus.NONE,
    /** Missile engine and range bonuses (Missile.java:240-244, :296-297; e.g. ECCM Package). */
    val missileAccel: Bonus = Bonus.NONE,
    val missileTurnRate: Bonus = Bonus.NONE,
    val missileTurnAccel: Bonus = Bonus.NONE,
    val missileRange: Bonus = Bonus.NONE,
    /** Its attack module's state and plan at the snapshot; null: not captured (older snapshots, other AIs). */
    val attackPlan: AttackPlan? = null,
    /**
     * Its mounted weapons left out of [weapons] (empty launchers without regeneration, PD_ONLY, disabled for good) that
     * vanilla's system AIs still weigh; empty in older snapshots.
     */
    val idle: List<IdleWeapon> = emptyList(),
    /**
     * Its missiles' guidance (MutableShipStatsAPI.getMissileGuidance, base 0, ECCM +1): MissileAI leads with
     * k = 1.5 - 0.5 g and 0.5 maxSpeed g extra (MissileAI.java:216-221, g = min(1, this)); -1: not captured.
     */
    val missileGuidance: Float = -1f,
    /**
     * The dynamic stat pd_ignores_flares (Integrated Point Defense AI, Terminator Core: +1): at >= 1 its PD skips flares
     * (private.java:409-411, RC7); -1 not captured (older snapshots: [pdBestLeading] stands in).
     */
    val pdIgnoresFlares: Float = -1f,
    /**
     * Its missiles' ECCM chance (MutableShipStatsAPI.getEccmChance, Missile.getECCMChance with no bonus: ECCM Package
     * 0.5, s-modded 1): a flare's decoy roll fails against it (FlareAI.java:62, RC7); -1 not captured.
     */
    val eccmChance: Float = -1f,
) {
    /** Cached static AttackState weapon-group template ([org.starficz.combataitweaks.sim.vanilla.AttackState]), shared across sims. */
    @Transient @Volatile internal var attackGroupsCache: Any? = null
    /** The farthest any weapon reaches, the system's range boost included: for the range culls. */
    val maxRange: Float = weapons.maxOfOrNull { it.range * (it.boost?.range ?: 1f) } ?: 0f
}

/**
 * A weapon its ship can't fire (an empty launcher, PD_ONLY, disabled for good) that vanilla's fast missile racks AI
 * still counts: its OP weight in the total and, if of the system's types, its cooldown in the cooldown sum (RC7
 * ai/system/F.java:66-93). n=vv-capture7 seed 2: two empty Dragonfire pods kept a Pegasus's racks unused (0 uses in
 * real, 22 in the sim without them). [cooldown] and [cooldownLeft] in the ship's seconds, as [SimWeapon.cooldown].
 */
class IdleWeapon(
    val op: Float,
    val pd: Boolean,
    val strike: Boolean,
    val weaponClass: WeaponClass,
    val cooldown: Float,
    val cooldownLeft: Float,
)

/**
 * Vanilla's attack module at the snapshot (AttackAIModule, RC7; [org.starficz.combataitweaks.capture.AttackPlanCapture]):
 * its state machine and the plan it fires, so a snapshot taken mid-volley continues that volley in the sim instead of
 * starting a fresh one (a fresh 3 s window and shot budget: n=vv-capture2 seed 2, a Pegasus fired a 2nd Dragonfire
 * volley in the sim at snapshots taken mid-burst, where the real plan timed out first). Times in engine seconds.
 */
class AttackPlan(
    /** [SELECT], [FIRE] or [WAIT] (AttackAIModule.Oo's constants in order). */
    val state: Int,
    /** The state's timer and its limit (AAM.java:257-273): FIRE times out, WAIT ends, when the timer passes the limit. */
    val timer: Float,
    val limit: Float,
    /** The plan (state FIRE): its weapon group index ([SimWeapon.group]; -1 none) and target ship id. */
    val group: Int = -1,
    val targetId: String? = null,
    /** Its fire duration and the fire clock (oOOO: ö00000, Ó00000), the group's ammo at its start and its shot budget. */
    val duration: Float = 0f,
    val elapsed: Float = 0f,
    val ammoAtStart: Float = 0f,
    val maxShots: Float = Float.MAX_VALUE,
    /** Its aim time and the module's aim clock (OÒ0000), its mean projectile speed, least range, longest burst. */
    val aimTime: Float = 0f,
    val aimClock: Float = 0f,
    val speed: Float = Float.MAX_VALUE,
    val minRange: Float = 0f,
    val burst: Float = 0f,
    /** An alternating group's chosen weapon (index in the group; -1 all). */
    val altIndex: Int = -1,
    /** Its flags: a STRIKE weapon in it, every weapon fired like DO_NOT_AIM, friendly fire matters, it uses flux. */
    val strike: Boolean = false,
    val allDoNotAim: Boolean = false,
    val friendlyFire: Boolean = false,
    val usesFlux: Boolean = false,
    /**
     * The module's time firing at one target (õo0000; sharpens its lead's accuracy, AAM.java:170-190), the time since it
     * last fired (øo0000) and that target's id; the alternating trigger timer (private.super). No sim reader for
     * [offTarget] and [onTargetId]: no longer captured (defaults), kept so older snapshots decode.
     */
    val onTarget: Float = 0f,
    val offTarget: Float = 0f,
    val onTargetId: String? = null,
    val pullTimer: Float = 0f,
) {
    companion object {
        const val SELECT = 0
        const val FIRE = 1
        const val WAIT = 2
    }
}

/**
 * A ship system that deals damage (the Tempest's drone strike, the Omen's EMP emitter...), from its AI hints: the
 * hints vanilla's own vent-safety check reads (decompiled threat evaluator: the system counts when it is ready
 * within the window, its damage is `threatDamage`, and with `threatSpeed` < 10000 it arrives after the distance at
 * that speed). Range, arc and angle as vanilla's threat module checks them: within `threatRange` + the target's
 * radius, inside `facing + threatAngle +- threatArc / 2`.
 */
class SystemThreat(
    /** Seconds (engine time) until it can be used: cooldown, an active use running out, or reloading. */
    val readyIn: Float,
    /** Seconds from one use to the next (charge up + active + charge down + cooldown). */
    val cycle: Float,
    /** Uses left (ammo); Int.MAX_VALUE for systems without ammo. */
    val uses: Int,
    val damage: Float,
    val emp: Float,
    val kind: DamageKind,
    val range: Float,
    val arc: Float,
    val angle: Float,
    /** Travel speed of the damage; 10000 or more = instant. */
    val speed: Float,
    // The system's own model where the sim has one (drone_strike); blank / defaults: older snapshots.
    /** The system's spec id. */
    val id: String = "",
    /** Flux per use (vanilla's flux/use, this ship's). */
    val fluxPerUse: Float = 0f,
    /** drone_strike: Terminator drones alive now (-1: unknown), at most, engine seconds to rebuild one, the ship's fighter replacement rate. */
    val drones: Int = -1,
    val maxDrones: Int = 0,
    val droneRefit: Float = 10f,
    val replacementRate: Float = 1f,
    /** Vanilla's AI type of the system (its .system aiType), "": unknown. */
    val aiType: String = "",
    /** After flameout its collision class isn't NONE (it can still hit), and its dud chance then (Missile.java:242, :466, :604). */
    val flameoutCollides: Boolean = true,
    val dudChance: Float = 0f,
    /** Proximity-fuse mines (GuidedProximityFuseAI): trigger range and delay; 0 unknown (the old drift-and-touch rule). */
    val mineTrigger: Float = 0f,
    val mineDelay: Float = 0f,
    /**
     * The system's own clock and reach (ship seconds; -1 unknown, older snapshots: vanilla's values for the AI type):
     * charge-up, active, charge-down, cooldown; the spec's range (getRange: the EMP emitter's arcs); its restrictions
     * ([SysFlags]).
     */
    val inTime: Float = -1f,
    val activeDur: Float = -1f,
    val outTime: Float = -1f,
    val cooldownDur: Float = -1f,
    val sysRange: Float = -1f,
    val restrict: Int = -1,
    /**
     * Ship-local positions (forward, port) of the hull's SYSTEM slots, weapon or not (HullSpec system slots: the EMP
     * emitter measures its reach from them, systems/D.java:60, :188-196; the Omen's WS 004 at 35, -2 holds no weapon);
     * empty: unknown (older snapshots).
     */
    val slotForward: FloatArray = FloatArray(0),
    val slotSide: FloatArray = FloatArray(0),
)

/** The Tempest's / Apex's drone strike (Termination Sequence); older snapshots: by its hints (1,200 at 400). */
fun SystemThreat.isDroneStrike() = aiType == "DRONE_STRIKE" || (aiType.isEmpty() &&
    (id == "drone_strike" || (id.isEmpty() && damage == 1200f && speed == 400f)))

/** A projectile already in flight (or a DEM drone's beam ticks, which wait [delay] seconds). */
class InFlightShot(
    val x: Float, val y: Float,
    val vx: Float, val vy: Float,
    val owner: Int,
    val damage: Float,
    val hitStrength: Float,
    val emp: Float,
    val kind: DamageKind,
    val delivery: Delivery,
    val softFlux: Boolean,
    val timeLeft: Float,
    val delay: Float = 0f,
    /** The ship that fired it (DamagingProjectileAPI.getSource), so its hits count for that shooter as the trace's
     *  `src` does; [IN_FLIGHT] when unknown (older snapshots, DEM drone payloads). */
    val sourceId: String = IN_FLIGHT,
    /**
     * Its projectile spec's width and length (DamagingProjectileAPI.getProjectileSpec; its collision segment,
     * BallisticProjectile.java:95-106, RC7) and its weapon's spec id; 0 / "": unknown (older snapshots, DEM payloads).
     */
    val width: Float = 0f,
    val length: Float = 0f,
    val weaponId: String = "",
)

class InFlightMissile(
    val x: Float, val y: Float,
    val vx: Float, val vy: Float,
    val facing: Float,
    val angularVelocity: Float,
    val owner: Int,
    val damage: Float,
    val emp: Float,
    val kind: DamageKind,
    val softFlux: Boolean,
    val info: MissileInfo,
    /** Seconds flown so far; negative for missiles that launch later. */
    val flightTime: Float,
    val targetId: String?,
    val conservative: Boolean = false,
    val demState: DemState = DemState.WAIT,
    val demElapsed: Float = 0f,
    val sourceId: String = IN_FLIGHT,
    /** Hitpoints left (a missile in flight may be damaged already) and collision radius, for point defense. */
    val hitpoints: Float = info.hitpoints,
    val radius: Float = info.radius,
    /** Where it was spawned (a DEM's trigger angle measures from it); NaN: unknown (older snapshots). */
    val spawnX: Float = Float.NaN,
    val spawnY: Float = Float.NaN,
    /** Its collision class hits the launching side's ships too (MISSILE_FF, HITS_SHIPS_AND_ASTEROIDS...). */
    val friendlyFire: Boolean = false,
    /** Its launcher has the MISSILE_SPREAD hint ([WeaponHint.MISSILE_SPREAD]): its AI aims off the target's centre. */
    val spreadAim: Boolean = false,
    /** Its launcher's weapon spec id (MissileAPI.getWeapon().getId()); "": unknown (older snapshots, or no weapon). */
    val weaponId: String = "",
)

/**
 * A flare in flight at the snapshot (MissileAPI.isFlare; [DamageInputs.flares]). Its own list, not [InFlightMissile]s:
 * a flare carries no damage or [MissileInfo], and every missile reader (the missile sims, the threat and incoming
 * scans, the fire audit) would have to skip it. Vanilla's PD takes it as a target like any missile (private.java:412-433,
 * RC7); the sim flies it in [org.starficz.combataitweaks.sim.weapons.FlareField].
 */
class InFlightFlare(
    val x: Float, val y: Float,
    val vx: Float, val vy: Float,
    val owner: Int,
    /** Its projectile spec id (flare_fighter, flare_standard, flare_seeker...) and launcher's weapon spec id ("": none). */
    val specId: String,
    val weaponId: String,
    /** Hitpoints left and at launch (CombatEntityAPI), collision radius. */
    val hitpoints: Float,
    val maxHitpoints: Float,
    val radius: Float,
    /** Seconds flown and its powered flight time (MissileAPI.getFlightTime / getMaxFlightTime). */
    val flightTime: Float,
    val maxFlightTime: Float,
    /**
     * Seconds since it flamed out (MissileAPI.getTimeSinceFizzling; 0: still powered) and the spec's flameoutTime: it
     * expires that long after it flames out (Missile.java:685, RC7).
     */
    val sinceFizzle: Float,
    val flameout: Float,
    /** Its engine's max speed and acceleration (MissileAPI.getMaxSpeed / getAcceleration). */
    val maxSpeed: Float,
    val accel: Float,
    /** The ship (or fighter) that let it go; "": unknown. */
    val sourceId: String,
    /**
     * Its AI is FlareJammerAI (FLARE_JAMMER: it orbits [targetId]'s shield, FlareJammerAI.java:54-91, RC7); false: a
     * FLARE / FLARE_SEEKER, or a script's own AI. [targetId]: the jammer's target ship (picked once at launch), null
     * none or unread; [roll]: its `r`, 0 to 1 (under 0.5 turns the other way), -1 unread.
     */
    val jammer: Boolean,
    val targetId: String? = null,
    val roll: Float = -1f,
)

const val IN_FLIGHT = "in flight"

// --------------------------------------------------------------------------------------------------------- defences

enum class ShieldKind { NONE, FRONT, OMNI }

/**
 * A copy of an armor grid with the ship-local geometry of its cells. Cell (i, j)'s lower corner is
 * origin + i * axisI + j * axisJ in ship-local coordinates (captured from ArmorGridAPI.getLocation).
 */
class ArmorInfo(
    val width: Int,
    val height: Int,
    /** Cell armor, index i * height + j. */
    val cells: FloatArray,
    /** Armor rating with armor bonuses: the base of the minimum-armor floor. */
    val rating: Float,
    val originX: Float, val originY: Float,
    val axisIX: Float, val axisIY: Float,
    val axisJX: Float, val axisJY: Float,
    val armorDamageTakenMult: Float,
    val kineticArmorDamageTakenMult: Float,
    val effectiveArmorBonus: Bonus,
    val minArmorFraction: Float,
    val maxArmorDamageReduction: Float,
    val hullDamageTakenMult: Float,
) {
    /** Cached per-cell 20 deg hull sector index ([org.starficz.combataitweaks.sim.vanilla.armorSectorsOf]), shared across sims. */
    @Transient @Volatile internal var sectorsCache: IntArray? = null
}

/**
 * A ship system on at the snapshot on a defending ship (plan §11b): its effect on the ship's defences and what it
 * forbids, for the rest of its on-time. [SimDefense] holds the values with the system off; these replace them while
 * it is on.
 */
class DefenseSystem(
    /** Engine seconds of the system still to come (charge-up, active and charge-down left); Float.MAX_VALUE: toggle. */
    val onLeft: Float,
    /** The charge-down part of [onLeft]: the protected ship doesn't count on its effect then (conservative). */
    val chargeDown: Float,
    val shieldDamageTakenMult: Float,
    val armorDamageTakenMult: Float,
    val hullDamageTakenMult: Float,
    /** Shield upkeep, flux per second while the shield is up. */
    val upkeep: Float,
    /** Restrictions from the system's spec, over the whole [onLeft]. */
    val noShield: Boolean = false,
    val noVent: Boolean = false,
    val noFiring: Boolean = false,
    /** The system's own flux per second while on, and whether it is hard flux. */
    val fluxPerSecond: Float = 0f,
    val hardFlux: Boolean = false,
    /**
     * Engine seconds of charge-up still to come: the protected ship counts the effect only after it (conservative:
     * some systems ramp up over it); an enemy's counts from the start.
     */
    val effectFrom: Float = 0f,
    /**
     * The spec forbids flux dissipation, or hard-flux dissipation, while it is on (systems/return.java:481-487 ->
     * FluxTracker setCanDissipate(HardFlux)ThisFrame, ship/D.java:197-204, 300-325, RC7; no vanilla system sets them).
     */
    val noDissipation: Boolean = false,
    val noHardDissipation: Boolean = false,
    /**
     * The system's factor on EMP damage taken (damper fields: their hull and armor mult, DamperFieldStats.apply);
     * [SimDefense.empTakenMult] is without it since 2026-11-20. 1: none, or older snapshots (whose base had it in).
     */
    val empDamageTakenFactor: Float = 1f,
) {
    /** This system, ending after [left] engine seconds (turned off now: [left] is its charge-down). */
    fun endingIn(left: Float) = DefenseSystem(left, chargeDown, shieldDamageTakenMult, armorDamageTakenMult,
        hullDamageTakenMult, upkeep, noShield, noVent, noFiring, fluxPerSecond, hardFlux, effectFrom,
        noDissipation, noHardDissipation)
}

/**
 * The protected ship's own system in one branch, in place of the captured [SimDefense.system] (plan §11b): CAT
 * decides its defensive system, so a branch either uses it now ([system] is the planned use) or keeps it off (a
 * toggle that is on turns off now; [system] then is its charge-down, or null).
 */
class SystemPlan(val system: DefenseSystem?)

/**
 * Who flies a ship and how it is fitted, as captured (the record; the effects the sim models sit in [SimDefense] and
 * [SimShooter], read from the ship's stats and listeners, so a mod's skill changes them too).
 */
class ShipFit(
    val hullId: String,
    /** Its officer's level and personality (0 / "": no officer). */
    val officerLevel: Int = 0,
    val personality: String = "",
    /** Skills the officer has, and those of them at elite level. */
    val skills: List<String> = emptyList(),
    val eliteSkills: List<String> = emptyList(),
    /** Hullmods on the variant (built-in included), and the s-modded ones. */
    val hullmods: List<String> = emptyList(),
    val sMods: List<String> = emptyList(),
)

/** Everything about the protected ship (or one of its modules) that decides what a hit does to it. */
class SimDefense(
    val shipId: String,
    val hullClass: HullClass,
    val isDrone: Boolean,
    val collisionRadius: Float,
    /** Radius hits are tested against (shield radius, even without a shield). */
    val hitRadius: Float,
    val timeMult: Float,

    val shield: ShieldKind,
    val shieldArc: Float,
    /** Shield facing relative to the ship's facing, now. */
    val shieldOffset: Float,
    val shieldOn: Boolean,
    /** Current unfolded arc. */
    val shieldActiveArc: Float,
    val unfoldTime: Float,
    val upkeep: Float,
    /** Includes the absorption mult, not the shield damage-taken mult. */
    val fluxPerDamage: Float,
    val shieldDamageTakenMult: Float,
    /** Shield damage-taken mults by [DamageKind] and by [Delivery]. */
    val shieldKindMult: FloatArray,
    val shieldDeliveryMult: FloatArray,

    val flux: Float,
    val hardFlux: Float,
    val maxFlux: Float,
    val dissipation: Float,
    val hardFluxDissipationFraction: Float,
    val ventRate: Float,
    val isVenting: Boolean,
    val overloadLeft: Float,
    val overloadTimeMod: Bonus,

    /** Armor and hull damage-taken mults by [DamageKind] and by [Delivery]. */
    val kindMult: FloatArray,
    val deliveryMult: FloatArray,
    val armor: ArmorInfo?,
    /** For each ship-local direction in [RAY_STEP] degree steps: the armor cell a hit from there lands on (-1 = none). */
    val rayCells: IntArray,
    val hull: Float,
    val maxHull: Float,

    /** Modules on this ship (armor modules, the Orthrus shell): hits that cross them land there first. */
    val modules: List<SimDefense> = emptyList(),
    val owner: Int = 0,
    /** A system on at the snapshot (the damage-taken mults, upkeep and armor above are then its system-off values). */
    val system: DefenseSystem? = null,
    /** What the ship is worth to its fleet (its fleet points): the fleet plan weighs each ship's loss by it. */
    val value: Float = 1f,
    /** Damage it took (hull + armor + shield) over the 10 s before the snapshot; -1: unknown (vanilla's ship statistics). */
    val recentDamage: Float = -1f,
    /**
     * For each ray ([RAYS]) and lane ([LANES]): the armor cell a hit from that direction lands on when it comes in
     * [LANE_OFFSETS] x the hull's half-width to the side of the centre line (-1 = the lane misses the hull). Empty in
     * older snapshots (the sim then spreads over neighbouring rays). Real hits scatter across the cross-section:
     * one cell per ray took ~31 % more hull than the same real hits at their real points (n54b, agents/vanillahull54).
     */
    val laneCells: IntArray = IntArray(0),
    /** Its hull, officer and hullmods (null: older snapshots, modules). */
    val fit: ShipFit? = null,
    /**
     * EMP damage taken: [empTakenMult] is the stat without Polarized Armor's live part; the skill's listener
     * (PolarizedArmorEffectMod.advance, RC7) multiplies it by 1 - [empFluxCut] x the hard flux level, or x
     * [empFixedLevel] (0.5) for a ship without shield or phase cloak; -1: live hard flux.
     */
    val empTakenMult: Float = 1f,
    val empFluxCut: Float = 0f,
    val empFixedLevel: Float = -1f,
    /**
     * Elite Damage Control (DamageControlDamageTakenMod, RC7): the first hull/armor hit after [dcCooldown] s since the
     * last proc has its hull damage above [dcThreshold] multiplied by [dcMult] (Ship.java:4624-4630); [dcSince]: seconds
     * since the last proc at the snapshot. dcThreshold < 0: no skill.
     */
    val dcThreshold: Float = -1f,
    val dcMult: Float = 1f,
    val dcCooldown: Float = 2f,
    val dcSince: Float = 3f,
    /**
     * Elite Combat Endurance (CombatEnduranceRegen.advance, RC7): hull +[regenRate] per second (ship time) while under
     * [regenMaxLevel] of the max, up to [regenLeft] more in this battle. [repairRate] / [repairMaxLevel]: the hull
     * repair stats' regen (Ship.java:2559-2576), 0: none.
     */
    val regenRate: Float = 0f,
    val regenLeft: Float = 0f,
    val regenMaxLevel: Float = 1f,
    val repairRate: Float = 0f,
    val repairMaxLevel: Float = 0f,
    /**
     * Its weapons and engines as damageable components (Ship.java:4649-4684, B.buildComponentMap B.java:84-130, the
     * health tracker ship/A.java, RC7): each one's armor cell (unclamped: may sit off the grid), hit points now and at
     * most, repair per second of ship time, state (0 working, 1 disabled and repairing, 2 permanently disabled), weapon
     * slot id ("" for an engine) and engine thrust contribution (-1 for a weapon). Empty: older snapshots, modules.
     */
    val compI: IntArray = IntArray(0),
    val compJ: IntArray = IntArray(0),
    val compHp: FloatArray = FloatArray(0),
    val compMaxHp: FloatArray = FloatArray(0),
    val compRate: FloatArray = FloatArray(0),
    val compState: IntArray = IntArray(0),
    val compSlot: List<String> = emptyList(),
    val compContribution: FloatArray = FloatArray(0),
    /** Weapon and engine damage-taken stats (Impact Mitigation), and Damage Control's repair under fire. */
    val weaponTakenMult: Float = 1f,
    val engineTakenMult: Float = 1f,
    val repairUnderFire: Boolean = false,
    /** The ship's shieldTurnRateMult (an omni shield turns at 100 x this / radius rad/s, G.java:107-110). */
    val shieldTurnRateMult: Float = 1f,
) {
    /**
     * It can vent at all: a vent rate above 0. Safety Overrides (data/hullmods/SafetyOverrides.java) sets the vent
     * rate mult to 0, as can any mod; the engine then ignores a vent (FluxTracker.ventFlux returns while
     * getVentRate() <= 0, obf combat/entities/ship/String.java:158-171) whoever asks for it.
     */
    val canVent: Boolean get() = ventRate > 0f

    /** What the whole ship is worth in the cost unit (hull x 3 + armor): the base of its damage share (§13.3). */
    val worth: Float get() = maxHull * 3f + (armor?.rating ?: 0f)

    /**
     * Damage the shield can still take before the ship overloads (its free flux over the flux per point of damage), 0
     * without a shield: the shield as one more layer of the ship's effective HP (the fleet plan's score).
     */
    val shieldHp: Float get() = if (shield == ShieldKind.NONE) 0f
        else (maxFlux - flux).coerceAtLeast(0f) / (fluxPerDamage * shieldDamageTakenMult).coerceAtLeast(0.01f)

    companion object {
        const val RAY_STEP = 5
        const val RAYS = 360 / RAY_STEP
        /** Lateral offsets of the lanes, in half-widths of the hull seen from the ray's direction. */
        val LANE_OFFSETS = floatArrayOf(0f, -0.3f, 0.3f, -0.6f, 0.6f)
        val LANES = LANE_OFFSETS.size
        /** Older snapshots (no [laneCells]): the neighbouring rays a hit spreads over instead, in ray steps (15, 30 deg). */
        val RAY_SPREAD = intArrayOf(0, -3, 3, -6, 6)
    }
}
