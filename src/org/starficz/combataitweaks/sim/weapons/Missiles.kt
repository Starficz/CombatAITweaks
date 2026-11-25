package org.starficz.combataitweaks.sim.weapons

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*

/** Where a missile whose target is gone goes ([MissileSim.retargetLive]): the sim of its new target, or null. */
fun interface MissileRetarget { fun pick(x: Float, y: Float, owner: Int): MissileSim? }

/** Ships a missile can run into on its way to its target ([MissileSim.blockers]). */
fun interface MissileBlockers {
    /**
     * Whether missile [m]'s step i from (x0, y0) to (x1, y1) at [time] runs into a ship other than its target (one
     * hostile to it): that ship takes the hit (the implementation queues it) and true is returned.
     */
    fun absorb(m: InFlightMissile, x0: Float, y0: Float, x1: Float, y1: Float, time: Float, i: Int): Boolean
}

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
/** [MissileSim.forEachLive]'s per-missile view (no allocation). */
/** A ship's collision radius toward (x, y) at step i ([MissileSim.hitShape]). */
fun interface HitShape { fun radius(x: Float, y: Float, i: Int): Float }

/** One live missile for vanilla's incoming-damage scan ([MissileSim.forEachIncoming]); a reused view. */
class IncomingMissile {
    var x = 0f; var y = 0f; var vx = 0f; var vy = 0f
    var owner = 0
    var sourceId = ""
    var targetId: String? = null
    /** Damage per hit (with the shooter's damage-vs-size), EMP, type. */
    var damage = 0f; var emp = 0f
    var kind = DamageKind.ENERGY
    /** Its collision class hits its own side's ships too (MISSILE_FF). */
    var friendlyFire = false
    var fizzling = false
    /** Missile.getEtaModifier (negative for a waiting DEM or a DEM-carrying MIRV). */
    var etaModifier = 0f
    /** Its AI is a GuidedMissileAI, and it is agile (C.java:476-484: heatseeker, or fast-turning and quick). */
    var guided = false
    var agile = false
    var isMine = false
    var minePrimed = false
    var untilBlast = 0f
    var mineRange = 0f
}

fun interface IncomingMissileVisitor { fun visit(m: IncomingMissile) }

fun interface LiveMissileVisitor {
    /**
     * One live missile: position and velocity (world, engine units), collision radius, owner, damage per hit (with the
     * shooter's damage-vs-size), max speed, vanilla's Missile.getEtaModifier (negative for a waiting DEM or a DEM-carrying
     * MIRV, else 0), the target ship's id (null: none), whether it is a mine, its blast range, and its seconds to the
     * blast once primed (NaN: not a primed mine), whether vanilla counts it guided ([isGuidedMissile]) and its damage
     * type (Missile.getDamageType: the danger scan, C.java:404-684).
     */
    fun visit(x: Float, y: Float, vx: Float, vy: Float, radius: Float, owner: Int, damage: Float, maxSpeed: Float,
              etaModifier: Float, targetId: String?, isMine: Boolean, mineRange: Float, untilBlast: Float, isGuided: Boolean,
              kind: DamageKind)
}

/**
 * Vanilla's Missile.isGuided(): its AI is a GuidedMissileAI (Missile.java:688-690, RC7). The spec's missile type picks
 * the AI (loading/specs/_c130.java:118-150): MISSILE (DEMs too), MISSILE_TWO_STAGE_SECOND_UNGUIDED, HEATSEEKER,
 * CIRCLE_TARGET and MIRV are; ROCKET isn't; mines fly a GuidedProximityFuseAI (guided). Read by the flare AI's arc
 * (E.java:96-115: 180 deg guided, 90 unguided). Unknown type (older snapshots): it turns.
 */
/** The spec's missile type MISSILE_TWO_STAGE_SECOND_UNGUIDED: MissileTwoStageSecondUnguidedAI (Squall, Atropos, MIRV warheads). */
internal const val TWO_STAGE = "MISSILE_TWO_STAGE_SECOND_UNGUIDED"

/**
 * A two-stage missile in flight past its aiming stage (MissileTwoStageSecondUnguidedAI.seekTarget, RC7): the AI holds
 * the flight time at 0 while it aims, so a captured one that has flown longer than a frame flies a fixed heading.
 */
internal fun InFlightMissile.twoStageLocked(): Boolean = info.isTwoStage && flightTime > 0.15f

/** Flies straight on whatever it meets: no target (rockets, lost targets) or a two-stage missile past its aiming. */
internal fun InFlightMissile.fliesStraight(): Boolean = targetId == null || twoStageLocked()

