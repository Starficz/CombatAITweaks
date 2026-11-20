package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipSystemAPI
import com.fs.starfarer.api.combat.ShipSystemSpecAPI
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.impl.campaign.ids.Stats
import com.fs.starfarer.api.impl.combat.AcausalDisruptorStats
import com.fs.starfarer.api.impl.combat.DamperFieldOmegaStats
import com.fs.starfarer.api.impl.combat.EntropyAmplifierStats
import com.fs.starfarer.api.impl.combat.TargetingFeedStats
import com.fs.starfarer.api.impl.combat.TemporalShellStats
import com.fs.starfarer.api.loading.MissileSpecAPI
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.sim.model.SysFlags
import org.starficz.combataitweaks.sim.model.WeaponTypes
import org.starficz.combataitweaks.sim.systems.WeaponClass

/*
 * Where each number the sim uses for a ship system comes from (docs/vanilla-ai/system-sources.md): many modded systems
 * run a vanilla AI type with their own stats, so the capture reads the ship's own system, in this order: the API
 * (ShipSystemSpecAPI / ShipSystemAPI, the AI info providers, the vanilla stats scripts' public statics), what was
 * learned from a ship seen with the system fully on, a system profile (system_profiles.csv / register), and reflection
 * last (a custom script's statics under the vanilla names). Everything is cached per system id (and hull size) for the
 * battle: the capture's per-frame cost stays a few map lookups.
 */

/** A system spec's fixed values (one per system id). */
internal class SpecData(
    val restrict: Int,
    val randomRange: Float,
    val weaponTypes: Int,
    val minReload: Float,
    val reloadBaseOnly: Boolean,
    val script: String,
    val wpnCount: Int,
    val wpnRange: Float,
    val wpnFlight: Float,
    val wpnFlameout: Float,
    val wpnChance: Float,
    val wpnEffectRange: Float,
    val wpnDamage: Float,
)

/** [SpecData] per system id, read from ShipSystemSpecAPI (and its weapon's spec) once. */
internal object SystemSpecs {
    private val cache = HashMap<String, SpecData>()

    @Synchronized
    fun of(spec: ShipSystemSpecAPI): SpecData = cache.getOrPut(spec.id) { read(spec) }

    private fun read(spec: ShipSystemSpecAPI): SpecData {
        var r = 0
        fun bit(on: Boolean, b: Int) { if (on) r = r or b }
        bit(!spec.isShieldAllowed, SysFlags.NO_SHIELD)
        bit(!spec.isVentingAllowed, SysFlags.NO_VENT)
        bit(!spec.isFiringAllowed, SysFlags.NO_FIRING)
        bit(!spec.isTurningAllowed, SysFlags.NO_TURN)
        bit(!spec.isStrafeAllowed, SysFlags.NO_STRAFE)
        bit(!spec.isAccelerateAllowed, SysFlags.NO_ACCEL)
        bit(spec.isAlwaysAccelerate, SysFlags.ALWAYS_ACCEL)
        bit(spec.generatesHardFlux(), SysFlags.HARD_FLUX)
        bit(spec.isVulnerableChargeup, SysFlags.VULN_IN)
        bit(spec.isVulnerableChargedown, SysFlags.VULN_OUT)
        bit(!spec.isDissipationAllowed, SysFlags.NO_DISSIPATION)
        bit(!spec.isHardDissipationAllowed, SysFlags.NO_HARD_DISSIPATION)
        val types = runCatching { spec.weaponTypes }.getOrNull()
        val typeBits = if (types == null) WeaponTypes.ANY else types.fold(0) { acc, t -> acc or (1 shl t.toClass().ordinal) }
        // the system's weapon (flares, canister flak): its spec, and its projectile's
        val ws = spec.weaponId?.takeIf { it.isNotBlank() }?.let { runCatching { Global.getSettings().getWeaponSpec(it) }.getOrNull() }
        val ms = ws?.projectileSpec as? MissileSpecAPI
        val behavior = runCatching { ms?.behaviorJSON }.getOrNull()
        val effectRange = behavior?.let { b ->
            if (b.has("effectRange")) b.optDouble("effectRange").toFloat()
            else if (b.optString("behavior") == "PROXIMITY_FUSE" && b.has("range")) b.optDouble("range").toFloat() else null
        } ?: -1f
        return SpecData(
            restrict = r,
            randomRange = spec.randomRange,
            weaponTypes = typeBits,
            minReload = spec.minFractionToReload,
            reloadBaseOnly = spec.isReloadBaseAmmoAmountOnly,
            script = spec.statsScriptClassName ?: "",
            wpnCount = ws?.burstSize ?: -1,
            wpnRange = ws?.maxRange ?: -1f,
            wpnFlight = ms?.maxFlightTime ?: -1f,
            wpnFlameout = ms?.flameoutTime ?: -1f,
            wpnChance = behavior?.takeIf { it.has("effectChance") }?.optDouble("effectChance")?.toFloat() ?: -1f,
            wpnEffectRange = effectRange,
            wpnDamage = (runCatching { ms?.damage?.damage }.getOrNull() ?: ws?.derivedStats?.damagePerShot) ?: -1f,
        )
    }

