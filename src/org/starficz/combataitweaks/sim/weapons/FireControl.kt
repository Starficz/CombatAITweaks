package org.starficz.combataitweaks.sim.weapons

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.*

/** A target's live shield for autofire's effective radius ([FireControl.effRadius]). */
interface ShieldView {
    /** World facing of the shield at step i (the latest known), NaN when it is down. */
    fun facing(i: Int): Float
    /** Its arc now (degrees). */
    fun arc(): Float
}

/** A shooter's flux as its weapons see it: whether it can fire at all this step, and what it can afford. */
interface FluxGate {
    /** Venting or overloaded: nothing fires. */
    fun silenced(): Boolean
    /** Whether [cost] more flux stays within the max. */
    fun affords(cost: Float): Boolean
    fun spend(cost: Float)
    /** Flux level (0..1) and the flux still free under the max, for fire discipline ([FireDiscipline]). */
    fun level(): Float
    fun available(): Float
    /** Hard flux level (0..1) and whether the shield is up: vanilla's hard-flux autofire mode ([FireDiscipline]). */
    fun hardLevel(): Float = 0f
    fun shieldUp(): Boolean = false
}

/**
 * A shooter's own flux budget, apart from its defences (plan §5.6): it dissipates down to its hard flux, and the
 * shooter is silent while venting or overloaded at the snapshot.
 */
class ShooterFlux(
    private val shooter: SimShooter,
    /** Flux its weapons spend per step, recorded here when given. */
    private val spent: FloatArray? = null,
    /** A vent in the run (the commit plan): silent from [ventFrom] until [ventUntil], all flux gone after it. */
    private val ventFrom: Float = NEVER,
    private val ventUntil: Float = NEVER,
) : FluxGate {
    private var flux = shooter.flux
    private var floor = shooter.hardFlux
    /** The shooter's time mult this step (a phase ship's changes as it cloaks; [VanillaSim] sets it). */
    var timeMult = shooter.timeMult
    private var time = 0f
    private var step = 0

    /** Moves to step [i]: dissipation over the step, before its weapons fire. */
    fun tick(i: Int, stepSpan: Int = 1) {
        step = i
        time = (i + stepSpan) * DT
        if (time >= ventUntil) floor = 0f
        flux = if (time >= ventFrom && time < ventUntil) 0f.also { floor = 0f }
               else max(floor, flux - shooter.dissipation * DT * stepSpan * timeMult)
    }

    override fun silenced() = time < shooter.silenceTime ||
        (time >= ventFrom && time < ventUntil)
    override fun affords(cost: Float) = flux + cost <= shooter.maxFlux
    override fun spend(cost: Float) {
        flux += cost
        if (spent != null) spent[step] += cost
    }
    override fun level() = flux / shooter.maxFlux.coerceAtLeast(1f)
    override fun available() = shooter.maxFlux - flux
}

/**
 * Fires every hostile shooter's weapons at one target along one branch's timelines (plan §6.1 and §5.6).
 *
 * Step i covers the time up to (i + 1) * DT and uses the poses of frame i. A weapon starts a burst when the target
 * is in range and inside its arc, its turret is on target, it has ammo and its ship can afford the flux and isn't
 * venting or overloaded. Projectile damage is scaled by the chance the spread cone hits the target; beams deliver
 * ticks every 0.1 s. Guided missiles are launched into [launched] for the missile simulation.
 *
 * Also the target of a [Volley]: then a shooter's weapons engage it only on the steps autofire picks it.
 */
