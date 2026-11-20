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

/** A system run by vanilla's entropy amplifier AI (AI type ENTROPY_AMPLIFIER: entropyamplifier, a mod's). */
fun isEntropy(info: SystemInfo) = if (info.aiType.isNotEmpty()) info.aiType == "ENTROPY_AMPLIFIER" else info.id == "entropyamplifier"

/**
 * One ship's entropy amplifier (EntropyAmplifierStats): its target (locked at the use) takes x(1 + 0.3 x effect level)
 * shield, armor and hull damage over IN 0.5 + ACTIVE 10 + OUT 1 s (the ramps as steps at their midpoints); reach 1,500
 * x the system range bonus; cooldown 10 s.
 */
class Entropy(val info: SystemInfo, phase: Float) {
    private val timed = info.inTime + info.activeDur + info.outTime > 0f
    val inTime = if (timed) info.inTime else 0.5f
    val activeDur = if (timed) info.activeDur else 10f
    val outTime = if (timed) info.outTime else 1f
    val cooldown = if (timed) info.cooldownDur else 10f
    val range = if (info.range > 0f) info.range else 1500f
    var readyAt = if (info.state in 1..4) info.readyIn.coerceAtMost(1e9f) else 0f
    var nextEval = 0.25f * phase
    /** The amplified target's agent index (-1: none), the sim-time window of its x1.3. */
    var target = -1
    var from = -1f
    var until = -1f

    companion object {
        /** EntropyAmplifierStats.DAM_MULT. */
        const val DAM_MULT = 1.3f
    }
}

/** A system run by vanilla's temporal shell AI (AI type TEMPORAL_SHELL: temporalshell, a mod's). */
fun isTemporalShell(info: SystemInfo) = if (info.aiType.isNotEmpty()) info.aiType == "TEMPORAL_SHELL" else info.id == "temporalshell"

/**
 * One ship's temporal shell (TemporalShellStats): the ship's time mult x (1 + 2 x level^2) (x3 at full), its own clock
 * running with it (ship systems advance on the ship's time). Over IN and OUT, the squared ramp with the faster clock
 * gives, in engine time, IN lasting 0.676 x its ship-time length (0.513 at x1, then 0.162 at x3: the same extra time),
 * ACTIVE a third of its, OUT 0.162 at x3 then 0.513 at x1 ([use]). Times are sim seconds.
 */
class TemporalShell(val info: SystemInfo, phase: Float) {
    private val timed = info.inTime + info.activeDur + info.outTime > 0f
    val inTime = if (timed) info.inTime else 4f
    val activeDur = if (timed) info.activeDur else 10f
    val outTime = if (timed) info.outTime else 2f
    val cooldown = if (timed) info.cooldownDur else 10f
    /** The shell's factor in the captured time mult (on at the snapshot), divided out of it. */
    val capturedFactor = when (info.state) {
        1 -> 1f + (MAX_TIME_MULT - 1f) * sq(1f - info.stateLeft / maxOf(0.01f, inTime))
        2 -> MAX_TIME_MULT
        3 -> 1f + (MAX_TIME_MULT - 1f) * sq(info.stateLeft / maxOf(0.01f, outTime))
        else -> 1f
    }
    /** Its full-effect window, the use's end and when it is ready again. */
    var from = if (info.state == 1) 0.513f * info.stateLeft else 0f
    var until = when (info.state) { 1 -> 0.676f * info.stateLeft + activeDur / 3f + 0.162f * outTime; 2 -> info.stateLeft / 3f + 0.162f * outTime; else -> 0f }
    var end = when (info.state) { 1, 2 -> until + 0.513f * outTime; 3 -> info.stateLeft * 0.676f; else -> 0f }
    var readyAt = if (info.state in 1..4) info.readyIn.coerceAtMost(1e9f) else 0f
    var nextEval = 0.25f * phase