fun MissileInfo.isGuidedMissile(): Boolean = isGuided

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
    /**
     * The target's collision radius toward a point at step i: its shield's where the shield covers that side, else its
     * hull's ([FireControl.collisionRadius]); null: its hit radius all round.
     */
    internal var hitShape: HitShape? = null

    /**
     * The target's radius toward a point at step i, its hull only (vanilla's OO0O.java:3297 effective radius with no
     * shield: [FireControl.effRadius]); null: its collision radius. MISSILE_SPREAD's aim offset reads it.
     */
    internal var aimShape: HitShape? = null
    /** The step [stepFlight] is on (the aim shape's step). */
    private var curStep = 0

    /** Per-side spatial index for fleet PD; set by `VanillaSim` to avoid per-missile track allocations. */
    internal var pdFleet: PdFleet? = null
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
    /** Damage each shooter fired per step ([FireControl.firedBy]): MIRV warheads count here, when they split. */
    var firedBy: HashMap<String, FloatArray>? = null

    /** Per step: bearing from the target to the nearest powered missile within 600 units closing on it, or NaN. */
    /** Only for omni shields ([FireControl.omniFacing] combines them); empty otherwise. */
    private val tracksMissiles = target.shield == ShieldKind.OMNI
    val missileBearing = if (!tracksMissiles) FloatArray(0)
        else pool?.floats(steps, Float.NaN) ?: FloatArray(steps) { Float.NaN }
    private val missileDistance = if (!tracksMissiles) FloatArray(0)
        else pool?.floats(steps, Float.MAX_VALUE) ?: FloatArray(steps) { Float.MAX_VALUE }

    private inner class Flight(val m: InFlightMissile) {
        var x = m.x; var y = m.y
        var vx = m.vx; var vy = m.vy
        var facing = m.facing
        var angVel = m.angularVelocity
        var flight = m.flightTime
        var dem = m.demState
        var demElapsed = m.demElapsed
        var pvx = m.vx; var pvy = m.vy
        /** The PD tracking it (one per defending ship), lazily tracked via [pdFleet] or eagerly via [fleetPd]. */
        var tracks: Array<PdFire.Track>? = null
        var activeTracks: ArrayList<PdFire.Track>? = null
        var hp = m.hitpoints
        /** Step-wise flights: the next step to fly. */
        var next = 0
        /**
         * MissileAI's course offset (updateCourseOffset): +-15-30 deg, re-rolled every 1-3 s of flight, from a
         * per-missile seed (its launch state: vanilla's roll is random, the sim's must replay the same).
         */
        var rng = (java.lang.Float.floatToIntBits(m.x) * 31 + java.lang.Float.floatToIntBits(m.y)) * 31 +
            java.lang.Float.floatToIntBits(m.flightTime) xor 0x5DEECE66 xor (rollSalt?.let { (it + 1) * -0x61c88647 } ?: 0)
        var offset = 0f
        var nextRoll = -1f
        /** MissileAI: past acquireAndPrepare (facing within 10 deg of the target once). HeatseekerAI: its final approach. */
        var seeking = m.flightTime > 0.2f
        var finalApproach = false
        /** HeatseekerAI's orbit radius offset (0-100), rolled at its first step. */
        var radiusOffset = Float.NaN
        /** The last flare cloud it rolled against ([decoy]; 0: none). */
        var cloud = 0
        /** The flare it chases ([lure]: its [FlareField.id]; -1 none), and the flares whose roll it failed (immune). */
        var flare = -1
        var immune: IntArray? = null
        var nImmune = 0
        fun immuneTo(fid: Int): Boolean { val im = immune ?: return false; for (q in 0 until nImmune) if (im[q] == fid) return true; return false }
        fun addImmune(fid: Int) {
            val im = immune ?: IntArray(4).also { immune = it }
            if (nImmune == im.size) immune = im.copyOf(nImmune * 2)
            immune!![nImmune++] = fid
        }
        fun roll(): Float { rng = rng * 1103515245 + 12345; return ((rng ushr 8) and 0xFFFF) / 65535f }
        /** Per-missile rolls (seeded like [offset]): armed after flameout (Missile.java:242), its MIRV split range. */
        val armedFizzling = m.info.dudChance <= 0f || roll() > m.info.dudChance
        val splitRange = m.info.mirv?.let { it.splitRange - it.splitRangeRange / 2f + it.splitRangeRange * roll() } ?: 0f
        /** DEMScript's per-missile values for a launcher's DEM (its rolls), else the captured ones. */
        val dem0 = m.info.dem
        val demMinDelay = demRolled(dem0?.minDelay, 0)
        val demTrigger = demRolled(dem0?.triggerDistance, 1)
        val demPrefMin = demRolled(dem0?.preferredMin, 2)
        val demPrefMax = demRolled(dem0?.preferredMax, 3)
        val demTargeting = demRolled(dem0?.targetingTime, 4)
        /** Precomputed negative etaModifier when active (DEM not in FIRE, or DEM-carrying MIRV). */
        val cachedEtaMod = when {
            dem0 != null -> -demTrigger / max(50f, m.info.maxSpeed)
            m.info.hasMirvDem -> -splitRange / max(50f, m.info.maxSpeed)
            else -> 0f
        }
        private fun demRolled(mid: Float?, q: Int): Float {
            if (mid == null) return 0f
            val h = dem0!!.rollHalf
            return if (q < h.size && h[q] > 0f) mid - h[q] + 2f * h[q] * roll() else mid
        }
        /** A proximity mine primed at this flight time (NaN: not yet); hit by a hostile missile (destroyed). */
        var primedAt = Float.NaN
        var clashed = false
        /** Gunfire it took on a line of fire ([MissileScreen]) and PD fire ([pdHit]): damage landing per step (null: none). */
        var shot: FloatArray? = null
        /**
         * Gunfire and PD damage queued on it ([shot]) and not yet taken off [hp]: it is dead to later fire once this
         * reaches [hp] (the screen used to compare the sum of all it ever took, damage already off [hp] included, so a
         * Locust at half hitpoints turned immune to every further shot).
         */
        var due = 0f
        /** Whose damage it took last ([pdHit]: the PD weapon's id; "gun": fire aimed at a ship): the audit's killer. */
        var lastBy: String? = null
        /** MissileTwoStageSecondUnguidedAI: seconds spent aiming, and the heading it locked (NaN: still aiming). */
        var seekElapsed = 0f
        /** MISSILE_SPREAD's offset multiplier in [-1, 1], rolled at its first aim (NaN: not yet). */
        var spreadMult = Float.NaN
        var fixedHeading = if (m.twoStageLocked()) m.facing else Float.NaN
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

    /** The PD trackers for missile [m]: every defender's (fleet-wide) or the target's own; null when none or [pdFleet] handles it. */
    private fun tracksFor(m: InFlightMissile): Array<PdFire.Track>? {
        if (pdFleet != null) return null
        val list = fleetPd?.mapNotNull { it.track(m.hitpoints, m.radius) } ?: listOfNotNull(pdFire?.track(m.hitpoints, m.radius))
        return if (list.isEmpty()) null else list.toTypedArray()
    }

    /** One step of [f]'s flight; true when it is over (hit, intercepted, split, expired). */
    private fun stepFlight(f: Flight, i: Int, queue: ArrayDeque<InFlightMissile>, subShots: MutableList<InFlightShot>): Boolean {
        val m = f.m
        val info = m.info
        val lifespan = info.maxFlightTime + info.flameoutTime
        val tracks = f.tracks
        val pf = pdFleet
        curStep = i
        if (f.flight < 0f) { f.flight += DT; return false }
        // destroyed by a hostile missile it ran into ([missileClash])
        if (f.clashed) { intercepted++; audit?.missileEnd(m, FireAudit.Fate.BLOCKED); return true }
        // a triggered DEM flies on until its sequence ends (DEMScript sets its flight time to 10000)
        if (f.flight >= lifespan && f.dem == DemState.WAIT) { audit?.missileEnd(m, FireAudit.Fate.EXPIRED); return true }
        if (pf != null) {
            val act = f.activeTracks
            if (act != null) {
                pf.beforeStep(i)
                var d = 0f
                for (q in 0 until act.size) d += act[q].landingRaw(i)
                if (d > 0f) {
                    f.hp -= d
                    if (f.hp <= 0f) { intercepted++; audit?.missileEnd(m, FireAudit.Fate.PD); return true }
                }
            }
        } else if (tracks != null) {
            var d = 0f
            for (t in tracks) d += t.landingAt(i)
            if (d > 0f) {
                f.hp -= d
                if (f.hp <= 0f) { intercepted++; audit?.missileEnd(m, FireAudit.Fate.PD); return true }
            }
        }
        // gunfire aimed at ships it crossed ([MissileScreen])
        val sh = f.shot
        if (sh != null && i < sh.size && sh[i] > 0f) {
            f.hp -= sh[i]; f.due -= sh[i]
            if (f.hp <= 0f) f.lastBy?.let { audit?.missileKiller(m, it) }
            if (f.hp <= 0f) { intercepted++; audit?.missileEnd(m, FireAudit.Fate.PD); return true }
        }
        f.pvx = f.vx; f.pvy = f.vy
        val tx = timeline.x[i]; val ty = timeline.y[i]
        val tvx = FireControl.velocityX(timeline, i)
        val tvy = FireControl.velocityY(timeline, i)
        val dx = tx - f.x; val dy = ty - f.y
        val dist = sqrt(dx * dx + dy * dy)
        val time = (i + 1) * DT
        val powered = f.flight <= info.maxFlightTime
        // a lured missile flies at its flare (GuidedMissileAI.setTarget, FlareAI.java:63-64, RC7) while it lives; then its
        // target is invalid and it re-acquires (the sim: its ship again)
        val fl = shots?.pd?.flares
        var fq = -1
        if (f.flare >= 0 && fl != null) { fq = fl.indexOf(f.flare); if (fq < 0 || !fl.live(fq, time)) { f.flare = -1; fq = -1 } }
        val x0 = f.x; val y0 = f.y

        val mirv = info.mirv
        // MirvAI checks the split while fizzling too (MirvAI.java:156-159, RC7; the sim used to need powered flight)
        // its split range rolled per missile (MirvAI.java:130); canSplitEarly: past 1 s and due to arrive within the
        // minimum time to split (:140-157)
        if (fq < 0 && mirv != null && (f.flight >= mirv.minTimeToSplit || (mirv.canSplitEarly && f.flight > 1f &&
                splitEta(f, mirv, dist, tx, ty, tvx, tvy) < mirv.minTimeToSplit - f.flight)) &&
            dist < f.splitRange + target.collisionRadius && facingWithinSplit(f, mirv, dx, dy, dist)) {
            split(f, mirv, i, tx, ty, queue, subShots)
            return true
        }

        val done = when {
            info.isMine -> mine(f, dist, time)
            info.dem != null && f.dem != DemState.WAIT -> dem(f, info.dem, dist, dx, dy, time, i)
            else -> {
                if (info.dem != null && (f.flight >= f.demMinDelay || angleTriggered(f, info.dem, tx, ty)) &&
                    dist - target.hitRadius < f.demTrigger) {
                    f.dem = DemState.TURN_TO_TARGET
                    false
                } else if (fq >= 0) {
                    val fx = fl!!.x[fq] - f.x; val fy = fl.y[fq] - f.y
                    guided(f, powered, fl.x[fq], fl.y[fq], fl.vx[fq], fl.vy[fq], sqrt(fx * fx + fy * fy), time, i, dist)
                } else guided(f, powered, tx, ty, tvx, tvy, dist, time, i)
            }
        }
        if (done) return true
        if (fl != null && fl.n > 0 && !info.isMine && (info.dem == null || f.dem == DemState.WAIT) && hitsFlare(f, fl, x0, y0, time, powered)) return true
        if (pf != null) {
            if (m.hitpoints > 0f) {
                val ax = (f.vx - f.pvx) / DT; val ay = (f.vy - f.pvy) / DT
                f.activeTracks = pf.engage(f.activeTracks, i, f.x, f.y, f.vx, f.vy, ax, ay, m.hitpoints, m.radius)
            }
        } else if (tracks != null) {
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
    /** Each of [liveSubShots]' launching ship (its missile's [InFlightMissile.sourceId]): its hits are that ship's. */
    private val liveSubSources = ArrayList<String>()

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

    /** Vanilla's Missile.getEtaModifier (DEMScript.java:186-188, 351; MirvAI.java:89-90): negative while a DEM awaits
     *  firing (so heavyCount keeps orbiting/drifting DEMs even when closing < 0) or on a DEM-carrying MIRV like Hydra. */
    private fun etaMod(f: Flight): Float {
        if (f.dem0 != null) return if (f.dem != DemState.FIRE) f.cachedEtaMod else 0f
        return f.cachedEtaMod
    }

    /**
     * Vanilla's heavy-missile count (N.java Ô00000(ship, 0, 360, range), RC4 :2858-2890) over this sim's live
     * missiles, for a ship at (x, y) moving (vx, vy): within [range], damage >= 200 (fragmentation x 0.33), and either
     * closing relative to the ship or carrying a negative etaModifier (Orbiting/waiting DEMs, Hydra MIRVs) or a mine.
     */
    fun heavyCount(x: Float, y: Float, range: Float, vx: Float = 0f, vy: Float = 0f): Int {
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
            val closing = if (d > 1e-3f) ((f.vx - vx) * dx + (f.vy - vy) * dy) / d else 0f
            if (closing >= 0f || etaMod(f) < 0f || f.m.info.isMine) n++
        }
        return n
    }

    /**
     * This sim's share of vanilla's heavy-missile count for ship [shipId] of side [owner] at (x, y) moving (vx, vy),
     * as a kill volley's target (OO0O.java:2753-2790, RC7; AttackAIModule.java:923 asks it with range 3,500): every
     * missile of the other side, or of any side when its collision class hits its own side's ships too, with damage
     * >= 200 (fragmentation x 0.33) within [range]; a guided one (its AI a GuidedMissileAI: not a DEM past its WAIT,
     * whose DEMScript takes over the AI, DEMScript.java:257) only when that AI's target is the ship; and closing on
     * the ship or carrying a negative etaModifier. A mine counts toward the ship whose sim holds it, as [heavyCount].
     * So a rocket, or a DEM warhead firing at a neighbour, counts toward every ship it closes on.
     */
    fun heavyCountFor(shipId: String, owner: Int, x: Float, y: Float, range: Float, vx: Float, vy: Float): Int {
        var n = 0
        val ownSim = shipId == target.shipId
        for (k in live.indices) {
            val f = live[k]
            if (!(f.flight >= 0f)) continue
            val m = f.m; val info = m.info
            if (m.owner == owner && !m.friendlyFire) continue
            val dmg = m.damage * (if (m.kind == DamageKind.FRAGMENTATION) 0.33f else 1f)
            if (dmg < 200f) continue
            val dx = x - f.x; val dy = y - f.y
            val d2 = dx * dx + dy * dy
            if (d2 > range * range) continue
            if (info.isMine) { if (ownSim) n++; continue }
            val guided = info.isGuidedMissile() && (info.dem == null || f.dem == DemState.WAIT)
            if (guided && m.targetId != shipId) continue
            val d = sqrt(d2)
            val closing = if (d > 1e-3f) ((f.vx - vx) * dx + (f.vy - vy) * dy) / d else 0f
            if (closing >= 0f || etaMod(f) < 0f) n++
        }
        return n
    }

    /**
     * The guided missiles in flight at this sim's target, for the incoming-ordnance scan (C.java:420-684, RC7): each one
     * (not a mine) due within [within] s (vanilla's ETA, as [threatCount]) as (damage, DamageKind ordinal, eta, x, y)
     * into [out], at most out.size / 5; returns how many.
     */
    fun inbound(x: Float, y: Float, vx: Float, vy: Float, within: Float, out: FloatArray): Int {
        var n = 0
        val max = out.size / 5
        for (k in live.indices) {
            if (n >= max) break
            val f = live[k]
            if (!(f.flight >= 0f) || f.m.info.isMine) continue
            val eta = etaOf(f, x, y, vx, vy)
            if (eta > within) continue
            val o = n * 5
            out[o] = f.m.damage; out[o + 1] = f.m.kind.ordinal.toFloat(); out[o + 2] = eta; out[o + 3] = f.x; out[o + 4] = f.y
            n++
        }
        return n
    }

    /** True when at least one step-wise missile is currently active in [live]. */
    internal val hasLive: Boolean get() = live.isNotEmpty()

    /** The field's projectiles in flight ([ShotField]): MIRV projectile warheads join it; null: not kept. */
    internal var shots: ShotField? = null

    /** [forEachIncoming]'s view, reused. */
    private val incomingView = IncomingMissile()

    /**
     * Read-only: each live missile in flight (launched, not yet over) of this sim, for vanilla's incoming-damage scan
     * (C.java:427-480, RC7). Changes nothing.
     */
    fun forEachIncoming(visit: IncomingMissileVisitor) {
        val n = live.size
        if (n == 0) return
        val v = incomingView
        for (k in 0 until n) {
            val f = live[k]
            if (!(f.flight >= 0f)) continue
            fillIncoming(f, v)
            visit.visit(v)
        }
    }

    /** Bounding-box (+ optional squared-distance & friendly-no-FF) filtered [forEachIncoming] (exact). */
    fun forEachIncomingNear(bx: Float, by: Float, range: Float, visit: IncomingMissileVisitor,
                            aOwn: Int = -1, range2: Float = Float.POSITIVE_INFINITY) {
        val n = live.size
        if (n == 0) return
        val v = incomingView
        for (k in 0 until n) {
            val f = live[k]
            if (!(f.flight >= 0f)) continue
            val dx = bx - f.x
            if (abs(dx) > range) continue
            val dy = by - f.y
            if (abs(dy) > range) continue
            if (dx * dx + dy * dy > range2) continue
            val m = f.m
            if (aOwn >= 0 && m.owner == aOwn && !m.friendlyFire && !m.info.isMine &&
                !(m.info.maxFlightTime > 0f && f.flight > m.info.maxFlightTime)) continue
            fillIncoming(f, v)
            visit.visit(v)
        }
    }

    private fun fillIncoming(f: Flight, v: IncomingMissile) {
        val m = f.m; val info = m.info
        v.x = f.x; v.y = f.y; v.vx = f.vx; v.vy = f.vy
        v.owner = m.owner; v.sourceId = m.sourceId; v.targetId = m.targetId
        v.damage = m.damage; v.emp = m.emp; v.kind = m.kind; v.friendlyFire = m.friendlyFire
        v.fizzling = info.maxFlightTime > 0f && f.flight > info.maxFlightTime
        v.etaModifier = etaMod(f)
        v.guided = info.isGuided && (info.dem == null || f.dem == DemState.WAIT)
        v.agile = info.isAgile
        v.isMine = info.isMine
        v.minePrimed = info.isMine && !f.primedAt.isNaN()
        v.untilBlast = if (v.minePrimed) max(0f, info.mineDelay - (f.flight - f.primedAt)) else 0f
        v.mineRange = if (info.mineRange > 0f) info.mineRange else info.mineTrigger
    }

    /**
     * Read-only: each live step-wise missile in flight (launched, not yet over) of this sim, for the collision-avoidance
     * scan (CollisionAnalysisModule.java:300-430, 555-667, RC7). Changes nothing.
     */
    fun forEachLive(visit: LiveMissileVisitor) {
        val n = live.size
        if (n == 0) return
        for (k in 0 until n) {
            val f = live[k]
            if (!(f.flight >= 0f)) continue
            val m = f.m; val info = m.info
            val untilBlast = if (info.isMine && !f.primedAt.isNaN()) max(0f, info.mineDelay - (f.flight - f.primedAt)) else Float.NaN
            visit.visit(f.x, f.y, f.vx, f.vy, m.radius, m.owner, m.damage, info.maxSpeed, etaMod(f), m.targetId,
                info.isMine, if (info.mineRange > 0f) info.mineRange else info.mineTrigger, untilBlast, info.isGuided, m.kind)
        }
    }

    /** Bounding-box filtered [forEachLive] (exact: mines always pass when [includeMines], else within [pad] + radius). */
    fun forEachLiveNear(bx: Float, by: Float, pad: Float, visit: LiveMissileVisitor, includeMines: Boolean = true) {
        val n = live.size
        if (n == 0) return
        for (k in 0 until n) {
            val f = live[k]
            if (!(f.flight >= 0f)) continue
            val m = f.m; val info = m.info
            if (!includeMines || !info.isMine) {
                val lim = pad + m.radius
                if (abs(bx - f.x) > lim || abs(by - f.y) > lim) continue
            }
            val untilBlast = if (info.isMine && !f.primedAt.isNaN()) max(0f, info.mineDelay - (f.flight - f.primedAt)) else Float.NaN
            visit.visit(f.x, f.y, f.vx, f.vy, m.radius, m.owner, m.damage, info.maxSpeed, etaMod(f), m.targetId,
                info.isMine, if (info.mineRange > 0f) info.mineRange else info.mineTrigger, untilBlast, info.isGuided, m.kind)
        }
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
        return if (v > 1f) d / v + etaMod(f) else 1000f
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

    /**
     * A live missile that could reach (x, y) within [window] s at its top speed, from within its reach + [pad]
     * (CAT's shield rule, [org.starficz.combataitweaks.plan.CatShield.missileNear]).
     */
    fun anyNear(x: Float, y: Float, window: Float, pad: Float): Boolean {
        for (k in live.indices) {
            val f = live[k]
            if (f.flight >= 0f && org.starficz.combataitweaks.plan.CatShield.missileNear(f.x - x, f.y - y,
                    f.m.info.maxSpeed, window, pad)) return true
        }
        return false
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
                val h = ((java.lang.Float.floatToIntBits(f.m.x) * 31 + java.lang.Float.floatToIntBits(f.m.flightTime)) * 31 + cloud + (rollSalt?.let { (it + 1) * 40503 } ?: 0)) *
                    1103515245 + 12345
                if (((h ushr 8) and 0xFFFF) / 65535f < p) {
                    intercepted++
                    audit?.missileEnd(f.m, FireAudit.Fate.FLARE)
                    live[k] = live[live.size - 1]; live.removeAt(live.size - 1)
                    n++
                    continue
                }
            }
            k++
        }
        return n
    }

    /**
     * A flare's lure scan (FlareAI.java:49-70 / SeekerFlareAI.java:77-97, RC7): every hostile guided missile (a
     * GuidedMissileAI: not a rocket, mine or DEM) within [range] of (x, y) not immune to flare [fid] rolls [chance], and
     * its source ship's ECCM chance against it; a hit makes the flare its target ([Flight.flare]), a miss immune to it.
     * [own] is the flare's side, [i] the step (the rolls' seed with the missile's launch state and the roll salt).
     */
    fun lure(x: Float, y: Float, range: Float, chance: Float, fid: Int, own: Int, i: Int, shooterOf: (String) -> SimShooter?) {
        for (k in live.indices) {
            val f = live[k]
            val info = f.m.info
            if (!(f.flight >= 0f) || f.m.owner == own || info.isMine || info.dem != null || info.isRocket ||
                info.maxTurnRate <= 0f || f.immuneTo(fid)) continue
            val dx = f.x - x; val dy = f.y - y
            if (dx * dx + dy * dy > range * range) continue
            var h = (java.lang.Float.floatToIntBits(f.m.x) * 31 + java.lang.Float.floatToIntBits(f.m.flightTime)) * 31 + fid
            h = (h * 31 + i) * 31 + (rollSalt?.let { (it + 1) * 40503 } ?: 0)
            h = h * 1103515245 + 12345
            val r1 = ((h ushr 8) and 0xFFFF) / 65535f
            h = h * 1103515245 + 12345
            val r2 = ((h ushr 8) and 0xFFFF) / 65535f
            if (r1 <= chance && !(eccmOf(shooterOf(f.m.sourceId)) > r2)) f.flare = fid else f.addImmune(fid)
        }
    }

    /**
     * Whether [f], moved this step from ([x0], [y0]), ran into a live hostile flare (D.java:63-80, RC7): a missile
     * whose spec explodes on flares (all but a few; explodesWhenHittingFlares defaults true) is the damager: it ends
     * there (fate FLARE) and the flare takes its damage. Unarmed missiles bump off (D.java:104-131); after flameout
     * only one that still collides.
     */
    private fun hitsFlare(f: Flight, fl: FlareField, x0: Float, y0: Float, time: Float, powered: Boolean): Boolean {
        val info = f.m.info
        if (f.flight < info.armingTime || (!powered && !info.flameoutCollides)) return false
        val mr = if (f.m.radius > 0f) f.m.radius else MISSILE_RADIUS
        val sx = f.x - x0; val sy = f.y - y0
        val s2 = sx * sx + sy * sy
        for (k in 0 until fl.n) {
            if (fl.owner[k] == f.m.owner || !fl.live(k, time)) continue
            val r = mr + fl.radius[k]
            val px = fl.x[k] - x0; val py = fl.y[k] - y0
            val u = if (s2 > 1e-6f) ((px * sx + py * sy) / s2).coerceIn(0f, 1f) else 0f
            val ex = px - sx * u; val ey = py - sy * u
            if (ex * ex + ey * ey > r * r) continue
            fl.hit(k, f.m.damage)
            audit?.missileEnd(f.m, FireAudit.Fate.FLARE)
            return true
        }
        return false
    }

    /**
     * Appends the positions of the missiles [nearestLive] measures to [out], as x, y pairs, and to [guided] (when given)
     * 1 or 0 per missile in the same order: whether vanilla counts it guided ([isGuidedMissile]).
     */
    fun liveTo(out: FloatList, guided: FloatList? = null) {
        for (k in live.indices) {
            val f = live[k]
            if (f.flight >= 0f) {
                out += f.x; out += f.y
                if (guided != null) guided += if (f.m.info.isGuidedMissile()) 1f else 0f
            }
        }
    }

    /**
     * Adds [m] to the missiles flown step by step ([advanceTo]): the vanilla sim launches them as it goes, so the
     * target's path is only known up to the current step. Hostile missiles aimed at this target (or mines) only.
     */
    fun launch(m: InFlightMissile) {
        if (m.owner == targetOwner) return
        if (!m.info.isMine && !m.fliesStraight() && m.targetId != target.shipId) return
        live += Flight(m).also { it.tracks = tracksFor(m) }
    }

    /** One live DEM flight as [demFlights] shows it (a reused view: copy what you keep). */
    class DemView {
        var x = 0f; var y = 0f; var facing = 0f
        var owner = 0
        var state = DemState.WAIT
        /** Its targeting laser's range ([DemInfo.laserRange]; 0: none). */
        var laserRange = 0f
        /** The payload weapon's range ([DemInfo.payloadRange]; Float.MAX_VALUE unknown), damage, and beam (else burst). */
        var payloadRange = 0f
        var payloadDamage = 0f
        var payloadIsBeam = false
        /** The drone weapons' mount sizes ([DemInfo.laserSize] / [DemInfo.payloadSize]: 1 small, 2 medium, 3 large, 0 unknown) and STRIKE / DANGEROUS hints. */
        var laserSize = 0
        var payloadSize = 0
        var laserStrike = false
        var payloadStrike = false
    }
    private val demView = DemView()

    /**
     * Read-only: each live DEM flight past its wait (TURN_TO_TARGET, SIGNAL, FIRE; a DONE one has left [live]) and still
     * powered (not fizzling: flight time under the spec's max), shown to [visit] one at a time in [DemView]. Vanilla lists
     * an active `dem_drone` as a fighter-class threat (DEMScript.java:262-289), which the motion lane's threat entries add.
     */
    fun demFlights(visit: (DemView) -> Unit) {
        val v = demView
        for (k in live.indices) {
            val f = live[k]
            val p = f.m.info.dem ?: continue
            if (f.dem == DemState.WAIT || f.dem == DemState.DONE || !(f.flight >= 0f) || f.flight >= f.m.info.maxFlightTime) continue
            v.x = f.x; v.y = f.y; v.facing = f.facing; v.owner = f.m.owner; v.state = f.dem
            v.laserRange = p.laserRange; v.payloadRange = p.payloadRange; v.payloadDamage = p.payloadDamage
            v.payloadIsBeam = p.payloadIsBeam
            v.laserSize = p.laserSize; v.payloadSize = p.payloadSize
            v.laserStrike = "STRIKE" in p.laserHints || "DANGEROUS" in p.laserHints
            v.payloadStrike = "STRIKE" in p.payloadHints || "DANGEROUS" in p.payloadHints
            visit(v)
        }
    }

    /** The side whose ship this sim's missiles fly at (all of them belong to the other side). */
    internal val targetSide get() = targetOwner
    /** Its launcher's missile guidance stat by source ship id ([SimShooter.missileGuidance]; < 0: not captured). */
    internal var guidanceOf: ((String) -> Float)? = null
    /** [VanillaSimParams.realRolls]: salts the missiles' own rolls (course offsets, duds, flares); null: unsalted. */
    internal var rollSalt: Int? = null

    /**
     * [MissileScreen]: this sim's live missiles that a projectile from (mx, my) at world velocity (wx, wy) meets within
     * [tMax] s, with the chance it hits each (its spread cone, half-angle tangent [tanHalf], uniform across the missile's
     * width: a projectile collides as a point, its segment per frame against the missile's circle), added to [buf].
     */
    internal fun screenShot(buf: MissileScreen.Buf, mx: Float, my: Float, wx: Float, wy: Float, tMax: Float, tanHalf: Float) {
        val sp = sqrt(wx * wx + wy * wy)
        for (k in live.indices) {
            val f = live[k]
            if (f.flight < 0f || f.clashed || f.due >= f.hp) continue
            val px = f.x - mx; val py = f.y - my
            val qx = f.vx - wx; val qy = f.vy - wy
            val q2 = qx * qx + qy * qy
            if (q2 < 1e-3f) continue
            val tc = -(px * qx + py * qy) / q2
            if (tc <= 0f || tc > tMax) continue
            val ex = px + qx * tc; val ey = py + qy * tc
            val miss = sqrt(ex * ex + ey * ey)
            val r = f.m.radius
            val spreadR = sp * tc * tanHalf
            val p = if (spreadR < 1f) { if (miss <= r) 1f else 0f }
                else max(0f, min(miss + r, spreadR) - max(miss - r, -spreadR)) / (2f * spreadR)
            if (p > 0f) buf.add(this, k, tc, p)
        }
    }

    /** [MissileScreen]: this sim's live missiles on a beam from (mx, my) along the unit (ux, uy) for [len], added to [buf]. */
    internal fun screenBeam(buf: MissileScreen.Buf, mx: Float, my: Float, ux: Float, uy: Float, len: Float) {
        for (k in live.indices) {
            val f = live[k]
            if (f.flight < 0f || f.clashed || f.due >= f.hp) continue
            val px = f.x - mx; val py = f.y - my
            val along = px * ux + py * uy
            if (along <= 0f || along > len) continue
            val side = px * uy - py * ux
            if (abs(side) <= f.m.radius) buf.add(this, k, along, 1f)
        }
    }

    /** [MissileScreen]: [d] of gunfire lands on live missile [k] at step [at]. */
    internal fun shotLands(k: Int, at: Int, d: Float) = pdHit(k, at, d, "gun")

    /** [d] of point-defense fire from [who] (a weapon id) lands on live missile [k] at step [at] ([PdSweep]). */
    internal fun pdHit(k: Int, at: Int, d: Float, who: String?) {
        if (at >= steps) return
        val f = live[k]
        val a = f.shot ?: FloatArray(steps).also { f.shot = it }
        a[at] += d; f.due += d
        f.lastBy = who
    }

    /**
     * Adds this sim's live missiles PD can meet to [out] (flying, not dead, not flown out collision-less after flameout:
     * vanilla's PD and projectiles skip CollisionClass.NONE, private.java:412), at their positions after this step.
     */
    internal fun pdTargets(out: PdTargets, bounds: FloatArray) {
        for (k in live.indices) {
            val f = live[k]
            if (f.flight < 0f || f.clashed || f.due >= f.hp) continue
            val info = f.m.info
            if (f.flight > info.maxFlightTime && !info.flameoutCollides) continue
            PdGeom.bounds(f.m.radius, info.spriteW, info.spriteH, info.hullId == "minelayer_mine_heavy", bounds)
            out.add(f.x, f.y, f.vx, f.vy, f.facing, f.m.radius, bounds[0], bounds[1], f.m.owner, f.hp - f.due, this, k)
        }
    }

    internal fun hasLive(): Boolean = live.isNotEmpty()

    private var liveMinX = 0f
    private var liveMaxX = 0f
    private var liveMinY = 0f
    private var liveMaxY = 0f
    private var liveMaxRad = 0f
    private var liveBoundsValid = false

    internal fun updateLiveBounds() {
        var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
        var maxR = 0f; var any = false
        for (k in live.indices) {
            val f = live[k]
            if (f.flight < 0f || f.clashed || f.m.info.isMine) continue
            any = true
            if (f.x < minX) minX = f.x; if (f.x > maxX) maxX = f.x
            if (f.y < minY) minY = f.y; if (f.y > maxY) maxY = f.y
            if (f.m.radius > maxR) maxR = f.m.radius
        }
        liveBoundsValid = any
        liveMinX = minX; liveMaxX = maxX; liveMinY = minY; liveMaxY = maxY; liveMaxRad = maxR
    }

    /** [missileClash] between this sim's live missiles and [o]'s (hostile to them). */
    internal fun clashWith(o: MissileSim) {
        if (!liveBoundsValid || !o.liveBoundsValid) return
        val pad = liveMaxRad + o.liveMaxRad
        if (liveMaxX + pad < o.liveMinX || o.liveMaxX + pad < liveMinX ||
            liveMaxY + pad < o.liveMinY || o.liveMaxY + pad < liveMinY) return
        for (p in live.indices) {
            val f = live[p]
            if (f.flight < 0f || f.clashed || f.m.info.isMine) continue
            for (q in o.live.indices) {
                val g = o.live[q]
                if (g.flight < 0f || g.clashed || g.m.owner == f.m.owner || g.m.info.isMine) continue
                val r = f.m.radius + g.m.radius
                val dx = g.x - f.x
                if (dx > r || dx < -r) continue
                val dy = g.y - f.y
                if (dx * dx + dy * dy > r * r) continue
                f.hp -= g.m.damage; g.hp -= f.m.damage
                if (f.hp <= 0f) f.clashed = true
                if (g.hp <= 0f) g.clashed = true
                if (f.clashed) break
            }
        }
    }

    /**
     * This sim's target is gone (a hulk): every live missile that steers re-acquires the nearest hostile ship
     * (MissileAI.java:197-199, 312-350, RC7: isTargetValid fails, acquireAndPrepare picks the nearest to the missile;
     * HeatseekerAI likewise every 0.5-1 s) and moves to that ship's sim from its next step, turning to it before it
     * thrusts again. The sim used to fly them on at the wreck.
     */
    fun retargetLive(pick: MissileRetarget) {
        var k = 0
        while (k < live.size) {
            val f = live[k]
            val info = f.m.info
            if (f.flight < 0f || f.m.targetId == null || info.isMine || info.maxTurnRate <= 0f || info.aiType == "ROCKET" || info.aiType == TWO_STAGE ||
                (info.dem != null && f.dem != DemState.WAIT)) { k++; continue }
            val to = pick.pick(f.x, f.y, f.m.owner)
            if (to == null || to === this) { k++; continue }
            val m = f.m
            val moved = InFlightMissile(f.x, f.y, f.vx, f.vy, f.facing, f.angVel, m.owner, m.damage, m.emp, m.kind, m.softFlux,
                info, f.flight, to.target.shipId, m.conservative, f.dem, f.demElapsed, m.sourceId, f.hp, m.radius,
                m.spawnX, m.spawnY, m.friendlyFire, m.spreadAim, m.weaponId)
            to.live += Flight(moved).also { nf -> nf.tracks = to.tracksFor(moved); nf.next = f.next; nf.seeking = false }
            live[k] = live[live.size - 1]; live.removeAt(live.size - 1)
        }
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
            val subs0 = liveSubShots.size
            while (f.next <= i && !done) { done = stepFlight(f, f.next, liveQueue, liveSubShots); f.next++ }
            for (q in subs0 until liveSubShots.size) liveSubSources += f.m.sourceId
            if (done) {
                if (f.m.info.dem == null && hits.isNotEmpty() && hits[hits.size - 1].sourceId == f.m.sourceId) arrived++
                live[k] = live[live.size - 1]; live.removeAt(live.size - 1)
            } else k++
            while (liveQueue.isNotEmpty()) launch(liveQueue.removeFirst())
        }
        // indexed (perf): a for-in here allocated an iterator per target per step, almost always over an empty list
        // the MIRV's launcher, as the trace credits the warheads' hits (they used to be no one's: a Shrike's Sabot
        // hits counted in nobody's landed damage, vv-capture5 seed 5)
        for (sk in liveSubShots.indices) sweepSubShot(liveSubShots[sk], i, liveSubSources.getOrElse(sk) { IN_FLIGHT })
        // and they fly on the field (a missile's projectiles: vanilla's scan counts them at any size)
        shots?.let { fs -> for (sk in liveSubShots.indices) { val s = liveSubShots[sk]; val t0 = (i + 1) * DT
            fs.add(s.x, s.y, s.vx, s.vy, t0, t0 + s.timeLeft, s.owner, fs.srcOf(liveSubSources.getOrElse(sk) { IN_FLIGHT }),
                s.damage, s.emp, s.kind, ShotField.FROM_MISSILE) } }
        liveSubShots.clear(); liveSubSources.clear()
    }

    /**
     * A split's projectile warhead (a Sabot's), spawned at the end of step [i]: it flies straight from the split point
     * at the missile's velocity + its spread (MirvAI.java:238-264) for projectileRange, and hits only if it meets the
     * target's hit circle (+10, as [shoot]) on the way. The target's path past step [i] isn't known yet: it is swept
     * against the target's current motion. (It used to land every warhead after distance / speed: the outer ones of a
     * 20-degree fan hit frigates they fly past.)
     */
    private fun sweepSubShot(shot: InFlightShot, i: Int, sourceId: String) {
        val r = target.hitRadius + 10f
        val dx = shot.x - timeline.x[i]; val dy = shot.y - timeline.y[i]
        val rvx = shot.vx - FireControl.velocityX(timeline, i)
        val rvy = shot.vy - FireControl.velocityY(timeline, i)
        val c = dx * dx + dy * dy - r * r
        var tau = 0f
        if (c > 0f) {
            val dot = dx * rvx + dy * rvy
            val a = rvx * rvx + rvy * rvy
            val disc = dot * dot - a * c
            if (dot >= 0f || a < 1e-4f || disc < 0f) return
            tau = (-dot - sqrt(disc)) / a
            if (tau > shot.timeLeft) return
        }
        hits += pool.hit(
            time = shot.delay + tau, damage = shot.damage, hitStrength = shot.hitStrength, emp = shot.emp,
            kind = shot.kind, delivery = shot.delivery, softFlux = shot.softFlux, conservative = false,
            fromX = shot.x + shot.vx * tau, fromY = shot.y + shot.vy * tau, sourceId = sourceId,
        )
        audit?.subShotHit(shot, hits[hits.size - 1])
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
        firedBy?.let { m -> if (i in 0 until steps) m.getOrPut(f.m.sourceId) { FloatArray(steps) }[i] += n * mirv.sub.damage }
        // spawned at the end of step i: simulated from step i + 1
        val start = -((i + 1) * DT)
        val sub = mirv.sub
        for (k in 0 until n) {
            // MirvAI.java:238-258: a random angle in the arc unless evenSpread, +- half the spread inaccuracy, speed
            // spreadSpeed + spreadSpeedRange x rand (rolled per missile, seeded; the capture's spreadSpeed is the midpoint)
            var angle = if (mirv.evenSpread) { if (n == 1) base else base - mirv.arc / 2f + mirv.arc / (n - 1) * k }
                else base - mirv.arc / 2f + mirv.arc * f.roll()
            angle += (f.roll() - 0.5f) * mirv.spreadInaccuracy
            val spd = mirv.spreadSpeed - mirv.spreadSpeedRange / 2f + mirv.spreadSpeedRange * f.roll()
            val a = angle * DEG_TO_RAD
            val ux = cos(a); val uy = sin(a)
            val subMissile = sub.missile
            if (subMissile != null) {
                val subHp = when {
                    mirv.hitpoints > 0f -> mirv.hitpoints
                    subMissile.hitpoints > 1f -> subMissile.hitpoints
                    f.m.info.hitpoints > 1f -> min(f.m.info.hitpoints, 250f)
                    else -> subMissile.hitpoints
                }
                queue += InFlightMissile(
                    x = f.x, y = f.y,
                    vx = f.vx + ux * spd, vy = f.vy + uy * spd,
                    // missile submunitions face the target when spawned
                    facing = normalizeAngle(angleOf(tx - f.x, ty - f.y)), angularVelocity = 0f,
                    owner = f.m.owner, damage = sub.damage, emp = sub.emp, kind = sub.kind, softFlux = false,
                    info = subMissile, flightTime = start, targetId = target.shipId,
                    conservative = f.m.conservative, sourceId = f.m.sourceId, spawnX = f.x, spawnY = f.y,
                    friendlyFire = f.m.friendlyFire, hitpoints = subHp, weaponId = f.m.weaponId,
                )
                audit?.missileChild(f.m, queue.last())
            } else {
                val speed = if (mirv.spreadSpeedRange > 0f || sub.speed <= 0f) spd else sub.speed
                subShots += InFlightShot(
                    x = f.x, y = f.y, vx = f.vx + ux * speed, vy = f.vy + uy * speed,
                    owner = f.m.owner, damage = sub.damage, hitStrength = sub.damage, emp = sub.emp,
                    kind = sub.kind, delivery = Delivery.PROJECTILE, softFlux = false,
                    // MirvAI sets the projectile's max range to projectileRange (MirvAI.java:85, :111, :258)
                    timeLeft = if (mirv.projectileRange > 0f) mirv.projectileRange / max(1f, speed) else SUBMUNITION_LIFE,
                    delay = (i + 1) * DT,
                )
                audit?.missileSubShot(f.m, subShots[subShots.size - 1])
            }
        }
    }

    /** MirvAI's ETA for canSplitEarly (MirvAI.java:140-154): (distance - radius - 0.75 split range) / closing, else 1000. */
    private fun splitEta(f: Flight, mirv: MirvInfo, dist: Float, tx: Float, ty: Float, tvx: Float, tvy: Float): Float {
        val gap = max(0f, dist - target.collisionRadius - f.splitRange * 0.75f)
        val closing = if (dist > 1e-3f) ((f.vx - tvx) * (tx - f.x) + (f.vy - tvy) * (ty - f.y)) / dist else 0f
        return if (closing > 10f) gap / closing else 1000f
    }

    private fun mine(f: Flight, dist: Float, time: Float): Boolean {
        f.x += f.vx * DT; f.y += f.vy * DT
        val info = f.m.info
        if (info.mineTrigger > 0f) {
            // GuidedProximityFuseAI.java:100-211 (RC7): primed once within its range + the target's radius, it goes off
            // after its delay where it is then; the target takes it if within the blast (the explosion's radius, or
            // the trigger range when unknown) + its radius
            if (f.primedAt.isNaN()) {
                if (dist < info.mineTrigger + target.hitRadius) f.primedAt = f.flight
                if (f.primedAt.isNaN() || info.mineDelay > 0f) return false
            }
            if (f.flight - f.primedAt < info.mineDelay) return false
            val blast = if (info.mineRange > 0f) info.mineRange else info.mineTrigger
            if (dist <= blast + target.collisionRadius) hit(f, time, 1f, Delivery.MISSILE)
            else audit?.missileEnd(f.m, FireAudit.Fate.EXPIRED)
            return true
        }
        if (dist <= target.hitRadius + f.m.info.mineRange * 1.1f) {
            hit(f, time, 1f, Delivery.MISSILE)
            return true
        }
        return false
    }

    /** The target is phased this step (the vanilla sim sets it): missiles fly straight on (MissileAI.java:206-207). */
    var targetPhased = false

    /**
     * Ships other than the target a missile can run into on its way (the vanilla sim; null: none): true when the step
     * from (x0, y0) to (x1, y1) hits one, which then takes the missile's hit.
     */
    var blockers: MissileBlockers? = null

    private fun guided(
        f: Flight, powered: Boolean, tx: Float, ty: Float, tvx: Float, tvy: Float, dist: Float, time: Float, i: Int,
        /** Its distance to the target ship ([dist] unless it steers at a flare). */
        shipDist: Float = dist,
    ): Boolean {
        val m = f.m
        val info = m.info
        val x0 = f.x; val y0 = f.y
        if (!powered) {
            f.x += f.vx * DT; f.y += f.vy * DT
        } else {
            val brake = if (f.flare < 0 && (m.targetId == null || targetPhased) || info.aiType == "ROCKET") {
                // RocketAI (and any missile without a target, or at a phased one): no steering, full thrust
                dampTurn(f, info.turnAcceleration)
                false
            } else if (info.aiType == TWO_STAGE) twoStage(f, info, tx, ty, tvx, tvy, dist)
            else if (info.aiType == "HEATSEEKER") { heatseek(f, tx, ty, dist, i); false }
            else if (info.aiType == "CIRCLE_TARGET") { circleTarget(f, info, tx, ty, dist); false }
            else steer(f, info, tx, ty, tvx, tvy, dist)
            if (brake == null) { f.x += f.vx * DT; f.y += f.vy * DT } else thrust(f, info, brake)
        }
        // after flameout its collision class is the spec's afterFlameoutCollisionClass (Missile.java:604): NONE flies
        // through everything
        if (!powered && !info.flameoutCollides) return false
        val bl = blockers
        if (bl != null && f.flight >= info.armingTime && bl.absorb(m, x0, y0, f.x, f.y, time, i)) {
            audit?.missileEnd(m, FireAudit.Fate.BLOCKED); return true
        }

        if (shipDist > target.hitRadius + MISSILE_RADIUS) return false
        // the collision is with the shield circle on the side it covers, else with the hull (the ellipse toward the
        // missile); the hit radius all round made rockets that cross a frigate's or a shield-down ship's flank hit
        if (shipDist > (hitShape?.radius(f.x, f.y, i) ?: target.hitRadius) + (if (m.radius > 0f) m.radius else MISSILE_RADIUS)) return false
        if (f.flight < info.armingTime) return false
        var scale = 1f
        var soft = m.softFlux
        if (!powered) {
            // a dud after flameout (dudProbabilityOnFlameout, Missile.java:242, :466): it bumps off without damage
            if (!f.armedFizzling) { audit?.missileEnd(m, FireAudit.Fate.EXPIRED); return true }
            val sinceFlameout = f.flight - info.maxFlightTime
            if (sinceFlameout > info.flameoutTime - info.fadeTime && info.fadeTime > 0f) {
                val fade = ((info.flameoutTime - sinceFlameout) / info.fadeTime).coerceIn(0f, 1f)
                if (info.noCollisionWhileFading && fade < 1f) { audit?.missileEnd(m, FireAudit.Fate.EXPIRED); return true }
                // fading damage is scaled and soft flux (Missile.java:636-638)
                if (info.reduceDamageWhileFading && fade < 1f) { scale = fade; soft = true }
            }
        }
        hit(f, time, scale, Delivery.MISSILE, soft)
        return true
    }

    /** DEMScript after triggering: turn to the target, hold position in its preferred band, paint it, then fire. */
    private fun dem(f: Flight, p: DemInfo, dist: Float, dx: Float, dy: Float, time: Float, i: Int): Boolean {
        val bearing = angleOf(dx, dy)
        val x0 = f.x; val y0 = f.y
        when (f.dem) {
            DemState.TURN_TO_TARGET -> {
                demMove(f, p, dist, bearing)
                if (demCollide(f, x0, y0, time, i)) return true
                if (abs(shortestRotation(f.facing, bearing)) <= p.targetingArc / 2f) {
                    f.dem = DemState.SIGNAL; f.demElapsed = 0f
                }
            }
            DemState.SIGNAL -> {
                demMove(f, p, dist, bearing)
                if (demCollide(f, x0, y0, time, i)) return true
                demLaser(f, p, time, dist - target.hitRadius)
                f.demElapsed += DT
                if (f.demElapsed >= f.demTargeting) { f.dem = DemState.FIRE; f.demElapsed = 0f }
            }
            DemState.FIRE -> {
                val surface = dist - target.hitRadius
                // bomb-pumped: the whole payload at once, nothing can cut it
                if (!p.payloadCutWithMissile) { demPayload(f, p, time, surface, f.demElapsed, Float.MAX_VALUE); return true }
                // otherwise hold station and collide if the still-armed missile body hits: point defense or impact ends it
                demMove(f, p, dist, bearing)
                if (demCollide(f, x0, y0, time, i)) return true
                demPayload(f, p, time, surface, f.demElapsed, f.demElapsed + DT)
                f.demElapsed += DT
                return f.demElapsed >= max(p.firingTime, p.payloadStart + p.payloadDuration) - 1e-4f
            }
            else -> return true
        }
        return false
    }

    /** Armed DEM bodies collide with blockers or the target during TURN_TO_TARGET, SIGNAL, and non-bombPumped FIRE. */
    private fun demCollide(f: Flight, x0: Float, y0: Float, time: Float, i: Int): Boolean {
        val m = f.m
        if (f.flight < m.info.armingTime) return false
        val bl = blockers
        if (bl != null && bl.absorb(m, x0, y0, f.x, f.y, time, i)) {
            audit?.missileEnd(m, FireAudit.Fate.BLOCKED); return true
        }
        val dx = timeline.x[i] - f.x; val dy = timeline.y[i] - f.y
        val reach = target.hitRadius + MISSILE_RADIUS
        if (dx * dx + dy * dy > reach * reach) return false
        hit(f, time, 1f, Delivery.MISSILE, m.softFlux)
        return true
    }

    /** The payload ticks due from [from] to [to] seconds into the firing (the ones before are already fired). */
    /**
     * The drone's targeting laser while it signals (DEMScript.java:334-336): with a range and a targeting time, the drone
     * fires it at the target every frame of SIGNAL, each fire offset a beam ([DemInfo.laserBeams]) at [DemInfo.laserDps],
     * reaching [DemInfo.laserRange] (its base range 0 + the range bonus, :276). Energy, soft flux; a Dragonfire's paints
     * 2 x 100 dps for 3 s (vv-capture6: ~20k raw of targetinglaser3). It keeps the target's time since damage low.
     */
    private fun demLaser(f: Flight, p: DemInfo, time: Float, surface: Float) {
        if (p.laserDps <= 0f || p.laserBeams <= 0 || p.laserRange <= 0f || f.demTargeting <= 0f || surface > p.laserRange) return
        val m = f.m
        val dps = p.laserDps * p.laserBeams
        hits += pool.hit(
            time = time, damage = dps * DT, hitStrength = dps, emp = 0f, kind = DamageKind.ENERGY,
            delivery = Delivery.BEAM, softFlux = true, conservative = m.conservative, fromX = f.x, fromY = f.y,
            sourceId = m.sourceId,
        )
        audit?.missileHit(m, hits[hits.size - 1])
    }

    private fun demPayload(f: Flight, p: DemInfo, time: Float, surface: Float, from: Float, to: Float) {
        if (p.payloadDamage <= 0f && p.payloadEmp <= 0f) return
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
            surface < f.demPrefMin -> { f.vx -= cos(a) * info.acceleration * DT; f.vy -= sin(a) * info.acceleration * DT }
            surface > f.demPrefMax -> { f.vx += cos(a) * info.acceleration * DT; f.vy += sin(a) * info.acceleration * DT }
            speed > info.maxSpeed * p.allowedDriftFraction && speed > 0f -> {
                val brake = min(speed, info.acceleration * DT)
                f.vx -= f.vx / speed * brake; f.vy -= f.vy / speed * brake
            }
        }
        capSpeed(f, info.maxSpeed)
        f.x += f.vx * DT; f.y += f.vy * DT
    }

    private fun hit(f: Flight, time: Float, scale: Float, delivery: Delivery, soft: Boolean = f.m.softFlux) {
        val m = f.m
        hits += pool.hit(
            time = time, damage = m.damage * scale, hitStrength = m.damage * scale, emp = m.emp * scale,
            kind = m.kind, delivery = delivery, softFlux = soft, conservative = m.conservative,
            fromX = f.x, fromY = f.y, sourceId = m.sourceId,
        )
        hits[hits.size - 1].shieldBonus = m.info.shieldBonus * scale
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
     * Vanilla MissileAI's aim point (MissileAI.java:214-222, OO0O.java:3103-3180, RC7), into [leadX], [leadY]: the
     * missile's own velocity damped by k / (T + k) (k = 2 x max speed / acceleration, T the gap over the closing
     * speed), vM'; the gap to the target less 0.75 x both radii over (vM' 's closing speed on the target + extra) x m,
     * capped at 10 s, is t; aim at target + (vT - vM') x t. With the launcher's guidance g = min(1, stat) captured
     * ([leadTerms]): m = 1.5 - 0.5 g, extra = g x half the max speed, a two-stage missile's seek
     * (MissileTwoStageSecondUnguidedAI.java:160-165) the full max speed. Not captured: guidance 1, half the max speed
     * for both. Before v3.5 4b: the plain intercept at the max speed. (The 15-30 deg course offset is not ported.)
     */
    private fun vanillaLead(f: Flight, info: MissileInfo, tx: Float, ty: Float, tvx: Float, tvy: Float, dist: Float,
                            twoStage: Boolean = false) {
        val gap = max(0f, dist - 0.75f * (MISSILE_RADIUS + target.hitRadius))
        val ux = if (dist > 1e-3f) (tx - f.x) / dist else 0f
        val uy = if (dist > 1e-3f) (ty - f.y) / dist else 0f
        val closing = max(100f, info.maxSpeed - (tvx * ux + tvy * uy))
        val tGap = max(0.1f, gap / closing)
        val k = 2f * info.maxSpeed / max(10f, info.acceleration)
        val damp = k / (tGap + k)
        val rx = tvx - f.vx * damp; val ry = tvy - f.vy * damp
        // the closing speed of the damped missile on the target (OO0O.java:404-409), plus the extra, times the mult
        leadTerms(guidanceOf?.invoke(f.m.sourceId) ?: -1f, info.maxSpeed, twoStage, leadOut)
        var s = (-(rx * ux + ry * uy) + leadOut[1]) * leadOut[0]
        if (s <= 10f) s = 20f
        val t = (gap / s).coerceIn(0f, 10f)
        leadX = tx + rx * t
        leadY = ty + ry * t
        if (f.m.spreadAim) spreadAim(f, tx, ty)
    }

    /**
     * MISSILE_SPREAD (MissileAI.java:223-240, MissileTwoStageSecondUnguidedAI.java:167-184, RC7; Squall, Breach): the
     * aim point moves sideways, square to the line from the target to the missile, by m x 0.67 x the target's hull
     * radius toward a point 1000 + its collision radius out that side of the lead point (OO0O.java:3297, no shield);
     * m uniform in [-1, 1], rolled once per missile. A salvo's aim points spread across the target, so some of a
     * Squall salvo's locked headings miss a ship that moves.
     */
    private fun spreadAim(f: Flight, tx: Float, ty: Float) {
        val side = (angleOf(f.x - tx, f.y - ty) + 90f) * DEG_TO_RAD
        val ux = cos(side); val uy = sin(side)
        val reach = target.collisionRadius + 1000f
        val r = aimShape?.radius(leadX + ux * reach, leadY + uy * reach, curStep) ?: target.collisionRadius
        if (f.spreadMult.isNaN()) f.spreadMult = (f.roll() - 0.5f) * 2f
        val off = f.spreadMult * 0.67f * r
        leadX += ux * off; leadY += uy * off
    }

    /**
     * MissileAI's steering (MissileAI.java:203-306, 312-378, RC7). Until it first faces within 10 deg of its target it
     * only turns (acquireAndPrepare: no thrust); then it turns to the lead point + the course offset and always
     * accelerates, decelerating as well (both commands, the engine applies both: entities/ship/H.java:670-687) while its
     * velocity is > 90 deg off its facing beyond v^2/2a + 300 of the target (v: max speed + the target's approach
     * speed), > 20 deg inside it. Returns whether it brakes, or null when it doesn't thrust at all. Before v3.5 4c: brake
     * only when > 90 deg off and no acquire phase.
     */
    private fun steer(f: Flight, info: MissileInfo, tx: Float, ty: Float, tvx: Float, tvy: Float, dist: Float): Boolean? {
        if (!f.seeking) {
            val toTarget = angleOf(tx - f.x, ty - f.y)
            val off = abs(shortestRotation(f.facing, toTarget))
            if (off > 5f) turnToward(f, toTarget, info.maxTurnRate, info.turnAcceleration) else dampTurn(f, info.turnAcceleration)
            if (off < 10f) f.seeking = true
            return null
        }
        vanillaLead(f, info, tx, ty, tvx, tvy, dist)
        val bearing = angleOf(leadX - f.x, leadY - f.y)
        turnToward(f, bearing + courseOffset(f, info, bearing, tx, ty, tvx, tvy, dist), info.maxTurnRate, info.turnAcceleration)
        val speed = sqrt(f.vx * f.vx + f.vy * f.vy)
        if (speed < 1f) return false
        val a = f.facing * DEG_TO_RAD
        val cosOff = (cos(a) * f.vx + sin(a) * f.vy) / speed
        val ux = if (dist > 1e-3f) (f.x - tx) / dist else 0f
        val uy = if (dist > 1e-3f) (f.y - ty) / dist else 0f
        val v = info.maxSpeed + max(0f, tvx * ux + tvy * uy)
        val near = v * v / max(10f, info.acceleration) / 2f + 300f
        return if (dist > near) cosOff < 0f else cosOff < COS_20
    }

    /**
     * MissileTwoStageSecondUnguidedAI (missile/MissileTwoStageSecondUnguidedAI.java:139-218, RC7; Squall, Atropos, MIRV
     * warheads): while aiming it only turns to MissileAI's lead point (no thrust, no course offset) and holds its flight
     * time at 0; once facing within 1 deg of it after 0.5 s, or after 3 s, or when the target phases, it locks its
     * heading and flies it at full thrust for its whole flight time. Returns null while aiming (no thrust), else false.
     * MISSILE_SPREAD's aim offset across the target: [spreadAim]. Before: flown as MissileAI (acquire within 10 deg, then homing with the
     * 15-30 deg course offset), flight time counted from launch: vv-capture8 Squalls hit 0.61 of launches vs real 0.44,
     * ran out 0.13 vs 0.36 (seed 4's atlas2 vs frigates: hit 0.70 vs 0.33); with this 0.39 / 0.31.
     */
    private fun twoStage(f: Flight, info: MissileInfo, tx: Float, ty: Float, tvx: Float, tvy: Float, dist: Float): Boolean? {
        if (f.fixedHeading.isNaN()) {
            if (targetPhased) f.fixedHeading = f.facing
            else {
                f.seekElapsed += DT
                vanillaLead(f, info, tx, ty, tvx, tvy, dist, twoStage = true)
                val bearing = angleOf(leadX - f.x, leadY - f.y)
                val off = abs(shortestRotation(f.facing, bearing))
                if ((off < 1f && f.seekElapsed > 0.5f) || f.seekElapsed > 3f) f.fixedHeading = f.facing
                else {
                    f.flight = 0f
                    turnToward(f, bearing, info.maxTurnRate, info.turnAcceleration)
                    return null
                }
            }
        }
        turnToward(f, f.fixedHeading, info.maxTurnRate, info.turnAcceleration)
        return false
    }

    /**
     * HeatseekerAI (missile/HeatseekerAI.java:56-100, RC7; Salamander): unless already behind its target (within 45 deg of
     * its rear), a fighter or on final approach, it circles out to the target's collision radius + 225 + rand(0-100),
     * heading min((215 - angle off the target's nose) / 2, 90) + min(0.25 x |radius gap|, 90) toward the outside or
     * inside, + a +-15-30 deg offset re-rolled every 1-3 s, off the bearing to the target on the side it is turning;
     * behind it, it turns straight in for good. Always full thrust. Before v3.5 4c: flown as MissileAI.
     */
    private fun heatseek(f: Flight, tx: Float, ty: Float, dist: Float, i: Int) {
        val info = f.m.info
        if (f.radiusOffset.isNaN()) f.radiusOffset = 100f * f.roll()
        if (f.flight >= f.nextRoll) {
            f.nextRoll = f.flight + 1f + 2f * f.roll()
            f.offset = (15f + 15f * f.roll()) * (if (f.roll() < 0.5f) -1f else 1f)
        }
        val bearing = angleOf(tx - f.x, ty - f.y)
        val behind = abs(shortestRotation(timeline.facing[i], angleOf(f.x - tx, f.y - ty)))
        var off = 0f
        if (behind <= 135f && !f.finalApproach && target.hullClass != HullClass.FIGHTER) {
            val gap = target.collisionRadius + 225f + f.radiusOffset - dist
            off = min((215f - behind) / 2f, 90f) + min(abs(gap) * 0.25f, 90f) * sign(gap) + f.offset
        } else f.finalApproach = true
        val side = sign(shortestRotation(f.facing, bearing))
        turnToward(f, bearing - side * off, info.maxTurnRate, info.turnAcceleration)
    }

    /** CircleTargetAI (CircleTargetAI.java:90-119, RC4): approaches with course offset outside angledApproachDist,
     *  then curves smoothly up to 90 deg off the bearing to orbit around target.hitRadius + circleRadius. */
    private fun circleTarget(f: Flight, info: MissileInfo, tx: Float, ty: Float, dist: Float) {
        if (f.flight >= f.nextRoll) {
            f.nextRoll = f.flight + 1f + 2f * f.roll()
            f.offset = (15f + 15f * f.roll()) * (if (f.roll() < 0.5f) -1f else 1f)
        }
        val circleR = if (info.dem != null) 25f else 250f
        val angledR = if (info.dem != null) 1050f else 450f
        val rCircle = target.hitRadius + circleR
        val rAngle = target.hitRadius + angledR
        val bearing = angleOf(tx - f.x, ty - f.y)
        val velAng = if (f.vx * f.vx + f.vy * f.vy >= 100f) angleOf(f.vx, f.vy) else f.facing
        val side = -sign(shortestRotation(velAng, bearing))
        val desired = when {
            dist > rAngle -> bearing + f.offset
            dist >= rCircle -> bearing + ((rAngle - dist) / max(1f, rAngle - rCircle)) * 90f * side
            else -> bearing + 90f * side
        }
        turnToward(f, desired, info.maxTurnRate, info.turnAcceleration)
    }

    /** Thrust along the facing (and the brake along the velocity first when [brake]), capped, then the move. */
    private fun thrust(f: Flight, info: MissileInfo, brake: Boolean) {
        if (brake) {
            val speed = sqrt(f.vx * f.vx + f.vy * f.vy)
            if (speed > 0f) { val b = min(speed, info.acceleration * DT); f.vx -= f.vx / speed * b; f.vy -= f.vy / speed * b }
        }
        val a = f.facing * DEG_TO_RAD
        f.vx += cos(a) * info.acceleration * DT; f.vy += sin(a) * info.acceleration * DT
        capSpeed(f, info.maxSpeed)
        f.x += f.vx * DT; f.y += f.vy * DT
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

    private val leadOut = FloatArray(2)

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
        private val COS_20 = cos(20f * DEG_TO_RAD)
        /** Added to the target's hit radius for missile contact. */
        const val MISSILE_RADIUS = 15f
        /** How long a ballistic MIRV submunition flies when its range isn't known. */
        const val SUBMUNITION_LIFE = 3f
    }
}

