package org.starficz.combataitweaks.sim.systems

import org.starficz.combataitweaks.sim.model.*

// Pure. Vanilla's phase displacer (systems.md §10: displacer, displacer_degraded, displacer_threat), for the vanilla sim.

/** A system run by vanilla's acausal disruptor AI (AI type ACAUSAL_DISRUPTOR: the quantum disruptor, a mod's). */
fun isDisruptor(info: SystemInfo) = if (info.aiType.isNotEmpty()) info.aiType == "ACAUSAL_DISRUPTOR" else info.id == "acausaldisruptor"

/**
 * One ship's quantum disruptor (AcausalDisruptorStats): at full effect (after the charge-up) its target, if not
 * overloaded or venting, overloads for 1 s of base duration; reach 500 x the system range bonus.
 */
class Disruptor(val info: SystemInfo) {
    val range = if (info.range > 0f) info.range else 500f
    val inTime = if (info.inTime > 0f) info.inTime else 1f
    /** Engine time until usable again (charge-up + active + charge-down + cooldown after a use). */
    val cycle = (info.inTime + info.activeDur + info.outTime + info.cooldownDur).takeIf { it > 0f } ?: 10f
    var readyAt = if (info.readyIn < Float.MAX_VALUE) info.readyIn else 1e9f
    var nextEval = 0f
    /** The use running: when it hits (-1: none) and whom. */
    var hitAt = -1f
    var target = -1
}

/** A system run by vanilla's DamperFieldAI (AI type DAMPER_FIELD: damper, damper_omega, a mod's). */
fun isDamper(info: SystemInfo) = if (info.aiType.isNotEmpty()) info.aiType == "DAMPER_FIELD" else info.id == "damper" || info.id == "damper_omega"

/**
 * One ship's damper field (systems.md §3): charges (2, 0.05/s), each use full strength for IN + ACTIVE + OUT (3.5 s):
 * hull, armor and EMP damage taken x0.33 (fighters to destroyers) or x0.5 (cruisers, capitals); no shield, no vent,
 * no firing (damper_omega fires).
 */
class Damper(val info: SystemInfo) {
    val maxCharges = if (info.maxCharges in 1..99) info.maxCharges else 2
    private val regen = if (info.regen > 0f) info.regen else 0.05f
    var charges = (if (info.charges in 0..99) info.charges.toFloat() else maxCharges.toFloat()) + info.regenProgress.coerceIn(0f, 0.999f)
    val duration = (info.inTime + info.activeDur + info.outTime).takeIf { it > 0f } ?: 3.5f
    /** Its charge-down: the effect stays, its restrictions (no shield, vent, firing) lift (systems/return.java:409-411, RC7). */
    val outTime = if (info.inTime + info.activeDur + info.outTime > 0f) info.outTime else 0.25f
    val omega = info.id.endsWith("_omega")
    var nextEval = 0f
    /** Engine-time end of the use running now (-1: none); the captured state counts as one. */
    var onUntil = if (info.state in 1..3) maxOf(0f, info.stateLeft) + (if (info.state == 1) info.activeDur + info.outTime else if (info.state == 2) info.outTime else 0f) else -1f
    /** Sim time its restrictions lift (the charge-down starts; -1: none pending). */
    var outAt = -1f

    fun regen(dt: Float) { if (charges < maxCharges) charges = minOf(maxCharges.toFloat(), charges + regen * dt) }
}

/** The system ids that hop like the displacer (PhaseDisplacerAI), for older snapshots without the AI type. */
fun isDisplacer(id: String) = id == "displacer" || id == "displacer_degraded" || id == "displacer_threat"

/** A system run by a vanilla phase teleporter AI (AI type PHASE_TELEPORTER_2: phaseteleporter, a mod's); by id for older snapshots. */
fun isTeleporter(info: SystemInfo) = if (info.aiType.isNotEmpty()) info.aiType == "PHASE_TELEPORTER_2" || info.aiType == "PHASE_TELEPORTER"
    else info.id == "phaseteleporter"

/** A system run by vanilla's PhaseDisplacerAI (AI type PHASE_DISPLACER: a mod's too); by id for older snapshots. */
fun isDisplacer(info: SystemInfo) = if (info.aiType.isNotEmpty()) info.aiType == "PHASE_DISPLACER" else isDisplacer(info.id)

/**
 * One ship's displacer: charges (3 at most, 0.1 regained per engine second), a use that sets the destination 300 along
 * the movement direction and moves the ship there 0.25 s later (IN), the shield forced off for the jump, and the AI's
 * evaluation interval (0.25-0.5 s).
 */
class Displacer(info: SystemInfo, phase: Float) {
    val maxCharges = if (info.maxCharges in 1..99) info.maxCharges else 3
    private val regen = if (info.regen > 0f) info.regen else 0.1f
    var charges = (if (info.charges in 0..99) info.charges.toFloat() else maxCharges.toFloat()) +
        info.regenProgress.coerceIn(0f, 0.999f)
    val inTime = if (info.inTime > 0f) info.inTime else 0.25f
    val range = if (info.range > 0f) info.range else 300f
    /** Engine time of the pending jump (-1: none), its destination. */
    var jumpAt = -1f
    var destX = 0f
    var destY = 0f
    var nextEval = 0.25f * phase
    /** The hull at the last evaluation, and the shield-off end of the last use. */
    var lastHull = -1f
    var shieldOffUntil = -1f

    val ready get() = jumpAt < 0f && charges >= 1f
    val full get() = charges >= maxCharges.toFloat()

    fun regen(dt: Float) { if (charges < maxCharges) charges = minOf(maxCharges.toFloat(), charges + regen * dt) }

    fun use(time: Float, x: Float, y: Float, dirX: Float, dirY: Float) {
        charges -= 1f
        jumpAt = time + inTime
        destX = x + dirX * range; destY = y + dirY * range
        shieldOffUntil = time + 2f * inTime
    }
}
