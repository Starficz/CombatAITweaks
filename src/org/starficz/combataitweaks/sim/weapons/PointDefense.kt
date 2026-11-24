package org.starficz.combataitweaks.sim.weapons

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tan
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*

/**
 * One point-defense weapon as the missile sim sees it (plan §14, point defense): where it sits, what it covers, how
 * it aims and what it does to a missile.
 */
class PdWeapon(
    /** Mount in ship-local coordinates (ship facing +x). */
    val mountX: Float, val mountY: Float,
    /** Slot centre angle relative to the ship's facing, and the arc it covers, degrees. */
    val slotAngle: Float, val arc: Float,
    /** Turret turn rate while firing, degrees per second ([TurretRate.steady]; older snapshots: the live rate). */
    val turnRate: Float,
    val range: Float,
    /** Projectile speed; [BEAM_SPEED] for beams. */
    val speed: Float,
    /** Full spread cone in degrees (max spread with recoil; hardpoints halved). */
    val spread: Float,
    /** Sustained damage per second against missiles (the ship's damage bonuses and damage-to-missiles applied). */
    val dps: Float,
    /**
     * Vanilla's lead inaccuracy k (1 = perfect lead): 2 - the ship's autofire aim accuracy, - the weapon's autofire
     * accuracy bonus, at least 1; 1 with "best target leading" (Integrated Point Defense AI).
     */
    val inaccuracy: Float,
    /** Sustained flux per second while it fires (0: unknown, older snapshots: none). */
    val fluxPerSecond: Float = 0f,
    /** Turret turn rate while idle ([TurretRate.idle]); 0: [turnRate] (older snapshots). */
    val idleTurnRate: Float = 0f,
) {
    companion object {
        const val BEAM_SPEED = 1e6f
    }
}

/** A ship's point defense, and its collision radius (vanilla's lead measures from the ship, not the mount). */
class PointDefense(val weapons: List<PdWeapon>, val shipRadius: Float)

/**
 * Point defense against missiles for one missile run (plan §14): every PD weapon of the target engages one missile at
 * a time, aimed the way vanilla's autofire aims, and the expected damage of its hits (after their flight time) is
 * taken off the missile's hitpoints. A missile whose hitpoints run out never arrives.
 *
 * How vanilla aims (translation of obfuscated code: `combat.ai.N` lead point, used by the autofire AI
 * `combat.ai.P`): an intercept on the missile's current velocity relative to the ship, from the ship's centre, with
 * the distance less 0.75 x both radii, but every speed multiplied by k ([PdWeapon.inaccuracy]): k = 2 (no skills)
 * leads by about half the true flight time. k drops by 1/15 per second the weapon has been firing at the same target
 * (at least 1). Acceleration and turning aren't led at all.
 *
 * What the sim adds (heuristic, deliberately conservative):
 * - the shot leaves the mount with the ship's velocity plus its speed toward vanilla's aim point; its miss distance is
 *   the closest approach to the missile's path with the missile's acceleration this step carried on;
 * - the hit chance is that miss against the spread at that distance (a uniform cone across the missile's width, its
 *   radius + [SHOT_RADIUS]), times how well the turret tracks the missile's angular rate (beams: tracking only);
 * - a weapon needs the missile in range and arc for [ACQUIRE] s before it fires (re-targeting every 0.25-0.5 s and
 *   turning onto it), and stays on it while it lives; PD_ALSO weapons and flares are left out.
 */
