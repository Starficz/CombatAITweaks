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
    "MANEUVERING_JETS" -> if (info.id == "plasmajets" || info.scriptName == "PlasmaJetsStats" ||
        (info.engineMods?.let { it[0] > 75f } == true)) MobilityKind.PLASMA_JETS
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

private val VANILLA_MOB_SCRIPTS = setOf(
    "BurnDriveStats", "MicroBurnStats", "ManeuveringJetsStats", "PlasmaJetsStats",
)

/** Top speed while [info] is fully active given [kind] and unboosted [baseSpeed], without constructing a [MobilityRun]. */
fun mobilityActiveSpeed(info: SystemInfo, kind: MobilityKind, baseSpeed: Float): Float {
    info.engineMods?.let { m -> return (baseSpeed * (1f + m[1] / 100f) + m[0]) * m[2] }
    if (info.scriptName !in VANILLA_MOB_SCRIPTS && info.activeSpeedIncrease > 0f) {
        return baseSpeed + info.activeSpeedIncrease
    }
    val scriptKind = when (info.scriptName) {
        "BurnDriveStats" -> MobilityKind.BURN
        "MicroBurnStats" -> MobilityKind.MICROBURN
        "ManeuveringJetsStats" -> MobilityKind.JETS
        "PlasmaJetsStats" -> MobilityKind.PLASMA_JETS
        else -> kind
    }
    return baseSpeed + when (scriptKind) {
        MobilityKind.BURN -> 200f
        MobilityKind.MICROBURN -> 600f
        MobilityKind.PLASMA_JETS -> 125f
        else -> 50f
    }
}