internal fun VanillaSim.fillBlockerGrids(
    sinks: Array<FireControl?>,
    shipGrid: SpatialGrid,
    fighterGrid: SpatialGrid,
) {
    shipGrid.clear()
    for (a in agents) {
        if (a.owner !in 0..1 || a.phased || !alive(a)) continue
        val s = sinks[a.index] ?: continue
        shipGrid.add(a.index, a.body.x, a.body.y, s.target.hitRadius + 11f)
    }
    fighterGrid.clear()
    val fs = fighterList
    for (q in fs.indices) {
        val fi = fs[q]
        if (fi.dead || fi.ship.owner !in 0..1) continue
        fighterGrid.add(q, fi.body.x, fi.body.y, fi.ship.collisionRadius + 1f)
    }
}

/**
 * The vanilla sim's [MissileBlockers]: a missile's step against every live, unphased ship hostile to it other than its
 * target (vanilla's engine collides a missile with the first ship in its path); within the ship's autofire effective
 * radius ([FireControl.effRadius]: its shield if up and facing, else its hull) the nearest along the step takes the hit,
 * handed to [deliver] with its agent index; MISSILE_FF missiles also hit their own side's ships (not the launcher), and
 * hostile fighters take it within their collision radius (their hit queue). Flares aren't in the sim (no flare model).
 */
