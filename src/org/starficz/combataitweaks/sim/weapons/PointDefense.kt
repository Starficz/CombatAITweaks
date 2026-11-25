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
    /**
     * Its projectile's proximity fuse (the .proj behaviorSpec PROXIMITY_FUSE, ProjectileSpecAPI.getBehaviorJSON: flak_shot
     * range 35, the dual flak's 15): the fuse range it detonates within, and its explosion's radius
     * (explosionSpec.radius); 0: no fuse (beams, missiles, plain shots), or older snapshots.
     */
    val fuseRange: Float = 0f,
    val fuseRadius: Float = 0f,
    /** Its projectile spec's spawn type ([SimWeapon.spawnType]); "": none, or older snapshots. */
    val spawnType: String = "",
    /**
     * Its AI hint IGNORES_FLARES (WeaponAPI.hasAIHint): vanilla's PD skips flares for it (private.java:409-411, RC7):
     * 1 yes, 0 no, -1 not captured (older snapshots: no vanilla weapon has it).
     */
    val ignoresFlares: Int = -1,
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
    /**
     * Per-shot point defense (the vanilla sim): its shots and beam ticks go here, fired along the turret with their
     * spread, and the missiles they meet take them ([PdSweep]); null: the expected-damage model ([hitChance]).
     */
    private val field: PdShots? = null,
    /** The ship's side (its shots hit the other side's missiles) and its source index on the field ([ShotField.srcOf]). */
    private val owner: Int = -1,
    private val src: Int = ShotField.UNKNOWN_SRC,
    /** The run's roll salt for the shots' spread ([VanillaSimParams.rollSalt]). */
    private val shotSalt: Int = 0,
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

    /** A tracker for one missile with [hitpoints] and [radius]; null when its hitpoints aren't known. */
    fun track(hitpoints: Float, radius: Float): Track? = if (hitpoints <= 0f || n == 0) null else Track(hitpoints, radius)

    /** Farthest any PD weapon reaches from the ship's centre (range + mount offset): missiles beyond it are skipped. */
    private val reach = pd.weapons.maxOfOrNull { it.range + sqrt(it.mountX * it.mountX + it.mountY * it.mountY) } ?: 0f
    /**
     * How far from the ship a missile can be and still be a candidate. Per shot ([field]) vanilla's PD looks for missiles
     * within 2 x range + 100 of the mount (private.java:395-397) and keeps those whose lead point is in range.
     */
    internal val maxReach: Float = if (field != null) 2f * reach + 100f + maxFade else reach + maxFade
    internal val isStepwise: Boolean get() = stepwise
    internal fun timelineX(i: Int): Float = timeline.x[i]
    internal fun timelineY(i: Int): Float = timeline.y[i]
    internal fun isSilentAt(i: Int): Boolean = (i >= offFrom && i < offUntil) || silent?.invoke() == true
    internal fun resolveBeforeStep(i: Int) = resolveBefore(i)

    inner class Track(private var hp: Float, private val radius: Float) {
        // made when the missile first comes within reach: most missiles of most branches never do
        private var inRange = EMPTY
        private var firing = EMPTY
        private var pending = EMPTY
        private var near = false
        @JvmField internal var defIndex: Int = -1
        @JvmField internal var lastStep: Int = -1
        /** A flare's tracker ([FlareField]). */
        @JvmField internal var flare: Boolean = false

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
                val p = hitChance(w, kNow, mx, my, sx, sy, ux, uy, pd.shipRadius, x, y, vx, vy, ax, ay, radius, out)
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

    /** Weapon [k]'s turret starts at [angle] (ship-local: its captured aim, [SimWeapon.angle]) instead of its slot's centre. */
    fun startTurret(k: Int, angle: Float) { turret[k] = normalizeAngle(angle) }

    /**
     * The ship's gun model ([Volley]) and per PD weapon its twin there (-1: none, PD_ONLY): a twin fires on its own
     * cycle and ammo ([Volley.pdShot]) and is skipped while disabled; others fire continuously at their sustained DPS.
     */
    var gun: Volley? = null
    var gunTwin: IntArray? = null
    /** Per PD weapon: its shots' collision segment behind their point ([ShotTail]; 0: a point). */
    var tailOf: FloatArray? = null
    /** pd_ignores_flares (Integrated Point Defense AI, private.java:415-421): flares aren't its candidates. */
    var ignoresFlares = false
    /** Per PD weapon: its AI hint IGNORES_FLARES (private.java:411, RC7): flares aren't that weapon's candidates; null none. */
    var ignoresFlaresW: BooleanArray? = null
    /**
     * Damage fired at missiles per step (the detached runner's fire audit, as [FireControl.firedBy]: the trace counts
     * every projectile spawned, PD shots at missiles included), and each PD weapon's projectile damage (0: a beam, or no
     * gun twin). Null in the game.
     */
    var firedRow: (() -> FloatArray)? = null
    var shotDamage: FloatArray? = null
    /**
     * Per PD weapon: the share of a second of its [PdWeapon.dps] and [PdWeapon.fluxPerSecond] one shot of its gun twin
     * carries when that twin's ammo regenerates (0: the shot's own cycle). Both are sustained rates, the ammo's
     * (WeaponSpreadsheetLoader.java:350, :406, RC7: burst damage x ammo per second), so one shot (one round of ammo) is
     * dps / ammoPerSecond. The sim multiplied them by the shot's cycle: a Burst PD Laser burst (0.6 s cycle, 0.5 ammo/s)
     * landed 0.3 of its damage, and Hydra warheads (313 hp) took twice the bursts (capture12: PD shares 0.06 vs 0.33).
     */
    var perAmmo: FloatArray? = null
    /** Per PD weapon: its gun twin's weapon id (the audit's killer), null: unknown. */
    var wid: Array<String?>? = null
    /** Per PD weapon: its gun twin's damage type (the field's armor damage), and a burst beam's firing window (s; 0: none). */
    var kindOf: IntArray? = null
    var burstWindow: FloatArray? = null
    /** Per PD weapon: its gun twin's projectile fade range ([SimWeapon.fadeRange]; 0 none or unknown): its shots fly on through it. */
    var fadeRangeOf: FloatArray? = null
    /** Per PD weapon: its gun twin's max spread ([SimWeapon.spread]; 0: none known): its shots' spread scales by the twin's recoil. */
    var maxSpread: FloatArray? = null
    // per-shot: a burst beam's ticks left and damage per tick, and the step it last ticked
    private val burstLeft = IntArray(n)
    private val burstPer = FloatArray(n)
    private val tickedAt = IntArray(n) { -1 }
    private var shotSeq = 0L
    private val aim = FloatArray(2)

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
        val r = maxReach + t.missileRadius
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
        if (field != null) {
            if (regVelStep != i) { regUx = FireControl.velocityX(timeline, i); regUy = FireControl.velocityY(timeline, i); regVelStep = i }
        }
        val ignW = if (t.flare) ignoresFlaresW else null
        for (k in 0 until n) {
            if (ignW != null && ignW[k]) continue
            val w = pd.weapons[k]
            val mx = sx + w.mountX * c - w.mountY * s
            val my = sy + w.mountX * s + w.mountY * c
            if (field != null) {
                // vanilla's candidates (private.java:412-433): the lead point within range + the missile's radius of the
                // mount, and within the slot's arc + 15 deg seen from the ship's centre
                val kNow = max(1f, w.inaccuracy - onTarget[k] / 15f)
                if (w.speed >= PdWeapon.BEAM_SPEED) { aim[0] = x; aim[1] = y }
                else lead(w, kNow, sx, sy, regUx, regUy, pd.shipRadius, x, y, vx, vy, mr, aim)
                val lx = aim[0] - mx; val ly = aim[1] - my
                val wr = w.range + mr
                if (lx * lx + ly * ly > wr * wr) continue
                if (w.arc < 360f && abs(shortestRotation(facing + w.slotAngle, angleOf(aim[0] - sx, aim[1] - sy))) > w.arc / 2f + 7.5f) continue
                addCandidate(t, k, x, y, vx, vy, ax, ay, mx, my, facing)
                continue
            }
            val dx = x - mx; val dy = y - my
            val extra = if (aitPd && fadeOf != null) max(0f, fadeOf[k]) * 0.75f else 0f
            val wr = w.range + extra + mr
            if (dx * dx + dy * dy > wr * wr) continue
            if (w.arc < 360f && abs(shortestRotation(facing + w.slotAngle, angleOf(dx, dy))) > w.arc / 2f + 7.5f) continue
            addCandidate(t, k, x, y, vx, vy, ax, ay, mx, my, facing)
        }
    }

    private var regVelStep = -1
    private var regUx = 0f
    private var regUy = 0f

    private fun addCandidate(t: Track, k: Int, x: Float, y: Float, vx: Float, vy: Float, ax: Float, ay: Float, mx: Float,
                             my: Float, facing: Float) {
        if (cCount == cK.size) {
            cTrack = cTrack.copyOf(cCount * 2); cK = cK.copyOf(cCount * 2); cData = cData.copyOf(cCount * 2 * STRIDE)
        }
        cTrack[cCount] = t; cK[cCount] = k
        val o = cCount * STRIDE
        cData[o] = x; cData[o + 1] = y; cData[o + 2] = vx; cData[o + 3] = vy; cData[o + 4] = ax; cData[o + 5] = ay
        cData[o + 6] = mx; cData[o + 7] = my; cData[o + 8] = facing
        cCount++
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
            if (field != null) fireShot(k, t, at * STRIDE, s, sx, sy, ux, uy, free)
            else fireAt(k, t, at * STRIDE, s, sx, sy, ux, uy, free)
        }
        // a burst beam fires its whole burst: the ticks it has left go along its turret wherever that points
        if (field != null) for (k in 0 until n) if (burstLeft[k] > 0 && tickedAt[k] != s) beamTick(k, s, burstPer[k])
    }

    /**
     * Weapon [k]'s fire at its missile in step [s], per shot ([field]): its turret slews toward vanilla's lead point
     * (private.java:612-637: the aim check is against the lead point, within 0.75 x the missile's radius / its distance
     * rad), and once aimed and ready it fires one shot along the turret's angle within its spread (a uniform roll) at
     * its speed plus the ship's velocity; a beam casts a ray each step (a burst beam's burst over its window).
     */
    private fun fireShot(k: Int, t: Track, o: Int, s: Int, sx: Float, sy: Float, ux: Float, uy: Float, free: Boolean) {
        val w = pd.weapons[k]
        val x = cData[o]; val y = cData[o + 1]
        val mx = cData[o + 6]; val my = cData[o + 7]; val facing = cData[o + 8]
        val kNow = max(1f, w.inaccuracy - onTarget[k] / 15f)
        if (w.speed >= PdWeapon.BEAM_SPEED) { aim[0] = x; aim[1] = y }
        else lead(w, kNow, sx, sy, ux, uy, pd.shipRadius, x, y, cData[o + 2], cData[o + 3], t.missileRadius, aim)
        val dx = aim[0] - mx; val dy = aim[1] - my
        val d = max(1f, sqrt(dx * dx + dy * dy))
        val bearing = shortestRotation(facing, angleOf(dx, dy))
        val turn = shortestRotation(turret[k], bearing)
        val tw0 = gunTwin?.get(k) ?: -1
        val g0 = gun
        val cycling = if (g0 != null && tw0 >= 0) g0.cycling(tw0) else onTarget[k] > 0f
        val maxTurn = TurretRate.now(w.turnRate, w.idleTurnRate, cycling) * DT
        turret[k] = normalizeAngle(turret[k] + turn.coerceIn(-maxTurn, maxTurn))
        val aimed = abs(shortestRotation(turret[k], bearing)) <= max(0.75f * t.missileRadius / d * RAD_TO_DEG, 0.5f)
        wasAimed[k] = aimed
        if (!aimed || burstLeft[k] > 0) return
        // in range to fire (private.java:624-637): the lead point within range + its radius (vanilla takes 0.4 x the
        // radius off a no-fade weapon's range past 300 su: a few su, left out)
        if (d > w.range + t.missileRadius) return
        val perSec = fluxOf?.get(k) ?: w.fluxPerSecond
        val g = gate
        if (perSec > 0f && g != null && (!free || !g.affords(perSec * DT))) return
        val v = gun; val tw = gunTwin?.get(k) ?: -1
        var secs = DT
        // the twin's recoil spread as a share of its max (PdWeapon.spread is the max, hardpoints halved)
        var spread = w.spread
        if (v != null && tw >= 0) {
            val dis = v.disabled
            if (dis != null && tw < dis.size && dis[tw]) return
            secs = v.pdShot(tw)
            if (secs <= 0f) return
            val ms = maxSpread?.get(k) ?: 0f
            if (ms > 0f) spread = w.spread * (v.pdSpread / ms).coerceIn(0f, 1f)
        }
        val pa = perAmmo?.get(k) ?: 0f
        if (pa > 0f) secs = pa
        val flux = perSec * secs
        if (flux > 0f && g != null) { if (!g.affords(flux)) return; g.spend(flux) }
        val fd = shotDamage?.get(k) ?: 0f
        if (fd > 0f) firedRow?.invoke()?.let { row -> if (s < row.size) row[s] += fd }
        onTarget[k] += DT
        val dmg = w.dps * secs
        if (w.speed >= PdWeapon.BEAM_SPEED) {
            val win = burstWindow?.get(k) ?: 0f
            if (win > 0f) {
                val ticks = max(1, kotlin.math.round(win / DT).toInt())
                burstLeft[k] = ticks; burstPer[k] = dmg / ticks
                beamTick(k, s, burstPer[k])
            } else beamTick(k, s, dmg)
            return
        }
        val f = field!!
        val u = org.starficz.combataitweaks.sim.vanilla.roll01((seed.toLong() shl 24) + (k.toLong() shl 16) + s * 7919L +
            shotSeq++ * 104729L, shotSalt)
        val ang = (facing + turret[k] + (u - 0.5f) * spread) * DEG_TO_RAD
        val c = kotlin.math.cos(ang); val sn = kotlin.math.sin(ang)
        val t0 = (s + 1) * DT
        // a flak shell bursts at its range's end (ProximityFuseAI: isFading); a plain shot flies on through its fade
        val fade = if (w.fuseRange > 0f) 0f else fadeRangeOf?.get(k) ?: 0f
        f.add(mx, my, ux + c * w.speed, uy + sn * w.speed, t0, t0 + (w.range + fade) / w.speed, dmg,
            kindOf?.get(k) ?: DamageKind.FRAGMENTATION.ordinal, owner, src, w.fuseRange, w.fuseRadius, wid?.get(k),
            t0 + w.range / w.speed, tailOf?.get(k) ?: 0f)
    }

    /** A beam tick of [dmg] from weapon [k] along its turret at step [s] ([PdShots.addBeam]). */
    private fun beamTick(k: Int, s: Int, dmg: Float) {
        val w = pd.weapons[k]
        tickedAt[k] = s
        if (burstLeft[k] > 0) burstLeft[k]--
        val facing = timeline.facing[s]
        val c = kotlin.math.cos(facing * DEG_TO_RAD); val sn = kotlin.math.sin(facing * DEG_TO_RAD)
        val mx = timeline.x[s] + w.mountX * c - w.mountY * sn
        val my = timeline.y[s] + w.mountX * sn + w.mountY * c
        val a = (facing + turret[k]) * DEG_TO_RAD
        field!!.addBeam(mx, my, kotlin.math.cos(a), kotlin.math.sin(a), w.range, dmg, owner, wid?.get(k), (s + 1) * DT)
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
        val pa = perAmmo?.get(k) ?: 0f
        if (pa > 0f) secs = pa
        val flux = perSec * secs
        if (flux > 0f && g != null) { if (!g.affords(flux)) return; g.spend(flux) }
        val fd = shotDamage?.get(k) ?: 0f
        if (fd > 0f) firedRow?.invoke()?.let { row -> if (s < row.size) row[s] += fd }
        onTarget[k] += DT
        val kNow = max(1f, w.inaccuracy - onTarget[k] / 15f)
        val p = hitChance(w, kNow, mx, my, sx, sy, ux, uy, pd.shipRadius, x, y, cData[o + 2], cData[o + 3], cData[o + 4],
            cData[o + 5], t.missileRadius, out)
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
        private const val STRIDE = 9
        /** A PD projectile's own radius, added to the missile's. */
        const val SHOT_RADIUS = 5f
        private val EMPTY = FloatArray(0)

        /**
         * Vanilla's lead point for [w] at a missile at (x, y) moving (vx, vy), from a ship at (sx, sy) moving (ux, uy)
         * (translation of obfuscated code, see the class comment): out = the aim point.
         */
        fun lead(w: PdWeapon, k: Float, sx: Float, sy: Float, ux: Float, uy: Float, shipRadius: Float, x: Float, y: Float,
                 vx: Float, vy: Float, radius: Float, out: FloatArray) {
            val rvx = vx - ux; val rvy = vy - uy
            val cx = x - sx; val cy = y - sy
            val cd = max(1e-3f, sqrt(cx * cx + cy * cy))
            val d = max(0f, cd - (shipRadius + radius) * 0.75f)
            val closing = -(cx * rvx + cy * rvy) / cd
            var denom = k * (closing + w.speed)
            if (denom <= 10f) denom = 20f
            var t = d / denom
            t = ((d - k * closing * t) / denom).coerceIn(0f, 10f)
            out[0] = x + rvx * t; out[1] = y + rvy * t
        }

        /**
         * The chance one shot from [w] (fired from its mount (mx, my) on a ship at (sx, sy) moving at (ux, uy)) hits a
         * missile at (x, y) with velocity (vx, vy), acceleration (ax, ay) and [radius], aimed with lead inaccuracy
         * [k]. out[0] = seconds until it gets there.
         */
        fun hitChance(
            w: PdWeapon, k: Float, mx: Float, my: Float, sx: Float, sy: Float, ux: Float, uy: Float, shipRadius: Float,
            x: Float, y: Float, vx: Float, vy: Float, ax: Float, ay: Float, radius: Float, out: FloatArray,
        ): Float {
            val rvx = vx - ux; val rvy = vy - uy
            // turret tracking: the missile's angular rate seen from the mount
            val px = x - mx; val py = y - my
            val d2 = max(1f, px * px + py * py)
            val omega = abs(px * rvy - py * rvx) / d2 * RAD_TO_DEG
            val track = if (omega <= w.turnRate) 1f else w.turnRate / omega
            if (w.speed >= PdWeapon.BEAM_SPEED) { out[0] = 0f; return track }

            // vanilla's lead point, from the ship's centre (translation of obfuscated code, see the class comment)
            val aim = FloatArray(2)
            lead(w, k, sx, sy, ux, uy, shipRadius, x, y, vx, vy, radius, aim)
            val aimX = aim[0]; val aimY = aim[1]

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
            val r = radius + SHOT_RADIUS
            val spreadR = w.speed * tc * tan(w.spread / 2f * DEG_TO_RAD)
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
        aitPd = aitActive, fadeOf = fadeOf, rollSalt = rollSalt,
        field = if (Tuning.pdPerShot != 0f) shotField.pd else null, owner = a.owner, src = a.index, shotSalt = pdShotSalt)
    if (Tuning.pdPerShot != 0f) {
        shotField.pd.fires += fire
        // the turret where the capture found it (vanilla's one turret: the gun twin's aim)
        for (q in pd.weapons.indices) twinOf(pd.weapons[q]).let { k -> if (k >= 0) fire.startTurret(q, ws[k].angle) }
    }
    fire.ignoresFlares = pdIgnoresFlares(a.shooter)
    if (pd.weapons.any { it.ignoresFlares == 1 }) fire.ignoresFlaresW = BooleanArray(pd.weapons.size) { pd.weapons[it].ignoresFlares == 1 }
    if (Tuning.pdTail != 0f) fire.tailOf = FloatArray(pd.weapons.size) { q -> twinOf(pd.weapons[q]).let { k ->
        if (k >= 0 && ws[k].mode == FireMode.PROJECTILE && ws[k].missile == null)
            ShotTail.of(ws[k].weaponId, pd.weapons[q].speed, ws[k].projLength, ws[k].projWidth,
                pd.weapons[q].spawnType.ifEmpty { ws[k].spawnType }) else 0f } }
    fire.wid = Array(pd.weapons.size) { q -> twinOf(pd.weapons[q]).let { k -> if (k >= 0) ws[k].weaponId else null } }
    fire.kindOf = IntArray(pd.weapons.size) { q -> twinOf(pd.weapons[q]).let { k -> if (k >= 0) ws[k].kind.ordinal else DamageKind.FRAGMENTATION.ordinal } }
    fire.fadeRangeOf = FloatArray(pd.weapons.size) { q -> twinOf(pd.weapons[q]).let { k -> if (k >= 0) max(0f, ws[k].fadeRange) else 0f } }
    fire.maxSpread = FloatArray(pd.weapons.size) { q -> twinOf(pd.weapons[q]).let { k -> if (k >= 0) max(0f, ws[k].spread) else 0f } }
    fire.burstWindow = FloatArray(pd.weapons.size) { q ->
        twinOf(pd.weapons[q]).let { k -> if (k >= 0 && ws[k].mode == FireMode.BURST_BEAM) burstBeamWindow(ws[k]) else 0f }
    }
    if (g != null) {
        val twin = IntArray(ws.size) { -1 }
        for (q in pd.weapons.indices) { val k = twinOf(pd.weapons[q]); if (k >= 0) twin[k] = q }
        g.pdTwin = twin; g.pdFire = fire
        fire.gun = g.volley; fire.gunTwin = IntArray(pd.weapons.size) { q -> twinOf(pd.weapons[q]) }
        fire.perAmmo = FloatArray(pd.weapons.size) { q ->
            twinOf(pd.weapons[q]).let { k -> if (k >= 0) pdPerAmmo(ws[k]) else 0f }
        }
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
/**
 * A burst beam's firing window (s): its raw ramp-up + burst when captured (trackers/E.java:62-99 burst mode, RC7),
 * else the spec's burst duration; per-shot PD spreads the burst's damage over it, a tick per step.
 */
internal fun burstBeamWindow(w: SimWeapon): Float =
    max(DT, if (w.beamBurst > 0f) w.rampUp + w.beamBurst else w.burstDuration)

/** [PdFire.perAmmo] of a PD weapon's gun twin [w]: 1 / ammo per second for a non-beam with regenerating ammo, else 0. */
internal fun pdPerAmmo(w: SimWeapon): Float =
    if (w.mode != FireMode.BEAM && w.ammo >= 0 && w.ammoPerSecond > 0f) 1f / w.ammoPerSecond else 0f

/**
 * Whether [sh]'s PD skips flares (private.java:409-410, RC7): its captured pd_ignores_flares >= 1 (Integrated Point
 * Defense AI, Terminator Core); not captured: Integrated Point Defense AI's best target leading stands in.
 */
internal fun pdIgnoresFlares(sh: SimShooter?): Boolean {
    if (sh == null) return false
    return if (sh.pdIgnoresFlares >= 0f) sh.pdIgnoresFlares >= 1f else sh.pdBestLeading
}
