package org.starficz.combataitweaks.sim.systems

import org.starficz.combataitweaks.sim.model.*

// Pure. Vanilla's phase displacer (systems.md §10: displacer, displacer_degraded, displacer_threat), for the vanilla sim.

/** A system run by vanilla's acausal disruptor AI (AI type ACAUSAL_DISRUPTOR: the quantum disruptor, a mod's). */
fun isDisruptor(info: SystemInfo) = if (info.aiType.isNotEmpty()) info.aiType == "ACAUSAL_DISRUPTOR" else info.id == "acausaldisruptor"

/**
 * One ship's quantum disruptor (AcausalDisruptorStats): at full effect (after the charge-up) its target, if not
 * overloaded or venting, overloads for [overload] s of base duration (DISRUPTION_DUR); reach getMaxRange (500 x the
 * system range bonus). Older snapshots: 1 s, 500.
 */
class Disruptor(val info: SystemInfo) {
    val range = if (info.range > 0f) info.range else 500f
    val overload = if (info.overload >= 0f) info.overload else 1f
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
 * One ship's entropy amplifier (EntropyAmplifierStats): its target (locked at the use) takes x(1 + ([mult] - 1) x effect
 * level) shield, armor and hull damage (DAM_MULT 1.3) over IN 0.5 + ACTIVE 10 + OUT 1 s (the ramps as steps at their
 * midpoints); reach getMaxRange (1,500 x the system range bonus); cooldown 10 s. The captured values first.
 */
class Entropy(val info: SystemInfo, phase: Float) {
    private val timed = info.inTime + info.activeDur + info.outTime > 0f
    val inTime = if (timed) info.inTime else 0.5f
    val activeDur = if (timed) info.activeDur else 10f
    val outTime = if (timed) info.outTime else 1f
    val cooldown = if (timed) info.cooldownDur else 10f
    val range = if (info.range > 0f) info.range else 1500f
    /** The target's damage taken at full effect (captured: the script's DAM_MULT; older snapshots: vanilla's). */
    val mult = if (info.targetMult > 0f) info.targetMult else DAM_MULT
    var readyAt = if (info.state in 1..4) info.readyIn.coerceAtMost(1e9f) else 0f
    var nextEval = 0.25f * phase
    /** The amplified target's agent index (-1: none), the sim-time window of its [mult]. */
    var target = -1
    var from = -1f
    var until = -1f

    companion object {
        /** EntropyAmplifierStats.DAM_MULT: the fallback for older snapshots. */
        const val DAM_MULT = 1.3f
    }
}

/** A system run by vanilla's temporal shell AI (AI type TEMPORAL_SHELL: temporalshell, a mod's). */
fun isTemporalShell(info: SystemInfo) = if (info.aiType.isNotEmpty()) info.aiType == "TEMPORAL_SHELL" else info.id == "temporalshell"

/**
 * One ship's temporal shell (TemporalShellStats): the ship's time mult x (1 + (M - 1) x level^2) (M = [maxTm]: the
 * ship's TEMPORAL_SHELL_MODIFIER on MAX_TIME_MULT 3, or what was learned), its own clock running with it (ship systems
 * advance on the ship's time). Over IN and OUT, the squared ramp with the faster clock gives, in engine time, IN lasting
 * E = atan(sqrt(M - 1)) / sqrt(M - 1) x its ship-time length (x3: 0.676; as steps, E - B at x1 then B = (1 - E) / (M - 1)
 * at xM: 0.513 and 0.162, the same extra time), ACTIVE 1 / M of its, OUT B at xM then E - B at x1 ([use]). Times are
 * sim seconds. Older snapshots: x3 and the rounded 0.676 / 0.513 / 0.162.
 */
class TemporalShell(val info: SystemInfo, phase: Float) {
    private val timed = info.inTime + info.activeDur + info.outTime > 0f
    val inTime = if (timed) info.inTime else 4f
    val activeDur = if (timed) info.activeDur else 10f
    val outTime = if (timed) info.outTime else 2f
    val cooldown = if (timed) info.cooldownDur else 10f
    /** The time mult at full effect. */
    val maxTm = if (info.timeMult > 0f) info.timeMult else MAX_TIME_MULT
    // the ramp's engine-time shares (see the class doc): E, its x1 part, its xM part
    private val rampAll: Float
    private val rampSlow: Float
    private val rampFast: Float
    init {
        if (info.timeMult > 0f) { val r = ramp(maxTm); rampAll = r[0]; rampSlow = r[1]; rampFast = r[2] }
        else { rampAll = 0.676f; rampSlow = 0.513f; rampFast = 0.162f }
    }
    /** The shell's factor in the captured time mult (on at the snapshot), divided out of it. */
    val capturedFactor = when (info.state) {
        1 -> 1f + (maxTm - 1f) * sq(1f - info.stateLeft / maxOf(0.01f, inTime))
        2 -> maxTm
        3 -> 1f + (maxTm - 1f) * sq(info.stateLeft / maxOf(0.01f, outTime))
        else -> 1f
    }
    /** Its full-effect window, the use's end and when it is ready again. */
    var from = if (info.state == 1) rampSlow * info.stateLeft else 0f
    var until = when (info.state) { 1 -> rampAll * info.stateLeft + activeDur / maxTm + rampFast * outTime; 2 -> info.stateLeft / maxTm + rampFast * outTime; else -> 0f }
    var end = when (info.state) { 1, 2 -> until + rampSlow * outTime; 3 -> info.stateLeft * rampAll; else -> 0f }
    var readyAt = if (info.state in 1..4) info.readyIn.coerceAtMost(1e9f) else 0f
    var nextEval = 0.25f * phase