internal fun VanillaSim.missileBlockers(
    sinkAt: Array<FireControl?>,
    shipGrid: SpatialGrid,
    fighterGrid: SpatialGrid,
    deliver: (Int, Hit) -> Unit,
): MissileBlockers {
    return MissileBlockers { m, x0, y0, x1, y1, time, i ->
        if (shipGrid.count == 0 && fighterGrid.count == 0) return@MissileBlockers false
        val dx = x1 - x0; val dy = y1 - y0
        val len2 = dx * dx + dy * dy
        val len = sqrt(len2)
        val minX = min(x0, x1); val maxX = max(x0, x1)
        val minY = min(y0, y1); val maxY = max(y0, y1)
        var hitK = -1; var best = 2f
        if (shipGrid.count > 0) shipGrid.forEachNear(minX, minY, maxX, maxY, 0f) { sl ->
            val ax = shipGrid.x[sl] - x0; val ay = shipGrid.y[sl] - y0
            val pre = len + shipGrid.r[sl]
            if (ax * ax + ay * ay > pre * pre) return@forEachNear
            val a = agents[shipGrid.id[sl]]
            // MISSILE_FF also hits its own side (A.java:74-79: MISSILE_FF vs SHIP any owner), never its launcher
            if ((a.owner == m.owner && (!m.friendlyFire || a.id == m.sourceId)) || a.id == m.targetId) return@forEachNear
            val t = if (len2 <= 1e-6f) 0f else ((ax * dx + ay * dy) / len2).coerceIn(0f, 1f)
            if (t > best || (t == best && hitK in 0..a.index)) return@forEachNear
            val s = sinkAt[a.index]!!
            val qx = ax - dx * t; val qy = ay - dy * t
            val q2 = qx * qx + qy * qy
            val rMax = s.target.hitRadius + 10f
            if (q2 > rMax * rMax) return@forEachNear
            val r = s.effRadiusFromDelta(-ax, -ay, i)
            if (q2 <= r * r) { best = t; hitK = a.index }
        }
        // hostile fighters in the path (MISSILE_* vs FIGHTER, hostile only): within their collision radius
        var hitF = -1
        val fs = fighterList
        if (fighterGrid.count > 0) fighterGrid.forEachNear(minX, minY, maxX, maxY, 0f) { sl ->
            val ax = fighterGrid.x[sl] - x0; val ay = fighterGrid.y[sl] - y0
            val pre = len + fighterGrid.r[sl]
            if (ax * ax + ay * ay > pre * pre) return@forEachNear
            val q = fighterGrid.id[sl]
            val fi = fs[q]
            if (fi.ship.owner == m.owner) return@forEachNear
            val t = if (len2 <= 1e-6f) 0f else ((ax * dx + ay * dy) / len2).coerceIn(0f, 1f)
            if (t > best || (t == best && (hitF < 0 || q >= hitF))) return@forEachNear
            val qx = ax - dx * t; val qy = ay - dy * t
            val r = fi.ship.collisionRadius
            if (qx * qx + qy * qy <= r * r) { best = t; hitF = q }
        }
        val h = if (hitK < 0 && hitF < 0) null else Hit(time - DT + best * DT, m.damage, m.damage, m.emp, m.kind,
            Delivery.MISSILE, m.softFlux, m.conservative, x0, y0, m.sourceId).also { it.shieldBonus = m.info.shieldBonus }
        when {
            h == null -> false
            hitF >= 0 -> { fs[hitF].queue += h; true }
            else -> { deliver(hitK, h); true }
        }
    }
}