    private fun WeaponAPI.WeaponType.toClass(): WeaponClass = when (this) {
        WeaponAPI.WeaponType.BALLISTIC -> WeaponClass.BALLISTIC
        WeaponAPI.WeaponType.ENERGY -> WeaponClass.ENERGY
        WeaponAPI.WeaponType.MISSILE -> WeaponClass.MISSILE
        else -> WeaponClass.OTHER
    }
}

/** A system's effect at full strength (effect level 1): see [SystemEffects]. -1: unknown. */
internal class FullEffect(
    val hullTaken: Float, val armorTaken: Float, val shieldTaken: Float, val upkeepMult: Float, val timeMult: Float,
    val targetMult: Float, val overload: Float,
)

/**
 * The one learner for what a system does at full effect (effect level 1). A ship seen with its system (or its
 * right-click system) ACTIVE at level 1 has the stats script's modifiers under "<id> effect" on its MutableShipStats
 * (translation of obfuscated code: systems/return.getStatModId): the engine stats (max speed, acceleration,
 * deceleration, turn acceleration, turn rate as [flat, percent, mult]), hull / armor / shield damage taken, shield
 * upkeep and time mult; the targeting feed's on its fighters' weapon damage. Learned once per system id (the defence
 * and time factors per hull size: the damper's cut depends on it) and kept for the battle. The weapon stats of an
 * offensive system go to [SystemProfiles.learn].
 *
 * Unseen: [full] falls back to a system profile (system_profiles.csv / register), then to the vanilla stats script's
 * public statics by statsScriptClassName, then to a custom script's statics under the vanilla names (reflection),
 * else -1 (the sim's vanilla constants).
 */
internal object SystemEffects {
    private val engine = HashMap<String, FloatArray>()
    /** Ids already read for engine effects without any (no re-reading while they stay on). */
    private val noEngine = HashSet<String>()
    /** id -> per hull size ordinal: [hull, armor, shield, upkeep, time, target] factors ([NOTHING]: read, none found). */
    private val learned = HashMap<String, Array<FloatArray?>>()
    /** id -> per hull size ordinal: the fallbacks (profile, statics), computed once. */
    private val fallback = HashMap<String, Array<FullEffect?>>()
    /** id -> [damage, explosion range, hitpoints, collision radius] of the mine strike's mine. */
    private val mines = HashMap<String, FloatArray>()
    /** id -> the drone strike's missile damage (its script's weapon), NaN: unreadable. */
    private val droneDamage = HashMap<String, Float>()

    private val NOTHING = FloatArray(0)

    /** The engine modifiers learned for [systemId] (15 floats), or null. */
    @Synchronized
    fun engineOf(systemId: String): FloatArray? = engine[systemId]

    /** Learns [ship]'s systems that are fully on now (called by the capture for every ship it captures). */
    @Synchronized
    fun learn(ship: ShipAPI) {
        SystemProfiles.learn(ship)
        ship.system?.let { learnSystem(ship, it, true) }
        ship.phaseCloak?.let { learnSystem(ship, it, false) }
    }

