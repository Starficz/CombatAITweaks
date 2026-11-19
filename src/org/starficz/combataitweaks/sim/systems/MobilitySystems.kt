package org.starficz.combataitweaks.sim.systems

// Pure: no game API. Vanilla's mobility ship systems in the sim (docs/v3-design.md §14 "Ship systems"): the effect
// scripts and system AIs of maneuvering jets, plasma jets, burn drive and microburn, for every ship. CAT ships too:
// their systems are vanilla's (BasicShipAI runs under V3ShipAI and the frame AI leaves systems alone). Sources (the
// starsector-knowledge skill): ManeuveringJetsStats, BurnDriveStats, MicroBurnStats; obf/combat/ai/system/classsuper
// (jets), A (burn drive), _c78 (microburn, the burn drive tree in burst mode). Systems outside these keep the older
// hint model (SystemInfo.burstPotential / activeSpeedIncrease in VanillaSim).

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*

enum class MobilityKind { JETS, PLASMA_JETS, BURN, MICROBURN }

/** The modelled kind of a system id; null: not modelled here. */
/**
 * The sim's model for a system: by vanilla's AI type (a mod's system with a vanilla AI type runs that AI), by the
 * vanilla system id for older snapshots.
 */
fun mobilityKind(info: SystemInfo): MobilityKind? = when (info.aiType) {
    "" -> mobilityKind(info.id)
    "MANEUVERING_JETS" -> if (info.id == "plasmajets" || (info.engineMods?.let { it[0] > 75f } == true)) MobilityKind.PLASMA_JETS
        else MobilityKind.JETS
    "BURN_DRIVE_TOGGLE" -> MobilityKind.BURN
    "BURN_DRIVE" -> MobilityKind.MICROBURN
    else -> null
}

fun mobilityKind(id: String): MobilityKind? = when (id) {
    "maneuveringjets" -> MobilityKind.JETS
    "plasmajets" -> MobilityKind.PLASMA_JETS
    "burndrive" -> MobilityKind.BURN
    "microburn" -> MobilityKind.MICROBURN
    else -> null
}

/** What a mobility system's AI reads at one evaluation (angles in degrees; NaN: none). Filled by the sim. */
class MobilityView {
    var speed = 0f
    /** The ship's engine limits without the system. */
    var maxSpeed = 0f
    var acceleration = 0f
    var deceleration = 0f
    var maxTurnRate = 0f
    var turnAcceleration = 0f
    var angularVelocity = 0f
    var collisionRadius = 0f
    var facing = 0f
    var vx = 0f
    var vy = 0f
    /** Where the ship's maneuver wants to face and how fast it wants to go (NaN: no wish). */
    var desiredFacing = Float.NaN
    var desiredVx = Float.NaN
    var desiredVy = Float.NaN
    var flux = 0f
    var hardFlux = 0f
    /** Engaging its target (not backing off), and the BACK_OFF flag. */
    var engaged = true
    var backOff = false
    /** Share of the last ~5 s spent backing off, and the hard flux level's slope over it (per second). */
    var backingOffAvg = 0f
    var hardSlope = 0f
    /** The nearest enemy ship (frigate or bigger) moving away faster than 20 su/s. */
    var enemyReceding = false
    /** Centre distance to its target (NaN: none), its facing's angle off the bearing to it, the closing speed. */
    var targetDist = Float.NaN
    var targetOff = 0f
    var closingSpeed = 0f
    var targetFlux = 0f
    var targetBigger = false
    var targetSmaller = false
    /** Behind the target's facing (more than 90° off it, seen from the target). */
    var behindTarget = false
    /** No allied ship of its size or bigger ahead within the dash (burn drive's safe-path test, simplified). */
    var pathSafe = true
}

/**
 * One ship's mobility system through a sim run: its state machine (in, active, out, cooldown, charges), what it does
 * to the engine, and vanilla's AI for when to use it. [phase] (0..1, per ship) spreads the AI's evaluation interval
 * over vanilla's 0.25-0.5 s.
 */
class MobilityRun(val info: SystemInfo, val kind: MobilityKind, private val phase: Float) {
    enum class State { IDLE, IN, ACTIVE, OUT, COOLDOWN }

    var state = State.entries.getOrElse(info.state) { State.IDLE }
        private set
    private var left = if (state == State.IDLE) 0f else max(0f, info.stateLeft)
    var charges = info.charges
        private set
    private var progress = info.regenProgress
    /** Seconds in the active phase of the current use (the burn drive's early stop waits 3 s). */
    var activeFor = 0f
        private set
    /** Microburn's post-boost seconds left (accel and turning stay up for 3 s after it). */
    private var post = 0f
    private var nextEval = 0.25f * phase