/** Burn/dash top speed used by burn corridor checks (applied to hull spec speed when known, else [baseSpeed]). */
fun mobilityDashSpeed(info: SystemInfo, kind: MobilityKind, baseSpeed: Float): Float =
    mobilityActiveSpeed(info, kind, if (info.hullSpeed > 0f) info.hullSpeed else baseSpeed)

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
    /** The ship statistics' 5 s windows: BACKING_OFF's mean, the hard flux level's slope (per second). */
    var backingOffAvg = 0f
    var hardSlope = 0f
    /** The threat evaluator's level over 0 ([threatLevel]: some enemy weapon in reach aiming at it). */
    var threatened = false
    /** The system's flux per use as a share of the max flux. */
    var useLevel = 0f
    /** The nearest enemy ship's edge distance (frigate or bigger, within 3,000) rising faster than 20 su/s over the statistics' 5 s. */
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
class MobilityRun(val info: SystemInfo, val kind: MobilityKind, private val phase: Float, firstEval: Float = 0.25f * phase,
                  forcedPhase: Float = 0f) {
    enum class State { IDLE, IN, ACTIVE, OUT, COOLDOWN }
    /** Debug (decision diff): the rule that fired the last use. */
    @JvmField var why = ""

    var state = State.entries.getOrElse(info.state) { State.IDLE }
        private set
    private var left = if (state == State.IDLE) 0f else max(0f, info.stateLeft)
    var charges = info.charges
        private set
    private var progress = info.regenProgress
    /**
     * Seconds since the current use began, its charge-up included (the burn drive's early stop waits 3 s of it: vanilla
     * counts while isActive(), A.java:636-638, RC7).
     */
    var activeFor = if (state == State.IN || state == State.ACTIVE) 3f else 0f
        private set
    /**
     * Microburn's residual plasma (MicroBurnStats.PBBoostPostSystemUse): accel, decel and turn accel +200 %, turn rate
     * +100 %, at full strength from its charge-down's start until 3 s after its end (the listener's duration is reset to
     * 3 s every charge-down frame). Seconds left.
     */
    private var post = 0f
    /** Its AI's next evaluation; the first: [firstEval] ([trackerFirstEval] of its 0.25-0.5 s tracker). */
    private var nextEval = firstEval
    /** The effect level the charge-down started from (the scripts leave accel / turn accel at their last values in OUT). */
    private var outLevel = 1f
    /**
     * A burn drive that may turn (the spec's isTurningAllowed: combat_burn); its stop rules differ (A.java:648-665).
     * Older snapshots without the restrictions: by id (combat_burn).
     */
    val turnAllowed = !info.flag(SysFlags.NO_TURN, kind == MobilityKind.BURN && info.id != "combat_burn")
    /** The burn drive's target off-angle at its use (A.java:392), for the early stop's 45-deg rule. */
    var offAtUse = 0f
    /**
     * The burn drive's path was not clear (surrounded) at its use (A.java:341-342 `ÒO0000`): then the early stop's
     * surround test doesn't apply (:689-692).
     */
    var blockedAtUse = false

    /**
     * A burn in progress at the capture resumes from the burn AI's captured state ([BurnAiState]): its active clock
     * ([activeFor]: the 3 s wait, the 10 s no-target end), the off-angle and blocked flag at its use. Null (older
     * snapshots): 3 s on, off-angle 0, clear.
     */
    fun resume(s: BurnAiState?) {
        if (s == null || kind != MobilityKind.BURN || !on) return
        activeFor = s.sinceOn
        offAtUse = s.angleAtOn
        blockedAtUse = s.blockedAtOn
    }

    val on get() = state == State.IN || state == State.ACTIVE
    /**
     * On at the capture: the snapshot's defence then carries it as a captured system (a toggle's with no end, onLeft
     * MAX); [VanillaSim.tickMobility] ends that one once this run leaves IN / ACTIVE ([capturedEnded]).
     */
    val capturedOn = on
    var capturedEnded = false
    // the spec's restrictions while charging up or active (systems/return.java:405-450, RC7); older snapshots by kind
    private val burnLike = kind == MobilityKind.BURN || kind == MobilityKind.MICROBURN
    private val alwaysAccel = info.flag(SysFlags.ALWAYS_ACCEL, burnLike)
    private val accelLocked = info.flag(SysFlags.NO_ACCEL, burnLike)
    private val strafeLocked = info.flag(SysFlags.NO_STRAFE, burnLike)
    private val shieldLocked = info.flag(SysFlags.NO_SHIELD, kind == MobilityKind.BURN)
    /** isAlwaysAccelerate: full ahead. */
    val forward get() = on && alwaysAccel
    /** !isAccelerateAllowed: accelerate, backwards and decelerate blocked ([forward] still pushes ahead). */
    val noAccel get() = on && accelLocked
    val noTurn get() = on && !turnAllowed
    val noStrafe get() = on && strafeLocked
    val noShield get() = on && shieldLocked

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
        if (state == State.IN || state == State.ACTIVE) activeFor += dt
        if (state == State.OUT && hasPost) post = POST_BOOST else if (post > 0f) post -= dt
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
        outLevel = if (state == State.IN) level() else 1f
        state = State.OUT
        left += info.outTime
        if (hasPost) post = POST_BOOST
    }

    /**
     * MicroBurnStats' residual plasma: by the stats script (microburn_omega, nova_burst, orion_device run others and
     * have none); older snapshots without it: by id.
     */
    private val hasPost = kind == MobilityKind.MICROBURN &&
        (if (info.script.isNotEmpty()) info.scriptName == "MicroBurnStats" else info.id == "microburn" || info.id.isEmpty())

    /**
     * The vanilla script whose numbers the effect falls back to when nothing was learned: by statsScriptClassName
     * (BurnDriveStats, MicroBurnStats, ManeuveringJetsStats, PlasmaJetsStats), else by the AI type's kind.
     */
    private val scriptKind = when (info.scriptName) {
        "BurnDriveStats" -> MobilityKind.BURN
        "MicroBurnStats" -> MobilityKind.MICROBURN
        "ManeuveringJetsStats" -> MobilityKind.JETS
        "PlasmaJetsStats" -> MobilityKind.PLASMA_JETS
        else -> kind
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

    /**
     * The system's modifiers on the five engine stats now ([flat, percent / 100, mult] x max speed, accel, decel, turn
     * accel, turn rate; modified = (base x (1 + percent) + flat) x mult), from its stats script: ManeuveringJetsStats,
     * PlasmaJetsStats, BurnDriveStats, MicroBurnStats (data/shipsystems/scripts, api/impl/combat). In IN / ACTIVE the
     * scripts set every stat (the jets' top speed and turn rate unscaled, the rest x the effect level); in OUT they
     * unmodify only the top speed (and the jets' turn rate), so accel / decel / turn accel keep their last values
     * ([outLevel]) to the end of OUT. Microburn's residual plasma on top. Learned modifiers ([SystemInfo.engineMods],
     * seen at level 1) follow the same pattern. False: no effect.
     */
    private fun effect(m: FloatArray): Boolean {
        m.fill(0f)
        for (s in 0 until 5) m[s * 3 + 2] = 1f
        val inOrActive = on
        val out = state == State.OUT
        var any = false
        if (inOrActive || out) {
            any = true
            val lvl = if (out) outLevel else level()
            val jets = kind == MobilityKind.JETS || kind == MobilityKind.PLASMA_JETS
            val learned = info.engineMods
            if (learned != null) {
                for (s in 0 until 5) {
                    val speedLike = s == 0 || s == 4
                    if (out && speedLike) continue
                    val k = if (speedLike && jets) 1f else lvl
                    m[s * 3] = learned[s * 3] * k; m[s * 3 + 1] = learned[s * 3 + 1] / 100f * k
                    m[s * 3 + 2] = 1f + (learned[s * 3 + 2] - 1f) * k
                }
            } else when (scriptKind) {
                MobilityKind.JETS, MobilityKind.PLASMA_JETS -> {
                    val plasma = scriptKind == MobilityKind.PLASMA_JETS
                    if (!out) { m[0] = if (plasma) 125f else 50f; m[12] = 15f; m[13] = 1f }
                    val pct = (if (plasma) 3.75f else 2f) * lvl
                    m[4] = pct; m[7] = pct
                    m[9] = (if (plasma) 20f else 30f) * lvl; m[10] = (if (plasma) 1f else 2f) * lvl
                }
                MobilityKind.BURN -> { if (!out) m[0] = 200f * lvl; m[3] = 200f * lvl }
                MobilityKind.MICROBURN -> { if (!out) m[0] = 600f * lvl; m[3] = 1200f * lvl }
            }
        }
        if (post > 0f) { any = true; m[4] += 2f; m[7] += 2f; m[10] += 2f; m[13] += 1f }
        return any
    }

    private val mods = FloatArray(15)

    private fun fwd(base: Float, s: Int) = (base * (1f + mods[s * 3 + 1]) + mods[s * 3]) * mods[s * 3 + 2]
    private fun inv(v: Float, s: Int) = max(1f, (v / max(0.01f, mods[s * 3 + 2]) - mods[s * 3]) / max(0.01f, 1f + mods[s * 3 + 1]))

    /** [limits] undone at the current state: an older snapshot's engine stats, captured with the system on. */
    fun unapply(captured: EngineLimits): EngineLimits {
        if (!effect(mods)) return captured
        return EngineLimits(inv(captured.maxSpeed, 0), inv(captured.acceleration, 1), inv(captured.deceleration, 2),
            captured.strafeFactor, inv(captured.turnAcceleration, 3), inv(captured.maxTurnRate, 4))
    }

    /**
     * The burn AIs' dash speed (A.java:75-80, RC7): the stats script applied at level 1 to fresh hull-spec stats, so
     * the hull spec's top speed with the system's modifiers; older snapshots: [activeSpeed] of [baseSpeed].
     */
    fun dashSpeed(baseSpeed: Float): Float = activeSpeed(if (info.hullSpeed > 0f) info.hullSpeed else baseSpeed)

    /** The top speed while fully on: learned, else AI hint for non-vanilla scripts, else vanilla's numbers for the script (or kind). */
    fun activeSpeed(baseSpeed: Float): Float = mobilityActiveSpeed(info, kind, baseSpeed)

    /** The engine limits with the system's effect ([effect]). */
    fun limits(base: EngineLimits): EngineLimits {
        if (!effect(mods)) return base
        return EngineLimits(fwd(base.maxSpeed, 0), fwd(base.acceleration, 1), fwd(base.deceleration, 2), base.strafeFactor,
            fwd(base.turnAcceleration, 3), fwd(base.maxTurnRate, 4))
    }

    /** Whether the AI evaluates at [time] (every 0.25-0.5 s: [roll] 0..1 picks it, IntervalTracker's random). */
    fun due(time: Float, roll: Float = phase): Boolean {
        if (time < nextEval) return false
        // a burning burn drive's active checks run on an interval advanced at twice the rate (A.java:637)
        nextEval = time + (0.25f + 0.25f * roll) * (if (kind == MobilityKind.BURN && on) 0.5f else 1f)
        return true
    }

    /**
     * The microburn AI's forced evaluation (ifsuper.java:101-108, RC7): a clock that runs while the system is ready, and
     * once past 1 s evaluates at the first ready step the ship is settled (its turn under max(5, turn accel / 2)),
     * then restarts; it runs beside the 0.25-0.5 s tracker. Its phase at a snapshot: [forcedPhase] (0..1, a roll).
     */
    private var sinceForced = forcedPhase

    /** Whether the forced evaluation fires this ready step of [dt] seconds ([settled]: the AI's turn test held). */
    fun forcedDue(dt: Float, settled: Boolean): Boolean {
        if (sinceForced > 1f) { if (settled) { sinceForced = 0f; return true }; return false }
        sinceForced += dt
        return false
    }

    /** Vanilla's AI: use it now? (Only asked while [ready].) */
    fun wantsUse(v: MobilityView): Boolean = when (kind) {
        MobilityKind.JETS, MobilityKind.PLASMA_JETS -> jetsWant(v)
        MobilityKind.BURN, MobilityKind.MICROBURN -> burnWant(v)
    }

    /**
     * Vanilla's early stop for the burn drive toggle (A.java:636-760, RC7), checked 3 s after the use (charge-up
     * included) at its interval: a no-turn drive whose target's off-angle moved over 45 deg since the use; a turning
     * one (combat_burn) not backing off, at 90 % of its top speed, closing on the target at under 20 % of its speed;
     * no target for 10 s; or the path no longer clear ([MobilityView.pathSafe]: the stop's own path test).
     */
    fun wantsStop(v: MobilityView): Boolean {
        if (kind != MobilityKind.BURN || !on || activeFor <= 3f) return false
        if (!v.targetDist.isNaN()) {
            if (!turnAllowed && abs(abs(v.targetOff) - offAtUse) > 45f) return true
            if (turnAllowed && !v.backOff && v.closingSpeed < 0.2f * v.speed && v.speed >= 0.9f * dashSpeed(v.maxSpeed)) return true
        } else if (activeFor > 10f) return true
        return !v.pathSafe
    }

    /** Maneuvering jets (classsuper): run mode, a turn or speed change it can't make in 2 s, or a stuck back-off. */
    private fun jetsWant(v: MobilityView): Boolean {
        val gain = activeSpeed(0f).takeIf { info.engineMods != null } ?: if (kind == MobilityKind.PLASMA_JETS) 125f else 50f
        val run = gain > 50f || (v.flux <= 0f && info.fluxPerSecond <= 0f && info.fluxPerUse <= 0f)
        // quiet (W.java:98-112, RC7): no target, not engaged, over half speed, no threat (no orders in the sim: the
        // order-distance branch and isRetreating() never apply)
        if (run && !v.engaged && v.targetDist.isNaN() && v.speed > 0.5f * v.maxSpeed && !v.threatened) { why = "J1"; return true }
        if (info.fluxPerUse > 0f && v.flux + v.useLevel > 0.75f) return false
        val limit = min(2f, info.cooldownDur * 0.5f).takeIf { it > 0f } ?: 2f
        if (!v.desiredFacing.isNaN() && v.maxTurnRate > 0f) {
            val diff = shortest(v.facing, v.desiredFacing)
            var t = abs(diff) / v.maxTurnRate
            // vanilla (classsuper): whenever the closest turn direction isn't the spin's sign, a still ship included
            if (Math.signum(diff) != Math.signum(v.angularVelocity) && v.turnAcceleration > 0f) {
                t += (abs(v.angularVelocity) + v.maxTurnRate * 0.5f) / v.turnAcceleration
            }
            if (abs(diff) > 90f || t > limit) { why = "J2"; return true }
        }
        // the velocity change (W.java:136-152): whenever the maneuver has a heading (with no orders: always; the sim
        // gated it on the target being over 500 away); the angle to the velocity (the facing under 5 su/s)
        val ds = if (v.desiredVx.isNaN()) 0f else sqrt(v.desiredVx * v.desiredVx + v.desiredVy * v.desiredVy)
        if (ds > 1e-3f) {
            val dvx = v.desiredVx - v.vx; val dvy = v.desiredVy - v.vy
            val dv = sqrt(dvx * dvx + dvy * dvy)
            val acc = 0.5f * (v.acceleration + v.deceleration)
            val ref = if (v.speed > 5f) bearing(0f, 0f, v.vx, v.vy) else v.facing
            if (abs(shortest(ref, bearing(0f, 0f, v.desiredVx, v.desiredVy))) > 90f) { why = "J3"; return true }
            if (acc > 0f && dv / acc > limit) { why = "J4"; return true }
        }
        return (v.backingOffAvg > 0.8f && v.hardSlope > -0.02f && v.hardFlux > 0.03f && !v.enemyReceding).also { if (it) why = "Jstuck" }
    }

    /**
     * Burn drive and microburn (A, _c78): with a steady heading and a safe path, a dash at a target beyond the dash's
     * reach it faces, or a lunge (0.25-0.7 of the reach) at a bigger target, or at one it has the flux edge on that is
     * smaller or that it is behind; not while backing off toward the target or above 0.75 flux.
     */
    private fun burnWant(v: MobilityView): Boolean {
        if (abs(v.angularVelocity) >= max(5f, v.turnAcceleration * 0.5f)) return false
        if (!v.pathSafe) return false
        val speed = if (info.hullSpeed > 0f) dashSpeed(v.maxSpeed) else v.maxSpeed + if (kind == MobilityKind.MICROBURN) 600f else 200f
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
        /** MicroBurnStats.POST_ENGINE_BOOST_DUR. */
        const val POST_BOOST = 3f
        private val VANILLA_MOBILITY_SCRIPTS = setOf(
            "BurnDriveStats", "MicroBurnStats", "ManeuveringJetsStats", "PlasmaJetsStats",
        )
        /** Bearing in degrees from (x, y) to (tx, ty). */
        fun bearing(x: Float, y: Float, tx: Float, ty: Float): Float =
            Math.toDegrees(atan2((ty - y).toDouble(), (tx - x).toDouble())).toFloat()
    }
}