/**
 * Hostile missiles that meet destroy each other (translation of obfuscated code: the collision matrix
 * combat/E/A.java:74-79, RC7: MISSILE_FF / MISSILE_NO_FF pairs collide, hostile only): every step, each live missile
 * of a sim against those of sims holding the other side's missiles, within both radii; each takes the other's damage
 * on its hitpoints and is lost when they run out.
 */
internal fun missileClash(sims: Array<MissileSim>) {
    for (a in sims.indices) if (sims[a].hasLive()) sims[a].updateLiveBounds()
    for (a in sims.indices) {
        if (!sims[a].hasLive()) continue
        for (b in a + 1 until sims.size) {
            if (!sims[b].hasLive() || sims[b].targetSide == sims[a].targetSide) continue
            sims[a].clashWith(sims[b])
        }
    }
}
/**
 * The sim a missile in flight at the snapshot without a target flies in: RocketAI only thrusts ahead (RocketAI.java:
 * 15-20, RC7), a two-stage missile's second stage is unguided, a MissileAI that lost its target flies on until it
 * re-acquires. Straight on: the first hostile ship its path meets within its remaining flight (both on their current
 * velocities; a missile not yet up to speed at its max speed along its facing), else the one it passes closest. Ships
 * crossed on the way still take it ([missileBlockers]). The sim used to drop them all (vv-capture7: Annihilator and
 * Breach salvos in flight landed nothing; 0.43 M of the 2.1 M in-flight damage).
 */