class FireControl(
    val target: SimDefense,
    internal val targetOwner: Int,
    val targetTimeline: Timeline,
    /** Where its hits come from; null: new ones (hits kept past the run). */
    private val pool: Scratch? = null,
) {
    private val steps = targetTimeline.steps

    val hits = ArrayList<Hit>()
    val launched = ArrayList<InFlightMissile>()

    /** A fighter target that is dead (until its carrier replaces it): no weapon picks it. */
    var gone = false

    /** The target's live shield (the vanilla sim sets it); null: the snapshot's shield state, fixed. */
    var shield: ShieldView? = null

    /** The target's live flux gate (the vanilla sim sets it, for `AttackRules`); null: snapshot flux. */
    var targetGate: FluxGate? = null

    /** The target is phased this step (the vanilla sim sets it): autofire holds most weapons ([Gunnery]). */
    var phasedNow = false

    /**
     * The hull's ellipse (OO0O.super(Vector2f, OoOO, boolean), OO0O.java:3321-3381, RC7), one semi-axis pair per
     * quadrant: along the facing min(sprite height / 2, collision radius) moved by the sprite centre's offset (the
     * front or the back half, by the side the point is on), across that x width / height moved by the sideways offset.
     * The sprite comes from the armor grid ([spriteFromGrid]); without a grid, the collision radius and 0.6 of it,
     * centred.
     */
    private val semiFront: Float
    private val semiBack: Float
    private val semiLeft: Float
    private val semiRight: Float
    /** Upper bound on [effRadius] from any direction (shield radius or largest hull semi-axis, + 10). */
    internal val maxEffR: Float
    init {
        val a = target.armor
        val sp = if (a != null) spriteFromGrid(a) else null
        if (sp != null) {
            val (front, back, left, right) = sp
            val h = front + back; val w = left + right
            val half = min(h / 2f, target.collisionRadius)
            // var27 / var28: the sprite centre's offsets from the sprite's middle (centre y from the back, x from the left)
            val offY = h / 2f - back; val offX = w / 2f - left
            val across = half * w / h
            semiFront = max(1f, half + offY); semiBack = max(1f, half - offY)
            semiLeft = max(1f, across - offX); semiRight = max(1f, across + offX)
        } else {
            val len = max(1f, target.collisionRadius); val wid = max(1f, 0.6f * target.collisionRadius)
            semiFront = len; semiBack = len; semiLeft = wid; semiRight = wid
        }
        maxEffR = max(target.hitRadius, max(max(semiFront, semiBack), max(semiLeft, semiRight))) + 10f
    }
    private var facingStep = -1
    private var facingCos = 1f
    private var facingSin = 0f

    /**
     * Vanilla's effective radius of this target seen from (fx, fy) at step [i] (OO0O.super(Vector2f, OoOO, true),
     * OO0O.java:3297-3381, RC7): its shield radius + 10 when the shield is up and covers that point, else the hull
     * ellipse's radius toward it + 10. Autofire's range, arc and aim tests and the hit use it; the sim used
     * the shield radius for all (an unshielded frigate is ~0.5 of it), then the armor grid's ellipse (~2.5 cells
     * larger each way: a Grendel's arbalests fired at another 30-50 su past their reach).
     */
    fun effRadius(fx: Float, fy: Float, i: Int, withShield: Boolean = true): Float {
        val tx = targetTimeline.x[i]; val ty = targetTimeline.y[i]
        val dx = fx - tx; val dy = fy - ty
        return effRadiusDelta(dx, dy, sqrt(dx * dx + dy * dy), i, withShield)
    }

    /** [effRadius] given already-computed relative vector ([dx], [dy]) = (from - target) and its length [d]. */
    internal fun effRadiusDelta(dx: Float, dy: Float, d: Float, i: Int, withShield: Boolean = true): Float {
        if (d < 1e-3f) return target.hitRadius + 10f
        if (withShield && shieldCoversAt(dx, dy, i)) return target.hitRadius + 10f
        if (facingStep != i) {
            val f = targetTimeline.facing[i] * DEG_TO_RAD
            facingCos = cos(f); facingSin = sin(f); facingStep = i
        }
        val c = (dx * facingCos + dy * facingSin) / d
        val s = (dy * facingCos - dx * facingSin) / d
        val l = if (c >= 0f) semiFront else semiBack
        val w = if (s > 0f) semiLeft else semiRight
        return l * w / sqrt((w * c) * (w * c) + (l * s) * (l * s)) + 10f
    }

    /** [effRadius] given relative vector ([dx], [dy]) = (from - target) without precomputed sqrt: skips sqrt when shielded. */
    internal fun effRadiusFromDelta(dx: Float, dy: Float, i: Int): Float {
        val d2 = dx * dx + dy * dy
        if (d2 < 1e-6f) return target.hitRadius + 10f
        if (shieldCoversAt2(dx, dy, d2, i)) return target.hitRadius + 10f
        val d = sqrt(d2)
        if (facingStep != i) {
            val f = targetTimeline.facing[i] * DEG_TO_RAD
            facingCos = cos(f); facingSin = sin(f); facingStep = i
        }
        val c = (dx * facingCos + dy * facingSin) / d
        val s = (dy * facingCos - dx * facingSin) / d
        val l = if (c >= 0f) semiFront else semiBack
        val w = if (s > 0f) semiLeft else semiRight
        return l * w / sqrt((w * c) * (w * c) + (l * s) * (l * s)) + 10f
    }

    /** Per-step shield facing/arc cache (enabled by VanillaSim where shield state is fixed during fireStep/hitStep). */
    internal var shieldCacheOn = false
    private var shStep = -1
    private var shFacing = Float.NaN
    private var shHalfArc = 0f
    private var shCos = 1f
    private var shSin = 0f
    private var shSignedCosHi = 2f
    private var shSignedCosLo = -2f

    /** Whether this target's shield is up at step [i] and covers relative vector ([rx], [ry]) from its centre. */
    fun shieldCoversAt(rx: Float, ry: Float, i: Int): Boolean = shieldCoversAt2(rx, ry, rx * rx + ry * ry, i)

    private fun shieldCoversAt2(rx: Float, ry: Float, r2: Float, i: Int): Boolean {
        if (target.shield == ShieldKind.NONE) return false
        if (shieldCacheOn) {
            if (shStep != i) {
                val sv = shield
                val f = if (sv != null) sv.facing(i) else if (target.shieldOn) targetTimeline.facing[i] + target.shieldOffset else Float.NaN
                val ha = (if (sv != null) sv.arc() else target.shieldActiveArc) * 0.5f
                shFacing = f
                shHalfArc = ha
                if (!f.isNaN() && ha < 180f) {
                    val fr = f * DEG_TO_RAD
                    shCos = cos(fr); shSin = sin(fr)
                    if (ha > 0.2f) {
                        val cHi = cos((ha - 0.2f) * DEG_TO_RAD)
                        shSignedCosHi = cHi * abs(cHi)
                    } else shSignedCosHi = 2f
                    if (ha < 179.8f) {
                        val cLo = cos((ha + 0.2f) * DEG_TO_RAD)
                        shSignedCosLo = cLo * abs(cLo)
                    } else shSignedCosLo = -2f
                }
                shStep = i
            }
            val sf = shFacing
            if (sf.isNaN()) return false
            val halfArc = shHalfArc
            if (halfArc >= 180f) return true
            if (r2 > 1e-6f) {
                val dot = rx * shCos + ry * shSin
                val dot2 = dot * abs(dot)
                if (dot2 >= r2 * shSignedCosHi) return true
                if (dot2 <= r2 * shSignedCosLo) return false
            }
            return abs(shortestRotation(sf, angleOf(rx, ry))) <= halfArc
        }
        val sv = shield
        val sf = if (sv != null) sv.facing(i) else if (target.shieldOn) targetTimeline.facing[i] + target.shieldOffset else Float.NaN
        if (sf.isNaN()) return false
        val halfArc = (if (sv != null) sv.arc() else target.shieldActiveArc) * 0.5f
        return halfArc >= 180f || abs(shortestRotation(sf, angleOf(rx, ry))) <= halfArc
    }

    /** The collision radius toward (fx, fy) at step [i]: [effRadius] without the AI's pad (shield circle or hull ellipse). */
    fun collisionRadius(fx: Float, fy: Float, i: Int): Float = effRadius(fx, fy, i) - AI_PAD

    /** Hull collision radius toward (fx, fy) at step [i] without vanilla's +10 pad (fighters: [SimDefense.collisionRadius]). */
    fun hullRadius(fx: Float, fy: Float, i: Int): Float =
        if (target.hullClass == HullClass.FIGHTER) target.collisionRadius else effRadius(fx, fy, i, withShield = false) - 10f

    /**
     * Shots aimed at this target blocked by hostile fighters on the line of fire (the vanilla sim): the share that
     * gets through for a shooter of [owner] at (fromX, fromY) in step i; null: none.
     */
    var blocking: ((owner: Int, fromX: Float, fromY: Float, i: Int) -> Float)? = null

    /** Hostile missiles on the line of fire take shots and beam ticks aimed at this target ([MissileScreen]); null: none. */
    internal var screen: MissileScreen? = null
    /** [VanillaSimParams.realRolls]: each projectile hits or misses on a roll of its chance under this salt; null: expected damage. */
    internal var rollSalt: Int? = null
    private var rollSeq = 0L

    /**
     * One use of the shooter's damage-dealing system at step [i], if this target is inside its threat range and arc
     * then: its hit is recorded and true returned. The caller keeps the uses and the cycle (the vanilla sim spends
     * them on whichever ship the shooter closes on).
     */
    fun systemHit(shooter: SimShooter, timeline: Timeline, i: Int): Boolean {
        val sys = shooter.systemThreat ?: return false
        if (shooter.owner == targetOwner || shooter.shipId == target.shipId) return false
        val time = (i + 1) * DT
        val sx = timeline.x[i]; val sy = timeline.y[i]
        val dx = targetTimeline.x[i] - sx; val dy = targetTimeline.y[i] - sy
        val dist = sqrt(dx * dx + dy * dy)
        if (dist > sys.range + target.hitRadius) return false
        if (sys.arc < 360f && abs(shortestRotation(timeline.facing[i] + sys.angle, angleOf(dx, dy))) > sys.arc / 2f) return false
        val vsSize = shooter.damageVsSize.getOrElse(target.hullClass.ordinal) { 1f }
        val instant = sys.speed >= 10000f
        val travel = if (instant) 0f else max(0f, dist - target.hitRadius) / max(sys.speed, 1f)
        hits += pool.hit(
            time = time + travel, damage = sys.damage * vsSize, hitStrength = sys.damage * vsSize,
            emp = sys.emp * vsSize, kind = sys.kind,
            delivery = if (instant) Delivery.PROJECTILE else Delivery.MISSILE,
            softFlux = false, conservative = false, fromX = sx, fromY = sy, sourceId = shooter.shipId,
        )
        // a travelling system shot is in flight on the field until it lands (counted as a missile's: no size test)
        if (!instant && dist > 1e-3f) shots?.let { f ->
            f.add(sx, sy, dx / dist * sys.speed, dy / dist * sys.speed, time, time + travel, shooter.owner,
                f.srcOf(shooter.shipId), sys.damage, sys.emp, sys.kind, ShotField.FROM_MISSILE)
        }
        if (instant) (untracedHits ?: java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Hit, Boolean>())
            .also { untracedHits = it }).add(hits[hits.size - 1])
        return true
    }

    /** Instant system hits (EMP emitter arcs) made this run: the trace records them with no source (`del` E). */
    private var untracedHits: MutableSet<Hit>? = null

    /**
     * Whether [h] is a hit the trace attributes to no shooter: an instant system's EMP arc ([systemHit]; the trace's
     * `del` E with `src` null, vv-capture6: Omen and Shade landed 3.4x and 1.9x real by them). The replay's landed
     * leaves it out on both sides; raw on the target keeps it, as the trace's raw does.
     */
    fun untraced(h: Hit): Boolean = untracedHits?.contains(h) == true

    /** Beams deal their damage in 0.1 s ticks (engine time). */
    internal fun beamTick(
        w: SimWeapon, st: Gunnery.WeaponState, shooter: SimShooter, time: Float,
        mx: Float, my: Float, dist: Float, onTarget: Boolean, vsSize: Float, timeMult: Float = shooter.timeMult,
        dtEngine: Float = DT,
    ) {
        st.beamTick += dtEngine
        if (st.beamTick < BEAM_TICK - 1e-4f) return
        val tick = st.beamTick
        st.beamTick = 0f
        if (!onTarget) return
        var pass = 1f
        screen?.let { sc ->
            val i = ((time / DT).roundToInt() - 1).coerceIn(0, steps - 1)
            pass = sc.beam(shooter.owner, i, mx, my, targetTimeline.x[i], targetTimeline.y[i], w.damage * timeMult * tick)
        }
        if (pass <= 0f) return
        val perSecond = timeMult * vsSize
        val travel = if (w.speed > 0f) dist / w.speed else 0f
        hits += pool.hit(
            time = time + travel,
            damage = w.damage * perSecond * tick,
            hitStrength = w.damage * vsSize,
            emp = w.emp * perSecond * tick,
            kind = w.kind, delivery = Delivery.BEAM, softFlux = w.softFlux, conservative = w.conservative,
            fromX = mx, fromY = my, sourceId = shooter.shipId,
        )
    }

    /**
     * Damage each shooter fired at this target per step, projectiles and missiles (on target or not), when set: the
     * detached runner's fire audit against the trace's fire records. Null in the game.
     */
    var firedBy: HashMap<String, FloatArray>? = null

    /** The detached runner's per-shot audit ([FireAudit]); null in the game. */
    var audit: FireAudit? = null

    /** [shoot]'s geometry inputs, set by the caller first (no per-shot allocation): effective radius, velocities. */
    internal var effR = 0f
    internal var shooterVx = 0f
    internal var shooterVy = 0f
    internal var targetVx = 0f
    internal var targetVy = 0f
    /** The shooting weapon's spread now (its tracker; -1: its max). */
    internal var shotSpread = -1f

    internal fun shoot(
        w: SimWeapon, shooter: SimShooter, timeline: Timeline, i: Int, time: Float,
        mx: Float, my: Float, worldAngle: Float, dist: Float, onTarget: Boolean, vsSize: Float,
    ) {
        var firedDamage = 0f
        SimDebug.ship?.let { pre -> if (shooter.shipId.startsWith(pre)) SimDebug.firedByWeapon.getOrPut(w) { FloatArray(2) }.let {
            it[0] += 1f; it[1] += w.damage * vsSize } }
        firedBy?.let { m ->
            // as the trace's fire records count it (TraceRecorder: each projectile's damageAmount when it spawns): no
            // damage-vs-hull-size bonus (applied on the hit), and a MIRV's warheads when they split ([MissileSim.split]),
            // not the parent at launch (2026-11-23: a Pegasus' damage-to-capitals 1.2 and its Hydras shot down
            // before splitting were 20-35 % of its fire excess)
            val mirv = w.missile?.mirv
            firedDamage = if (mirv != null) mirv.numShots * mirv.sub.damage else w.damage
            val row = m.getOrPut(shooter.shipId) { FloatArray(steps) }
            if (mirv == null) row[i] += w.damage
        }
        val missile = w.missile
        // unguided rockets and torpedoes fly too (straight, from the launch angle): they can miss a target that moves
        // off the line, be shot down and run out of flight (2026-11-17; they used to land like a gun shot, always)
        if (missile != null) {
            val isGuided = w.mode == FireMode.GUIDED_MISSILE || (missile.maxTurnRate > 0f &&
                (missile.aiType == "MISSILE" || missile.aiType == "MIRV" || missile.aiType == "HEATSEEKER" ||
                    missile.aiType == "CIRCLE_TARGET" || missile.aiType == "MISSILE_TWO_STAGE_SECOND_UNGUIDED" ||
                    missile.dem != null))
            val info = boosted(w, shooter, if (isGuided) missile else straight(missile))
            val vx = velocityX(timeline, i); val vy = velocityY(timeline, i)
            val a = worldAngle * DEG_TO_RAD
            launched += InFlightMissile(
                x = mx, y = my,
                vx = vx + cos(a) * info.launchSpeed, vy = vy + sin(a) * info.launchSpeed,
                facing = normalizeAngle(worldAngle), angularVelocity = 0f, owner = shooter.owner,
                damage = w.damage * vsSize, emp = w.emp * vsSize, kind = w.kind, softFlux = w.softFlux,
                info = info, flightTime = -time, targetId = target.shipId, conservative = w.conservative,
                sourceId = shooter.shipId, spawnX = mx, spawnY = my, friendlyFire = w.missileFf,
                spreadAim = w.hint(WeaponHint.MISSILE_SPREAD), weaponId = w.weaponId,
            )
            audit?.shot(w, shooter, target.shipId, i, firedDamage, dist, onTarget, 1f, null, launched[launched.size - 1])
            return
        }
        if (!onTarget) {
            audit?.shot(w, shooter, target.shipId, i, firedDamage, dist, false, 0f, null, null)
            recordShot(w, shooter, time, mx, my, worldAngle, -1f)
            return
        }
        // where the shot goes (v3.5 4c): it leaves the mount along the barrel at its speed plus the ship's velocity
        // (BallisticProjectile inherits it); against the target moving on at its velocity, the closest approach is the
        // miss, and the share of the spread cone (uniform across) that passes within effR of the centre lands. Vanilla
        // aims at a partial lead (k > 1: OO0O.java:3103-3183) within 0.75 effR, so crossing targets and the cone's edge
        // miss; the sim used to land every aimed shot whose cone covered the shield circle (row 4/6/7 of the audit).
        // the collision radius: vanilla's +10 on the effective radius is the AI's aim and range pad, not the hull's
        // or the shield's extent (a frigate's flank is ~20-30 % wider with it)
        val r = max(1f, effR - AI_PAD)
        val px = mx - targetTimeline.x[i]; val py = my - targetTimeline.y[i]
        val a = worldAngle * DEG_TO_RAD
        val wx = cos(a) * w.speed + shooterVx - targetVx; val wy = sin(a) * w.speed + shooterVy - targetVy
        val w2 = max(1e-3f, wx * wx + wy * wy)
        val tc = (-(px * wx + py * wy) / w2).coerceIn(0f, max(0.05f, w.range / max(1f, w.speed) * 1.2f))
        val qx = px + wx * tc; val qy = py + wy * tc
        val miss = sqrt(qx * qx + qy * qy)
        val spreadR = w.speed * tc * tan((if (shotSpread >= 0f) shotSpread else w.spread) / 2f * DEG_TO_RAD)
        var chance = if (spreadR < 1f) { if (miss <= r) 1f else 0f }
            else max(0f, min(miss + r, spreadR) - max(miss - r, -spreadR)) / (2f * spreadR)
        // the hostile missiles it meets on the way to the target take it first
        screen?.let { sc ->
            chance *= sc.projectile(shooter.owner, i, mx, my, cos(a) * w.speed + shooterVx, sin(a) * w.speed + shooterVy,
                tc, tan((if (shotSpread >= 0f) shotSpread else w.spread) / 2f * DEG_TO_RAD), w.damage)
        }
        if (chance <= 0f) {
            audit?.shot(w, shooter, target.shipId, i, firedDamage, dist, false, 0f, null, null)
            recordShot(w, shooter, time, mx, my, worldAngle, -1f)
            return
        }
        blocking?.let { chance *= it(shooter.owner, mx, my, i) }
        rollSalt?.let { salt ->
            val u = org.starficz.combataitweaks.sim.vanilla.roll01((shooter.shipId.hashCode().toLong() shl 32) +
                target.shipId.hashCode() * 31L + i * 7919L + rollSeq++ * 104729L, salt)
            if (u >= chance) {
                audit?.shot(w, shooter, target.shipId, i, firedDamage, dist, false, 0f, null, null)
                recordShot(w, shooter, time, mx, my, worldAngle, -1f)
                return
            }
            chance = 1f
        }
        // it reaches the rim before the closest approach
        val travel = if (w.speed > 0f) max(0f, tc - sqrt(max(0f, r * r - miss * miss)) / sqrt(w2)) else 0f
        hits += pool.hit(
            time = time + travel,
            damage = w.damage * vsSize * chance,
            hitStrength = w.damage * vsSize,
            emp = w.emp * vsSize * chance,
            kind = w.kind,
            delivery = Delivery.PROJECTILE,
            softFlux = w.softFlux, conservative = w.conservative,
            fromX = mx, fromY = my, sourceId = shooter.shipId,
        )
        audit?.shot(w, shooter, target.shipId, i, firedDamage, dist, true, chance, hits[hits.size - 1], null)
        // in flight until it lands (an expected hit under half: it flies on, as it mostly does)
        recordShot(w, shooter, time, mx, my, worldAngle, if (chance >= 0.5f) time + travel else -1f)
    }

    /** The field's projectiles in flight ([ShotField]); null: not kept (a sink outside the vanilla sim). */
    internal var shots: ShotField? = null

    /**
     * Records a projectile [shoot] fired on the field ([shots]): from the mount at its speed along [worldAngle] plus the
     * shooter's velocity, until [end] (its impact), or (-1) its range. Its damage is the weapon's, without the
     * damage-vs-size bonus of the ship it was aimed at (vanilla applies that on the hit).
     */
    private fun recordShot(w: SimWeapon, shooter: SimShooter, time: Float, mx: Float, my: Float, worldAngle: Float, end: Float) {
        val f = shots ?: return
        if (w.speed <= 0f) return
        val a = worldAngle * DEG_TO_RAD
        val src = f.srcOf(shooter.shipId)
        f.add(mx, my, cos(a) * w.speed + shooterVx, sin(a) * w.speed + shooterVy, time,
            if (end >= 0f) end else time + ShotField.rangeLife(w.range, w.speed), shooter.owner, src, w.damage, w.emp,
            w.kind, if (src == ShotField.FIGHTER_SRC) ShotField.NO_FF else 0)
    }

    /** A zeroed per-step array: from the scratch when there is one (valid for this run only). */
    private fun floats(): FloatArray = pool?.floats(steps) ?: FloatArray(steps)

    /** Per launching weapon: its missiles' flight model with the shooter's missile max speed bonus (built once). */
    private var boostedInfo: java.util.IdentityHashMap<SimWeapon, MissileInfo>? = null

    /**
     * [m] at the shooter's missile max speed, health, engine, and range bonuses (Missile.java:237-301): spec
     * values are captured unmodified, missiles in flight already have their own.
     */
    private fun boosted(w: SimWeapon, shooter: SimShooter, m: MissileInfo): MissileInfo {
        fun isIdentity(b: Bonus) = b === Bonus.NONE || (b.percent == 0f && b.flat == 0f && b.mult == 1f)
        val sb = shooter.missileSpeed
        val hb = shooter.missileHealth
        val legacyEccm = sb.percent >= 25f &&
            isIdentity(shooter.missileAccel) && isIdentity(shooter.missileTurnRate) &&
            isIdentity(shooter.missileTurnAccel) && isIdentity(shooter.missileRange)
        val ab = if (legacyEccm) ECCM_ACCEL else shooter.missileAccel
        val trb = if (legacyEccm) ECCM_TURN_RATE else shooter.missileTurnRate
        val tab = if (legacyEccm) ECCM_TURN_ACCEL else shooter.missileTurnAccel
        val rb = if (legacyEccm) ECCM_RANGE else shooter.missileRange
        if (isIdentity(sb) && isIdentity(hb) && isIdentity(ab) && isIdentity(trb) && isIdentity(tab) && isIdentity(rb)) return m
        val map = boostedInfo ?: java.util.IdentityHashMap<SimWeapon, MissileInfo>().also { boostedInfo = it }
        return map.getOrPut(w) { m.withBoost(sb, hb, ab, trb, tab, rb) }
    }

    companion object {
        /**
         * The sprite's extent from the ship's centre (front, back, left, right) recovered from its armor grid: vanilla
         * lays the grid out as ceil(extent / cell) + 2 cells on each side of the centre (ship/B.java:55-62, RC7), so
         * each extent is its side's cells less 2.5 (to within half a cell). Null when the grid has no size.
         */
        fun spriteFromGrid(a: ArmorInfo): FloatArray? {
            val cell = sqrt(a.axisIX * a.axisIX + a.axisIY * a.axisIY)
            if (a.width <= 0 || a.height <= 0 || cell <= 0f) return null
            var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for (u in 0..1) for (v in 0..1) {
                val x = a.originX + u * a.width * a.axisIX + v * a.height * a.axisJX
                val y = a.originY + u * a.width * a.axisIY + v * a.height * a.axisJY
                minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
            }
            val pad = GRID_PAD_CELLS * cell; val least = 0.5f * cell
            return floatArrayOf(max(least, maxX - pad), max(least, -minX - pad), max(least, maxY - pad), max(least, -minY - pad))
        }
        /** Vanilla's armor grid margin: 2 cells past the cell holding each sprite edge, half a cell on average. */
        const val GRID_PAD_CELLS = 2.5f
        const val BEAM_TICK = 0.1f
        /** OO0O.java:3297-3381 (RC7): the effective radius' pad over the shield radius or the hull ellipse. */
        const val AI_PAD = 10f

        private val ECCM_ACCEL = Bonus(percent = 150f)
        private val ECCM_TURN_RATE = Bonus(percent = 50f)
        private val ECCM_TURN_ACCEL = Bonus(percent = 150f)
        private val ECCM_RANGE = Bonus(mult = 0.8f)

        private val straightInfo = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<MissileInfo, MissileInfo>())

        /** [m] without turning: an unguided rocket's flight. */
        fun straight(m: MissileInfo): MissileInfo = straightInfo.getOrPut(m) {
            MissileInfo(maxSpeed = m.maxSpeed, acceleration = m.acceleration, maxTurnRate = 0f, turnAcceleration = 0f,
                launchSpeed = m.launchSpeed, maxFlightTime = m.maxFlightTime, flameoutTime = m.flameoutTime,
                fadeTime = m.fadeTime, armingTime = m.armingTime, noCollisionWhileFading = m.noCollisionWhileFading,
                reduceDamageWhileFading = m.reduceDamageWhileFading, isMine = m.isMine, mineRange = m.mineRange,
                mirv = m.mirv, dem = m.dem, hitpoints = m.hitpoints, radius = m.radius, aiType = m.aiType,
                flameoutCollides = m.flameoutCollides, dudChance = m.dudChance, mineTrigger = m.mineTrigger, mineDelay = m.mineDelay,
                shieldBonus = m.shieldBonus, spriteW = m.spriteW, spriteH = m.spriteH, hullId = m.hullId)
        }

        /** Velocity at frame [i] from the timeline's positions. */
        fun velocityX(timeline: Timeline, i: Int): Float = velocity(timeline.x, timeline.steps, i)
        fun velocityY(timeline: Timeline, i: Int): Float = velocity(timeline.y, timeline.steps, i)

        private fun velocity(v: FloatArray, steps: Int, i: Int): Float = when {
            steps < 2 -> 0f
            i <= 0 -> (v[1] - v[0]) / DT
            else -> (v[i] - v[i - 1]) / DT
        }
    }
}