class PdFire(
    private val pd: PointDefense,
    private val timeline: Timeline,
    private val scratch: Scratch?,
    /** Steps [offFrom, offUntil) the ship's PD is silent: venting (the fleet forecast's scheduled vents). */
    private val offFrom: Int = Int.MAX_VALUE,
    private val offUntil: Int = -1,
    /**
     * Whether the ship's PD is silent at the step being engaged now (step-wise sims: dead, venting, overloaded,
     * phased); null: never.
     */
    private val silent: (() -> Boolean)? = null,
    /**
     * The step-wise engagement (the vanilla sim, where every missile flies step by step together): each step's eligible
     * missiles are gathered and each weapon picks among them as vanilla's autofire does ([resolve]). False: the older
     * first-come claim with a fixed [ACQUIRE] (missiles flown one after another).
     */
    private val stepwise: Boolean = false,
    /** The ship's flux: PD shots pay it like any weapon (B/E.deductEnergy); null: free. */
    private val gate: FluxGate? = null,
    /** Per weapon: its flux/s (from the gun model when the snapshot has none); null: [PdWeapon.fluxPerSecond]. */
    private val fluxOf: FloatArray? = null,
    /** Whether the ship's autofire has its flux-using weapons off (DO_NOT_USE_FLUX); null: never. */
    private val noFlux: (() -> Boolean)? = null,
    /** Seed for the weapons' random picks (stable per ship). */
    private val seed: Int = 0,
    /** AI Tweaks PD missile targeting & `+0.75 * fadeRange` fringe (`AutofireAI.kt:144-200, 415`). */
    private val aitPd: Boolean = false,
    private val fadeOf: FloatArray? = null,
    /** [VanillaSimParams.realRolls]: each shot hits or misses on a roll of its chance under this salt; null: expected damage. */
    private val rollSalt: Int? = null,
) {
    private var rollSeq = 0L
    private val steps = timeline.steps
    private val n = pd.weapons.size
    private val maxFade = if (aitPd && fadeOf != null) (fadeOf.maxOfOrNull { max(0f, it) * 0.75f } ?: 0f) else 0f
    /**
     * Weapon k is busy at step i (with an earlier missile of this run): taken[k * steps + i] != 0. Made when the first
     * missile comes within reach.
     */
    private var taken = EMPTY

    /**
     * A tracker for one missile with [hitpoints], [radius] and sprite (spriteW, spriteH) ([MissileBounds]; 0: its
     * circle); null when its hitpoints aren't known.
     */
    fun track(hitpoints: Float, radius: Float, spriteW: Float = 0f, spriteH: Float = 0f): Track? =
        if (hitpoints <= 0f || n == 0) null else Track(hitpoints, radius, spriteW, spriteH)

    /** Farthest any PD weapon reaches from the ship's centre (range + mount offset): missiles beyond it are skipped. */
    private val reach = pd.weapons.maxOfOrNull { it.range + sqrt(it.mountX * it.mountX + it.mountY * it.mountY) } ?: 0f
    internal val maxReach: Float = reach + maxFade
    internal val isStepwise: Boolean get() = stepwise
    internal fun timelineX(i: Int): Float = timeline.x[i]
    internal fun timelineY(i: Int): Float = timeline.y[i]
    internal fun isSilentAt(i: Int): Boolean = (i >= offFrom && i < offUntil) || silent?.invoke() == true
    internal fun resolveBeforeStep(i: Int) = resolveBefore(i)

    inner class Track(private var hp: Float, private val radius: Float, internal val spriteW: Float = 0f,
        internal val spriteH: Float = 0f) {
        /** The missile's facing this step (its triangle's orientation), set before it registers. */
        @JvmField internal var facing: Float = 0f
        // made when the missile first comes within reach: most missiles of most branches never do
        private var inRange = EMPTY
        private var firing = EMPTY
        private var pending = EMPTY
        private var near = false
        @JvmField internal var defIndex: Int = -1
        @JvmField internal var lastStep: Int = -1

        /** The damage this ship's PD lands on the missile in step [i] (fleet-wide PD sums it over the defenders). */
        fun landingAt(i: Int): Float {
            if (stepwise) resolveBefore(i)
            return if (pending.isEmpty()) 0f else pending[i]
        }

        internal fun landingRaw(i: Int): Float = if (pending.isEmpty()) 0f else pending[i]

        internal fun clearIfNear() {
            if (near) { java.util.Arrays.fill(inRange, 0f); java.util.Arrays.fill(firing, 0f); near = false }
        }

        /** Adds [d] to the damage landing on it at step [land] (the step-wise resolution). */
        internal fun land(land: Int, d: Float) {
            if (pending.isEmpty()) pending = scratch?.floats(steps) ?: FloatArray(steps)
            if (land < steps) pending[land] += d
        }

        internal val missileRadius get() = radius

        /** Step [i]: the missile at (x, y) with velocity (vx, vy) and acceleration (ax, ay); free PD weapons shoot. */
        fun engage(i: Int, x: Float, y: Float, vx: Float, vy: Float, ax: Float, ay: Float) {
            if (stepwise) { register(this, i, x, y, vx, vy, ax, ay); return }
            if ((i >= offFrom && i < offUntil) || silent?.invoke() == true) {
                // venting: no weapon fires, and whatever was acquiring loses it
                if (near) { java.util.Arrays.fill(inRange, 0f); java.util.Arrays.fill(firing, 0f); near = false }
                return
            }
            val sx = timeline.x[i]; val sy = timeline.y[i]
            val r = reach + radius
            val cdx = x - sx; val cdy = y - sy
            if (cdx * cdx + cdy * cdy > r * r) {
                // out of every weapon's reach: whatever was acquiring loses it
                if (near) { java.util.Arrays.fill(inRange, 0f); java.util.Arrays.fill(firing, 0f); near = false }
                return
            }
            if (taken.isEmpty()) taken = scratch?.floats(n * steps) ?: FloatArray(n * steps)
            if (pending.isEmpty()) {
                inRange = scratch?.floats(n) ?: FloatArray(n)
                firing = scratch?.floats(n) ?: FloatArray(n)
                pending = scratch?.floats(steps) ?: FloatArray(steps)
            }
            near = true
            val ux = FireControl.velocityX(timeline, i); val uy = FireControl.velocityY(timeline, i)
            val facing = timeline.facing[i]
            val c = kotlin.math.cos(facing * DEG_TO_RAD); val s = kotlin.math.sin(facing * DEG_TO_RAD)
            for (k in 0 until n) {
                val w = pd.weapons[k]
                val slot = k * steps + i
                if (taken[slot] != 0f) { inRange[k] = 0f; firing[k] = 0f; continue }
                val mx = sx + w.mountX * c - w.mountY * s
                val my = sy + w.mountX * s + w.mountY * c
                val dx = x - mx; val dy = y - my
                val wr = w.range + radius
                // range first (cheap), the arc only in range
                if (dx * dx + dy * dy > wr * wr ||
                    (w.arc < 360f && abs(shortestRotation(facing + w.slotAngle, angleOf(dx, dy))) > w.arc / 2f)) {
                    inRange[k] = 0f; firing[k] = 0f; continue
                }
                inRange[k] += DT
                if (inRange[k] < ACQUIRE) continue
                taken[slot] = 1f
                firing[k] += DT
                val kNow = max(1f, w.inaccuracy - firing[k] / 15f)
                val p = hitChance(w, kNow, mx, my, sx, sy, ux, uy, pd.shipRadius, x, y, vx, vy, ax, ay, radius, out,
                    spriteW, spriteH, facing)
                if (p <= 0f) continue
                // lands no earlier than the next step (this step's hits are already counted)
                val land = i + max(1, ceil(out[0] / DT).toInt())
                if (land < steps) pending[land] += w.dps * DT * p
            }
        }
    }

    // ------------------------------------------------------------------ step-wise engagement (the vanilla sim)

    // per weapon: turret angle (ship-local), current missile, time on it, next re-pick step, last step it held a missile,
    // whether it was aimed at its missile last step
    private val turret = FloatArray(n) { pd.weapons[it].slotAngle }
    private val cur = arrayOfNulls<Track>(n)
    private val onTarget = FloatArray(n)
    private val nextPick = IntArray(n)
    private val heldAt = IntArray(n) { -10 }
    private val wasAimed = BooleanArray(n)
    // the step being gathered and its candidates: track, weapon, and the state to aim at it (STRIDE floats each)
    private var candStep = -1
    private var cCount = 0
    private var cTrack = arrayOfNulls<Track>(16)
    private var cK = IntArray(16)
    private var cData = FloatArray(16 * STRIDE)

    /**
     * Whether PD weapon [k] held a missile target lately (its gun then leaves ships alone): the last resolved step, i - 2
     * while the guns of step i fire (step i - 1 resolves when the missiles fly step i).
     */
    fun engaged(k: Int, i: Int): Boolean = heldAt[k] >= i - 2

    /**
     * The ship's gun model ([Volley]) and per PD weapon its twin there (-1: none, PD_ONLY): a twin fires on its own
     * cycle and ammo ([Volley.pdShot]) and is skipped while disabled; others fire continuously at their sustained DPS.
     */
    var gun: Volley? = null
    var gunTwin: IntArray? = null
    /**
     * Damage fired at missiles per step (the detached runner's fire audit, as [FireControl.firedBy]: the trace counts
     * every projectile spawned, PD shots at missiles included), and each PD weapon's projectile damage (0: a beam, or no
     * gun twin). Null in the game.
     */
    var firedRow: (() -> FloatArray)? = null
    var shotDamage: FloatArray? = null

    private var regStep = -1
    private var regCos = 1f
    private var regSin = 0f

    private fun resolveBefore(i: Int) {
        if (candStep in 0 until i) { resolve(candStep); candStep = -1; cCount = 0 }
    }

    /** Gathers [t] at step [i] as a candidate of every PD weapon with it in range and arc (+15 deg wide, :435). */
    private fun register(t: Track, i: Int, x: Float, y: Float, vx: Float, vy: Float, ax: Float, ay: Float) {
        resolveBefore(i)
        if (i >= offFrom && i < offUntil) return
        val sx = timeline.x[i]; val sy = timeline.y[i]
        val r = reach + maxFade + t.missileRadius
        val cdx = x - sx; val cdy = y - sy
        // (perf) out of reach before the silence callback (both only return)
        if (cdx * cdx + cdy * cdy > r * r) return
        if (silent?.invoke() == true) return
        registerChecked(t, i, x, y, vx, vy, ax, ay, sx, sy)
    }

    /** Fast path called by [PdFleet] once step, silence, and outer reach radius have already been checked. */
    internal fun registerChecked(
        t: Track, i: Int, x: Float, y: Float, vx: Float, vy: Float, ax: Float, ay: Float, sx: Float, sy: Float,
    ) {
        candStep = i
        val facing = timeline.facing[i]
        // the ship's facing at step i is fixed: its cos and sin once per step, not per missile
        if (regStep != i) { regCos = kotlin.math.cos(facing * DEG_TO_RAD); regSin = kotlin.math.sin(facing * DEG_TO_RAD); regStep = i }
        val c = regCos; val s = regSin
        val mr = t.missileRadius
        for (k in 0 until n) {
            val w = pd.weapons[k]
            val mx = sx + w.mountX * c - w.mountY * s
            val my = sy + w.mountX * s + w.mountY * c
            val dx = x - mx; val dy = y - my
            val extra = if (aitPd && fadeOf != null) max(0f, fadeOf[k]) * 0.75f else 0f
            val wr = w.range + extra + mr
            if (dx * dx + dy * dy > wr * wr) continue
            if (w.arc < 360f && abs(shortestRotation(facing + w.slotAngle, angleOf(dx, dy))) > w.arc / 2f + 7.5f) continue
            if (cCount == cK.size) {
                cTrack = cTrack.copyOf(cCount * 2); cK = cK.copyOf(cCount * 2); cData = cData.copyOf(cCount * 2 * STRIDE)
            }
            cTrack[cCount] = t; cK[cCount] = k
            val o = cCount * STRIDE
            cData[o] = x; cData[o + 1] = y; cData[o + 2] = vx; cData[o + 3] = vy; cData[o + 4] = ax; cData[o + 5] = ay
            cData[o + 6] = mx; cData[o + 7] = my; cData[o + 8] = facing; cData[o + 9] = t.facing
            cCount++
        }
    }

    /**
     * Each PD weapon's fire at step [s] (translation of obfuscated code, private.java:76-133, 188-216, 393-455, RC7): it
     * re-picks every (0.5-1) x 0.25 s, keeping a missile it is aimed at, else a RANDOM eligible one; without one it
     * polls every 0.05-0.1 s. Its turret slews at its turn rate; it fires once within 0.75 x the missile's radius / its
     * distance (rad) of it, paying its flux (none while the ship's autofire is under DO_NOT_USE_FLUX); time on target
     * sharpens the lead (k - t / 15). Replaces the first-come claim and a fixed 0.3 s acquire.
     */
    private fun resolve(s: Int) {
        val sx = timeline.x[s]; val sy = timeline.y[s]
        val ux = FireControl.velocityX(timeline, s); val uy = FireControl.velocityY(timeline, s)
        val free = noFlux?.invoke() != true
        for (k in 0 until n) {
            // this weapon's candidates: whether its current missile is one, and how many there are
            var count = 0; var curAt = -1
            for (q in 0 until cCount) if (cK[q] == k) { if (cTrack[q] === cur[k]) curAt = q; count++ }
            if (count == 0) { if (cur[k] != null && (aitPd || s >= nextPick[k])) { cur[k] = null; onTarget[k] = 0f }; continue }
            var at = curAt
            if (aitPd) {
                if (at < 0) {
                    var bestEval = Float.MAX_VALUE
                    val engR = max(1f, pd.weapons[k].range + (if (fadeOf != null) max(0f, fadeOf[k]) * 0.33f else 0f))
                    for (q in 0 until cCount) if (cK[q] == k) {
                        val o = q * STRIDE
                        val dx = cData[o] - cData[o + 6]; val dy = cData[o + 1] - cData[o + 7]
                        val dist = sqrt(dx * dx + dy * dy)
                        val local = shortestRotation(cData[o + 8], angleOf(dx, dy))
                        val angRad = abs(shortestRotation(turret[k], local)) * DEG_TO_RAD
                        val ev = angRad * (if (dist <= engR) 0.75f else 0.25f) + dist / engR
                        if (ev < bestEval) { bestEval = ev; at = q }
                    }
                }
            } else if (s >= nextPick[k] || cur[k] == null) {
                val h = (seed * 31 + k) * 1103515245 + s * 12345
                val r = ((h ushr 8) and 0xFFFF) / 65536f
                if (at < 0 || !wasAimed[k]) {
                    var pick = (r * count).toInt().coerceIn(0, count - 1)
                    for (q in 0 until cCount) if (cK[q] == k) { if (pick == 0) { at = q; break }; pick-- }
                }
                nextPick[k] = s + max(1, kotlin.math.round((0.5f + 0.5f * r) * 0.25f / DT).toInt())
            }
            if (at < 0) continue
            val t = cTrack[at]!!
            if (t !== cur[k]) { cur[k] = t; onTarget[k] = 0f }
            heldAt[k] = s
            fireAt(k, t, at * STRIDE, s, sx, sy, ux, uy, free)
        }
    }

    private val out = FloatArray(1)

    private fun fireAt(k: Int, t: Track, o: Int, s: Int, sx: Float, sy: Float, ux: Float, uy: Float, free: Boolean) {
        val w = pd.weapons[k]
        val x = cData[o]; val y = cData[o + 1]
        val mx = cData[o + 6]; val my = cData[o + 7]
        val dx = x - mx; val dy = y - my
        val d = max(1f, sqrt(dx * dx + dy * dy))
        val bearing = shortestRotation(cData[o + 8], angleOf(dx, dy))
        val turn = shortestRotation(turret[k], bearing)
        // slewing at the idle 5x (TurretRate) unless its gun twin is in its cycle (PD_ONLY: once it fires at this one)
        val tw0 = gunTwin?.get(k) ?: -1
        val g0 = gun
        val cycling = if (g0 != null && tw0 >= 0) g0.cycling(tw0) else onTarget[k] > 0f
        val maxTurn = TurretRate.now(w.turnRate, w.idleTurnRate, cycling) * DT
        turret[k] = normalizeAngle(turret[k] + turn.coerceIn(-maxTurn, maxTurn))
        val aimed = abs(shortestRotation(turret[k], bearing)) <= max(0.75f * t.missileRadius / d * RAD_TO_DEG, 0.5f)
        wasAimed[k] = aimed
        if (!aimed) return
        // its cycle and ammo through its twin in the gun model (vanilla: one weapon, one tracker; private.java's PD
        // fire goes through the same weapon), PD_ONLY ones continuously at their sustained DPS
        val perSec = fluxOf?.get(k) ?: w.fluxPerSecond
        val g = gate
        if (perSec > 0f && g != null && (!free || !g.affords(perSec * DT))) return
        val v = gun; val tw = gunTwin?.get(k) ?: -1
        var secs = DT
        if (v != null && tw >= 0) {
            val dis = v.disabled
            if (dis != null && tw < dis.size && dis[tw]) return
            secs = v.pdShot(tw)
            if (secs <= 0f) return
        }
        val flux = perSec * secs
        if (flux > 0f && g != null) { if (!g.affords(flux)) return; g.spend(flux) }
        val fd = shotDamage?.get(k) ?: 0f
        if (fd > 0f) firedRow?.invoke()?.let { row -> if (s < row.size) row[s] += fd }
        onTarget[k] += DT
        val kNow = max(1f, w.inaccuracy - onTarget[k] / 15f)
        val p = hitChance(w, kNow, mx, my, sx, sy, ux, uy, pd.shipRadius, x, y, cData[o + 2], cData[o + 3], cData[o + 4],
            cData[o + 5], t.missileRadius, out, t.spriteW, t.spriteH, cData[o + 9])
        if (p <= 0f) return
        val share = if (rollSalt == null) p
            else if (org.starficz.combataitweaks.sim.vanilla.roll01((seed.toLong() shl 24) + (k.toLong() shl 16) + s * 7919L + rollSeq++ * 104729L, rollSalt) < p) 1f
            else return
        t.land(s + max(1, ceil(out[0] / DT).toInt()), w.dps * secs * share)
    }

    companion object {
        /** Seconds a missile must be in range and arc before a PD weapon fires at it (the first-come engagement). */
        const val ACQUIRE = 0.3f
        /** Floats per step-wise candidate. */
        private const val STRIDE = 10
        /** A PD projectile's own radius, added to the missile's circle. */
        const val SHOT_RADIUS = 5f
        /**
         * A PD projectile's reach across its path against a missile's triangle: its bounds' crossbar, width / 4
         * (BallisticProjectile.java:95-106, RC7): 0.9-2.8 su for vanilla's PD shots (Vulcan 3.5 wide, IR pulse 11), 1.5
         * for a typical 6; the shot's width isn't captured.
         */
        const val SHOT_HALF_WIDTH = 1.5f
        /** A projectile's bounds trail it by its speed x this (BallisticProjectile.java:101: 3 frames at 30 fps). */
        const val SHOT_FRAMES = 0.1f
        private val bounds = ThreadLocal.withInitial { Array(3) { FloatArray(2) } }
        private val EMPTY = FloatArray(0)

        /**
         * Vanilla's lead time to a missile at (x, y) moving at (rvx, rvy) relative to the ship at (sx, sy), for shots
         * of [speed] with inaccuracy [k] (OO0O.java:3103-3182, RC7; see the class comment): seconds the aim point
         * sits ahead along the relative velocity.
         */
        fun leadTime(k: Float, speed: Float, sx: Float, sy: Float, shipRadius: Float, x: Float, y: Float, rvx: Float, rvy: Float,
            radius: Float): Float {
            if (speed >= PdWeapon.BEAM_SPEED) return 0f
            val cx = x - sx; val cy = y - sy
            val cd = max(1e-3f, sqrt(cx * cx + cy * cy))
            val d = max(0f, cd - (shipRadius + radius) * 0.75f)
            val closing = -(cx * rvx + cy * rvy) / cd
            var denom = k * (closing + speed)
            if (denom <= 10f) denom = 20f
            val t = d / denom
            return ((d - k * closing * t) / denom).coerceIn(0f, 10f)
        }

        /**
         * The chance one shot from [w] (fired from its mount (mx, my) on a ship at (sx, sy) moving at (ux, uy)) hits a
         * missile at (x, y) with velocity (vx, vy), acceleration (ax, ay) and [radius], aimed with lead inaccuracy
         * [k]. out[0] = seconds until it gets there.
         */
        fun hitChance(
            w: PdWeapon, k: Float, mx: Float, my: Float, sx: Float, sy: Float, ux: Float, uy: Float, shipRadius: Float,
            x: Float, y: Float, vx: Float, vy: Float, ax: Float, ay: Float, radius: Float, out: FloatArray,
            spriteW: Float = 0f, spriteH: Float = 0f, facing: Float = 0f,
        ): Float {
            val rvx = vx - ux; val rvy = vy - uy
            // turret tracking: the missile's angular rate seen from the mount
            val px = x - mx; val py = y - my
            val d2 = max(1f, px * px + py * py)
            val omega = abs(px * rvy - py * rvx) / d2 * RAD_TO_DEG
            val track = if (omega <= w.turnRate) 1f else w.turnRate / omega
            if (w.speed >= PdWeapon.BEAM_SPEED) { out[0] = 0f; return track }

            val t = leadTime(k, w.speed, sx, sy, shipRadius, x, y, rvx, rvy, radius)
            val aimX = x + rvx * t; val aimY = y + rvy * t

            // the shot: the ship's velocity plus its speed toward the aim point, from the mount
            val ddx = aimX - mx; val ddy = aimY - my
            val dl = max(1e-3f, sqrt(ddx * ddx + ddy * ddy))
            val wx = ux + ddx / dl * w.speed; val wy = uy + ddy / dl * w.speed
            // closest approach to the missile, its acceleration carried on
            val qx = vx - wx; val qy = vy - wy
            val q2 = max(1e-3f, qx * qx + qy * qy)
            val tMax = w.range / w.speed * 1.2f
            val tc = (-(px * qx + py * qy) / q2).coerceIn(0f, tMax)
            val missX = px + qx * tc + 0.5f * ax * tc * tc
            val missY = py + qy * tc + 0.5f * ay * tc * tc
            val miss = sqrt(missX * missX + missY * missY)
            out[0] = tc

            // the spread across the missile's width at that distance
            val spreadR = w.speed * tc * tan(w.spread / 2f * DEG_TO_RAD)
            if (MissileBounds.known(spriteW, spriteH)) {
                // its triangle across the shot's path relative to it, against the shot's bounds (its trailing segment
                // and crossbar: BallisticProjectile.java:95-106)
                val ql = sqrt(q2); val nx = -qy / ql; val ny = qx / ql
                val b = bounds.get()
                MissileBounds.across(radius, spriteW, spriteH, facing, nx, ny, 0f, b[0])
                MissileBounds.shotSpan(nx, ny, ddx / dl, ddy / dl, w.speed * SHOT_FRAMES, SHOT_HALF_WIDTH, b[1])
                MissileBounds.band(missX * nx + missY * ny, b[0], b[1], b[2])
                return MissileBounds.share(b[2][0], b[2][1], spreadR) * track
            }
            val r = radius + SHOT_RADIUS
            val p = if (spreadR < 1f) { if (miss <= r) 1f else 0f }
                    else max(0f, min(miss + r, spreadR) - max(miss - r, -spreadR)) / (2f * spreadR)
            return p * track
        }
    }
}