    val on get() = state == State.IN || state == State.ACTIVE
    val forward get() = on && (kind == MobilityKind.BURN || kind == MobilityKind.MICROBURN)
    val noTurn get() = on && kind == MobilityKind.BURN
    val noStrafe get() = on && (kind == MobilityKind.BURN || kind == MobilityKind.MICROBURN)
    val noShield get() = on && kind == MobilityKind.BURN

    /** Effect level: ramps 0 to 1 over the charge-up, 1 while active, 1 to 0 over the charge-down. */
    fun level(): Float = when (state) {
        State.IN -> if (info.inTime <= 0f) 1f else (1f - left / info.inTime).coerceIn(0f, 1f)
        State.ACTIVE -> 1f
        State.OUT -> if (info.outTime <= 0f) 0f else (left / info.outTime).coerceIn(0f, 1f)
        else -> 0f
    }

    fun ready(): Boolean = state == State.IDLE && charges > 0

    fun advance(dt: Float) {
        if (charges < info.maxCharges && info.regen > 0f) {
            progress += info.regen * dt
            while (progress >= 1f && charges < info.maxCharges) { charges++; progress -= 1f }
        }
        if (state == State.ACTIVE) activeFor += dt
        if (post > 0f) post -= dt
        if (state == State.IDLE) return
        left -= dt
        while (left <= 0f && state != State.IDLE) {
            when (state) {
                State.IN -> { state = State.ACTIVE; left += info.activeDur }
                State.ACTIVE -> enterOut()
                State.OUT -> if (info.cooldownDur > 0f) { state = State.COOLDOWN; left += info.cooldownDur } else { state = State.IDLE; left = 0f }
                State.COOLDOWN -> { state = State.IDLE; left = 0f }
                State.IDLE -> {}
            }
        }
    }

    private fun enterOut() {
        state = State.OUT
        left += info.outTime
        if (kind == MobilityKind.MICROBURN) post = 3f
    }

    /** Activates it (the caller has checked [ready] and paid [SystemInfo.fluxPerUse]). */
    fun use() {
        if (!ready()) return
        if (charges != Int.MAX_VALUE) charges--
        activeFor = 0f
        state = State.IN
        left = info.inTime
        if (left <= 0f) { state = State.ACTIVE; left = info.activeDur }
    }

    /** A toggle's early stop: on to charge-down. */
    fun stop() {
        if (!on) return
        left = 0f
        enterOut()
    }

    /** [limits] undone at the current state: an older snapshot's engine stats, captured with the system on. */
    fun unapply(captured: EngineLimits): EngineLimits {
        val lvl = level()
        val onNow = on
        if (info.engineMods != null && !(kind == MobilityKind.MICROBURN && !onNow)) {
            if (state == State.IDLE || state == State.COOLDOWN) return captured
            return learnedLimits(captured, lvl, true)
        }
        return when (kind) {
            MobilityKind.JETS, MobilityKind.PLASMA_JETS -> {
                if (state == State.IDLE || state == State.COOLDOWN) return captured
                val plasma = kind == MobilityKind.PLASMA_JETS
                val pct = (if (plasma) 3.75f else 2f) * lvl
                EngineLimits(
                    max(1f, captured.maxSpeed - if (onNow) (if (plasma) 125f else 50f) else 0f),
                    captured.acceleration / (1f + pct), captured.deceleration / (1f + pct), captured.strafeFactor,
                    max(1f, (captured.turnAcceleration - 30f * lvl) / (1f + 2f * lvl)),
                    if (onNow) max(1f, (captured.maxTurnRate - 15f) / 2f) else captured.maxTurnRate,
                )
            }
            MobilityKind.BURN -> {
                if (!onNow) return captured
                EngineLimits(max(1f, captured.maxSpeed - 200f * lvl), max(1f, captured.acceleration - 200f * lvl),
                    captured.deceleration, captured.strafeFactor, captured.turnAcceleration, captured.maxTurnRate)
            }
            MobilityKind.MICROBURN -> {
                if (onNow) EngineLimits(max(1f, captured.maxSpeed - 600f * lvl), max(1f, captured.acceleration - 1200f * lvl),
                    captured.deceleration, captured.strafeFactor, captured.turnAcceleration, captured.maxTurnRate)
                else if (post > 0f) {
                    val k = min(1f, post)
                    EngineLimits(captured.maxSpeed, captured.acceleration / (1f + 2f * k), captured.deceleration / (1f + 2f * k),
                        captured.strafeFactor, captured.turnAcceleration / (1f + 2f * k), captured.maxTurnRate / (1f + k))
                } else captured
            }
        }
    }