/**
 * Shots left in the burst under way at the snapshot. The capture's [SimWeapon.shotsLeftInBurst] is
 * floor(getBurstFireTimeRemaining / burstDelay) + 1, but vanilla's burst time remaining is already (burst size - shots
 * fired) x burst delay (translation of obfuscated code: ship/A/J.getBurstFireTimeRemaining over the weapon's fire
 * tracker, trackers/_c87: the first shot leaves as the burst starts and the counter counts it), so the capture counts
 * one shot too many: 5 of 5 left on a firing Annihilator pod, which can't be. capture13 (decision-log spawn times):
 * weapons firing at the snapshot shot 1,614 times in the sim's first second against 1,406 in the game.
 */
internal fun burstShotsLeft(w: SimWeapon): Int = (w.shotsLeftInBurst - 1).coerceAtLeast(1)

/**
 * Seconds to the next shot of a projectile burst under way at the snapshot: the capture's [SimWeapon.burstNextShot]
 * (from the fire tracker's burst-delay timer, trackers/B.java:148-151 + D.java, RC7; ship time, live rate of fire
 * included). Older snapshots: its expected value, half the delay (getCooldownRemaining reads 0 mid-burst,
 * ship/A/J.java:1003-1011). capture13: guided launchers firing at the snapshot 383 -> 328 first-second launches (game 329).
 */
internal fun burstStartTimer(w: SimWeapon): Float =
    if (w.phase == WeaponPhase.FIRING && w.mode != FireMode.BEAM && w.mode != FireMode.BURST_BEAM)
        (if (w.burstNextShot >= 0f) w.burstNextShot else w.burstDelay * 0.5f)
    else w.phaseTimeLeft

/**
 * The angle offset of the barrel that fires this shot, then the next barrel (translation of obfuscated code:
 * Weapon.fireProjectile, O0oO.java:300-337, and the spec's offsets by slot and next index, _c76.java:88-110, RC7):
 * each shot leaves at the weapon's angle + its barrel's offset ([SimWeapon.angleOffsets]), barrels in order.
 * 0 without offsets (older snapshots).
 */
internal fun barrelOffset(w: SimWeapon, st: Gunnery.WeaponState): Float {
    val o = w.angleOffsets
    if (o.isEmpty()) return 0f
    val k = st.barrel % o.size
    st.barrel = (k + 1) % o.size
    return o[k]
}

/**
 * Vanilla autofire's lead time (OO0O.java:3103-3183, RC7; [Gunnery.leadFor]): the [gap] (centre distance less 0.75 x
 * both radii) over k x ([closing] + shot [speed]) (20 when <= 10), shortened by the closing speed once, capped at 10 s.
 * k ([acc]) = 1 is a true lead. Shared with CAT's facing ([org.starficz.combataitweaks.plan.Facing]).
 */
fun leadTime(gap: Float, closing: Float, speed: Float, acc: Float): Float {
    var denom = (closing + speed) * acc
    if (denom <= 10f) denom = 20f
    val t = gap / denom
    return ((gap - closing * acc * t) / denom).coerceIn(0f, 10f)
}

/**
 * One shooter's weapons stepped through time: turrets tracking, the fire cycle (charge, burst, cooldown, beams),
 * ammo, and the flux each shot costs from a [FluxGate]. Each step every weapon engages the [FireControl] the caller
 * names for it (or none), so one shooter can spread its weapons over several targets ([Volley]).
 */