/**
 * [a]'s point defense in the vanilla sim: step-wise, paying flux from its defence (its gun model's flux/s for weapons
 * the snapshot has none for, matched by mount), silent while it is dead, down or phased, held by DO_NOT_USE_FLUX; its
 * gun learns which of its weapons are twins of these ([VanillaSim.Gun.pdTwin]).
 */
internal fun VanillaSim.pdFireFor(a: VanillaSim.Agent, pd: PointDefense, firedBy: HashMap<String, FloatArray>? = null,
    rollSalt: Int? = null): PdFire {
    val ws = a.shooter?.weapons ?: emptyList()
    fun twinOf(p: PdWeapon): Int {
        for (k in ws.indices) if (abs(ws[k].mountX - p.mountX) < 0.5f && abs(ws[k].mountY - p.mountY) < 0.5f) return k
        return -1
    }
    val fluxOf = FloatArray(pd.weapons.size) { q ->
        val p = pd.weapons[q]
        if (p.fluxPerSecond > 0f) p.fluxPerSecond else twinOf(p).let { k -> if (k >= 0) FireDiscipline.perSecond(ws[k]) else 0f }
    }
    val g = gunOf[a.id]
    val aitActive = Tuning.aitPd != 0f && snap.aitSettings["aitweaks_use_vanilla_ai"] != "true" &&
        (a.info?.aitShipAi == "ext" || ws.any { it.aitAutofire })
    val fadeOf = if (!aitActive) null else FloatArray(pd.weapons.size) { q ->
        twinOf(pd.weapons[q]).let { k -> if (k >= 0) max(0f, ws[k].fadeRange) else 0f }
    }
    val fire = PdFire(pd, a.tl, null, silent = { !alive(a) || a.down() || a.phased }, stepwise = true,
        gate = a.stepper?.gate, fluxOf = fluxOf, noFlux = g?.let { gg -> { gg.volley.noFlux } },
        seed = if (rollSalt == null) a.id.hashCode() else hash(a.id).toInt(),
        aitPd = aitActive, fadeOf = fadeOf, rollSalt = rollSalt)
    if (g != null) {
        val twin = IntArray(ws.size) { -1 }
        for (q in pd.weapons.indices) { val k = twinOf(pd.weapons[q]); if (k >= 0) twin[k] = q }
        g.pdTwin = twin; g.pdFire = fire
        fire.gun = g.volley; fire.gunTwin = IntArray(pd.weapons.size) { q -> twinOf(pd.weapons[q]) }
        // the fire audit: a twin's PD shot is one projectile of its damage, as the trace's fire records count it
        if (firedBy != null) {
            // made on its first shot: a ship that never fires has no row, as in [FireControl.shoot]
            fire.firedRow = { firedBy.getOrPut(a.id) { FloatArray(steps) } }
            fire.shotDamage = FloatArray(pd.weapons.size) { q ->
                twinOf(pd.weapons[q]).let { k -> if (k >= 0 && ws[k].mode == FireMode.PROJECTILE && ws[k].missile == null) ws[k].damage else 0f }
            }
        }
    }
    return fire
}