    /** A learned modifier on stat [s] (0 speed, 1 accel, 2 decel, 3 turn accel, 4 turn rate) at effect level [lvl]. */
    private fun mod(base: Float, s: Int, lvl: Float): Float {
        val m = info.engineMods ?: return base
        return (base * (1f + m[s * 3 + 1] / 100f * lvl) + m[s * 3] * lvl) * (1f + (m[s * 3 + 2] - 1f) * lvl)
    }
    private fun unmod(v: Float, s: Int, lvl: Float): Float {
        val m = info.engineMods ?: return v
        return max(1f, (v / max(0.01f, 1f + (m[s * 3 + 2] - 1f) * lvl) - m[s * 3] * lvl) / max(0.01f, 1f + m[s * 3 + 1] / 100f * lvl))
    }
    private fun learnedLimits(b: EngineLimits, lvl: Float, inv: Boolean): EngineLimits {
        fun f(v: Float, s: Int) = if (inv) unmod(v, s, lvl) else mod(v, s, lvl)
        return EngineLimits(f(b.maxSpeed, 0), f(b.acceleration, 1), f(b.deceleration, 2), b.strafeFactor, f(b.turnAcceleration, 3), f(b.maxTurnRate, 4))
    }

    /** The top speed while fully on (the burn AIs' dash speed): learned, else vanilla's numbers for the kind. */
    fun activeSpeed(baseSpeed: Float): Float = if (info.engineMods != null) mod(baseSpeed, 0, 1f)
        else baseSpeed + when (kind) { MobilityKind.BURN -> 200f; MobilityKind.MICROBURN -> 600f; MobilityKind.PLASMA_JETS -> 125f; else -> 50f }

    /** The engine limits with the system's effect (the stats scripts; modified = (base x (1 + pct) + flat)). */
    fun limits(base: EngineLimits): EngineLimits {
        val lvl = level()
        val onNow = on
        // learned from the game (any system of a modelled AI type): its own modifiers; the microburn's after-burst
        // maneuvering stays vanilla's
        if (info.engineMods != null && !(kind == MobilityKind.MICROBURN && !onNow)) {
            if (state == State.IDLE || state == State.COOLDOWN) return base
            return learnedLimits(base, lvl, false)
        }
        return when (kind) {
            MobilityKind.JETS, MobilityKind.PLASMA_JETS -> {
                if (state == State.IDLE || state == State.COOLDOWN) return base
                val plasma = kind == MobilityKind.PLASMA_JETS
                val pct = (if (plasma) 3.75f else 2f) * lvl
                EngineLimits(
                    base.maxSpeed + if (onNow) (if (plasma) 125f else 50f) else 0f,
                    base.acceleration * (1f + pct), base.deceleration * (1f + pct), base.strafeFactor,
                    base.turnAcceleration * (1f + 2f * lvl) + 30f * lvl,
                    if (onNow) base.maxTurnRate * 2f + 15f else base.maxTurnRate,
                )
            }
            MobilityKind.BURN -> {
                if (!onNow) return base
                EngineLimits(base.maxSpeed + 200f * lvl, base.acceleration + 200f * lvl, base.deceleration,
                    base.strafeFactor, base.turnAcceleration, base.maxTurnRate)
            }
            MobilityKind.MICROBURN -> {
                if (onNow) EngineLimits(base.maxSpeed + 600f * lvl, base.acceleration + 1200f * lvl, base.deceleration,
                    base.strafeFactor, base.turnAcceleration, base.maxTurnRate)
                else if (post > 0f) {
                    val k = min(1f, post)
                    EngineLimits(base.maxSpeed, base.acceleration * (1f + 2f * k), base.deceleration * (1f + 2f * k),
                        base.strafeFactor, base.turnAcceleration * (1f + 2f * k), base.maxTurnRate * (1f + k))
                } else base
            }
        }
    }

    /** Whether the AI evaluates at [time] (every 0.25-0.5 s, per ship). */
    fun due(time: Float): Boolean {
        if (time < nextEval) return false
        nextEval = time + 0.25f + 0.25f * phase
        return true
    }

    /** Vanilla's AI: use it now? (Only asked while [ready].) */
    fun wantsUse(v: MobilityView): Boolean = when (kind) {
        MobilityKind.JETS, MobilityKind.PLASMA_JETS -> jetsWant(v)
        MobilityKind.BURN, MobilityKind.MICROBURN -> burnWant(v)
    }