class Gunnery(
    private val shooter: SimShooter,
    private val timeline: Timeline,
    /** Use the shooter's system whenever it is ready and a weapon it boosts could fire ([SystemClock]): enemies. */
    autoUseSystem: Boolean = false,
    /** The shooter's collision radius (vanilla's lead measures from it); <= 0: its farthest mount. */
    shipRadius: Float = 0f,
    /** Its aim accuracy (Ship.getAimAccuracy) when the snapshot has none; <= 0: vanilla's default for no ship, 1.5. */
    aimFallback: Float = 0f,
    /** AI Tweaks `AutofireAI` ballistic lead, hit-range check, stabilization and 0.93 flux hold. */
    private val aitLead: Boolean = false,
    /** Whether the shooter has a shield (`holdFireIfOverfluxed` exempts shieldless ships). */
    private val hasShield: Boolean = false,
    /** AI Tweaks `AttackRules` (`avoidPhased`, `conservePDAmmo`, needler anti-shield, strict `USE_LESS_VS_SHIELDS` + finisher beams). */
    private val aitDamageRules: Boolean = false,
    private val aitNeedlerFix: Boolean = true,
    private val aitStrictLessVsShields: Boolean = true,
    private val aitFinisherBeams: Boolean = false,
    /** AI Tweaks `HighEnergyFocus` system AI (`VanillaInfo.aitHef`). */
    private val aitHef: Boolean = false,
    /** AI Tweaks `SyncFire` staggered firing mode (`SyncFire.kt`). */
    private val aitStagger: Boolean = false,
    private val staggerThreshold: Float = 4.5f,
) {
    internal class SyncState(val count: Int, var lastAttack: Float)

    object MissileTarget {
        /**
         * Whether a guided missile of [w] flies at its shooter's target rather than the weapon's: vanilla's MissileAI
         * (ai/missile/MissileAI.java:47-66, RC7) takes the source's getShipTarget whenever it has one; only without one
         * does it keep the weapon's aim (its target point; nearest for ANTI_FTR). Fighters only ([fighterGun]): a
         * Swarmer on a Talon or Broadsword aimed at fighters 0.54 of the time in the sim, 0.38 in reality (0.47 with
         * this). For ships the same rule moved Swarmers 0.24 -> 0.20 (real 0.18) but made raw, hull and landed per-ship
         * error worse (Mora, Atlas Mk.II), so ships keep the weapon's target until their ship target is checked.
         */
        fun missileFliesAtShipTarget(w: SimWeapon, fighterGun: Boolean): Boolean {
            val m = w.missile ?: return false
            return fighterGun && m.aiType == "MISSILE" && w.mode == FireMode.GUIDED_MISSILE
        }
    }

    internal class WeaponState(w: SimWeapon) {
        var phase = w.phase
        var timeLeft = burstStartTimer(w)
        var shotsLeft = if (w.phase == WeaponPhase.FIRING) burstShotsLeft(w) else 0
        var angle = w.angle
        var ammo = w.ammo
        // the reload under way at the snapshot, in ammo (one chunk of reloadSize per full progress)
        var ammoAccrued = w.reloadProgress.coerceIn(0f, 1f) * (if (w.reloadSize > 0f) w.reloadSize else 1f)
        var beamTick = 0f
        /** The barrel that fires next ([barrelOffset]; the game's index isn't captured: the first). */
        var barrel = 0
        /** Last step: in range, in arc and aimed at its target (vanilla's fire test, private.java:612-667). */
        var onTarget = false
        /** Its target, and its time on it (private.java:76-94: seconds firing, reset on a new target or 3 s idle). */
        var sinkRef: FireControl? = null
        var firingFor = 0f
        var idleFor = 0f
        /** AI Tweaks `onTargetTime`: seconds barrel hit target continuously (`stabilizeOnTarget`). */
        var onTargetTime = 0f
        /** AI Tweaks `SyncFire` state shared by weapons of the same `weaponId` on this ship. */
        var sync: SyncState? = null
        var syncIdleSteps = 0
        var syncInSync = w.phase != WeaponPhase.READY
        var syncPrevRof = 1f
        /** A continuous beam's brightness (0..1). */
        var level = if (w.mode == FireMode.BEAM && w.phase == WeaponPhase.FIRING) 1f else 0f
        /** The spread tracker's spread now (trackers/J.java); the max when unknown. */
        var spread = if (w.minSpread >= 0f && w.spreadNow >= 0f) w.spreadNow else w.spread
        /** Deferred turret-turn step accumulated while skipping deep-cooldown aim passes. */
        var turretSkip = 0
    }

    /** Weapons the damage model has disabled this step (index as [SimShooter.weapons]); null: none. */
    var disabled: BooleanArray? = null
    /** A multiplier on every hit this shooter lands (a carrier's targeting feed on its fighters: TargetingFeedStats). */
    var damageMult = 1f

    /** Weapon [k] disabled now: by the damage model ([disabled]) or captured disabled ([SimWeapon.disabledFor]). */
    fun isDisabled(k: Int, time: Float): Boolean {
        val dis = disabled
        return (dis != null && k < dis.size && dis[k]) || time < weapons[k].disabledFor
    }
    /** Seconds (ship time) the shooter has been silenced (venting, overloaded) without a break. */
    private var silentFor = 0f

    private val weapons = shooter.weapons
    private val states = Array(weapons.size) { WeaponState(weapons[it]) }
    init {
        if (aitStagger && staggerThreshold > 0f) initAitSync()
    }

    private fun initAitSync() {
        val byId = HashMap<String, ArrayList<Int>>()
        for (k in weapons.indices) {
            val w = weapons[k]
            if (!w.aitAutofire || w.group < 0 || w.weaponId.isEmpty()) continue
            if (w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) continue
            if (w.missile != null || w.weaponClass == WeaponClass.MISSILE) continue
            byId.getOrPut(w.weaponId) { ArrayList() } += k
        }
        for (ks in byId.values) {
            if (ks.size < 2) continue
            var last = -100f
            for (k in ks) {
                val w = weapons[k]
                val age = when (w.phase) {
                    WeaponPhase.READY -> -1f
                    WeaponPhase.CHARGING -> max(0f, w.chargeUp - w.phaseTimeLeft)
                    WeaponPhase.FIRING -> w.chargeUp + max(0, w.burstSize - burstShotsLeft(w)) * w.burstDelay
                    WeaponPhase.COOLDOWN -> w.chargeUp + max(0, w.burstSize - 1) * w.burstDelay + max(0f, w.cooldown - w.phaseTimeLeft)
                }
                if (age >= 0f) last = max(last, -age)
            }
            val sync = SyncState(ks.size, last)
            for (k in ks) states[k].sync = sync
        }
    }
    /** The shooter's time mult this step (a phase ship's changes as it cloaks; [VanillaSim] sets it via [Volley]). */
    var timeMult = shooter.timeMult
    private val dtShip get() = DT * timeMult
    private val maxRange = shooter.maxRange
    private val clock = shooter.system?.takeIf { weapons.any { w -> w.boost != null } }?.let { SystemClock(it, autoUseSystem) }
    /** Whether the system was on in the last step. */
    private var systemOn = false
    /** The weapons the system strengthens, the ship's radius (its farthest mount, a proxy), the last centre distance. */
    private val boosted: IntArray = run {
        var n = 0
        for (k in weapons.indices) if (weapons[k].boost?.strengthens == true) n++
        if (n == 0) EMPTY_INTS else IntArray(n).also { a ->
            var j = 0; for (k in weapons.indices) if (weapons[k].boost?.strengthens == true) a[j++] = k
        }
    }
    /**
     * The weapons the weapon-boost AI weighs (R.java:85-110): the spec's weapon types (a spec without a list: none,
     * any range: [boostAnyType]); older snapshots: the ones the system strengthens.
     */
    private val boostTypes = shooter.system?.weaponTypes ?: -1
    private val boostAnyType = boostTypes >= 0 && (boostTypes and WeaponTypes.ANY) != 0
    private val boostAi: IntArray = if (boostTypes < 0) boosted
        else if (boostAnyType) EMPTY_INTS
        else {
            var n = 0
            for (k in weapons.indices) if (WeaponTypes.has(boostTypes, weapons[k].weaponClass, false)) n++
            if (n == 0) EMPTY_INTS else IntArray(n).also { a ->
                var j = 0; for (k in weapons.indices) if (WeaponTypes.has(boostTypes, weapons[k].weaponClass, false)) a[j++] = k
            }
        }
    private var lastSystemDist = Float.NaN
    private val mountRadius = weapons.maxOfOrNull { sqrt(it.mountX * it.mountX + it.mountY * it.mountY) } ?: 0f
    private val hefActiveDur = shooter.system?.let { max(0.5f, (it.onTime - it.chargeUp - it.chargeDown) * shooter.timeMult) } ?: 2f


    /**
     * Vanilla's weapon-boost system AI (system/R.java:46-134, RC7; accelerated ammo feeder, high energy focus), every
     * [SYSTEM_EVAL_STEPS] steps (vanilla: 0.25-0.5 s): not while silenced (overloaded, venting) or above 0.9 flux; over
     * the weapons it strengthens, use it when the target is within their longest range and closing (> 5 per s), or
     * within half that range, unless it is the last of several charges; or when half their weight (S 1, M 2, L 7; x2
     * STRIKE, x0.5 beams) is firing. The target is the ship AI's ([shipSink]); distances centre to centre less 0.75 x
     * both collision radii. Before v3.5 4b the sim used it whenever a weapon it strengthens could fire (n65-n67 audit row 3).
     */
    /**
     * The lidar array (LidarArrayStats, system/X.java, RC7; ship_systems.csv: charge-up 3.25, active 5, down 1): by its AI
     * type (LIDAR_ARRAY: a mod's lidar too); older snapshots without it by id, or by its x3 fire rate and range boost.
     */
    private val lidar = shooter.system?.let { s -> if (s.aiType.isNotEmpty()) s.aiType == "LIDAR_ARRAY" else s.id == "lidararray" ||
        (s.id.isEmpty() && weapons.any { w -> w.boost?.let { it.rof > 2.9f && it.range > 1.3f } == true }) } == true
    /** Lidar: the weapons that may fire while it is on: hardpoint, non-beam, ballistic or energy (LidarArrayStats.apply). */
    private val lidarOk = BooleanArray(weapons.size) { k -> weapons[k].let { w -> w.hardpoint &&
        w.mode != FireMode.BEAM && w.mode != FireMode.BURST_BEAM &&
        (w.weaponClass == WeaponClass.BALLISTIC || w.weaponClass == WeaponClass.ENERGY) } }
    private val lidarIn = shooter.system?.chargeUp?.takeIf { it > 0f } ?: LIDAR_CHARGE_UP
    /** The ship's own target (the lidar AI's), set by [Volley] each step; null: none. */
    var shipSink: FireControl? = null
    private var lidarLastDist = Float.NaN

    /**
     * The lidar array's AI (system/X.java:61-152, RC7), every 0.25-0.5 s: not silenced, a visible ship target, flux <=
     * 0.9; over its hardpoint non-beam ballistic/energy weapons: use it when over half are aimed within 5 deg of the
     * target and in their boosted range (distance less half its radius and the target's hull radius) while closing (> 5),
     * or over half have it within 0.85 x that range.
     */
    private fun wantsLidar(i: Int, gate: FluxGate, sx: Float, sy: Float, sf: Float): Boolean {
        if (gate.silenced() || gate.level() > 0.9f) return false
        val t = shipSink ?: run { lidarLastDist = Float.NaN; return false }
        val tx = t.targetTimeline.x[i]; val ty = t.targetTimeline.y[i]
        val dx = tx - sx; val dy = ty - sy
        val d = length(dx, dy)
        val closing = !lidarLastDist.isNaN() && (lidarLastDist - d) / (SYSTEM_EVAL_STEPS * DT) > 5f
        lidarLastDist = d
        val edge = d - 0.5f * ownRadius - t.effRadius(sx, sy, i, withShield = false)
        val bearing = shortestRotation(sf, angleOf(dx, dy))
        var total = 0; var aimedIn = 0; var near = 0
        for (k in weapons.indices) {
            if (!lidarOk[k]) continue
            total++
            val w = weapons[k]
            val r = w.range * (w.boost?.range ?: 1f)
            if (abs(shortestRotation(states[k].angle, bearing)) <= 5f && edge < r) { aimedIn++; if (edge < 0.85f * r) near++ }
        }
        if (total == 0) return false
        return (aimedIn * 2 > total && closing) || near * 2 > total
    }

    /** AI Tweaks `HighEnergyFocus.shouldTriggerHEF` (`HighEnergyFocus.kt:41-125`). */
    private fun wantsAitHef(
        i: Int, c: SystemClock, gate: FluxGate, sinkOf: (Int) -> FireControl?, sx: Float, sy: Float,
    ): Boolean {
        if (gate.silenced()) return false
        val tEnd = (i + 1) * DT
        var largest = -1
        var anyReady = false
        for (k in weapons.indices) {
            val w = weapons[k]
            if (w.group < 0 || w.weaponClass != WeaponClass.ENERGY || isDisabled(k, tEnd)) continue
            if (w.size > largest) largest = w.size
            if (cooldownLeft(k) <= 0f) anyReady = true
        }
        if (largest < 0 || !anyReady) return false
        val sf = timeline.facing[i]
        val cosF = cos(sf * DEG_TO_RAD); val sinF = sin(sf * DEG_TO_RAD)
        var baseNonPd = 0f
        var hefDps = 0f
        var largestFiring = false
        for (k in weapons.indices) {
            val w = weapons[k]
            if (w.group < 0 || w.weaponClass != WeaponClass.ENERGY || isDisabled(k, tEnd)) continue
            val base = aitPeakDps(w, hefActiveDur) * (if (w.size == largest) 2f else 1f)
            if (!w.pd) baseNonPd += base
            val mult = aitHefMult(k, w, sinkOf(k), i, sx, sy, cosF, sinF)
            if (mult > 0f) {
                hefDps += base * mult
                if (w.size == largest) largestFiring = true
            }
        }
        if (hefDps <= 0f || hefDps < 0.5f * baseNonPd) return false
        return if (c.lastCharge(i * DT)) largestFiring else true
    }

    private fun aitHefMult(
        k: Int, w: SimWeapon, sink: FireControl?, i: Int, sx: Float, sy: Float, cosF: Float, sinF: Float,
    ): Float {
        if (sink == null || sink.gone || sink.phasedNow) return 0f
        if (w.aitAutofire && !states[k].onTarget && !(i == 0 && cycling(k))) return 0f
        if (!cycling(k)) return 0f
        if (w.cooldown > hefActiveDur && cooldownLeft(k) > 0.5f) return 0f
        if (w.pd) return 0.25f
        if (sink.target.hullClass == HullClass.FIGHTER) return 0.25f
        if (w.kind != DamageKind.HIGH_EXPLOSIVE && w.kind != DamageKind.KINETIC) return 1f
        val mx = sx + w.mountX * cosF - w.mountY * sinF
        val my = sy + w.mountX * sinF + w.mountY * cosF
        val shHit = sink.shieldCoversAt(mx - sink.targetTimeline.x[i], my - sink.targetTimeline.y[i], i)
        return when (w.kind) {
            DamageKind.HIGH_EXPLOSIVE -> if (!shHit) 2f else 0f
            DamageKind.KINETIC -> if (shHit) 2f else 0f
            else -> 1f
        }
    }

    /** AI Tweaks `WeaponHandle.peakDPS(duration)`. */
    private fun aitPeakDps(w: SimWeapon, dur: Float): Float {
        val isBurst = w.mode == FireMode.BURST_BEAM || (w.mode != FireMode.BEAM && w.burstSize > 1)
        val burstDur = when (w.mode) {
            FireMode.BEAM -> 0f
            FireMode.BURST_BEAM -> w.burstDuration + (w.rampUp + w.rampDown) * 2f / 3f
            else -> max(0, w.burstSize - 1) * w.burstDelay
        }
        val cycleDur = aitCycleDuration(w)
        val cycleDmg = when (w.mode) {
            FireMode.BEAM -> w.damage
            FireMode.BURST_BEAM -> w.damage * w.burstDuration
            else -> w.damage * max(1, w.burstSize)
        }
        val bursts = if (!isBurst || cycleDur <= dur) floor(dur / max(0.01f, cycleDur)).coerceAtLeast(1f)
            else (dur / max(0.01f, burstDur)).coerceAtMost(1f)
        var d = bursts * cycleDmg
        if (w.ammo >= 0) d *= 0.5f
        if (w.kind == DamageKind.FRAGMENTATION) d *= 0.25f
        return d
    }

    private fun wantsSystem(i: Int, gate: FluxGate, sinkOf: (Int) -> FireControl?, sx: Float, sy: Float): Boolean {
        val c = clock ?: return false
        if (lidar) return wantsLidar(i, gate, sx, sy, timeline.facing[i])
        if (aitHef) return wantsAitHef(i, c, gate, sinkOf, sx, sy)
        if (boosted.isEmpty() || gate.silenced() || gate.level() > 0.9f) return false
        // the ship AI's own target (BasicShipAI.java:401-433, RC7: its target, passed to R.java as var4), not a
        // weapon's: the sim used the first boosted weapon's autofire target, any nearer ship it was shooting at
        val sink = shipSink ?: run { lastSystemDist = Float.NaN; return false }
        val d = length(sink.targetTimeline.x[i] - sx, sink.targetTimeline.y[i] - sy)
        // vanilla takes the instantaneous closing speed (OO0O.java:400-409, RC7); the distance change since the last
        // evaluation tested the same on capture13 (Sunder / Hammerhead uses and every field within noise, 2026-11-24)
        val closing = !lastSystemDist.isNaN() && (lastSystemDist - d) / (SYSTEM_EVAL_STEPS * DT) > 5f
        lastSystemDist = d
        var maxR = 0f; var total = 0f; var firing = 0f
        for (k in boostAi) {
            val w = weapons[k]
            maxR = max(maxR, w.range)
            var wt = when (w.size) { 2 -> 2f; 3 -> 7f; else -> 1f }
            if (w.strike) wt *= 2f
            if (w.mode == FireMode.BEAM) wt *= 0.5f
            total += wt
            if (cycling(k) && (w.cooldown < 1f || cooldownLeft(k) <= 0f)) firing += wt
        }
        // R.java:85-118: no weapon of its types, no use; no range among them (a spec without a list), 100,000
        if (boostTypes >= 0) {
            if (boostAi.isEmpty() && !boostAnyType) return false
            if (maxR <= 0f) maxR = 100000f
        }
        // R.java:124-125: less 0.75 x both collision radii (the sim had the farthest mount and the target's hit radius)
        val edge = d - 0.75f * (ownRadius + sink.target.collisionRadius)
        val last = c.lastCharge(i * DT)
        return (maxR >= edge && closing && !last) || (0.5f * maxR >= edge && !last) || (firing > 0f && firing >= 0.5f * total)
    }

    private val ownRadius = if (shipRadius > 0f) shipRadius else mountRadius
    /** Ship.getAimAccuracy (2 - the autofire aim stat): vanilla's lead inaccuracy before time on target and bonuses. */
    private val aimAccuracy = when {
        shooter.aimAccuracy > 0f -> shooter.aimAccuracy
        aimFallback > 0f -> aimFallback
        else -> 1.5f
    }

    // the current sink's geometry (prepareSink): its centre, velocity relative to the shooter, gap and closing speed
    private var sSx = 0f; private var sSy = 0f
    private var sTx = 0f; private var sTy = 0f
    private var sRvx = 0f; private var sRvy = 0f
    internal fun relVx(): Float = sRvx
    internal fun relVy(): Float = sRvy
    private var sGap = 0f; private var sClosing = 0f
    private var prepSink: FireControl? = null; private var prepStep = -1
    private var prepSx = Float.NaN; private var prepSy = Float.NaN
    // the shooter's velocity this step
    private var svx = 0f; private var svy = 0f; private var svStep = -1
    // aimWeapon's results (no allocation)
    private var aMx = 0f; private var aMy = 0f; private var aDist = 0f
    private var aInRange = false; private var aInArc = false; private var aAimed = false
    /** [leadFor]'s result. */
    internal var leadX = 0f
    internal var leadY = 0f

    /** The geometry of [sink] at step [i] from the shooter at (sx, sy), for [leadFor] and its hits ([FireControl.shoot]). */
    internal fun prepareSink(sink: FireControl, i: Int, sx: Float, sy: Float) {
        if (prepSink === sink && prepStep == i && prepSx == sx && prepSy == sy) return
        prepSink = sink; prepStep = i; prepSx = sx; prepSy = sy
        if (svStep != i) { svx = FireControl.velocityX(timeline, i); svy = FireControl.velocityY(timeline, i); svStep = i }
        sSx = sx; sSy = sy
        val tl = sink.targetTimeline
        sTx = tl.x[i]; sTy = tl.y[i]
        val tvx = FireControl.velocityX(tl, i); val tvy = FireControl.velocityY(tl, i)
        sRvx = tvx - svx; sRvy = tvy - svy
        val cx = sTx - sx; val cy = sTy - sy
        val cd = max(1e-3f, sqrt(cx * cx + cy * cy))
        sGap = max(0f, cd - 0.75f * (ownRadius + sink.target.collisionRadius))
        sClosing = -(cx * sRvx + cy * sRvy) / cd
        sink.shooterVx = svx; sink.shooterVy = svy; sink.targetVx = tvx; sink.targetVy = tvy
    }

    private fun aitAccFor(w: SimWeapon, st: WeaponState): Float {
        val tot = if (w.pd && !w.strike && shooter.pdBestLeading) 10000f else st.firingFor
        return max(1f, aimAccuracy - (w.accBonus + tot / 15f))
    }

    /**
     * Autofire's aim point for weapon [k] on the prepared sink into [leadX], [leadY]. When [aitLead] and
     * [SimWeapon.aitAutofire], uses AI Tweaks' exact quadratic intercept from ([mx], [my]) (beams: current position);
     * else vanilla's OO0O.java:3103-3183 approximation.
     */
    internal fun leadFor(k: Int, w: SimWeapon, mx: Float = sSx, my: Float = sSy) {
        val st = states[k]
        if (aitLead && w.aitAutofire) {
            if (w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) {
                leadX = sTx; leadY = sTy; return
            }
            val spd = max(1f, w.speed * aitAccFor(w, st))
            val rvx = sRvx / spd; val rvy = sRvy / spd
            val px = sTx - mx; val py = sTy - my
            val d = solveSmallestNonNegQuad(rvx * rvx + rvy * rvy - 1f, 2f * (px * rvx + py * rvy), px * px + py * py)
            val t = if (d.isNaN()) 10f else min(10f, d / spd)
            leadX = sTx + sRvx * t; leadY = sTy + sRvy * t
            return
        }
        val tot = if (w.pd && shooter.pdBestLeading) 10000f else st.firingFor
        var acc = aimAccuracy
        if (tot > 0f) acc = max(1f, acc - tot / 15f)
        acc = max(1f, acc - w.accBonus)
        val speed = if (w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) max(w.speed, 10000f) else w.speed
        val t = leadTime(sGap, sClosing, speed, acc)
        leadX = sTx + sRvx * t; leadY = sTy + sRvy * t
    }

    private fun aimWeapon(k: Int, w: SimWeapon, st: WeaponState, sink: FireControl, i: Int, sf: Float, cosF: Float,
                          sinF: Float, on: Boolean, dtS: Float) {
        if (aitLead && w.aitAutofire) { aimWeaponAit(k, w, st, sink, i, sf, cosF, sinF, on, dtS); return }
        val sx = timeline.x[i]; val sy = timeline.y[i]
        val mx = sx + w.mountX * cosF - w.mountY * sinF
        val my = sy + w.mountX * sinF + w.mountY * cosF
        leadFor(k, w, mx, my)
        val dx = leadX - mx; val dy = leadY - my
        val dist = max(1f, sqrt(dx * dx + dy * dy))
        val boost = w.boost
        val rangeNow = w.range * (if (on && boost != null) boost.range else 1f)
        val localBearing = shortestRotation(sf, angleOf(dx, dy))
        val offSlot = shortestRotation(w.slotAngle, localBearing)
        // the turret tracks the aim point within its arc
        val desired = w.slotAngle + offSlot.coerceIn(-w.arc / 2f, w.arc / 2f)
        val turn = shortestRotation(st.angle, desired)
        // the idle turret's 5x (vanilla's tracker rate: TurretRate)
        val turnMult = 1 + st.turretSkip
        st.turretSkip = 0
        val maxTurn = TurretRate.now(w.turnRate, w.idleTurnRate, st.phase != WeaponPhase.READY) * dtS * turnMult
        st.angle = normalizeAngle(st.angle + turn.coerceIn(-maxTurn, maxTurn))
        aMx = mx; aMy = my; aDist = dist
        // Exact fast path: beyond rangeNow + maxEffR, aInRange is guaranteed false (and effR / aInArc / aAimed are unused)
        if (dist > rangeNow + sink.maxEffR) {
            aInRange = false; aInArc = false; aAimed = false
            return
        }
        // effR from this mount (OO0O.super(mount, target, true), private.java:624), skipping sqrt when shielded
        val effR = sink.effRadiusFromDelta(mx - sTx, my - sTy, i)
        sink.effR = effR
        val tol = 0.75f * effR / dist * RAD_TO_DEG
        // every weapon without a projectile fade range (O0oO.getProjectileFadeRange: fade time x speed; beams 0), not
        // beams only; older snapshots: beams
        val noFade = if (w.fadeRange >= 0f) w.fadeRange <= 0f else (w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM)
        aInRange = dist <= rangeNow + effR - (if (noFade && rangeNow > 300f) 0.4f * effR else 0f)
        aInArc = w.noAim || abs(offSlot) <= w.arc / 2f + tol
        aAimed = w.noAim || abs(shortestRotation(st.angle, localBearing)) <= tol
    }

    /** AI Tweaks `AutofireAI.advance` / `analyzeHit` / `isHitInRange` / `stabilizeOnTarget`. */
    private fun aimWeaponAit(k: Int, w: SimWeapon, st: WeaponState, sink: FireControl, i: Int, sf: Float, cosF: Float,
                             sinF: Float, on: Boolean, dtS: Float) {
        val sx = timeline.x[i]; val sy = timeline.y[i]
        val mx = sx + w.mountX * cosF - w.mountY * sinF
        val my = sy + w.mountX * sinF + w.mountY * cosF
        leadFor(k, w, mx, my)
        val dx = leadX - mx; val dy = leadY - my
        val dist = max(1f, sqrt(dx * dx + dy * dy))
        val effR = sink.effRadius(mx, my, i)
        sink.effR = effR
        val localBearing = shortestRotation(sf, angleOf(dx, dy))
        val offSlot = shortestRotation(w.slotAngle, localBearing)
        val rangeNow = w.range * (if (on && w.boost != null) w.boost.range else 1f)
        val desired = w.slotAngle + offSlot.coerceIn(-w.arc / 2f, w.arc / 2f)
        val turn = shortestRotation(st.angle, desired)
        val maxTurn = TurretRate.now(w.turnRate, w.idleTurnRate, st.phase != WeaponPhase.READY) * dtS
        st.angle = normalizeAngle(st.angle + turn.coerceIn(-maxTurn, maxTurn))
        aMx = mx; aMy = my; aDist = dist
        if (w.noAim) {
            aInArc = true; aAimed = true
            aInRange = dist <= rangeNow + effR
            st.onTargetTime += dtS
            return
        }
        val rad = (sf + st.angle) * DEG_TO_RAD
        val ux = cos(rad); val uy = sin(rad)
        val px = mx - sTx; val py = my - sTy
        val isBeam = w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM
        val spd = if (isBeam) 1f else max(1f, w.speed * aitAccFor(w, st))
        val vx = if (isBeam) ux else ux - sRvx / spd
        val vy = if (isBeam) uy else uy - sRvy / spd
        var hitShield = false
        var hitDist = Float.NaN
        if (sink.target.shield != ShieldKind.NONE) {
            val sr = sink.target.hitRadius
            if (px * px + py * py <= sr * sr && sink.shieldCoversAt(px, py, i)) {
                hitShield = true; hitDist = 0f
            } else {
                val sd = solveSmallestNonNegQuad(vx * vx + vy * vy, 2f * (px * vx + py * vy),
                    px * px + py * py - sr * sr)
                if (!sd.isNaN() && sink.shieldCoversAt(px + vx * sd, py + vy * sd, i)) {
                    hitShield = true; hitDist = sd
                }
            }
        }
        if (hitDist.isNaN()) {
            val hr = max(1f, sink.hullRadius(mx, my, i))
            hitDist = if (px * px + py * py <= hr * hr) 0f else solveSmallestNonNegQuad(
                vx * vx + vy * vy, 2f * (px * vx + py * vy), px * px + py * py - hr * hr)
        }
        val hasHit = !hitDist.isNaN()
        aInArc = abs(offSlot) <= w.arc / 2f + effR / dist * RAD_TO_DEG
        val conserve = w.ammo >= 0 || w.mode == FireMode.BURST_BEAM || w.cooldown > 5f
        val maxR = if (conserve || hitShield) rangeNow else rangeNow + max(0f, w.fadeRange) * 0.33f
        aInRange = hasHit && hitDist <= maxR
        if (hasHit) {
            st.onTargetTime += dtS
            val plainBeam = w.mode == FireMode.BEAM && !conserve
            val cr = sink.target.collisionRadius
            val halfArc = if (dist <= cr) 180f else asin((cr / dist).coerceIn(0f, 1f)) * RAD_TO_DEG
            aAimed = w.pd || sink.target.hullClass == HullClass.FIGHTER || plainBeam ||
                st.onTargetTime >= min(2f, aitCycleDuration(w)) ||
                abs(shortestRotation(st.angle, localBearing)) * 2f <= halfArc
        } else {
            st.onTargetTime = 0f
            aAimed = false
        }
    }

    /** Time on target (private.java:76-94): a new target resets it; firing adds, 3 s without firing resets. */
    private fun trackTime(st: WeaponState, sink: FireControl?, dtS: Float) {
        if (sink !== st.sinkRef) { st.sinkRef = sink; st.firingFor = 0f; st.idleFor = 0f; st.onTargetTime = 0f; st.turretSkip = 0 }
        if (st.phase == WeaponPhase.FIRING || st.phase == WeaponPhase.CHARGING) { st.firingFor += dtS; st.idleFor = 0f }
        else { st.idleFor += dtS; if (st.idleFor > 3f) { st.firingFor = 0f; st.idleFor = 0f } }
    }

    /** Whether weapon [k] was in range, in arc and aimed at its target last step (vanilla keeps such a target). */
    fun onTarget(k: Int): Boolean = states[k].onTarget

    /** The turret's current aim of weapon [k], ship-local. */
    fun angle(k: Int): Float = states[k].angle

    /**
     * Whether weapon [k] is in its firing cycle (charging, firing or cooling down): vanilla's isFiring, its cooldown
     * tracker's state not IDLE (O0oO.java:1290, void.java:1012, RC7).
     */
    fun cycling(k: Int): Boolean = states[k].phase != WeaponPhase.READY

    /**
     * Weapon [k] charging or firing, cool-down left out: NOT vanilla's isFiring ([cycling] is). The fighters' manager
     * reads it where vanilla's (_c59.java:88) reads isFiring; switching it to [cycling] tested within noise on capture13.
     */
    fun firing(k: Int): Boolean = states[k].phase == WeaponPhase.FIRING || states[k].phase == WeaponPhase.CHARGING

    /** AI Tweaks `WeaponHandle.isInFiringSequence`: warmup (`CHARGING`) or non-interruptible burst (`inBurst`). */
    fun inSequence(k: Int): Boolean = states[k].phase == WeaponPhase.CHARGING || inBurst(k)

    /**
     * Weapon [k] mid-burst as AutofireManagerV2's burst guard counts it (:107-108): a burst of more than one shot under
     * way, or a burst beam firing.
     */
    fun inBurst(k: Int): Boolean = states[k].phase == WeaponPhase.FIRING &&
        (weapons[k].mode == FireMode.BURST_BEAM || (weapons[k].mode != FireMode.BEAM && weapons[k].burstSize > 1))

    /** Weapon [k]'s cooldown left (its ship's seconds; 0 when not cooling down). */
    fun cooldownLeft(k: Int): Float = states[k].let { if (it.phase == WeaponPhase.COOLDOWN) it.timeLeft else 0f }

    /**
     * Seconds left in weapon [k]'s burst (WeaponAPI.getBurstFireTimeRemaining; its ship's seconds): a burst beam's firing
     * window, a projectile burst's shots still to come at its burst delay; 0 outside a burst (continuous beams too).
     */
    fun burstLeft(k: Int): Float {
        val st = states[k]
        if (st.phase != WeaponPhase.FIRING) return 0f
        val w = weapons[k]
        return when (w.mode) {
            FireMode.BEAM -> 0f
            FireMode.BURST_BEAM -> max(0f, st.timeLeft)
            else -> if (w.burstSize <= 1) 0f else max(0f, st.timeLeft + (st.shotsLeft - 1).coerceAtLeast(0) * w.burstDelay)
        }
    }

    /** The shooter has a weapon-boost system (its clock), and whether it was on in the last step; lidar or not. */
    val hasBoostSystem: Boolean get() = clock != null
    val boostSystemOn: Boolean get() = systemOn
    /** Weapon-boost system uses started in this run. */
    val boostUses: Int get() = clock?.uses ?: 0
    val isLidar: Boolean get() = lidar

    /** Weapon [k]'s ammo now (-1: unlimited). */
    fun ammoLeft(k: Int): Int = states[k].ammo

    /**
     * A FAST_RELOAD system's use (systems/E.java:18-31, RC7): every [cls] weapon cooling down for longer than [to]
     * (not mid-burst) has [to] left. Returns how many.
     */
    fun reloadTo(types: Int, to: Float): Int {
        var n = 0
        for (k in states.indices) {
            val st = states[k]
            if (WeaponTypes.has(types, weapons[k].weaponClass, false) && st.phase == WeaponPhase.COOLDOWN && st.timeLeft > to) { st.timeLeft = to; n++ }
        }
        return n
    }

    /**
     * An AMMO_RELOAD system's use (systems/null.java:27-45, RC7): every ammo weapon of [types] ([WeaponTypes] bits)
     * below its max refilled; [baseOnly] (reloadBaseAmmoAmountOnly): by its base ammo (the weapon spec's), up to its max.
     */
    fun refill(types: Int, baseOnly: Boolean): Int {
        var n = 0
        for (k in states.indices) {
            val w = weapons[k]; val st = states[k]
            if (!WeaponTypes.has(types, w.weaponClass, false) || st.ammo < 0 || w.maxAmmo <= 0 || st.ammo >= w.maxAmmo) continue
            st.ammo = if (baseOnly && w.baseAmmo > 0) min(w.maxAmmo, st.ammo + w.baseAmmo) else w.maxAmmo
            n++
        }
        return n
    }

    /** [SimDebug]: weapon [k]'s phase, time left in it, shots left and ammo. */
    fun debugState(k: Int): String = states[k].let { "%s %.2f shots %d ammo %d".format(it.phase, it.timeLeft, it.shotsLeft, it.ammo) }

    /** Weapon [k]'s range in the last step (the system's boost when it was on). */
    fun range(k: Int): Float = weapons[k].let { w -> if (systemOn && w.boost != null) w.range * w.boost.range else w.range }

    /**
     * Runs every weapon through step [i]; [sinkOf] gives the target weapon k engages this step (null: none).
     * [enabled]: weapons switched off by fire discipline start no new shots (a burst under way finishes).
     */
    fun step(i: Int, gate: FluxGate, sinkOf: (Int) -> FireControl?, enabled: BooleanArray? = null,
             forced: BooleanArray? = null, stepSpan: Int = 1) = stepImpl(i, gate, null, null, sinkOf, enabled, forced, stepSpan)

    /** Allocation/boxing-free overload for [Volley]: reads target index directly from [current] into [targets]. */
    internal fun stepDirect(i: Int, gate: FluxGate, current: IntArray, targets: List<FireControl>,
                            enabled: BooleanArray? = null, forced: BooleanArray? = null, stepSpan: Int = 1) =
        stepImpl(i, gate, current, targets, null, enabled, forced, stepSpan)

    private fun stepImpl(i: Int, gate: FluxGate, current: IntArray?, targets: List<FireControl>?,
                         sinkOf: ((Int) -> FireControl?)?, enabled: BooleanArray?, forced: BooleanArray?, stepSpan: Int) {
        val dtE = DT * stepSpan
        val dtS = dtShip * stepSpan
        val time = (i + stepSpan) * DT
        val silenced = gate.silenced()
        val sx = timeline.x[i]; val sy = timeline.y[i]; val sf = timeline.facing[i]
        var on = clock != null && clock.isOn(i * DT)
        if (!on && clock != null && (aitHef || i % SYSTEM_EVAL_STEPS < stepSpan) &&
            wantsSystem(i, gate, sinkOf ?: { k -> val ci = current!![k]; if (ci < 0) null else targets!![ci] }, sx, sy) &&
            clock.tryUse(i * DT)) on = true
        val lidarNow = lidar && on
        val lidarCharging = lidarNow && clock!!.sinceUse(i * DT) < lidarIn
        var trig = false
        var cosF = 1f; var sinF = 0f
        var lastSink: FireControl? = null
        var far = true
        var px = 0f; var py = 0f
        var vsSize = 1f

        val dis = disabled
        for (k in states.indices) {
            val w = weapons[k]
            val st = states[k]
            if (st.ammo >= 0 && w.ammoPerSecond > 0f) regenAmmo(w, st, dtS)
            if (time < w.disabledFor) continue
            if (dis != null && k < dis.size && dis[k]) { disable(w, st, dtS); continue }
            // the spread tracker decays only while the weapon is idle (trackers/J.java:31-44, called with its cooldown
            // tracker's state == idle: O0oO.java:805, 824, RC7): not in the charge-up or the cooldown between shots, so
            // sustained fire builds the spread to its max (a heavy autocannon's 1 s cooldown used to take 10 of its 18 deg)
            if (w.minSpread >= 0f && st.phase == WeaponPhase.READY) st.spread = max(w.minSpread, st.spread - w.spreadDecay * dtS)

            val sink = if (current != null) { val ci = current[k]; if (ci < 0) null else targets!![ci] } else sinkOf!!(k)
            if (sink == null && st.phase == WeaponPhase.READY && w.mode != FireMode.BEAM && w.mode != FireMode.BURST_BEAM && st.sync == null) {
                st.onTarget = false
                trackTime(st, null, dtS)
                continue
            }
            val frozen = silenced && silentFor < MIN_VENT_RELOAD
            // Deep-cooldown or disabled/silenced READY fast path: weapon cannot fire this step, so defer turret tracking
            // to 10 Hz when running at 20 Hz, skipping expensive effRadius/shieldCoversAt checks.
            val deepCd = st.phase == WeaponPhase.COOLDOWN && st.timeLeft > 2f * dtS + EPS
            val heldReady = st.phase == WeaponPhase.READY && (silenced || (enabled != null && !enabled[k]))
            if (stepSpan == 1 && (deepCd || heldReady) &&
                w.mode != FireMode.BEAM && w.mode != FireMode.BURST_BEAM &&
                !(aitLead && w.aitAutofire) && st.sync == null && (forced == null || !forced[k])) {
                if (((i + k) and 1) != 0) {
                    if (sink != null) st.turretSkip++
                    trackTime(st, sink, dtS)
                    if (deepCd && !frozen) st.timeLeft -= dtS
                    continue
                }
            }
            if (sink !== lastSink) {
                lastSink = sink
                far = true
                if (sink != null) {
                    px = sink.targetTimeline.x[i]; py = sink.targetTimeline.y[i]
                    val cdx = px - sx; val cdy = py - sy
                    val reach = maxRange + sink.target.hitRadius + 150f
                    far = cdx * cdx + cdy * cdy > reach * reach
                    vsSize = shooter.damageVsSize.getOrElse(sink.target.hullClass.ordinal) { 1f }
                    if (!far) prepareSink(sink, i, sx, sy)
                }
            }

            var mx = sx; var my = sy
            var dist = 0f
            var inRange = false
            var aimed = false
            var inArc = false
            val forcedMissile = forced != null && forced[k] && w.missile != null && sink != null
            if (!far && sink != null) {
                if (!trig) { cosF = cos(sf * DEG_TO_RAD); sinF = sin(sf * DEG_TO_RAD); trig = true }
                aimWeapon(k, w, st, sink, i, sf, cosF, sinF, on, dtS)
                mx = aMx; my = aMy; dist = aDist; inRange = aInRange; inArc = aInArc; aimed = aAimed
            } else if (forcedMissile) {
                if (!trig) { cosF = cos(sf * DEG_TO_RAD); sinF = sin(sf * DEG_TO_RAD); trig = true }
                mx = sx + w.mountX * cosF - w.mountY * sinF
                my = sy + w.mountX * sinF + w.mountY * cosF
                dist = sqrt((px - mx) * (px - mx) + (py - my) * (py - my))
            }
            st.onTarget = aimed && inRange && inArc
            trackTime(st, sink, dtS)
            if (forcedMissile) { inRange = true; inArc = true; aimed = true }
            var canEngage = inRange && inArc && !silenced && (enabled == null || enabled[k])
            // lidar on: every non-missile weapon holds through the charge-up, then only the hardpoint non-beam
            // ballistic/energy ones fire, and only they get the fire rate (LidarArrayStats.apply, setForceNoFireOneFrame)
            if (lidarNow && w.weaponClass != WeaponClass.MISSILE && w.missile == null && (lidarCharging || !lidarOk[k])) canEngage = false
            val b = if (on && (!lidar || lidarOk[k])) w.boost else null
            val rof = b?.rof ?: 1f
            val dmg = vsSize * (b?.damage ?: 1f) * damageMult
            val fluxCost = w.fluxCost * (b?.flux ?: 1f)
            if (canEngage && aitLead && w.aitAutofire && hasShield && !w.pd &&
                gate.level() + fluxCost / max(1f, shooter.maxFlux) >= AIT_OVERFLUX_HOLD) {
                canEngage = false
            }
            if (canEngage && sink != null && sink.phasedNow) {
                canEngage = if (aitDamageRules && w.aitAutofire) aitFiresAtPhased(w, sink) else firesAtPhased(w, gate, fluxCost)
            }
            if (canEngage && sink != null && aitDamageRules && w.aitAutofire) {
                canEngage = aitAllowsTarget(w, st, sink, i, mx, my, lidarNow, rof)
            }
            if (w.mode == FireMode.BEAM) {
                beamStep(w, st, gate, sink, canEngage && aimed && st.ammo != 0, aimed && inRange, time, mx, my, dist, dmg, fluxCost, dtS, dtE)
                continue
            }
            // the first minVentTimeForWeaponReload (2 s, settings.json) of a vent or overload freezes the weapon clocks
            // (trackers/B.java:70-80, E.java:55-60, RC7); after it they run on (the sim ran them all along)
            if (w.mode == FireMode.BURST_BEAM && w.beamBurst > 0f) {
                for (sub in 0 until stepSpan) {
                    burstBeamStep(w, st, gate, sink, canEngage && aimed && st.ammo != 0, aimed && inRange, silenced, frozen,
                        (i + sub + 1) * DT, mx, my, dist, dmg, fluxCost, rof, dtShip, DT)
                }
                continue
            }
            if (st.sync != null) aitSyncTick(st, rof, silenced, gate, fluxCost)
            runCycle(w, st, gate, sink, canEngage, aimed, inRange, silenced, if (frozen) 0f else dtS, time, i, mx, my,
                sf, dist, dmg, fluxCost, rof, dtE)
        }
        silentFor = if (silenced) silentFor + dtS else 0f
        systemOn = on
    }

    private fun aitSyncTick(st: WeaponState, rof: Float, silenced: Boolean, gate: FluxGate, fluxCost: Float) {
        if (st.phase != WeaponPhase.READY) st.syncIdleSteps = 0 else st.syncIdleSteps++
        if (st.syncIdleSteps > 1 || silenced || st.ammo == 0 || !gate.affords(fluxCost) || rof < st.syncPrevRof) {
            st.syncInSync = false
        }
        st.syncPrevRof = rof
    }

    private fun aitSyncAllows(w: SimWeapon, st: WeaponState, nowTime: Float, rof: Float): Boolean {
        val sync = st.sync ?: return true
        val cycleDur = refireDelay(w.chargeUp, rof) + max(0, w.burstSize - 1) * refireDelay(w.burstDelay, rof) +
            refireDelay(w.cooldown, rof)
        if (cycleDur > staggerThreshold) { st.syncInSync = false; return true }
        val stagger = cycleDur / sync.count
        if (stagger < 2f / 60f) { st.syncInSync = false; return true }
        val sinceLast = nowTime - sync.lastAttack
        val cycles = kotlin.math.round(sinceLast / stagger)
        val opportunity = sync.lastAttack + cycles * stagger
        val tolerance = min(stagger / 2f, DT)
        st.syncInSync = when {
            sinceLast > cycleDur -> { sync.lastAttack = nowTime; true }
            cycles <= 0f -> false
            st.syncIdleSteps <= 1 && st.syncInSync -> { sync.lastAttack = opportunity; true }
            nowTime >= opportunity - EPS && nowTime <= opportunity + tolerance + EPS -> {
                sync.lastAttack = opportunity; true
            }
            else -> false
        }
        return st.syncInSync
    }

    /**
     * The target a guided missile of [w] fired at the weapon's own target [sink] flies at: the shooter's target
     * ([shipSink]) where [missileFliesAtShipTarget], else [sink].
     */
    private fun missileSink(w: SimWeapon, sink: FireControl): FireControl {
        if (!MissileTarget.missileFliesAtShipTarget(w, fighterGun)) return sink
        val s = shipSink ?: return sink
        return if (s.gone) sink else s
    }

    /** Whether the shooter is a fighter (the vanilla sim sets it). */
    internal var fighterGun = false

    /** One weapon's projectile / burst-beam state machine through this step's [budget0] (its ship's seconds). */
    private fun runCycle(w: SimWeapon, st: WeaponState, gate: FluxGate, sink: FireControl?, canEngage: Boolean, aimed: Boolean,
                         inRange: Boolean, silenced: Boolean, budget0: Float, time: Float, i: Int, mx: Float, my: Float,
                         sf: Float, dist: Float, dmg: Float, fluxCost: Float, rof: Float, dtE: Float) {
        run {
            // Run the weapon's state machine through this step's time. A phase that ends mid-step hands the rest
            // of the step to the next phase, so cycle times don't round up to whole steps.
            var budget = budget0
            var transitions = 0
            cycle@ while (transitions++ < 8) {
                when (st.phase) {
                    WeaponPhase.READY -> {
                        if (!canEngage || !aimed || st.ammo == 0) break@cycle
                        if (!gate.affords(fluxCost)) break@cycle
                        if (st.sync != null && !aitSyncAllows(w, st, time - budget / timeMult, rof)) break@cycle
                        // burst beams pay for the burst as it starts (the sim's one-point approximation); projectile
                        // weapons pay when the charge-up completes (B.java:149-163)
                        if (w.mode == FireMode.BURST_BEAM) gate.spend(fluxCost)
                        if (w.chargeUp > 0f) {
                            st.phase = WeaponPhase.CHARGING
                            st.timeLeft = if (w.mode == FireMode.BURST_BEAM) w.chargeUp else refireDelay(w.chargeUp, rof)
                        } else if (w.mode == FireMode.BURST_BEAM) startFiring(w, st)
                        else if (!payBurst(w, st, gate, fluxCost)) break@cycle
                    }
                    WeaponPhase.CHARGING -> {
                        if (silenced) { st.phase = WeaponPhase.READY; break@cycle }
                        // a projectile weapon's charge-up is dropped with the trigger (D.java:29-31, 79-87: no
                        // charge-down for B's tracker), and lost when the volley can't be paid at its end (B.java:156-157)
                        if (w.mode != FireMode.BURST_BEAM && !(canEngage && aimed)) { st.phase = WeaponPhase.READY; break@cycle }
                        if (st.timeLeft > budget + EPS) { st.timeLeft -= budget; break@cycle }
                        budget = max(0f, budget - st.timeLeft)
                        if (w.mode == FireMode.BURST_BEAM) startFiring(w, st)
                        else if (!payBurst(w, st, gate, fluxCost)) { st.phase = WeaponPhase.READY; break@cycle }
                    }
                    WeaponPhase.FIRING -> {
                        if (silenced) { endBurst(w, st); break@cycle }
                        when (w.mode) {
                            FireMode.BURST_BEAM -> {
                                val active = min(budget, st.timeLeft)
                                val activeE = if (active > 0f) active / max(0.01f, timeMult) else 0f
                                if (sink != null && activeE > 0f) sink.beamTick(w, st, shooter, time, mx, my, dist, aimed && inRange, dmg, timeMult, activeE)
                                if (st.timeLeft > budget + EPS) { st.timeLeft -= budget; break@cycle }
                                budget = max(0f, budget - st.timeLeft)
                                endBurst(w, st, rof)
                            }
                            else -> {
                                while (st.shotsLeft > 0 && st.timeLeft <= budget + EPS) {
                                    budget = max(0f, budget - st.timeLeft)
                                    if (st.ammo != 0) {
                                        // the shot leaves part way through the step
                                        val shotTime = time - budget / timeMult
                                        if (sink != null) {
                                            val into = missileSink(w, sink)
                                            into.shotSpread = st.spread
                                            into.shoot(w, shooter, timeline, i, shotTime, mx, my, sf + st.angle + barrelOffset(w, st), dist,
                                                aimed && inRange, dmg)
                                        }
                                        // the spread grows per shot up to its max (trackers/J.java:59-75)
                                        if (w.minSpread >= 0f) st.spread = min(w.spread, st.spread + w.spreadBuildup)
                                        if (st.ammo > 0) st.ammo--
                                    }
                                    st.shotsLeft--
                                    st.timeLeft = refireDelay(w.burstDelay, rof).coerceAtLeast(1e-3f)
                                }
                                if (st.shotsLeft > 0) { st.timeLeft -= budget; break@cycle }
                                endBurst(w, st, rof)
                            }
                        }
                    }
                    WeaponPhase.COOLDOWN -> {
                        if (st.timeLeft > budget + EPS) { st.timeLeft -= budget; break@cycle }
                        budget = max(0f, budget - st.timeLeft)
                        st.phase = WeaponPhase.READY
                    }
                }
            }
        }
    }

    /**
     * A weapon the damage model has disabled (translation of obfuscated code, O0oO.java:723-729, RC7): a burst under way
     * ends into a full cooldown, a charge-up or a beam is dropped; its cooldown keeps running.
     */
    private fun disable(w: SimWeapon, st: WeaponState, dtS: Float) {
        when (st.phase) {
            WeaponPhase.FIRING -> if (w.mode == FireMode.BEAM) { st.phase = WeaponPhase.READY; st.level = 0f }
                else { st.level = 0f; st.phase = WeaponPhase.COOLDOWN; st.timeLeft = w.cooldown + (if (w.beamBurst > 0f) w.rampDown / 3f else 0f); st.shotsLeft = 0 }
            WeaponPhase.CHARGING -> { st.phase = WeaponPhase.READY; st.level = 0f }
            WeaponPhase.COOLDOWN -> { st.timeLeft -= dtS; st.level = 0f; if (st.timeLeft <= 0f) st.phase = WeaponPhase.READY }
            WeaponPhase.READY -> st.level = 0f
        }
    }

    /**
     * Point defense fires weapon [k] at a missile (its twin in [PdFire]): one shot of its cycle when it is ready and has
     * ammo; the weapon then cools down for a shot's share of its cycle (its ammo and cycle are the same weapon's).
     * Continuous beams always fire. Returns the seconds of fire the shot stands for, 0 when it can't fire.
     */
    fun pdShot(k: Int): Float {
        val w = weapons[k]; val st = states[k]
        if (w.mode == FireMode.BEAM) return DT
        if (st.phase != WeaponPhase.READY || st.ammo == 0) return 0f
        if (st.ammo > 0) st.ammo--
        // the shot's spread, and the recoil it builds (trackers/J.java:59-75, as the gun's own shots)
        pdSpread = if (w.minSpread >= 0f) st.spread else w.spread
        if (w.minSpread >= 0f) st.spread = min(w.spread, st.spread + w.spreadBuildup)
        val cycle = if (w.mode == FireMode.BURST_BEAM) w.chargeUp + w.burstDuration + w.cooldown
            else (w.chargeUp + w.burstDelay * (w.burstSize - 1) + w.cooldown) / w.burstSize.coerceAtLeast(1)
        val per = max(DT, cycle)
        st.phase = WeaponPhase.COOLDOWN; st.timeLeft = per
        return per
    }

    /** The spread (deg) the last [pdShot] left at: its weapon's spread tracker before that shot's recoil. */
    var pdSpread = 0f
        private set

    /** Every weapon back to a full magazine and ready (a relaunched fighter). */
    fun rearm() {
        for (k in states.indices) {
            val st = states[k]; val w = weapons[k]
            if (st.ammo >= 0) st.ammo = max(w.maxAmmo, 0)
            st.ammoAccrued = 0f; st.phase = WeaponPhase.READY; st.timeLeft = 0f; st.shotsLeft = 0; st.level = 0f
            st.beamTick = 0f; st.spread = if (w.minSpread >= 0f) w.minSpread else w.spread
        }
    }

    /**
     * A burst beam with its raw ramps known (trackers/E.java:62-99 burst mode over D.java, BeamWeaponRay, RC7): the
     * trigger starts a firing window of charge-up + burst (one ammo), paying flux through it; brightness ramps up over
     * the charge-up and holds; then the cooldown (charge-down + burst cooldown) in which brightness ramps down; damage x
     * brightness^2. Silenced mid-burst: dropped into the cooldown. Older snapshots fold the ramps into the plain cycle.
     */
    private fun burstBeamStep(w: SimWeapon, st: WeaponState, gate: FluxGate, sink: FireControl?, trigger: Boolean,
                              onTarget: Boolean, silenced: Boolean, frozen: Boolean, time: Float, mx: Float, my: Float,
                              dist: Float, dmg: Float, fluxCost: Float, rof: Float, dt: Float, dtE: Float) {
        val window = max(0.05f, w.rampUp + w.beamBurst)
        val cool = refireDelay(w.cooldown + w.rampDown / 3f, rof)
        if (st.phase == WeaponPhase.READY || st.phase == WeaponPhase.CHARGING) {
            if (!trigger || !gate.affords(fluxCost * dt / window)) { st.phase = WeaponPhase.READY; st.level = 0f; return }
            if (st.ammo > 0) st.ammo--
            st.phase = WeaponPhase.FIRING; st.timeLeft = window; st.beamTick = 0f
            st.level = if (w.rampUp <= 0f) 1f else 0f
        }
        val before = st.level
        if (st.phase == WeaponPhase.FIRING) {
            if (silenced) { st.phase = WeaponPhase.COOLDOWN; st.timeLeft = cool; st.level = 0f; return }
            val cost = fluxCost * dt / window
            if (gate.affords(cost)) gate.spend(cost)
            st.timeLeft -= dt
            st.level = if (w.rampUp > 0f) min(1f, (window - st.timeLeft) / w.rampUp) else 1f
            if (st.timeLeft <= 1e-4f) {
                if (cool <= 0f && w.rampDown <= 0f) { st.phase = WeaponPhase.READY; st.timeLeft = 0f }
                else { st.phase = WeaponPhase.COOLDOWN; st.timeLeft = cool + st.timeLeft }
            }
        } else {
            st.level = if (w.rampDown > 0f && !silenced) max(0f, st.level - dt / w.rampDown) else 0f
            if (!frozen) st.timeLeft -= dt
            if (st.timeLeft <= 0f) { st.phase = WeaponPhase.READY; st.timeLeft = 0f }
        }
        if (before <= 0f && st.level <= 0f) return
        val b = 0.5f * (before + st.level)
        if (sink != null) sink.beamTick(w, st, shooter, time, mx, my, dist, onTarget, dmg * b * b, timeMult, dtE)
    }

    /** The volley's flux at the end of the charge-up (B.java:149-163, RC7): false (and nothing fires) when unaffordable. */
    private fun payBurst(w: SimWeapon, st: WeaponState, gate: FluxGate, fluxCost: Float): Boolean {
        if (!gate.affords(fluxCost)) return false
        gate.spend(fluxCost)
        startFiring(w, st)
        return true
    }

    /**
     * A continuous beam's step (translation of obfuscated code: trackers/E.java:53-123 over D.java, BeamWeaponRay
     * :147-186, RC7): while the trigger is held it pays flux x dt (released when it can't) and its brightness ramps up
     * over the charge-up; released, it ramps down over the charge-down and a re-trigger resumes from that brightness
     * (D.java:38-46); damage = DPS x brightness^2. Before v3.5 4c: the full charge-up again after any lost target, no
     * flux or damage in it, and no tail after release.
     */
    private fun beamStep(w: SimWeapon, st: WeaponState, gate: FluxGate, sink: FireControl?, trigger: Boolean, onTarget: Boolean,
                         time: Float, mx: Float, my: Float, dist: Float, dmg: Float, fluxCost: Float, dt: Float, dtE: Float) {
        var trig = trigger
        if (trig) { val cost = fluxCost * dt; if (gate.affords(cost)) gate.spend(cost) else trig = false }
        val before = st.level
        st.level = if (trig) { if (w.chargeUp > 0f) min(1f, st.level + dt / w.chargeUp) else 1f }
                   else { if (w.chargeDown > 0f) max(0f, st.level - dt / w.chargeDown) else 0f }
        st.phase = when { st.level >= 1f -> WeaponPhase.FIRING; st.level <= 0f -> WeaponPhase.READY
            trig -> WeaponPhase.CHARGING; else -> WeaponPhase.COOLDOWN }
        if (st.level <= 0f && before <= 0f) { st.beamTick = 0f; return }
        val b = 0.5f * (before + st.level)
        if (sink != null) sink.beamTick(w, st, shooter, time, mx, my, dist, onTarget, dmg * b * b, timeMult, dtE)
    }

    /**
     * Autofire at a phased ship (private.java:542-558, RC7): never with ammo or a cooldown of 5 s or more; an AI ship
     * only while its soft flux is within 0.1 of its hard flux and its free flux holds 4 volleys.
     */
    private fun firesAtPhased(w: SimWeapon, gate: FluxGate, fluxCost: Float): Boolean {
        if (w.ammo >= 0 || w.cooldown >= 5f) return false
        val max = shooter.maxFlux.coerceAtLeast(1f)
        return gate.level() - gate.hardLevel() <= 0.1f && 1f - gate.level() >= 4f * fluxCost / max
    }

    /** AI Tweaks `AttackRules.avoidPhased` (AttackRules.kt:47-56). */
    private fun aitFiresAtPhased(w: SimWeapon, sink: FireControl): Boolean {
        val conserve = w.ammo >= 0 || w.mode == FireMode.BURST_BEAM || w.cooldown > 5f
        if (conserve) return false
        if (w.pd || w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) return true
        val tgtFlux = sink.targetGate?.level() ?: (sink.target.flux / max(1f, sink.target.maxFlux))
        return tgtFlux > 0.9f
    }

    /** AI Tweaks `AttackRules.conservePDAmmo` + `avoidWrongDamageType` (`avoidShields`, `avoidExposedHull`). */
    private fun aitAllowsTarget(
        w: SimWeapon, st: WeaponState, sink: FireControl, i: Int, mx: Float, my: Float, lidarNow: Boolean, rof: Float,
    ): Boolean {
        val hasAmmoToSpare = w.ammo < 0 || (w.ammoPerSecond > 0f && st.ammo + w.reloadSize > w.maxAmmo)
        if (!hasAmmoToSpare) {
            if (sink.target.hullClass == HullClass.FIGHTER) {
                if (!w.pd && !w.antiFighter && w.weaponId != "irautolance") return false
            } else if (w.pd && !w.hint(WeaponHint.PD_ALSO)) {
                return false
            }
        }
        if (sink.target.hullClass == HullClass.FIGHTER) return true
        val shieldHit = sink.shieldCoversAt(mx - sink.targetTimeline.x[i], my - sink.targetTimeline.y[i], i)
        val antiShield = aitNeedlerFix && ((w.kind == DamageKind.KINETIC && w.ammo >= 0) ||
            w.weaponId == "lightneedler" || w.weaponId == "heavyneedler")
        if (antiShield) {
            if (w.size == 3 && sink.target.hullClass == HullClass.FRIGATE) return true
            if (lidarNow) return true
            if (!shieldHit) return false
        }
        val antiArmor = w.lessVsShields || w.weaponId == "voidblaster" ||
            (aitFinisherBeams && (w.weaponId == "tachyonlance" || w.weaponId == "hil" ||
                w.weaponId == "phasebeam" || w.weaponId == "riftlance"))
        if (antiArmor && shieldHit) {
            if (w.ammo >= 0) {
                if (rof > 3f && hasAmmoToSpare) return true
                return !aitStrictLessVsShields && hasAmmoToSpare
            }
            if (w.mode == FireMode.BURST_BEAM) {
                val burstDur = if (w.beamBurst > 0f) w.beamBurst + (w.rampUp + w.rampDown) / 3f else w.burstDuration
                val tgtFluxLeft = sink.targetGate?.available() ?: (sink.target.maxFlux - sink.target.flux)
                return w.damage * burstDur > tgtFluxLeft * 2f
            }
            return false
        }
        return true
    }

    private fun startFiring(w: SimWeapon, st: WeaponState) {
        st.phase = WeaponPhase.FIRING
        if (w.mode == FireMode.BURST_BEAM && st.ammo > 0) st.ammo--
        st.shotsLeft = w.burstSize.coerceAtLeast(1)
        st.timeLeft = if (w.mode == FireMode.BURST_BEAM) w.burstDuration.coerceAtLeast(DT) else 0f
        st.beamTick = 0f
    }

    private fun endBurst(w: SimWeapon, st: WeaponState, rof: Float = 1f) {
        st.phase = WeaponPhase.COOLDOWN
        st.timeLeft = refireDelay(w.cooldown, rof)
        st.shotsLeft = 0
    }

    private fun regenAmmo(w: SimWeapon, st: WeaponState, dtS: Float) {
        if (st.ammo < 0 || w.ammoPerSecond <= 0f) return
        // vanilla zeroes the accumulator whenever the magazine is full (trackers/_c79.advance, audit row 15)
        if (st.ammo >= w.maxAmmo) { st.ammoAccrued = 0f; return }
        st.ammoAccrued += w.ammoPerSecond * dtS
        val chunk = if (w.reloadSize > 0f) w.reloadSize else 1f
        while (st.ammoAccrued >= chunk && st.ammo < w.maxAmmo) {
            st.ammoAccrued -= chunk
            st.ammo = min(w.maxAmmo, st.ammo + chunk.toInt().coerceAtLeast(1))
        }
    }

    private companion object {
        /** Float slack for phase ends, so a 1 s cooldown is 20 steps and not 19 or 21. */
        const val EPS = 1e-4f
        /** The weapon-boost system AI's evaluation interval in steps (vanilla 0.25-0.5 s; 7 x 0.05 s). */
        const val SYSTEM_EVAL_STEPS = 7
        /** settings.json minVentTimeForWeaponReload (StarfarerSettings.java:445): weapon clocks freeze this long into a vent. */
        const val MIN_VENT_RELOAD = 2f
        /** lidararray's charge-up (ship_systems.csv), when the snapshot has none. */
        const val LIDAR_CHARGE_UP = 3.25f
        /** AI Tweaks `Preset.holdFireThreshold`: non-PD weapons on shielded ships hold at 0.93 flux. */
        const val AIT_OVERFLUX_HOLD = 0.93f
        val EMPTY_INTS = IntArray(0)

        fun aitCycleDuration(w: SimWeapon): Float = when (w.mode) {
            FireMode.BEAM -> 1f
            FireMode.BURST_BEAM -> w.burstDuration + max(0f, w.cooldown - w.rampDown)
            else -> w.chargeUp + max(0, w.burstSize - 1) * w.burstDelay + w.cooldown
        }

        fun solveSmallestNonNegQuad(a: Float, b: Float, c: Float): Float {
            if (abs(a) < 1e-6f) {
                if (abs(b) < 1e-6f) return Float.NaN
                val x = -c / b
                return if (x >= 0f) x else Float.NaN
            }
            val delta = b * b - 4f * a * c
            if (delta < 0f) return Float.NaN
            val d = sqrt(delta)
            val x1 = (-b + d) / (2f * a)
            val x2 = (-b - d) / (2f * a)
            return when {
                x1 < 0f && x2 < 0f -> Float.NaN
                x2 < 0f -> x1
                x1 < 0f -> x2
                else -> min(x1, x2)
            }
        }
    }
}

