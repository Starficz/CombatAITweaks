package org.starficz.combataitweaks.sim.weapons

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*

/**
 * Missiles and projectiles heading for the protected ship (plan §6.1 missiles, §6.2).
 *
 * - Guided missiles steer at a lead point (the intercept with the target's current velocity), accelerate while their
 *   velocity is within 90 degrees of their facing and coast once their powered flight ends.
 * - MIRVs split by vanilla's MirvAI rule: closer than split range + the target's collision radius, facing within
 *   0.1 x the target's angular size + max(0, arc - 1.5) of it, and past their minimum time. No split at end of life.
 * - DEMs run DEMScript's states (wait, turn, signal, fire) with their own parameters.
 * - Mines drift and go off within their range.
 * - Projectiles in flight are swept against the target's path.
 */
class MissileSim(
    private val target: SimDefense,
    private val targetOwner: Int,
    private val timeline: Timeline,
    /** Where its hits come from; null: new ones. */
    private val pool: Scratch? = null,
    /** The target's point defense (plan §14); null: none modelled (venting, or not captured). */
    pd: PointDefense? = null,
    /** Seconds [from, until) the target's PD is silent (venting), or null: always on. */
    pdOff: Pair<Float, Float>? = null,
    /**
     * Point defense fleet-wide (the vanilla sim, from n57): every ship of the target's side that has PD, the target's
     * own included, each shared by all the missile sims of the run (a weapon engages one missile per step, whichever
     * it is aimed at); replaces [pd]. n56: real guided missiles lost 14-55 % on the way, the sim (own PD only) 2-24 %;
     * of the real missiles damaged on the way, 27 % were only in allies' PD range at the time (agents/missiles56).
     */
    private val fleetPd: List<PdFire>? = null,
) {
    private val pdFire = pd?.takeIf { it.weapons.isNotEmpty() }?.let {
        if (pdOff == null) PdFire(it, timeline, pool)
        else PdFire(it, timeline, pool, (pdOff.first / DT).toInt(),
            if (pdOff.second >= NEVER) Int.MAX_VALUE else kotlin.math.ceil(pdOff.second / DT).toInt())
    }

    /**
     * Missiles point defense destroyed before they arrived, and missiles that hit, in this run (tests, trace); DEMs
     * aren't counted (their payload fires from range).
     */
    var intercepted = 0
        private set
    var arrived = 0
        private set

    private val steps = timeline.steps

    val hits = ArrayList<Hit>()

    /** The detached runner's per-shot audit ([FireAudit]); null in the game. */
    var audit: FireAudit? = null

    /** Per step: bearing from the target to the nearest powered missile within 600 units closing on it, or NaN. */
    /** Only for omni shields ([FireControl.omniFacing] combines them); empty otherwise. */
    private val tracksMissiles = target.shield == ShieldKind.OMNI
    val missileBearing = if (!tracksMissiles) FloatArray(0)
        else pool?.floats(steps, Float.NaN) ?: FloatArray(steps) { Float.NaN }
    private val missileDistance = if (!tracksMissiles) FloatArray(0)
        else pool?.floats(steps, Float.MAX_VALUE) ?: FloatArray(steps) { Float.MAX_VALUE }

    private class Flight(val m: InFlightMissile) {
        var x = m.x; var y = m.y
        var vx = m.vx; var vy = m.vy
        var facing = m.facing
        var angVel = m.angularVelocity
        var flight = m.flightTime
        var dem = m.demState
        var demElapsed = m.demElapsed
        var pvx = m.vx; var pvy = m.vy
        /** The PD tracking it (one per defending ship), and its hitpoints left. */
        var tracks: Array<PdFire.Track>? = null
        var hp = m.hitpoints
        /** Step-wise flights: the next step to fly. */
        var next = 0
        /**
         * MissileAI's course offset (updateCourseOffset): +-15-30 deg, re-rolled every 1-3 s of flight, from a
         * per-missile seed (its launch state: vanilla's roll is random, the sim's must replay the same).
         */
        var rng = (java.lang.Float.floatToIntBits(m.x) * 31 + java.lang.Float.floatToIntBits(m.y)) * 31 +
            java.lang.Float.floatToIntBits(m.flightTime) xor 0x5DEECE66
        var offset = 0f
        var nextRoll = -1f
        /** The last flare cloud it rolled against ([decoy]; 0: none). */
        var cloud = 0
        fun roll(): Float { rng = rng * 1103515245 + 12345; return ((rng ushr 8) and 0xFFFF) / 65535f }
    }

    fun run(missiles: List<InFlightMissile>) {
        val queue = ArrayDeque<InFlightMissile>()
        for (m in missiles) {
            if (m.owner == targetOwner) continue
            if (!m.info.isMine && m.targetId != null && m.targetId != target.shipId) continue
            queue += m
        }
        val subShots = ArrayList<InFlightShot>()
        while (queue.isNotEmpty()) {
            val before = hits.size
            val m = queue.removeFirst()
            val stopped = intercepted
            simulate(Flight(m), queue, subShots)
            // the counts leave DEMs out: their drones fire from range, the missile itself never hits
            if (m.info.dem != null) intercepted = stopped
            else if (hits.size > before) arrived++
        }
        if (subShots.isNotEmpty()) shoot(subShots, IN_FLIGHT)
    }

    private fun simulate(f: Flight, queue: ArrayDeque<InFlightMissile>, subShots: MutableList<InFlightShot>) {
        f.tracks = tracksFor(f.m)
        for (i in 0 until steps) if (stepFlight(f, i, queue, subShots)) return
    }

    /** The PD trackers for missile [m]: every defender's (fleet-wide) or the target's own; null when none. */
    private fun tracksFor(m: InFlightMissile): Array<PdFire.Track>? {
        val list = fleetPd?.mapNotNull { it.track(m.hitpoints, m.radius) } ?: listOfNotNull(pdFire?.track(m.hitpoints, m.radius))
        return if (list.isEmpty()) null else list.toTypedArray()
    }

    /** One step of [f]'s flight; true when it is over (hit, intercepted, split, expired). */
    private fun stepFlight(f: Flight, i: Int, queue: ArrayDeque<InFlightMissile>, subShots: MutableList<InFlightShot>): Boolean {
        val m = f.m
        val info = m.info
        val lifespan = info.maxFlightTime + info.flameoutTime
        val tracks = f.tracks
        if (f.flight < 0f) { f.flight += DT; return false }
        // a triggered DEM flies on until its sequence ends (DEMScript sets its flight time to 10000)
        if (f.flight >= lifespan && f.dem == DemState.WAIT) { audit?.missileEnd(m, FireAudit.Fate.EXPIRED); return true }
        if (tracks != null) {
            var d = 0f
            for (t in tracks) d += t.landingAt(i)
            if (d > 0f) {
                f.hp -= d
                if (f.hp <= 0f) { intercepted++; audit?.missileEnd(m, FireAudit.Fate.PD); return true }
            }
        }
        f.pvx = f.vx; f.pvy = f.vy
        val tx = timeline.x[i]; val ty = timeline.y[i]
        val tvx = FireControl.velocityX(timeline, i)
        val tvy = FireControl.velocityY(timeline, i)
        val dx = tx - f.x; val dy = ty - f.y
        val dist = sqrt(dx * dx + dy * dy)
        val time = (i + 1) * DT
        val powered = f.flight <= info.maxFlightTime

        val mirv = info.mirv
        if (mirv != null && powered && f.flight >= mirv.minTimeToSplit &&
            dist < mirv.splitRange + target.collisionRadius && facingWithinSplit(f, mirv, dx, dy, dist)) {
            split(f, mirv, i, tx, ty, queue, subShots)
            return true
        }

        val done = when {
            info.isMine -> mine(f, dist, time)
            info.dem != null && f.dem != DemState.WAIT -> dem(f, info.dem, dist, dx, dy, time, i)
            else -> {
                if (info.dem != null && (f.flight >= info.dem.minDelay || angleTriggered(f, info.dem, tx, ty)) &&
                    dist - target.hitRadius < info.dem.triggerDistance) {
                    f.dem = DemState.TURN_TO_TARGET
                    false
                } else guided(f, powered, tx, ty, tvx, tvy, dist, time)
            }
        }
        if (done) return true
        if (tracks != null) {
            val ax = (f.vx - f.pvx) / DT; val ay = (f.vy - f.pvy) / DT
            for (t in tracks) t.engage(i, f.x, f.y, f.vx, f.vy, ax, ay)
        }
        if (tracksMissiles && powered && dist < 600f && dist < missileDistance[i]) {
            missileDistance[i] = dist
            missileBearing[i] = angleOf(f.x - tx, f.y - ty)
        }
        f.flight += DT
        return false
    }

    // ------------------------------------------------------------------ step-wise (the vanilla sim, VanillaSim.kt)

    private val live = ArrayList<Flight>()
    private val liveQueue = ArrayDeque<InFlightMissile>()
    private val liveSubShots = ArrayList<InFlightShot>()

    /**
     * Vanilla's missile-threat count (N.java:2761-2808) over this sim's live missiles, for a ship at (x, y) moving at
     * (vx, vy) with [armor] rating and [hull] left: within 2,500, damage >= 5 % of the armor rating and (>= hull / 20 or
     * >= 25 % of the armor), arriving within [within] s, ETA = distance / (closing speed + max(0, max speed - speed)).
     */
    fun threatCount(x: Float, y: Float, vx: Float, vy: Float, armor: Float, hull: Float, within: Float): Int {
        var n = 0
        for (k in live.indices) {
            val f = live[k]
            if (!(f.flight >= 0f)) continue
            val dmg = f.m.damage
            if (dmg < armor * 0.05f || (dmg * 20f < hull && dmg < armor * 0.25f)) continue
            if (etaOf(f, x, y, vx, vy) <= within) n++
        }
        return n
    }

    /**
     * Vanilla's heavy-missile count (N.java Ô00000(ship, 0, 360, range), RC4 :2858-2890) over this sim's live
     * missiles, for a ship at (x, y): within [range], damage >= 200 (fragmentation x 0.33), and not receding from the
     * ship (closing speed >= 0) unless it has no engines (unpowered: mines).
     */
    fun heavyCount(x: Float, y: Float, range: Float): Int {
        var n = 0
        for (k in live.indices) {
            val f = live[k]
            if (!(f.flight >= 0f)) continue
            val dmg = f.m.damage * (if (f.m.kind == DamageKind.FRAGMENTATION) 0.33f else 1f)
            if (dmg < 200f) continue
            val dx = x - f.x; val dy = y - f.y
            val d2 = dx * dx + dy * dy
            if (d2 > range * range) continue
            val d = sqrt(d2)
            val closing = if (d > 1e-3f) (f.vx * dx + f.vy * dy) / d else 0f
            if (closing >= 0f || f.m.info.isMine) n++
        }
        return n
    }

    /** The soonest live missile's ETA at (x, y) (vanilla's ETA, as [threatCount]), or Float.MAX_VALUE. */
    fun minEta(x: Float, y: Float, vx: Float, vy: Float): Float {
        var best = Float.MAX_VALUE
        for (k in live.indices) { val f = live[k]; if (f.flight >= 0f) best = min(best, etaOf(f, x, y, vx, vy)) }
        return best
    }

    private fun etaOf(f: Flight, x: Float, y: Float, vx: Float, vy: Float): Float {
        val dx = x - f.x; val dy = y - f.y
        val d = sqrt(dx * dx + dy * dy)
        if (d > 2500f) return Float.MAX_VALUE
        val closing = if (d > 1e-3f) ((f.vx - vx) * dx + (f.vy - vy) * dy) / d else 0f
        val speed = sqrt(f.vx * f.vx + f.vy * f.vy)
        val v = closing + max(0f, f.m.info.maxSpeed - speed)
        return if (v > 1f) d / v else 1000f
    }

    /** The distance from (x, y) to the nearest live step-wise missile in flight (launched, not yet over). */
    fun nearestLive(x: Float, y: Float): Float {
        // the nearest by squared distance, one sqrt (sqrt is monotonic: the same value as the min of the lengths)
        var best2 = Float.POSITIVE_INFINITY
        for (k in live.indices) {
            val f = live[k]
            if (!(f.flight >= 0f)) continue
            val dx = f.x - x; val dy = f.y - y
            best2 = min(best2, dx * dx + dy * dy)
        }
        return if (best2 == Float.POSITIVE_INFINITY) Float.MAX_VALUE else sqrt(best2)
    }

    /**
     * An EMP emitter's arc on the nearest live missile within [reach] of (x, y) (systems.D.advanceImpl, RC7: it flames
     * out a guided missile and disarms any, so it does no more damage): that missile's flight ends. False: none in reach.
     */
    fun zapNearest(x: Float, y: Float, reach: Float): Boolean {
        var best = -1; var best2 = reach * reach
        for (k in live.indices) {
            val f = live[k]
            if (!(f.flight >= 0f)) continue
            val dx = f.x - x; val dy = f.y - y
            val d2 = dx * dx + dy * dy
            if (d2 <= best2) { best2 = d2; best = k }
        }
        if (best < 0) return false
        intercepted++
        audit?.missileEnd(live[best].m, FireAudit.Fate.PD)
        live[best] = live[live.size - 1]; live.removeAt(live.size - 1)
        return true
    }

    /**
     * Vanilla's missileDir candidate among this sim's live missiles (CollisionAnalysisModule, shields.md §1.3) for a
     * ship at (x, y) moving (vx, vy) with [radius] and look-ahead [tLook]: within its damage (x4 for a front shield
     * within 2,000) of the hull, imminent (eta < tLook or inside R + 50, and inside R or eta < 2; R = the radii, x10 for a
     * front shield), the most dangerous by max(0, 5 - eta) x damage. Writes its bearing and score to [out] (score 0:
     * none); keeps an existing better one.
     */
    fun imminent(x: Float, y: Float, vx: Float, vy: Float, radius: Float, tLook: Float, frontShield: Boolean, out: FloatArray) {
        for (k in live.indices) {
            val f = live[k]
            if (!(f.flight >= 0f)) continue
            val dx = x - f.x; val dy = y - f.y
            val cd = sqrt(dx * dx + dy * dy)
            var d = cd - radius
            if (frontShield && d < 2000f) d *= 0.25f
            if (d > f.m.damage) continue
            val r = (radius + f.m.radius) * (if (frontShield) 10f else 1f)
            val v = if (cd > 1e-3f) ((f.vx - vx) * dx + (f.vy - vy) * dy) / cd else 0f
            val eta = if (v > 1e-3f) max(0f, cd - r) / v else Float.MAX_VALUE
            if (!((eta < tLook || cd < r + 50f) && (cd < r || eta < 2f))) continue
            val score = max(0f, 5f - eta) * f.m.damage
            if (score > out[1]) { out[0] = angleOf(f.x - x, f.y - y); out[1] = score }
        }
    }

    /** The damage of this sim's live missiles within [range] of (x, y). */
    fun damageWithin(x: Float, y: Float, range: Float): Float {
        var sum = 0f
        for (k in live.indices) {
            val f = live[k]
            if (f.flight >= 0f && length(f.x - x, f.y - y) <= range) sum += f.m.damage
        }
        return sum
    }

    /**
     * Flares (FlareAI, RC7 ai/missile/FlareAI.java:38-72): every guided missile within [reach] of (x, y) that hasn't
     * met the flare cloud [cloud] yet rolls once (each flare: one roll per missile, a miss makes it immune) and is decoyed
     * (its flight ends: it chases the flare) with [p] = 1 - (1 - chance)^flares; the roll is seeded by the missile's
     * launch state and the cloud (deterministic). Returns how many it decoyed.
     */
    fun decoy(x: Float, y: Float, reach: Float, p: Float, cloud: Int): Int {
        var n = 0
        var k = 0
        while (k < live.size) {
            val f = live[k]
            val info = f.m.info
            if (f.flight >= 0f && f.cloud != cloud && !info.isMine && info.dem == null && info.maxTurnRate > 0f &&
                length(f.x - x, f.y - y) <= reach) {
                f.cloud = cloud
                val h = ((java.lang.Float.floatToIntBits(f.m.x) * 31 + java.lang.Float.floatToIntBits(f.m.flightTime)) * 31 + cloud) *
                    1103515245 + 12345
                if (((h ushr 8) and 0xFFFF) / 65535f < p) {
                    intercepted++
                    audit?.missileEnd(f.m, FireAudit.Fate.PD)
                    live[k] = live[live.size - 1]; live.removeAt(live.size - 1)
                    n++
                    continue
                }
            }
            k++
        }
        return n
    }

    /** Appends the positions of the missiles [nearestLive] measures to [out], as x, y pairs. */
    fun liveTo(out: FloatList) {
        for (k in live.indices) {
            val f = live[k]
            if (f.flight >= 0f) { out += f.x; out += f.y }
        }
    }

    /**
     * Adds [m] to the missiles flown step by step ([advanceTo]): the vanilla sim launches them as it goes, so the
     * target's path is only known up to the current step. Hostile missiles aimed at this target (or mines) only.
     */
    fun launch(m: InFlightMissile) {
        if (m.owner == targetOwner) return
        if (!m.info.isMine && m.targetId != null && m.targetId != target.shipId) return
        live += Flight(m).also { it.tracks = tracksFor(m) }
    }

    /**
     * Flies every launched missile through step [i] (the target's path is known through it); new hits go to [hits].
     * Missile submunitions join at once; projectile submunitions land as one hit after their straight travel.
     */
    fun advanceTo(i: Int) {
        var k = 0
        while (k < live.size) {
            val f = live[k]
            var done = false
            while (f.next <= i && !done) { done = stepFlight(f, f.next, liveQueue, liveSubShots); f.next++ }
            if (done) {
                if (f.m.info.dem == null && hits.isNotEmpty() && hits[hits.size - 1].sourceId == f.m.sourceId) arrived++
                live[k] = live[live.size - 1]; live.removeAt(live.size - 1)
            } else k++
            while (liveQueue.isNotEmpty()) launch(liveQueue.removeFirst())
        }
        // indexed (perf): a for-in here allocated an iterator per target per step, almost always over an empty list
        for (sk in liveSubShots.indices) {
            val shot = liveSubShots[sk]
            val d = length(timeline.x[i] - shot.x, timeline.y[i] - shot.y)
            val speed = max(1f, length(shot.vx, shot.vy))
            hits += pool.hit(
                time = shot.delay + d / speed, damage = shot.damage, hitStrength = shot.hitStrength, emp = shot.emp,
                kind = shot.kind, delivery = shot.delivery, softFlux = shot.softFlux, conservative = false,
                fromX = shot.x, fromY = shot.y, sourceId = IN_FLIGHT,
            )
            audit?.subShotHit(shot, hits[hits.size - 1])
        }
        liveSubShots.clear()
    }

    /**
     * DEMScript's trigger angle: seen from the target at (tx, ty), the DEM is at least [DemInfo.triggerAngle] from
     * where it was spawned, so its minimum delay is skipped (DEMScript.java:232-245). False without the angle or the
     * spawn point (older snapshots).
     */
    private fun angleTriggered(f: Flight, dem: DemInfo, tx: Float, ty: Float): Boolean {
        if (dem.triggerAngle <= 0f || f.m.spawnX.isNaN()) return false
        val toSpawn = angleOf(f.m.spawnX - tx, f.m.spawnY - ty)
        val toMissile = angleOf(f.x - tx, f.y - ty)
        return abs(shortestRotation(toSpawn, toMissile)) >= dem.triggerAngle
    }

    /** MirvAI's facing tolerance: 0.1 x the target's angular size in degrees, plus max(0, arc - 1.5). */
    private fun facingWithinSplit(f: Flight, mirv: MirvInfo, dx: Float, dy: Float, dist: Float): Boolean {
        val angularSize = 2f * target.collisionRadius / (2f * Math.PI.toFloat() * max(dist, 1f)) * 360f
        val tolerance = angularSize * 0.1f + max(0f, mirv.arc - 1.5f)
        return abs(shortestRotation(f.facing, angleOf(dx, dy))) < tolerance
    }

    private fun split(
        f: Flight, mirv: MirvInfo, i: Int, tx: Float, ty: Float,
        queue: ArrayDeque<InFlightMissile>, subShots: MutableList<InFlightShot>,
    ) {
        val base = f.facing + mirv.arcOffset
        val n = mirv.numShots.coerceAtLeast(1)
        // spawned at the end of step i: simulated from step i + 1
        val start = -((i + 1) * DT)
        val sub = mirv.sub
        for (k in 0 until n) {
            // vanilla picks random angles inside the arc unless evenSpread; the even spread is their expected layout
            val angle = if (n == 1) base else base - mirv.arc / 2f + mirv.arc / (n - 1) * k
            val a = angle * DEG_TO_RAD
            val ux = cos(a); val uy = sin(a)
            val subMissile = sub.missile
            if (subMissile != null) {
                queue += InFlightMissile(
                    x = f.x, y = f.y,
                    vx = f.vx + ux * mirv.spreadSpeed, vy = f.vy + uy * mirv.spreadSpeed,
                    // missile submunitions face the target when spawned
                    facing = normalizeAngle(angleOf(tx - f.x, ty - f.y)), angularVelocity = 0f,
                    owner = f.m.owner, damage = sub.damage, emp = sub.emp, kind = sub.kind, softFlux = false,
                    info = subMissile, flightTime = start, targetId = target.shipId,
                    conservative = f.m.conservative, sourceId = f.m.sourceId, spawnX = f.x, spawnY = f.y,
                )
                audit?.missileChild(f.m, queue.last())
            } else {
                val speed = if (sub.speed > 0f) sub.speed else mirv.spreadSpeed
                subShots += InFlightShot(
                    x = f.x, y = f.y, vx = f.vx + ux * speed, vy = f.vy + uy * speed,
                    owner = f.m.owner, damage = sub.damage, hitStrength = sub.damage, emp = sub.emp,
                    kind = sub.kind, delivery = Delivery.PROJECTILE, softFlux = false,
                    timeLeft = SUBMUNITION_LIFE, delay = (i + 1) * DT,
                )
                audit?.missileSubShot(f.m, subShots[subShots.size - 1])
            }
        }
    }

    private fun mine(f: Flight, dist: Float, time: Float): Boolean {
        f.x += f.vx * DT; f.y += f.vy * DT
        if (dist <= target.hitRadius + f.m.info.mineRange * 1.1f) {
            hit(f, time, 1f, Delivery.MISSILE)
            return true
        }
        return false
    }

    private fun guided(
        f: Flight, powered: Boolean, tx: Float, ty: Float, tvx: Float, tvy: Float, dist: Float, time: Float,
    ): Boolean {
        val m = f.m
        val info = m.info
        if (!powered) {
            f.x += f.vx * DT; f.y += f.vy * DT
        } else {
            if (m.targetId != null) {
                vanillaLead(f, info, tx, ty, tvx, tvy, dist)
                val bearing = angleOf(leadX - f.x, leadY - f.y)
                turnToward(f, bearing + courseOffset(f, info, bearing, tx, ty, tvx, tvy, dist), info.maxTurnRate,
                    info.turnAcceleration)
            } else {
                dampTurn(f, info.turnAcceleration)
            }
            val a = f.facing * DEG_TO_RAD
            val fx = cos(a); val fy = sin(a)
            val speed = sqrt(f.vx * f.vx + f.vy * f.vy)
            // flying more than 90 degrees off its facing: the dot product says it without an atan2 per step
            val backwards = speed > 1f && fx * f.vx + fy * f.vy < 0f
            if (backwards) {
                val brake = min(speed, info.acceleration * DT)
                f.vx -= f.vx / speed * brake; f.vy -= f.vy / speed * brake
            } else {
                f.vx += fx * info.acceleration * DT; f.vy += fy * info.acceleration * DT
            }
            capSpeed(f, info.maxSpeed)
            f.x += f.vx * DT; f.y += f.vy * DT
        }

        if (dist > target.hitRadius + MISSILE_RADIUS) return false
        if (f.flight < info.armingTime) return false
        var scale = 1f
        if (!powered) {
            val sinceFlameout = f.flight - info.maxFlightTime
            if (sinceFlameout > info.flameoutTime - info.fadeTime && info.fadeTime > 0f) {
                val fade = ((info.flameoutTime - sinceFlameout) / info.fadeTime).coerceIn(0f, 1f)
                if (info.noCollisionWhileFading && fade < 1f) { audit?.missileEnd(m, FireAudit.Fate.EXPIRED); return true }
                if (info.reduceDamageWhileFading) scale = fade
            }
        }
        hit(f, time, scale, Delivery.MISSILE)
        return true
    }

    /** DEMScript after triggering: turn to the target, hold position in its preferred band, paint it, then fire. */
    private fun dem(f: Flight, p: DemInfo, dist: Float, dx: Float, dy: Float, time: Float, i: Int): Boolean {
        val bearing = angleOf(dx, dy)
        when (f.dem) {
            DemState.TURN_TO_TARGET -> {
                demMove(f, p, dist, bearing)
                if (abs(shortestRotation(f.facing, bearing)) <= p.targetingArc / 2f) {
                    f.dem = DemState.SIGNAL; f.demElapsed = 0f
                }
            }
            DemState.SIGNAL -> {
                demMove(f, p, dist, bearing)
                f.demElapsed += DT
                if (f.demElapsed >= p.targetingTime) { f.dem = DemState.FIRE; f.demElapsed = 0f }
            }
            DemState.FIRE -> {
                val surface = dist - target.hitRadius
                // bomb-pumped: the whole payload at once, nothing can cut it
                if (!p.payloadCutWithMissile) { demPayload(f, p, time, surface, f.demElapsed, Float.MAX_VALUE); return true }
                // otherwise this step's ticks only, holding station: point defense killing it cuts the rest
                demMove(f, p, dist, bearing)
                demPayload(f, p, time, surface, f.demElapsed, f.demElapsed + DT)
                f.demElapsed += DT
                return f.demElapsed >= p.payloadStart + p.payloadDuration - 1e-4f
            }
            else -> return true
        }
        return false
    }

    /** The payload ticks due from [from] to [to] seconds into the firing (the ones before are already fired). */
    private fun demPayload(f: Flight, p: DemInfo, time: Float, surface: Float, from: Float, to: Float) {
        val m = f.m
        if (surface > p.payloadRange) return
        if (!p.payloadIsBeam) {
            if (from <= 0f) {
                hits += pool.hit(
                    time = time, damage = p.payloadDamage, hitStrength = p.payloadDamage, emp = p.payloadEmp,
                    kind = p.payloadKind, delivery = Delivery.PROJECTILE, softFlux = false,
                    conservative = m.conservative, fromX = f.x, fromY = f.y, sourceId = m.sourceId,
                )
                audit?.missileHit(m, hits[hits.size - 1])
            }
            return
        }
        // beam payload: DPS over its full-power time, in beam ticks; the ones already fired are skipped
        val end = min(p.payloadStart + p.payloadDuration, to)
        var t = p.payloadStart
        while (t < end - 1e-4f) {
            val tick = min(FireControl.BEAM_TICK, p.payloadStart + p.payloadDuration - t)
            if (t >= from - 1e-4f) {
                hits += pool.hit(
                    time = time + (t - from), damage = p.payloadDamage * tick, hitStrength = p.payloadDamage,
                    emp = p.payloadEmp * tick, kind = p.payloadKind, delivery = Delivery.BEAM,
                    softFlux = p.payloadSoftFlux, conservative = m.conservative, fromX = f.x, fromY = f.y,
                    sourceId = m.sourceId,
                )
                audit?.missileHit(m, hits[hits.size - 1])
            }
            t += tick
        }
    }

    /** A triggered DEM's station keeping: boosted turning, closing or backing to its preferred band, braking in it. */
    private fun demMove(f: Flight, p: DemInfo, dist: Float, bearing: Float) {
        val info = f.m.info
        turnToward(f, bearing, info.maxTurnRate + p.turnRateBoost, info.turnAcceleration + p.turnRateBoost * 2f)
        val surface = dist - target.hitRadius
        val a = f.facing * DEG_TO_RAD
        val speed = sqrt(f.vx * f.vx + f.vy * f.vy)
        when {
            surface < p.preferredMin -> { f.vx -= cos(a) * info.acceleration * DT; f.vy -= sin(a) * info.acceleration * DT }
            surface > p.preferredMax -> { f.vx += cos(a) * info.acceleration * DT; f.vy += sin(a) * info.acceleration * DT }
            speed > info.maxSpeed * p.allowedDriftFraction && speed > 0f -> {
                val brake = min(speed, info.acceleration * DT)
                f.vx -= f.vx / speed * brake; f.vy -= f.vy / speed * brake
            }
        }
        capSpeed(f, info.maxSpeed)
        f.x += f.vx * DT; f.y += f.vy * DT
    }

    private fun hit(f: Flight, time: Float, scale: Float, delivery: Delivery) {
        val m = f.m
        hits += pool.hit(
            time = time, damage = m.damage * scale, hitStrength = m.damage * scale, emp = m.emp * scale,
            kind = m.kind, delivery = delivery, softFlux = m.softFlux, conservative = m.conservative,
            fromX = f.x, fromY = f.y, sourceId = m.sourceId,
        )
        audit?.missileHit(m, hits[hits.size - 1])
    }

    private var leadX = 0f
    private var leadY = 0f

    /**
     * MissileAI's course offset (MissileAI.java:137-167, 258-269, RC7): +-(15 + 15 x rand) deg, re-rolled every 1-3 s
     * (zero when the roll comes inside the missile's stopping distance + 300, or a MIRV's split range; never for
     * mines); applied while the lead bearing is within maxTurnRate x dist / maxSpeed of the facing and the missile is
     * farther than v^2 / 2a + 300 + the target's radius, faded in up to 2 v^2 / a + 300 (v: max speed + the target's
     * approach speed).
     */
    private fun courseOffset(f: Flight, info: MissileInfo, bearing: Float, tx: Float, ty: Float, tvx: Float, tvy: Float,
                             dist: Float): Float {
        if (info.isMine) return 0f
        val acc = max(10f, info.acceleration)
        val zero = info.mirv?.splitRange ?: 300f
        if (f.flight >= f.nextRoll) {
            f.nextRoll = f.flight + 1f + 2f * f.roll()
            val mag = 15f + 15f * f.roll()
            val sign = if (f.roll() < 0.5f) -1f else 1f
            f.offset = if (dist + target.hitRadius < info.maxSpeed * info.maxSpeed / acc / 2f + zero) 0f else sign * mag
        }
        if (f.offset == 0f) return 0f
        val ux = if (dist > 1e-3f) (f.x - tx) / dist else 0f
        val uy = if (dist > 1e-3f) (f.y - ty) / dist else 0f
        val v = info.maxSpeed + max(0f, tvx * ux + tvy * uy)
        val near = v * v / acc / 2f + zero
        val far = 2f * v * v / acc + zero
        if (abs(shortestRotation(f.facing, bearing)) > info.maxTurnRate * dist / max(1f, info.maxSpeed)) return 0f
        if (dist <= near + target.hitRadius) return 0f
        return f.offset * min(1f, (dist - near) / max(1f, far - near))
    }

    /**
     * Vanilla MissileAI's aim point (MissileAI.java:214-222, OO0O.java:3103-3180, RC7; guidance bonus 1), into
     * [leadX], [leadY]: the missile's own velocity damped by k / (T + k) (k = 2 x max speed / acceleration, T the gap
     * over the closing speed), vM'; the gap to the target less 0.75 x both radii over (vM' 's closing speed on the
     * target + half the max speed), capped at 10 s, is t; aim at target + (vT - vM') x t. Before v3.5 4b:
     * the plain intercept at the max speed, the quickest path. (The 15-30 deg course offset is not
     * ported.)
     */
    private fun vanillaLead(f: Flight, info: MissileInfo, tx: Float, ty: Float, tvx: Float, tvy: Float, dist: Float) {
        val gap = max(0f, dist - 0.75f * (MISSILE_RADIUS + target.hitRadius))
        val ux = if (dist > 1e-3f) (tx - f.x) / dist else 0f
        val uy = if (dist > 1e-3f) (ty - f.y) / dist else 0f
        val closing = max(100f, info.maxSpeed - (tvx * ux + tvy * uy))
        val tGap = max(0.1f, gap / closing)
        val k = 2f * info.maxSpeed / max(10f, info.acceleration)
        val damp = k / (tGap + k)
        val rx = tvx - f.vx * damp; val ry = tvy - f.vy * damp
        // the closing speed of the damped missile on the target (OO0O.java:404-409), plus half the max speed
        var s = -(rx * ux + ry * uy) + 0.5f * info.maxSpeed
        if (s <= 10f) s = 20f
        val t = (gap / s).coerceIn(0f, 10f)
        leadX = tx + rx * t
        leadY = ty + ry * t
    }

    private fun turnToward(f: Flight, desired: Float, maxRate: Float, accel: Float) {
        val acc = max(accel, 1f)
        val need = shortestRotation(f.facing, desired)
        val stopping = f.angVel * f.angVel / (2f * acc)
        val towards = sign(need) == sign(f.angVel) && abs(f.angVel) > 0.1f
        if (towards && abs(need) <= stopping) {
            val change = acc * DT
            f.angVel = if (abs(f.angVel) <= change) 0f else f.angVel - sign(f.angVel) * change
        } else {
            f.angVel += sign(need) * acc * DT
        }
        f.angVel = f.angVel.coerceIn(-maxRate, maxRate)
        f.facing = normalizeAngle(f.facing + f.angVel * DT)
    }

    private fun dampTurn(f: Flight, accel: Float) {
        val change = accel * DT
        f.angVel = if (abs(f.angVel) <= change) 0f else f.angVel - sign(f.angVel) * change
        f.facing = normalizeAngle(f.facing + f.angVel * DT)
    }

    private fun capSpeed(f: Flight, maxSpeed: Float) {
        val speed = sqrt(f.vx * f.vx + f.vy * f.vy)
        if (speed > maxSpeed && speed > 0f) { f.vx *= maxSpeed / speed; f.vy *= maxSpeed / speed }
    }

    /** Sweeps each shot against the target's path; a hit is recorded where the shot first touches its hit circle. */
    fun shoot(shots: List<InFlightShot>, sourceId: String = IN_FLIGHT) {
        val r = target.hitRadius + 10f
        val rSq = r * r
        val x0 = timeline.x[0]; val y0 = timeline.y[0]
        for (shot in shots) {
            if (shot.owner == targetOwner) continue
            val speed = length(shot.vx, shot.vy)
            val reach = (speed + 1500f) * (shot.timeLeft + shot.delay) + r
            val ox = shot.x - x0; val oy = shot.y - y0
            if (ox * ox + oy * oy > reach * reach) continue
            for (i in 0 until steps) {
                val tStart = i * DT
                if (tStart + DT <= shot.delay) continue
                val tFlight = max(0f, tStart - shot.delay)
                if (tFlight > shot.timeLeft) break
                val sx = if (i == 0) x0 else timeline.x[i - 1]
                val sy = if (i == 0) y0 else timeline.y[i - 1]
                val ex = timeline.x[i]; val ey = timeline.y[i]
                val px = shot.x + shot.vx * tFlight
                val py = shot.y + shot.vy * tFlight
                val vRelX = shot.vx - (ex - sx) / DT
                val vRelY = shot.vy - (ey - sy) / DT
                val dsx = px - sx; val dsy = py - sy
                val c = dsx * dsx + dsy * dsy - rSq
                if (c <= 0f) { record(shot, max(tStart, shot.delay), px, py, sourceId); break }
                val dot = dsx * vRelX + dsy * vRelY
                if (dot > 0f) continue
                val a = vRelX * vRelX + vRelY * vRelY
                if (a < 1e-4f) continue
                val disc = dot * dot - a * c
                if (disc < 0f) continue
                val tau = (-dot - sqrt(disc)) / a
                if (tau in 0f..DT && tFlight + tau <= shot.timeLeft) {
                    record(shot, max(tStart, shot.delay) + tau, px + shot.vx * tau, py + shot.vy * tau, sourceId)
                    break
                }
            }
        }
    }

    private fun record(shot: InFlightShot, time: Float, x: Float, y: Float, sourceId: String) {
        hits += pool.hit(
            time = time, damage = shot.damage, hitStrength = shot.hitStrength, emp = shot.emp, kind = shot.kind,
            delivery = shot.delivery, softFlux = shot.softFlux, conservative = false,
            fromX = x, fromY = y, sourceId = sourceId,
        )
    }

    companion object {
        /** Added to the target's hit radius for missile contact. */
        const val MISSILE_RADIUS = 15f
        /** How long a ballistic MIRV submunition flies when its range isn't known. */
        const val SUBMUNITION_LIFE = 3f
    }
}