internal fun VanillaSim.unguidedSink(sims: Map<String, MissileSim>, m: InFlightMissile): MissileSim? {
    val info = m.info
    if (info.isMine || info.dem != null) return null
    val life = info.maxFlightTime + (if (info.flameoutCollides) info.flameoutTime else 0f) - m.flightTime
    if (life <= 0f) return null
    var vx = m.vx; var vy = m.vy
    if (vx * vx + vy * vy < 0.81f * info.maxSpeed * info.maxSpeed) {
        val rad = Math.toRadians(m.facing.toDouble())
        vx = (cos(rad) * info.maxSpeed).toFloat(); vy = (sin(rad) * info.maxSpeed).toFloat()
    }
    var best: MissileSim? = null; var bestT = Float.MAX_VALUE
    var near: MissileSim? = null; var nearD = Float.MAX_VALUE
    for (a in agents) {
        if (a.owner == m.owner || a.owner !in 0..1 || !alive(a)) continue
        val sim = sims[a.id] ?: continue
        val r = (a.def?.hitRadius ?: continue) + m.radius
        val dx = m.x - a.body.x; val dy = m.y - a.body.y
        val dvx = vx - a.body.vx; val dvy = vy - a.body.vy
        val a2 = dvx * dvx + dvy * dvy
        val b = dx * dvx + dy * dvy
        val c = dx * dx + dy * dy - r * r
        val t = when {
            c <= 0f -> 0f
            a2 <= 1e-6f || b >= 0f -> Float.MAX_VALUE
            else -> { val disc = b * b - a2 * c; if (disc < 0f) Float.MAX_VALUE else (-b - sqrt(disc)) / a2 }
        }
        if (t <= life && t < bestT) { bestT = t; best = sim }
        val tc = if (a2 <= 1e-6f) 0f else (-b / a2).coerceIn(0f, life)
        val qx = dx + dvx * tc; val qy = dy + dvy * tc
        val q = qx * qx + qy * qy - r * r
        if (q < nearD) { nearD = q; near = sim }
    }
    return best ?: near
}