    private fun learnSystem(ship: ShipAPI, sys: ShipSystemAPI, main: Boolean) {
        if (sys.state != ShipSystemAPI.SystemState.ACTIVE || sys.effectLevel < 0.999f) return
        val id = sys.specAPI?.id ?: return
        val size = ship.hullSize?.ordinal ?: 0
        val st = ship.mutableStats
        val effect = SystemProfiles.effectId(id)
        if (main && id !in engine && id !in noEngine) {
            val out = FloatArray(15)
            var any = false
            for ((k, stat) in listOf(st.maxSpeed, st.acceleration, st.deceleration, st.turnAcceleration, st.maxTurnRate).withIndex()) {
                val m = StatView.of(stat).modifierOf(effect)
                out[k * 3] = m.flat; out[k * 3 + 1] = m.percent; out[k * 3 + 2] = m.mult
                if (!m.isNone) any = true
            }
            if (any) {
                engine[id] = out
                Global.getLogger(SystemEffects::class.java).info("CAT learned engine effect of $id: ${out.joinToString(",")}")
            } else noEngine += id
        }
        val slots = learned.getOrPut(id) { arrayOfNulls(ShipAPI.HullSize.values().size) }
        if (slots[size] != null) return
        fun f(m: StatModifier) = (1f + m.percent / 100f + m.flat) * m.mult
        val mods = listOf(StatView.of(st.hullDamageTakenMult), StatView.of(st.armorDamageTakenMult),
            StatView.of(st.shieldDamageTakenMult), StatView.of(st.shieldUpkeepMult), StatView.of(st.timeMult)).map { it.modifierOf(effect) }
        var target = -1f
        if (SystemAiType.of(sys.specAPI) == "TARGETING_FEED") {
            // TargetingFeedStats: its fighters' weapon damage under the system's id
            for (w in ship.allWings ?: emptyList()) for (m in w.wingMembers ?: emptyList()) {
                val mod = StatView.of(m.mutableStats.ballisticWeaponDamageMult).modifierOf(effect)
                if (!mod.isNone) { target = f(mod); break }
            }
        }
        if (mods.all { it.isNone } && target < 0f) { slots[size] = NOTHING; return }
        val out = floatArrayOf(f(mods[0]), f(mods[1]), f(mods[2]), f(mods[3]), f(mods[4]), target)
        slots[size] = out
        Global.getLogger(SystemEffects::class.java).info("CAT learned full effect of $id (${ship.hullSize}): ${out.joinToString(",")}")
    }

    /**
     * [sys]'s effect at full strength on [ship] (AI type [aiType]): learned for its id and hull size, else its fallbacks
     * (see the class doc); the temporal shell's time mult from the ship's own dynamic stat, as TemporalShellStats.
     */
    @Synchronized
    fun full(ship: ShipAPI, sys: ShipSystemAPI, aiType: String): FullEffect {
        val spec = sys.specAPI
        val id = spec.id
        val size = ship.hullSize?.ordinal ?: 0
        val fb = fallback.getOrPut(id) { arrayOfNulls(ShipAPI.HullSize.values().size) }
        val base = fb[size] ?: fallbackOf(ship, sys, aiType).also { fb[size] = it }
        val l = learned[id]?.get(size)?.takeIf { it.isNotEmpty() }
        // the temporal shell's script reads the ship's own TEMPORAL_SHELL_MODIFIER (skills): per ship, not per id, so
        // ahead of what was learned for the id and hull size (from another ship, its captain's skills)
        val time = when {
            spec.statsScriptClassName == TemporalShellStats::class.java.name ->
                ship.mutableStats.dynamic.getValue(Stats.TEMPORAL_SHELL_MODIFIER, TemporalShellStats.MAX_TIME_MULT)
            l != null -> l[4]
            else -> base.timeMult
        }
        if (l == null) return if (time == base.timeMult) base else
            FullEffect(base.hullTaken, base.armorTaken, base.shieldTaken, base.upkeepMult, time, base.targetMult, base.overload)
        return FullEffect(l[0], l[1], l[2], l[3], time, if (l[5] >= 0f) l[5] else base.targetMult, base.overload)
    }