    /** Vanilla's early stop for the burn drive toggle (checked after 3 s active). */
    fun wantsStop(v: MobilityView): Boolean {
        if (kind != MobilityKind.BURN || state != State.ACTIVE || activeFor < 3f) return false
        if (v.targetDist.isNaN()) return true
        if (!v.pathSafe) return true
        val top = v.maxSpeed + 200f
        return !v.backOff && v.closingSpeed < 0.2f * top && v.speed >= 0.9f * top
    }

    /** Maneuvering jets (classsuper): run mode, a turn or speed change it can't make in 2 s, or a stuck back-off. */
    private fun jetsWant(v: MobilityView): Boolean {
        val gain = activeSpeed(0f).takeIf { info.engineMods != null } ?: if (kind == MobilityKind.PLASMA_JETS) 125f else 50f
        val run = gain > 50f || v.flux <= 0f
        if (run && !v.engaged && v.targetDist.isNaN() && v.speed > 0.5f * v.maxSpeed) return true
        val limit = min(2f, info.cooldownDur * 0.5f).takeIf { it > 0f } ?: 2f
        if (!v.desiredFacing.isNaN() && v.maxTurnRate > 0f) {
            val diff = shortest(v.facing, v.desiredFacing)
            var t = abs(diff) / v.maxTurnRate
            // vanilla (classsuper): whenever the closest turn direction isn't the spin's sign, a still ship included
            if (Math.signum(diff) != Math.signum(v.angularVelocity) && v.turnAcceleration > 0f) {
                t += (abs(v.angularVelocity) + v.maxTurnRate * 0.5f) / v.turnAcceleration
            }
            if (abs(diff) > 90f || t > limit) return true
        }
        if (!v.desiredVx.isNaN() && (v.targetDist.isNaN() || v.targetDist > 500f)) {
            val dvx = v.desiredVx - v.vx; val dvy = v.desiredVy - v.vy
            val dv = sqrt(dvx * dvx + dvy * dvy)
            val acc = 0.5f * (v.acceleration + v.deceleration)
            val ds = sqrt(v.desiredVx * v.desiredVx + v.desiredVy * v.desiredVy)
            if (ds > 10f && v.speed > 10f && (v.desiredVx * v.vx + v.desiredVy * v.vy) < 0f) return true
            if (acc > 0f && dv / acc > limit) return true
        }
        return v.backingOffAvg > 0.8f && v.hardSlope > -0.02f && v.hardFlux > 0.03f && !v.enemyReceding
    }

    /**
     * Burn drive and microburn (A, _c78): with a steady heading and a safe path, a dash at a target beyond the dash's
     * reach it faces, or a lunge (0.25-0.7 of the reach) at a bigger target, or at one it has the flux edge on that is
     * smaller or that it is behind; not while backing off toward the target or above 0.75 flux.
     */
    private fun burnWant(v: MobilityView): Boolean {
        if (abs(v.angularVelocity) >= max(5f, v.turnAcceleration * 0.5f)) return false
        if (!v.pathSafe) return false
        val speed = v.maxSpeed + if (kind == MobilityKind.MICROBURN) 600f else 200f
        val reach = if (kind == MobilityKind.MICROBURN) (info.burstPotential.takeIf { it > 0f } ?: 400f)
            else info.inTime * speed * 0.5f + info.activeDur * speed + v.collisionRadius
        if (v.targetDist.isNaN()) return !v.engaged && v.speed >= 0.95f * v.maxSpeed
        if (v.backOff && abs(v.targetOff) < 100f) return false
        if (v.flux > 0.75f) return false
        if (v.targetDist > reach && abs(v.targetOff) < 30f) return true
        if (v.targetDist > 0.25f * reach && v.targetDist < 0.7f * reach && abs(v.targetOff) < 10f) {
            if (v.targetBigger) return true
            if (v.flux < 0.65f && (v.targetFlux - v.flux >= 0.2f || v.flux <= 0f) && (v.targetSmaller || v.behindTarget)) return true
        }
        return false
    }

    private fun shortest(from: Float, to: Float): Float {
        var d = (to - from) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    companion object {
        /** Bearing in degrees from (x, y) to (tx, ty). */
        fun bearing(x: Float, y: Float, tx: Float, ty: Float): Float =
            Math.toDegrees(atan2((ty - y).toDouble(), (tx - x).toDouble())).toFloat()
    }
}