/** [MissileRetarget] over the vanilla sim's ships: the nearest live ship hostile to the missile with a missile sim. */
internal fun VanillaSim.nearestMissileSim(sims: Map<String, MissileSim>): MissileRetarget {
    val simAt = Array(agents.size) { sims[agents[it].id] }
    return MissileRetarget { x, y, owner ->
        var best: MissileSim? = null; var bestD = Float.MAX_VALUE
        for (a in agents) {
            if (a.owner == owner || a.owner !in 0..1 || !alive(a)) continue
            val s = simAt[a.index] ?: continue
            val dx = a.body.x - x; val dy = a.body.y - y
            val d = dx * dx + dy * dy
            if (d < bestD) { bestD = d; best = s }
        }
        best
    }
}

/**
 * Vanilla's missile lead terms (MissileAI.java:216-221, MissileTwoStageSecondUnguidedAI.java:160-165, RC7) for a launcher
 * with missile guidance stat [guidance] (< 0: not captured): out[0] the lead mult 1.5 - 0.5 g, out[1] the speed added
 * to the closing speed, g x half [maxSpeed] (a two-stage missile's seek: the full max speed), g = min(1, guidance).
 * Not captured: mult 1, half the max speed (guidance 1, both AIs).
 */
internal fun leadTerms(guidance: Float, maxSpeed: Float, twoStage: Boolean, out: FloatArray) {
    if (guidance < 0f) { out[0] = 1f; out[1] = 0.5f * maxSpeed; return }
    val g = min(1f, guidance)
    out[0] = 1.5f - 0.5f * g
    out[1] = if (twoStage) maxSpeed else 0.5f * maxSpeed * g
}

