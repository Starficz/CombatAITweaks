package org.starficz.combataitweaks.sim.weapons

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.*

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
    fun tick(i: Int) {
        step = i
        time = (i + 1) * DT
        if (time >= ventUntil) floor = 0f
        flux = if (time >= ventFrom && time < ventUntil) 0f.also { floor = 0f }
               else max(floor, flux - shooter.dissipation * DT * timeMult)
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

    /**
     * Shots aimed at this target blocked by hostile fighters on the line of fire (the vanilla sim): the share that
     * gets through for a shooter of [owner] at (fromX, fromY) in step i; null: none.
     */
    var blocking: ((owner: Int, fromX: Float, fromY: Float, i: Int) -> Float)? = null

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
        return true
    }

    /** Beams deal their damage in 0.1 s ticks (engine time). */
    internal fun beamTick(
        w: SimWeapon, st: Gunnery.WeaponState, shooter: SimShooter, time: Float,
        mx: Float, my: Float, dist: Float, onTarget: Boolean, vsSize: Float, timeMult: Float = shooter.timeMult,
    ) {
        st.beamTick += DT
        if (st.beamTick < BEAM_TICK - 1e-4f) return
        val tick = st.beamTick
        st.beamTick = 0f
        if (!onTarget) return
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

    internal fun shoot(
        w: SimWeapon, shooter: SimShooter, timeline: Timeline, i: Int, time: Float,
        mx: Float, my: Float, worldAngle: Float, dist: Float, onTarget: Boolean, vsSize: Float,
    ) {
        var firedDamage = 0f
        SimDebug.ship?.let { pre -> if (shooter.shipId.startsWith(pre)) SimDebug.firedByWeapon.getOrPut(w) { FloatArray(2) }.let {
            it[0] += 1f; it[1] += w.damage * vsSize } }
        firedBy?.let { m ->
            val mirv = w.missile?.mirv
            val d = if (mirv != null) mirv.numShots * mirv.sub.damage else w.damage
            firedDamage = d * vsSize
            m.getOrPut(shooter.shipId) { FloatArray(steps) }[i] += d * vsSize
        }
        val missile = w.missile
        // unguided rockets and torpedoes fly too (straight, from the launch angle): they can miss a target that moves
        // off the line, be shot down and run out of flight (2026-11-17; they used to land like a gun shot, always)
        if (missile != null && (w.mode == FireMode.GUIDED_MISSILE || missile.mirv == null && missile.dem == null)) {
            val info = if (w.mode == FireMode.GUIDED_MISSILE) missile else straight(missile)
            val vx = velocityX(timeline, i); val vy = velocityY(timeline, i)
            val a = worldAngle * DEG_TO_RAD
            launched += InFlightMissile(
                x = mx, y = my,
                vx = vx + cos(a) * info.launchSpeed, vy = vy + sin(a) * info.launchSpeed,
                facing = normalizeAngle(worldAngle), angularVelocity = 0f, owner = shooter.owner,
                damage = w.damage * vsSize, emp = w.emp * vsSize, kind = w.kind, softFlux = w.softFlux,
                info = info, flightTime = -time, targetId = target.shipId, conservative = w.conservative,
                sourceId = shooter.shipId, spawnX = mx, spawnY = my,
            )
            audit?.shot(w, shooter, target.shipId, i, firedDamage, dist, onTarget, 1f, null, launched[launched.size - 1])
            return
        }
        if (!onTarget) {
            audit?.shot(w, shooter, target.shipId, i, firedDamage, dist, false, 0f, null, null)
            return
        }
        var chance = if (w.spread > 0f) {
            val spreadRadius = dist * tan(w.spread / 2f * DEG_TO_RAD)
            if (spreadRadius <= target.hitRadius) 1f else (target.hitRadius / spreadRadius).coerceIn(0f, 1f)
        } else 1f
        blocking?.let { chance *= it(shooter.owner, mx, my, i) }
        val travel = if (w.speed > 0f) dist / w.speed else 0f
        hits += pool.hit(
            time = time + travel,
            damage = w.damage * vsSize * chance,
            hitStrength = w.damage * vsSize,
            emp = w.emp * vsSize * chance,
            kind = w.kind,
            delivery = if (w.missile != null) Delivery.MISSILE else Delivery.PROJECTILE,
            softFlux = w.softFlux, conservative = w.conservative,
            fromX = mx, fromY = my, sourceId = shooter.shipId,
        )
        audit?.shot(w, shooter, target.shipId, i, firedDamage, dist, true, chance, hits[hits.size - 1], null)
    }

    /** A zeroed per-step array: from the scratch when there is one (valid for this run only). */
    private fun floats(): FloatArray = pool?.floats(steps) ?: FloatArray(steps)

    companion object {
        const val BEAM_TICK = 0.1f

        private val straightInfo = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<MissileInfo, MissileInfo>())

        /** [m] without turning: an unguided rocket's flight. */
        fun straight(m: MissileInfo): MissileInfo = straightInfo.getOrPut(m) {
            MissileInfo(maxSpeed = m.maxSpeed, acceleration = m.acceleration, maxTurnRate = 0f, turnAcceleration = 0f,
                launchSpeed = m.launchSpeed, maxFlightTime = m.maxFlightTime, flameoutTime = m.flameoutTime,
                fadeTime = m.fadeTime, armingTime = m.armingTime, noCollisionWhileFading = m.noCollisionWhileFading,
                reduceDamageWhileFading = m.reduceDamageWhileFading, isMine = m.isMine, mineRange = m.mineRange,
                mirv = m.mirv, dem = m.dem, hitpoints = m.hitpoints, radius = m.radius)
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
 * One shooter's weapons stepped through time: turrets tracking, the fire cycle (charge, burst, cooldown, beams),
 * ammo, and the flux each shot costs from a [FluxGate]. Each step every weapon engages the [FireControl] the caller
 * names for it (or none), so one shooter can spread its weapons over several targets ([Volley]).
 */
class Gunnery(
    private val shooter: SimShooter,
    private val timeline: Timeline,
    /** Use the shooter's system whenever it is ready and a weapon it boosts could fire ([SystemClock]): enemies. */
    autoUseSystem: Boolean = false,
) {
    internal class WeaponState(w: SimWeapon) {
        var phase = w.phase
        var timeLeft = w.phaseTimeLeft
        var shotsLeft = if (w.phase == WeaponPhase.FIRING) w.shotsLeftInBurst.coerceAtLeast(1) else 0
        var angle = w.angle
        var ammo = w.ammo
        var ammoAccrued = 0f
        var beamTick = 0f
    }

    private val weapons = shooter.weapons
    private val states = Array(weapons.size) { WeaponState(weapons[it]) }
    /** The shooter's time mult this step (a phase ship's changes as it cloaks; [VanillaSim] sets it via [Volley]). */
    var timeMult = shooter.timeMult
    private val dtShip get() = DT * timeMult
    private val maxRange = shooter.maxRange
    private val clock = shooter.system?.takeIf { weapons.any { w -> w.boost != null } }?.let { SystemClock(it, autoUseSystem) }
    /** Whether the system was on in the last step. */
    private var systemOn = false
    /** The weapons the system strengthens, the ship's radius (its farthest mount, a proxy), the last centre distance. */
    private val boosted = weapons.indices.filter { weapons[it].boost?.strengthens == true }.toIntArray()
    private val mountRadius = weapons.maxOfOrNull { sqrt(it.mountX * it.mountX + it.mountY * it.mountY) } ?: 0f
    private var lastSystemDist = Float.NaN


    /**
     * Vanilla's weapon-boost system AI (system/R.java:46-134, RC7; accelerated ammo feeder, high energy focus), every
     * [SYSTEM_EVAL_STEPS] steps (vanilla: 0.25-0.5 s): not while silenced (overloaded, venting) or above 0.9 flux; over
     * the weapons it strengthens, use it when the target is within their longest range and closing (> 5 per s), or
     * within half that range, unless it is the last of several charges; or when half their weight (S 1, M 2, L 7; x2
     * STRIKE, x0.5 beams) is firing. Distances centre to centre less 0.75 x both radii (the shooter's: its farthest
     * mount). Before v3.5 4b the sim used it whenever a weapon it strengthens could fire (n65-n67 audit row 3).
     */
    private fun wantsSystem(i: Int, gate: FluxGate, sinkOf: (Int) -> FireControl?, sx: Float, sy: Float): Boolean {
        val c = clock ?: return false
        if (boosted.isEmpty() || gate.silenced() || gate.level() > 0.9f) return false
        var sink: FireControl? = null
        for (k in boosted) { sink = sinkOf(k); if (sink != null) break }
        if (sink == null) { lastSystemDist = Float.NaN; return false }
        val d = length(sink.targetTimeline.x[i] - sx, sink.targetTimeline.y[i] - sy)
        val closing = !lastSystemDist.isNaN() && (lastSystemDist - d) / (SYSTEM_EVAL_STEPS * DT) > 5f
        lastSystemDist = d
        var maxR = 0f; var total = 0f; var firing = 0f
        for (k in boosted) {
            val w = weapons[k]
            maxR = max(maxR, w.range)
            var wt = when (w.size) { 2 -> 2f; 3 -> 7f; else -> 1f }
            if (w.strike) wt *= 2f
            if (w.mode == FireMode.BEAM) wt *= 0.5f
            total += wt
            if (cycling(k) && (w.cooldown < 1f || cooldownLeft(k) <= 0f)) firing += wt
        }
        val edge = d - 0.75f * (mountRadius + sink.target.hitRadius)
        val last = c.lastCharge(i * DT)
        return (maxR >= edge && closing && !last) || (0.5f * maxR >= edge && !last) || (firing > 0f && firing >= 0.5f * total)
    }

    /** The turret's current aim of weapon [k], ship-local. */
    fun angle(k: Int): Float = states[k].angle

    /** Whether weapon [k] is in its firing cycle (charging, firing or cooling down: vanilla's isFiring, roughly). */
    fun cycling(k: Int): Boolean = states[k].phase != WeaponPhase.READY

    /** Weapon [k]'s cooldown left (its ship's seconds; 0 when not cooling down). */
    fun cooldownLeft(k: Int): Float = states[k].let { if (it.phase == WeaponPhase.COOLDOWN) it.timeLeft else 0f }

    /** Weapon [k]'s ammo now (-1: unlimited). */
    fun ammoLeft(k: Int): Int = states[k].ammo

    /** Weapon [k] is mid-burst. */
    fun inBurst(k: Int): Boolean = states[k].phase == WeaponPhase.FIRING

    /**
     * A FAST_RELOAD system's use (systems/E.java:18-31, RC7): every [cls] weapon cooling down for longer than [to]
     * (not mid-burst) has [to] left. Returns how many.
     */
    fun reloadTo(cls: WeaponClass, to: Float): Int {
        var n = 0
        for (k in states.indices) {
            val st = states[k]
            if (weapons[k].weaponClass == cls && st.phase == WeaponPhase.COOLDOWN && st.timeLeft > to) { st.timeLeft = to; n++ }
        }
        return n
    }

    /** An AMMO_RELOAD system's use (systems/null.java:27-45, RC7): every [cls] ammo weapon below its max refilled. */
    fun refill(cls: WeaponClass): Int {
        var n = 0
        for (k in states.indices) {
            val w = weapons[k]; val st = states[k]
            if (w.weaponClass == cls && st.ammo >= 0 && w.maxAmmo > 0 && st.ammo < w.maxAmmo) { st.ammo = w.maxAmmo; n++ }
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
    fun step(i: Int, gate: FluxGate, sinkOf: (Int) -> FireControl?, enabled: BooleanArray? = null) {
        val time = (i + 1) * DT
        val silenced = gate.silenced()
        val sx = timeline.x[i]; val sy = timeline.y[i]; val sf = timeline.facing[i]
        var on = clock != null && clock.isOn(i * DT)
        if (!on && clock != null && i % SYSTEM_EVAL_STEPS == 0 && wantsSystem(i, gate, sinkOf, sx, sy) && clock.tryUse(i * DT)) on = true
        var trig = false
        var cosF = 1f; var sinF = 0f
        var lastSink: FireControl? = null
        var far = true
        var px = 0f; var py = 0f
        var vsSize = 1f

        for (k in states.indices) {
            val w = weapons[k]
            val st = states[k]
            regenAmmo(w, st)
            if (time < w.disabledFor) continue

            val sink = sinkOf(k)
            if (sink !== lastSink) {
                lastSink = sink
                far = true
                if (sink != null) {
                    px = sink.targetTimeline.x[i]; py = sink.targetTimeline.y[i]
                    val cdx = px - sx; val cdy = py - sy
                    val reach = maxRange + sink.target.hitRadius + 150f
                    far = cdx * cdx + cdy * cdy > reach * reach
                    vsSize = shooter.damageVsSize.getOrElse(sink.target.hullClass.ordinal) { 1f }
                }
            }

            var mx = sx; var my = sy
            var dist = 0f
            var inRange = false
            var aimed = false
            var inArc = false
            if (!far && sink != null) {
                if (!trig) { cosF = cos(sf * DEG_TO_RAD); sinF = sin(sf * DEG_TO_RAD); trig = true }
                val hitRadius = sink.target.hitRadius
                mx = sx + w.mountX * cosF - w.mountY * sinF
                my = sy + w.mountX * sinF + w.mountY * cosF
                val dx = px - mx; val dy = py - my
                dist = sqrt(dx * dx + dy * dy)
                val boost = w.boost
                // vanilla's fire test (P.java:618-632): dist(mount, lead) <= range' + effR, range' = range - 0.4 effR for
                // a weapon with no fade (beams) and range > 300 (the target search keeps range + effR): the sim used
                // range + effR for all, so a CAT Executor held at its beams' edge fired six beams where the game fired
                // the two forward-most (n49 seed 6)
                val rangeNow = w.range * (if (on && boost != null) boost.range else 1f)
                inRange = dist <= rangeNow + hitRadius - (if ((w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) && rangeNow > 300f) 0.4f * hitRadius else 0f)
                val localBearing = shortestRotation(sf, angleOf(dx, dy))
                val angularRadius = if (dist > hitRadius) asin(hitRadius / dist) * RAD_TO_DEG else 90f
                val offSlot = shortestRotation(w.slotAngle, localBearing)
                inArc = w.noAim || abs(offSlot) <= w.arc / 2f + angularRadius

                // the turret tracks the target within its arc
                val desired = w.slotAngle + offSlot.coerceIn(-w.arc / 2f, w.arc / 2f)
                val turn = shortestRotation(st.angle, desired)
                val maxTurn = w.turnRate * dtShip
                st.angle = normalizeAngle(st.angle + turn.coerceIn(-maxTurn, maxTurn))
                aimed = w.noAim || abs(shortestRotation(st.angle, localBearing)) <= angularRadius + 1f

            }
            val canEngage = inRange && inArc && !silenced && (enabled == null || enabled[k])
            val b = if (on) w.boost else null
            val rof = b?.rof ?: 1f
            val dmg = vsSize * (b?.damage ?: 1f)
            val fluxCost = w.fluxCost * (b?.flux ?: 1f)

            // Run the weapon's state machine through this step's time. A phase that ends mid-step hands the rest
            // of the step to the next phase, so cycle times don't round up to whole steps.
            var budget = dtShip
            var transitions = 0
            cycle@ while (transitions++ < 8) {
                when (st.phase) {
                    WeaponPhase.READY -> {
                        if (!canEngage || !aimed || st.ammo == 0) break@cycle
                        val cost = if (w.mode == FireMode.BEAM) fluxCost * budget else fluxCost
                        if (!gate.affords(cost)) break@cycle
                        if (w.mode != FireMode.BEAM) gate.spend(cost)
                        if (w.chargeUp > 0f) {
                            st.phase = WeaponPhase.CHARGING
                            val beam = w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM
                            st.timeLeft = if (beam) w.chargeUp else refireDelay(w.chargeUp, rof)
                        } else startFiring(w, st)
                    }
                    WeaponPhase.CHARGING -> {
                        if (silenced) { st.phase = WeaponPhase.READY; break@cycle }
                        if (st.timeLeft > budget + EPS) { st.timeLeft -= budget; break@cycle }
                        budget = max(0f, budget - st.timeLeft)
                        startFiring(w, st)
                    }
                    WeaponPhase.FIRING -> {
                        if (silenced) { endBurst(w, st); break@cycle }
                        when (w.mode) {
                            FireMode.BEAM -> {
                                val cost = fluxCost * budget
                                if (!canEngage || !gate.affords(cost)) {
                                    st.phase = WeaponPhase.READY; break@cycle
                                }
                                gate.spend(cost)
                                sink!!.beamTick(w, st, shooter, time, mx, my, dist, aimed, dmg, timeMult)
                                break@cycle
                            }
                            FireMode.BURST_BEAM -> {
                                if (sink != null) sink.beamTick(w, st, shooter, time, mx, my, dist, aimed && inRange, dmg, timeMult)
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
                                        sink?.shoot(w, shooter, timeline, i, shotTime, mx, my, sf + st.angle, dist,
                                            aimed && inRange, dmg)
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
        systemOn = on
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

    private fun regenAmmo(w: SimWeapon, st: WeaponState) {
        if (st.ammo < 0 || w.ammoPerSecond <= 0f || st.ammo >= w.maxAmmo) return
        st.ammoAccrued += w.ammoPerSecond * dtShip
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
    }
}