    /** Uses it at [time] on a ship whose time mult without it is [tm]. */
    fun use(time: Float, tm: Float) {
        val k = 1f / maxOf(0.01f, tm)
        from = time + 0.513f * inTime * k
        until = from + (0.162f * inTime + activeDur / 3f + 0.162f * outTime) * k
        end = time + (0.676f * (inTime + outTime) + activeDur / 3f) * k
        readyAt = end + cooldown * k
    }

    companion object {
        /** TemporalShellStats.MAX_TIME_MULT. */
        const val MAX_TIME_MULT = 3f
        private fun sq(x: Float) = x.coerceIn(0f, 1f) * x.coerceIn(0f, 1f)
    }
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
 * One ship's displacer or phase teleporter (systems/I.java, RC7): a use sets the destination (the displacer: its range
 * along the movement direction; the teleporter: the AI's point) and moves the ship there at the end of the charge-up
 * (systemActivated); the shield is toggled off at the use; the ship is phased (hits pass, no fire) through the
 * charge-up and charge-down unless the spec makes one vulnerable (phaseteleporter: vulnerable charge-up); busy until
 * the charge-down ends, then the cooldown. Displacer: 3 charges, 0.1 regained per engine second, IN / OUT 0.25 s,
 * range 300; teleporter (phaseteleporter.system): no charges, IN / OUT 0.5 s, cooldown 15 s, range 1,500, the
 * velocity halved at the jump. The AI's evaluation interval is 0.25-0.5 s.
 */
class Displacer(info: SystemInfo, phase: Float) {
    val teleporter = isTeleporter(info)
    /** Charges at most (0: none, a cooldown system). */
    val maxCharges = if (info.maxCharges in 1..99) info.maxCharges else if (teleporter) 0 else 3
    private val regen = if (info.regen > 0f) info.regen else 0.1f
    var charges = (if (info.charges in 0..99) info.charges.toFloat() else maxCharges.toFloat()) +
        info.regenProgress.coerceIn(0f, 0.999f)
    private val timed = info.inTime + info.activeDur + info.outTime > 0f
    val inTime = if (timed) info.inTime else if (teleporter) 0.5f else 0.25f
    val outTime = if (timed) info.outTime else if (teleporter) 0.5f else 0.25f
    val cooldown = if (timed) info.cooldownDur else if (teleporter) 15f else 0f
    val range = if (info.range > 0f) info.range else if (teleporter) 1500f else 300f
    val fluxPerUse = info.fluxPerUse
    /** Sim time of the pending jump (-1: none), its destination. */
    var jumpAt = -1f
    var destX = 0f
    var destY = 0f
    /** Sim time it can be used again (the current use's charge-down and cooldown, or the captured wait). */
    var readyAt = if (info.state in 1..4) info.readyIn.coerceAtMost(1e9f) else 0f
    /** Sim time window it is phased in (the jump's charge-up and / or charge-down). */
    var phasedFrom = -1f
    var phasedUntil = -1f
    var nextEval = 0.25f * phase
    /** The hull at the last evaluation, and the shield-off end of the last use. */
    var lastHull = -1f
    var shieldOffUntil = -1f
    /** The teleporter AI's time of its last offensive jump (its 3 s gap; vanilla starts the clock at 5 s). */
    var lastAttack = -5f

    fun ready(time: Float) = jumpAt < 0f && time >= readyAt && (maxCharges == 0 || charges >= 1f)
    val full get() = maxCharges > 0 && charges >= maxCharges.toFloat()

    fun regen(dt: Float) { if (charges < maxCharges) charges = minOf(maxCharges.toFloat(), charges + regen * dt) }

    /** Uses it at [time] toward (x, y), on a ship whose time mult is [tm]. */
    fun use(time: Float, tm: Float, x: Float, y: Float) {
        if (maxCharges > 0) charges -= 1f
        val k = 1f / maxOf(0.01f, tm)
        jumpAt = time + inTime * k
        destX = x; destY = y
        readyAt = jumpAt + (outTime + cooldown) * k
        phasedFrom = if (teleporter) jumpAt else time
        phasedUntil = jumpAt + outTime * k
        shieldOffUntil = phasedUntil
    }
}