    private fun fallbackOf(ship: ShipAPI, sys: ShipSystemAPI, aiType: String): FullEffect {
        val spec = sys.specAPI
        val script = spec.statsScriptClassName ?: ""
        var hull = -1f; var armor = -1f; var shield = -1f; var upkeep = -1f; var time = -1f; var target = -1f; var overload = -1f
        // a system profile (system_profiles.csv, register) for this id and hull size
        SystemProfiles.of(spec.id)?.forSize(SystemProfile.sizeName(ship.hullSize))?.let { p ->
            fun v(s: ProfileStat) = p[s]?.let { (1f + it.percent / 100f + it.flat) * it.mult } ?: -1f
            hull = v(ProfileStat.HULL_DAMAGE_TAKEN); armor = v(ProfileStat.ARMOR_DAMAGE_TAKEN)
            shield = v(ProfileStat.SHIELD_DAMAGE_TAKEN); upkeep = v(ProfileStat.SHIELD_UPKEEP)
        }
        // the vanilla scripts' public statics (the API), by statsScriptClassName
        when (script) {
            DamperFieldOmegaStats::class.java.name -> { if (hull < 0f) hull = DamperFieldOmegaStats.INCOMING_DAMAGE_MULT; if (armor < 0f) armor = DamperFieldOmegaStats.INCOMING_DAMAGE_MULT }
            TemporalShellStats::class.java.name -> time = TemporalShellStats.MAX_TIME_MULT
            EntropyAmplifierStats::class.java.name -> target = EntropyAmplifierStats.DAM_MULT
            TargetingFeedStats::class.java.name -> target = 1f + TargetingFeedStats.DAMAGE_INCREASE_PERCENT / 100f
            AcausalDisruptorStats::class.java.name -> overload = AcausalDisruptorStats.DISRUPTION_DUR
        }
        // reflection last: the script's statics under the vanilla script's names for its AI type (a mod's copy or
        // subclass of a vanilla script; DamperFieldStats' private per-size map; the loose FortressShieldStats)
        val inst = runCatching { spec.statsScript }.getOrNull()
        fun st(name: String): Any? = inst?.let { runCatching { ReflectionUtils.get(it, name, searchSuperclass = true) }.getOrNull() }
        fun num(name: String): Float? = (st(name) as? Number)?.toFloat()
        when (aiType) {
            "DAMPER_FIELD" -> if (hull < 0f || armor < 0f) {
                val m = num("INCOMING_DAMAGE_MULT") ?: ((st("mag") as? Map<*, *>)?.get(ship.hullSize) as? Number)?.toFloat()
                if (m != null) { if (hull < 0f) hull = m; if (armor < 0f) armor = m }
            }
            "FORTRESS_SHIELD" -> {
                if (shield < 0f) num("DAMAGE_MULT")?.let { shield = 1f - it }
                // FortressShieldStats: shield upkeep x0 while on (no static)
                if (upkeep < 0f && script.endsWith(".FortressShieldStats")) upkeep = 0f
            }
            "TEMPORAL_SHELL" -> if (time < 0f) num("MAX_TIME_MULT")?.let { time = it }
            "ENTROPY_AMPLIFIER" -> if (target < 0f) num("DAM_MULT")?.let { target = it }
            "TARGETING_FEED" -> if (target < 0f) num("DAMAGE_INCREASE_PERCENT")?.let { target = 1f + it / 100f }
            "ACAUSAL_DISRUPTOR" -> if (overload < 0f) num("DISRUPTION_DUR")?.let { overload = it }
        }
        return FullEffect(hull, armor, shield, upkeep, time, target, overload)
    }

    /**
     * A live mine: when it was laid by a ship's mine strike (a system-spawned mine: no weapon), learns its damage,
     * explosion range, hitpoints and collision radius for that system id (MineStrikeStats keeps them inside the script).
     */
    @Synchronized
    fun learnMine(m: MissileAPI) {
        if (!m.isMine || m.weapon != null) return
        val src = m.source ?: return
        val sys = src.system ?: return
        val id = sys.specAPI?.id ?: return
        if (id in mines || SystemAiType.of(sys.specAPI) != "MINE_STRIKE") return
        mines[id] = floatArrayOf(m.damageAmount, m.mineExplosionRange, m.maxHitpoints, m.collisionRadius)
        Global.getLogger(SystemEffects::class.java).info("CAT learned the mine of $id: ${mines[id]!!.joinToString(",")}")
    }

    @Synchronized
    fun mineOf(systemId: String): FloatArray? = mines[systemId]

    /**
     * The drone strike's missile damage: DroneStrikeStats fires its own weapon (getWeaponId, a protected method; the
     * weapon it makes is the protected field `weapon`, set once getMaxRange ran): reflection; null unreadable.
     */
    @Synchronized
    fun droneDamage(sys: ShipSystemAPI): Float? {
        val id = sys.specAPI?.id ?: return null
        val v = droneDamage[id] ?: run {
            val w = runCatching { sys.script?.let { ReflectionUtils.get(it, "weapon", searchSuperclass = true) } as? WeaponAPI }.getOrNull()
                ?: return null
            (runCatching { w.damage?.damage }.getOrNull() ?: Float.NaN).also { droneDamage[id] = it }
        }
        return v.takeIf { !it.isNaN() && it > 0f }
    }
}
