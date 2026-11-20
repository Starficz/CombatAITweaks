package org.starficz.combataitweaks.sim.systems

import org.starficz.combataitweaks.sim.model.*

// Pure. Vanilla's support systems for the vanilla sim (their AIs: sim/vanilla/SupportSystemsAI.kt): flares, canister
// flak, fast missile racks, forge vats, mine strike, interdictor array, and the carrier systems (targeting feed, reserve
// deployment, recall device, drone launchers). RC7 classes: combat/ai/system/*, docs/vanilla-ai/systems.md §15-16.

/** The support systems the sim models, by vanilla AI type. */
enum class SupportKind {
    FLARE, FLARE_JAMMER, CANISTER_FLAK, FAST_RELOAD, AMMO_RELOAD, MINE_STRIKE, INTERDICTOR,
    TARGETING_FEED, RESERVE_DEPLOYMENT, RECALL_DEVICE, DRONE_LAUNCHER,
}

/** The support kind of a system (by its AI type; by vanilla id for older snapshots); null: not one. */
fun supportKind(info: SystemInfo): SupportKind? = when (info.aiType) {
    "FLARE" -> SupportKind.FLARE
    "FLARE_JAMMER" -> SupportKind.FLARE_JAMMER
    "CANISTER_FLAK" -> SupportKind.CANISTER_FLAK
    "FAST_RELOAD" -> SupportKind.FAST_RELOAD
    "AMMO_RELOAD" -> SupportKind.AMMO_RELOAD
    "MINE_STRIKE" -> SupportKind.MINE_STRIKE
    "INTERDICTOR" -> SupportKind.INTERDICTOR
    "TARGETING_FEED" -> SupportKind.TARGETING_FEED
    "RESERVE_DEPLOYMENT" -> SupportKind.RESERVE_DEPLOYMENT
    "RECALL_DEVICE" -> SupportKind.RECALL_DEVICE
    "DRONE_LAUNCHER_PD", "DRONE_LAUNCHER_STANDARD" -> SupportKind.DRONE_LAUNCHER
    "" -> when (info.id) {
        "flarelauncher", "flarelauncher_active" -> SupportKind.FLARE
        "flarelauncher_fighter", "flarelauncher_single" -> SupportKind.FLARE_JAMMER
        "canister_flak" -> SupportKind.CANISTER_FLAK
        "fastmissileracks" -> SupportKind.FAST_RELOAD
        "forgevats", "forgevats_station" -> SupportKind.AMMO_RELOAD
        "mine_strike", "mine_strike_station" -> SupportKind.MINE_STRIKE
        "interdictor" -> SupportKind.INTERDICTOR
        "targetingfeed" -> SupportKind.TARGETING_FEED
        "reservewing" -> SupportKind.RESERVE_DEPLOYMENT
        "recalldevice" -> SupportKind.RECALL_DEVICE
        else -> null
    }
    else -> null
}

/**
 * Vanilla's flare launchers by system id (flarelauncher*.system -> wpn/flarelauncher*.wpn -> proj/flare_*.proj): flares
 * per use (burst size), each one's decoy chance (behaviorSpec effectChance; effectRange 300), the AI's reach (the
 * weapon's range) and the flares' life (flight time + 1 s flameout).
 */
class FlareSpec(val flares: Int, val chance: Float, val range: Float, val life: Float) {
    companion object {
        fun of(id: String): FlareSpec = when (id) {
            "flarelauncher_active" -> FlareSpec(3, 0.3f, 500f, 8f)
            "flarelauncher_fighter" -> FlareSpec(3, 0.2f, 200f, 6f)
            "flarelauncher_single" -> FlareSpec(1, 0.2f, 200f, 6f)
            else -> FlareSpec(10, 0.1f, 400f, 4f)
        }
        /** FlareAI's effectRange. */
        const val EFFECT_RANGE = 300f
    }
}

/**
 * One ship's (or fighter's) support system: its clock (charge-up, active, charge-down, cooldown; charges and their
 * regeneration), its AI's next evaluation, and the effect it has running (a flare cloud, flak canisters, a feed).
 * Times are sim seconds.
 */
class SupportSystem(val info: SystemInfo, val kind: SupportKind, phase: Float) {
    private val timed = info.inTime + info.activeDur + info.outTime + info.cooldownDur > 0f
    val inTime = if (timed) info.inTime else defaults()[0]
    val activeDur = if (timed) info.activeDur else defaults()[1]
    val outTime = if (timed) info.outTime else defaults()[2]
    val cooldown = if (timed) info.cooldownDur else defaults()[3]
    val maxCharges = if (info.maxCharges in 1..99) info.maxCharges else 0
    private val regen = info.regen
    var charges = if (maxCharges > 0) (if (info.charges in 0..99) info.charges.toFloat() else maxCharges.toFloat()) +
        info.regenProgress.coerceIn(0f, 0.999f) else 0f
    /** The current use's end (in + active + out) and when it can be used again. */
    var activeUntil = if (info.state in 1..3) (info.readyIn - info.cooldownDur).coerceIn(0f, 1e9f) else -1f
    var readyAt = if (info.state in 1..4) info.readyIn.coerceAtMost(1e9f) else 0f
    var nextEval = 0.25f * phase
    var lastUse = -1e9f
    /** The effect running: its start / end, a count (canisters left), a stamp (the flare cloud's id), a timer. */
    var effectFrom = -1f
    var effectUntil = -1f
    var count = 0
    var stamp = 0
    var timer = 0f

    fun active(time: Float) = time < activeUntil
    fun ready(time: Float) = !active(time) && time >= readyAt && (maxCharges == 0 || charges >= 1f)
    val full get() = maxCharges == 0 || charges >= maxCharges.toFloat()

    fun regen(dt: Float) { if (maxCharges > 0 && charges < maxCharges && regen > 0f) charges = minOf(maxCharges.toFloat(), charges + regen * dt) }

    /** Uses it at [time] on a ship whose time mult is [tm]. */
    fun use(time: Float, tm: Float) {
        if (maxCharges > 0) charges -= 1f
        val k = 1f / maxOf(0.01f, tm)
        activeUntil = time + (inTime + activeDur + outTime) * k
        readyAt = activeUntil + cooldown * k
        lastUse = time
    }

    /** ship_systems.csv (charge up, active, down, cooldown) for older snapshots without the timing. */
    private fun defaults(): FloatArray = when (kind) {
        SupportKind.FLARE, SupportKind.FLARE_JAMMER -> floatArrayOf(0f, 0f, 0f, 5f)
        SupportKind.CANISTER_FLAK -> floatArrayOf(0f, 0f, 0f, 3f)
        SupportKind.FAST_RELOAD -> floatArrayOf(1f, 0f, 0f, 0f)
        SupportKind.AMMO_RELOAD -> floatArrayOf(1f, 0f, 0f, 0f)
        SupportKind.MINE_STRIKE -> floatArrayOf(0.25f, 0f, 0.25f, 0f)
        SupportKind.INTERDICTOR -> floatArrayOf(0.5f, 0f, 0.5f, 20f)
        SupportKind.TARGETING_FEED -> floatArrayOf(0.5f, 20f, 0.5f, 10f)
        SupportKind.RESERVE_DEPLOYMENT -> floatArrayOf(0.1f, 0f, 3f, 60f)
        SupportKind.RECALL_DEVICE -> floatArrayOf(0.5f, 0f, 0.5f, 30f)
        SupportKind.DRONE_LAUNCHER -> floatArrayOf(0f, 0f, 0f, 0f)
    }
}