    /** Uses it at [time] on a ship whose time mult without it is [tm]. */
    fun use(time: Float, tm: Float) {
        val k = 1f / maxOf(0.01f, tm)
        from = time + rampSlow * inTime * k
        until = from + (rampFast * inTime + activeDur / maxTm + rampFast * outTime) * k
        end = time + (rampAll * (inTime + outTime) + activeDur / maxTm) * k
        readyAt = end + cooldown * k
    }

    companion object {
        /** TemporalShellStats.MAX_TIME_MULT: the fallback for older snapshots. */
        const val MAX_TIME_MULT = 3f
        private fun sq(x: Float) = x.coerceIn(0f, 1f) * x.coerceIn(0f, 1f)

        /**
         * A squared ramp to time mult [m]'s engine-time shares of its ship-time length: [all of it, its x1 step, its xm
         * step] (the integral of 1 / (1 + (m - 1) u^2) over 0..1, split as the same extra time at x1 then xm).
         */
        fun ramp(m: Float): FloatArray {
            if (kotlin.math.abs(m - 1f) < 1e-3f || m <= 0f) return floatArrayOf(1f, 1f, 0f)
            val e = if (m > 1f) { val r = kotlin.math.sqrt(m - 1.0); kotlin.math.atan(r) / r }
                else { val r = kotlin.math.sqrt(1.0 - m); 0.5 * kotlin.math.ln((1.0 + r) / (1.0 - r)) / r }
            val fast = ((1.0 - e) / (m - 1.0)).coerceIn(0.0, e)
            return floatArrayOf(e.toFloat(), (e - fast).toFloat(), fast.toFloat())
        }
    }
}

/** A system run by vanilla's DamperFieldAI (AI type DAMPER_FIELD: damper, damper_omega, a mod's). */
fun isDamper(info: SystemInfo) = if (info.aiType.isNotEmpty()) info.aiType == "DAMPER_FIELD" else info.id == "damper" || info.id == "damper_omega"

/**
 * One ship's damper field (systems.md §3): charges (2, 0.05/s), each use full strength for IN + ACTIVE + OUT (3.5 s):
 * hull, armor and EMP damage taken x [hullMult] / [armorMult] (captured: learned at full effect, its profile, the
 * script's statics; older snapshots: DamperFieldStats' x0.33 fighters to destroyers, x0.5 cruisers and capitals,
 * DamperFieldOmegaStats' x0.5 for every size); the spec's restrictions (damper: no shield, vent or firing;
 * damper_omega fires).
 */
/** [slot]: the ship's phase-slot system ([SimShip.slotSystem]), not its ship system: its uses aren't the system's. */
class Damper(val info: SystemInfo, val slot: Boolean = false) {
    val maxCharges = if (info.maxCharges in 1..99) info.maxCharges else 2
    private val regen = if (info.regen > 0f) info.regen else 0.05f
    var charges = (if (info.charges in 0..99) info.charges.toFloat() else maxCharges.toFloat()) + info.regenProgress.coerceIn(0f, 0.999f)
    val duration = (info.inTime + info.activeDur + info.outTime).takeIf { it > 0f } ?: 3.5f
    /** Its charge-down: the effect stays, its restrictions (no shield, vent, firing) lift (systems/return.java:409-411, RC7). */
    val outTime = if (info.inTime + info.activeDur + info.outTime > 0f) info.outTime else 0.25f
    /** The damper AI's own test for its disabled-weapons rule (P.java:200-226): the id ends with _omega. */
    val omega = info.id.endsWith("_omega")
    /** The spec's restrictions for IN + ACTIVE (older snapshots: vanilla's damper / damper_omega). */
    val noShield = info.flag(SysFlags.NO_SHIELD, true)
    val noVent = info.flag(SysFlags.NO_VENT, true)
    val noFiring = info.flag(SysFlags.NO_FIRING, !omega)
    var nextEval = 0f
    /** Engine-time end of the use running now (-1: none); the captured state counts as one. */
    var onUntil = if (info.state in 1..3) maxOf(0f, info.stateLeft) + (if (info.state == 1) info.activeDur + info.outTime else if (info.state == 2) info.outTime else 0f) else -1f
    /** Sim time its restrictions lift (the charge-down starts; -1: none pending). */
    var outAt = -1f

    fun regen(dt: Float) { if (charges < maxCharges) charges = minOf(maxCharges.toFloat(), charges + regen * dt) }

    /** Hull / armor damage taken at full effect on a ship of size order [ord] (the sim's Agent.ord: 4 and up cruisers). */
    fun hullMult(ord: Int) = if (info.hullTaken >= 0f) info.hullTaken else fallback(ord)
    fun armorMult(ord: Int) = if (info.armorTaken >= 0f) info.armorTaken else fallback(ord)
    /** Older snapshots: DamperFieldStats by size (x0.5 from [ord] 4), DamperFieldOmegaStats x0.5 for every size. */
    private fun fallback(ord: Int) = if (omega || ord >= 4) 0.5f else 0.33f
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
    /** ShipSystemSpecAPI.getRandomRange (0 for vanilla's): the teleporter AI's rings and destination checks. */
    val randomRange = if (info.randomRange >= 0f) info.randomRange else 0f
    /** The spec's vulnerable charge-up / charge-down: not phased then (older snapshots: the teleporter's charge-up). */
    private val vulnIn = info.flag(SysFlags.VULN_IN, teleporter)
    private val vulnOut = info.flag(SysFlags.VULN_OUT, false)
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
        phasedFrom = if (vulnIn) jumpAt else time
        phasedUntil = if (vulnOut) jumpAt else jumpAt + outTime * k
        shieldOffUntil = jumpAt + outTime * k
    }
}