/** [MissileScreen] on every target's fire, and [VanillaSimParams.realRolls]' salt ([rolls]; null: off) on guns and missiles. */
internal fun wireMissileFire(missileSims: Array<MissileSim>, sinks: List<FireControl>, rolls: Int?,
                             guidance: ((String) -> Float)? = null) {
    for (ms in missileSims) ms.guidanceOf = guidance
    if (rolls != null) {
        for (sk in sinks) sk.rollSalt = rolls
        for (ms in missileSims) ms.rollSalt = rolls
    }
    if (missileSims.isEmpty()) return
    val sc = MissileScreen(missileSims, rolls)
    for (sk in sinks) sk.screen = sc
}

/**
 * Gunfire aimed at ships hits the hostile missiles on its line of fire (translation of obfuscated code: the collision
 * matrix combat/E/A.java:53-56, 63-68, RC7: RAY and every PROJECTILE class collide with MISSILE_FF / MISSILE_NO_FF,
 * hostile only). A shot is stopped by the first missile it meets: each missile in its path, nearest first, takes the
 * shot's damage times its chance to be hit and the chance the shot got that far; the target gets what passes. A beam
 * stops at the first missile within its radius of the line to the target. Lost from the missile's next step (a
 * projectile's: once it gets there); damage already due to kill a missile makes it transparent to later fire.
 * vv-capture8: 46 % of the Locusts real point defense "shot down" died 600+ units from any hostile ship, out of every
 * PD weapon's reach (mostly in front of Eagles, Executors and Sunders firing beams and guns at their launchers); sim
 * Locusts shot down 0.21 -> 0.34 (real 0.32), Swarmers 0.36 -> 0.46 (0.42), Annihilators 0.22 -> 0.31 (0.27).
 */
internal class MissileScreen(
    private val sims: Array<MissileSim>,
    /** [VanillaSimParams.realRolls]: a projectile stops at the first missile it hits on a roll; null: expected shares. */
    private val rollSalt: Int? = null,
) {
    private var rollSeq = 0L
    class Buf {
        var n = 0
        var sim = arrayOfNulls<MissileSim>(16); var k = IntArray(16); var t = FloatArray(16); var p = FloatArray(16)
        fun add(s: MissileSim, kk: Int, tt: Float, pp: Float) {
            if (n == k.size) { sim = sim.copyOf(n * 2); k = k.copyOf(n * 2); t = t.copyOf(n * 2); p = p.copyOf(n * 2) }
            sim[n] = s; k[n] = kk; t[n] = tt; p[n] = pp; n++
        }
    }
    private val buf = Buf()

    /**
     * A projectile of [damage] fired by [owner] at step [i] from (mx, my) at world velocity (wx, wy), up to [tMax] s:
     * the share of it that gets past the hostile missiles on its way.
     */
    fun projectile(owner: Int, i: Int, mx: Float, my: Float, wx: Float, wy: Float, tMax: Float, tanHalf: Float, damage: Float): Float {
        buf.n = 0
        for (s in sims) if (s.targetSide == owner && s.hasLive()) s.screenShot(buf, mx, my, wx, wy, tMax, tanHalf)
        return spend(i, damage, true, owner)
    }

    /** A beam tick of [damage] fired by [owner] at step [i] from (mx, my) at (tx, ty): 0 when a missile takes it, else 1. */
    fun beam(owner: Int, i: Int, mx: Float, my: Float, tx: Float, ty: Float, damage: Float): Float {
        val dx = tx - mx; val dy = ty - my
        val len = sqrt(dx * dx + dy * dy)
        if (len < 1f) return 1f
        buf.n = 0
        for (s in sims) if (s.targetSide == owner && s.hasLive()) s.screenBeam(buf, mx, my, dx / len, dy / len, len)
        return spend(i, damage, false, owner)
    }

    private fun spend(i: Int, damage: Float, travel: Boolean, owner: Int): Float {
        val b = buf
        if (b.n == 0) return 1f
        // nearest first (few at a time: insertion sort)
        for (a in 1 until b.n) {
            var c = a
            while (c > 0 && b.t[c - 1] > b.t[c]) {
                val s = b.sim[c]; b.sim[c] = b.sim[c - 1]; b.sim[c - 1] = s
                var x = b.k[c]; b.k[c] = b.k[c - 1]; b.k[c - 1] = x
                var y = b.t[c]; b.t[c] = b.t[c - 1]; b.t[c - 1] = y
                y = b.p[c]; b.p[c] = b.p[c - 1]; b.p[c - 1] = y
                c--
            }
        }
        var pass = 1f
        for (a in 0 until b.n) {
            val at = i + (if (travel) max(1, ceil(b.t[a] / DT).toInt()) else 1)
            val salt = rollSalt
            if (salt != null && b.p[a] < 1f) {
                if (org.starficz.combataitweaks.sim.vanilla.roll01(owner * 1_000_003L + i * 7919L + rollSeq++ * 104729L, salt) >= b.p[a]) continue
                b.sim[a]!!.shotLands(b.k[a], at, damage)
                return 0f
            }
            b.sim[a]!!.shotLands(b.k[a], at, damage * pass * b.p[a])
            pass *= 1f - b.p[a]
            if (pass <= 1e-3f) return 0f
        }
        return pass
    }
}

/**
 * A missile source's ECCM chance (Missile.getECCMChance, RC7: the source ship's eccm stat): captured, else 0.5 when its
 * missile guidance shows ECCM Package (+1), else 0.
 */
internal fun eccmOf(sh: SimShooter?): Float {
    if (sh == null) return 0f
    if (sh.eccmChance >= 0f) return sh.eccmChance
    return if (sh.missileGuidance >= 1f) 0.5f else 0f
}
