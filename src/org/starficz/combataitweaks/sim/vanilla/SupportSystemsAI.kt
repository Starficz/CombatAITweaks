package org.starficz.combataitweaks.sim.vanilla

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.VanillaSim.Fighter
import org.starficz.combataitweaks.sim.weapons.FlareKind
import org.starficz.combataitweaks.sim.weapons.launchFlares
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.weapons.LiveMissileVisitor

// Ship systems' AIs, part 2: the support systems ([SupportSystem]: flares, canister flak, fast missile racks, forge
// vats, mine strike, interdictor array, targeting feed, reserve deployment, recall device, drone launchers) and the
// inputs several system AIs share (missileDir, collisionDir, the dangerous-volume test, the threat level). RC7 classes
// in combat/ai/system (docs/vanilla-ai/systems.md §15-16). Translation of obfuscated code.

// ------------------------------------------------------------------------------------------------ shared inputs

/**
 * The threat evaluator's level over its k (_c57.java:225-235, RC7: Σ weight / norm against k = 2 + bravery, 7 for
 * every personality in personalities.csv), refreshed at its own 0.25-0.5 s cadence ([threatEval]): the system AIs'
 * highThreat is > 0.5 (_c57.String()), someThreat > 0.1 (Ó00000()).
 */
internal fun VanillaSim.threatLevel(a: Agent): Float {
    threatEval(a, now)
    return vsOf(a).threatLevel() / THREAT_K
}

/** _c57's k: 2 + the officer's bravery (personalities.csv: 5 for every personality). */
internal const val THREAT_K = 7f

/** The threat evaluator's primary threat (agent index) while IN_CRITICAL_DPS_DANGER is set (the phase AI's), else -1. */
internal fun VanillaSim.criticalThreat(a: Agent): Int {
    val vs = a.vs ?: return -1
    return if (now < vs.criticalUntil) vs.primary else -1
}

/**
 * Vanilla's missileDir (CollisionAnalysisModule, shields.md §1.3) as BasicShipAI hands it to the system AIs: the shield
 * AIs' port ([shieldMissileDir]: the DEM ETA modifier, the radii + 1,250 cap, the T_look / 4 hold); NaN: none. The sim
 * read the missiles' own imminent scan without those.
 */
internal fun VanillaSim.missileDir(a: Agent): Float = shieldMissileDir(a, now)

/**
 * Vanilla's collisionDir (CollisionAnalysisModule.java:326-440, :153-165, RC7; BasicShipAI.avoidShipCollisions :497-540):
 * the bearing to a ship (hulks too, no fighters) of its size or bigger (a frigate drops a lighter frigate) closing on it
 * (closing speed > 0) within the radii + 750, inside the radii or reaching them within 2 s and the look-ahead
 * ([collisionLook], ~1.3 s for a Medusa), that matters ([collisionMatters]: my mass <= 0.75 x
 * its, or my hull < 2 x its mass). Snapshots without masses: a bigger hull class matters. NaN: none. (Asteroids: none in
 * the sim.) The sim took every ship its size or bigger, closing or not: capture6 seed 4's Wolf (D)s made 47 of their 160
 * defensive hops on it.
 */
internal fun VanillaSim.collisionDir(a: Agent): Float {
    val b = a.body
    val look = collisionLook(a.lim.maxSpeed, a.lim.acceleration, a.lim.deceleration)
    val hull = a.stepper?.hull ?: Float.MAX_VALUE
    for (e in agents) {
        if (e === a || e.ship.hullClass == HullClass.FIGHTER) continue
        val hulk = !alive(e)
        if (!hulk && e.ord() < a.ord()) continue
        if (!hulk && a.ship.hullClass == HullClass.FRIGATE && e.ship.hullClass == HullClass.FRIGATE && e.ship.mass < a.ship.mass) continue
        val matters = if (a.ship.mass > 0f && e.ship.mass > 0f) collisionMatters(a.ship.mass, hull, e.ship.mass) else e.ord() > a.ord()
        if (!matters) continue
        val dx = e.body.x - b.x; val dy = e.body.y - b.y
        val d = length(dx, dy)
        val r = a.ship.collisionRadius + e.ship.collisionRadius
        val v = if (d > 1e-3f) ((b.vx - e.body.vx) * dx + (b.vy - e.body.vy) * dy) / d else 0f
        if (collisionComing(d, r, v, look)) return angleOf(dx, dy)
    }
    return Float.NaN
}

/**
 * The collision module's look-ahead (CollisionAnalysisModule.java:690-696, RC7): my top speed over the mean of my
 * acceleration and deceleration, at most 5 s, from the current engine stats.
 */
internal fun collisionLook(maxSpeed: Float, acceleration: Float, deceleration: Float): Float =
    min(COLLISION_LOOK_MAX, maxSpeed / max(1e-3f, 0.5f * (acceleration + deceleration)))

/** [collisionLook]'s cap. */
private const val COLLISION_LOOK_MAX = 5f

/** The collision module's "matters" test (CollisionAnalysisModule.java:153-165): my [mass] <= 0.75 x its, or my [hull] < 2 x its mass. */
internal fun collisionMatters(mass: Float, hull: Float, otherMass: Float): Boolean = mass <= 0.75f * otherMass || hull < 2f * otherMass

/** [collisionDir]'s test: closing at [closing] > 0 and inside the radii [r] at [d], or reaching them within 2 s. */
internal fun collisionComing(d: Float, r: Float, closing: Float, look: Float = COLLISION_LOOK_MAX): Boolean {
    // only ships within the radii + 750 are weighed (CollisionAnalysisModule.java:333-334, RC7); the danger gate is
    // the time to the radii under the look-ahead or within 50 of them (:407), then inside the radii or within 2 s (:414)
    if (closing <= 0f || d > r + COLLISION_RANGE) return false
    val t = max(0f, d - r) / closing
    return (t < look || d < r + 50f) && (d < r || t < 2f)
}

/** [collisionComing]'s reach beyond the radii (CollisionAnalysisModule.java:333, RC7). */
private const val COLLISION_RANGE = 750f

/**
 * The incoming-ordnance assessor's non-strict danger (C.java:400-410, RC7: armor damage over half the armor rating or a
 * quarter of the hull) for what is within [range] of the ship (C.o00000(range, C.o): 360 deg, any ETA), scored by the
 * scan on the field's shots and missiles ([incomingScan]). With [SCAN_DANGER] in [ShotScanMode.legacy]: the older
 * stand-in, [dangerNearQueued].
 */
internal fun VanillaSim.dangerNear(a: Agent, time: Float, incoming: PriorityQueue<Hit>?, range: Float): Boolean {
    if (ShotScanMode.legacy and SCAN_DANGER != 0) return dangerNearQueued(a, time, incoming, range)
    val st = a.stepper ?: return false
    val total = incomingScan(a, null, time, 0f, 360f, range, 1e6f)
    val rating = a.def?.armor?.rating ?: 0f
    return total > 0.5f * rating || total > 0.25f * st.hull
}

/**
 * The older stand-in for [dangerNear]: each hostile live missile within the range ([DangerScan]) and each queued hit
 * due within range / 1,000 s (projectiles at ~1,000 su/s; not beams; non-missile hits only when big for the hull)
 * counts its armor damage x the proximity weight 1 - min(1, max(1, eta) / 5) after the armor toward it.
 */
private fun VanillaSim.dangerNearQueued(a: Agent, time: Float, incoming: PriorityQueue<Hit>?, range: Float): Boolean {
    val st = a.stepper ?: return false
    val scan = DangerScan(this, a, range)
    forEachHostileMissile(a, scan)
    var total = scan.total
    val within = time + range / 1000f
    val maxHull = a.def?.maxHull ?: st.hull
    if (incoming != null) for (h in incoming) {
        if (h.time >= within || h.delivery == Delivery.BEAM) continue
        val ad = h.damage * inputs.rules.armorMult[h.kind.ordinal]
        if (h.delivery != Delivery.MISSILE && ad <= 0.25f * st.hull && ad <= 0.05f * maxHull) continue
        val w = dangerWeight(max(1f, h.time - time), 0f)
        total += ad * w * armorReduction(ad * w, armorToward(a, angleOf(h.fromX - a.body.x, h.fromY - a.body.y), 30f))
    }
    val rating = a.def?.armor?.rating ?: 0f
    return total > 0.5f * rating || total > 0.25f * st.hull
}

/** The danger scan's proximity weight (C.java:627-636): 1 - min(1, [eta] / 5); a waiting DEM ([etaMod] < 0) 0.5 + half that. */
internal fun dangerWeight(eta: Float, etaMod: Float): Float {
    val w = 1f - min(1f, max(1f, eta) / 5f)
    return if (etaMod < 0f) 0.5f + 0.5f * w else w
}

/**
 * One hostile missile for [dangerNear] (C.java:557-640, RC7), seen from the ship at distance d: closing speed c (its
 * velocity minus the ship's, toward the ship); skipped beyond the range, and when c <= 1 outside the ship's radius
 * (inside: c = the radius); ETA = max(0, d - radius) / c + its ETA modifier; a non-DEM whose relative path passes more
 * than 1.25 x the radius from the ship is skipped. Counted: damage x armor mult x [dangerWeight] of (d / c + modifier),
 * after the armor toward it (30 deg). Returns -1 when skipped. Not modelled: a guided, agile missile at this ship
 * counts at least half its speed as closing (:563-581, 594), and the flux component (:641).
 */
internal fun dangerMissile(dx: Float, dy: Float, rvx: Float, rvy: Float, shipR: Float, range: Float, damage: Float,
                           armorMult: Float, etaMod: Float, armor: Float): Float {
    val d = kotlin.math.sqrt(dx * dx + dy * dy)
    if (d > range) return -1f
    var c = if (d > 1e-3f) (rvx * dx + rvy * dy) / d else 0f
    if (c <= 1f && d > shipR) return -1f
    if (d < shipR) c = shipR
    if (etaMod >= 0f) {
        // the relative path's miss distance from the ship (the line through the missile along its relative velocity)
        val v = kotlin.math.sqrt(rvx * rvx + rvy * rvy)
        if (v > 1e-3f && abs(dx * rvy - dy * rvx) / v > shipR * 1.25f) return -1f
    }
    val ad = damage * armorMult * dangerWeight(d / c + etaMod, etaMod)
    return ad * armorReduction(ad, armor)
}

/** [dangerNear]'s missile pass: [dangerMissile] summed over the hostile live missiles. */
private class DangerScan(private val sim: VanillaSim, private val a: Agent, private val range: Float) : LiveMissileVisitor {
    var total = 0f
    override fun visit(x: Float, y: Float, vx: Float, vy: Float, radius: Float, owner: Int, damage: Float, maxSpeed: Float,
                       etaModifier: Float, targetId: String?, isMine: Boolean, mineRange: Float, untilBlast: Float,
                       isGuided: Boolean, kind: DamageKind) {
        val b = a.body
        val dx = b.x - x; val dy = b.y - y
        if (dx * dx + dy * dy > range * range) return
        val armor = sim.armorToward(a, angleOf(-dx, -dy), 30f)
        val add = dangerMissile(dx, dy, vx - b.vx, vy - b.vy, a.ship.collisionRadius, range, damage,
            sim.inputs.rules.armorMult[kind.ordinal], etaModifier, armor)
        if (add > 0f) total += add
    }
}

/** [dir] (a bearing) inside [a]'s raised shield's arc. */
internal fun VanillaSim.shieldCovers(a: Agent, dir: Float): Boolean {
    val def = a.def ?: return false
    if (def.shield == ShieldKind.NONE || a.stepper?.shieldUp != true) return false
    val facing = if (def.shield == ShieldKind.OMNI && !a.omniNow.isNaN()) a.omniNow else a.body.facing + def.shieldOffset
    return abs(shortestRotation(facing, dir)) <= def.shieldArc / 2f
}

/**
 * The damper omega's disabled weight (P.java:200-226, RC7): mount weights (S1 M2 L4) of its disabled weapons (the
 * damage model's component health, [DefenseResolver.Stepper.weaponDisabled]) + the share of its engines disabled x all
 * the weights.
 */
internal fun disabledWeight(a: Agent): Float {
    val ws = a.shooter?.weapons ?: return 0f
    val st = a.stepper ?: return 0f
    var dis = 0f; var all = 0f
    for (k in ws.indices) {
        val w = when (ws[k].size) { 3 -> 4f; 2 -> 2f; else -> 1f }
        all += w
        if (st.weaponDisabled(k)) dis += w
    }
    return dis + st.engineDisabledShare * all
}

private fun VanillaSim.roll(a: Agent, salt: String, time: Float) = rnd(a.id + salt + (time * 8f).toInt())

// ------------------------------------------------------------------------------------------------ support systems

/** One step of [a]'s support system: its charges, its effect running, and its AI at the AI's interval. */
internal fun VanillaSim.supportAI(a: Agent, s: SupportSystem, time: Float, incoming: PriorityQueue<Hit>?) {
    s.regen(DT * a.tm())
    when (s.kind) {
        SupportKind.FLARE -> { flareCloud(a.owner, a.body.x, a.body.y, a.ship.collisionRadius, s, time); if (due(a, s, time)) flareAI(a, s, time, incoming) }
        SupportKind.CANISTER_FLAK -> { flakTick(a, s, time); if (due(a, s, time)) flakAI(a, s, time, incoming) }
        // fast missile racks: F.java's IntervalTracker(0.5, 1) (the sim had 0.25-0.5 s)
        SupportKind.FAST_RELOAD -> if (due(a, s, time, 0.5f, 0.5f)) fastReloadAI(a, s, time)
        SupportKind.AMMO_RELOAD -> if (due(a, s, time, 1.5f, 1f)) ammoReloadAI(a, s, time)
        SupportKind.MINE_STRIKE -> if (due(a, s, time)) mineStrikeAI(a, s, time)
        SupportKind.INTERDICTOR -> {
            // the flameout lands at the end of the charge-up
            if (s.count >= 0 && s.effectFrom >= 0f && time >= s.effectFrom) {
                agents[s.count].stepper?.interdict(INTERDICT_LIMIT, hash(a.id + "#interdict" + (time * 20f).toInt()).toInt())
                s.effectFrom = -1f
            }
            if (due(a, s, time)) interdictorAI(a, s, time)
        }
        SupportKind.TARGETING_FEED, SupportKind.RESERVE_DEPLOYMENT, SupportKind.RECALL_DEVICE -> {
            // a reserve deployment adds its craft at full effect (the end of the charge-up: ReserveWingStats.apply)
            if (s.kind == SupportKind.RESERVE_DEPLOYMENT && s.effectFrom >= 0f && time >= s.effectFrom) { reserveDeploy(a); s.effectFrom = -1f }
            if (due(a, s, time, if (s.kind == SupportKind.RECALL_DEVICE) 1f else 0.25f, if (s.kind == SupportKind.RECALL_DEVICE) 1f else 0.25f))
                carrierSystemAI(a, s, time)
        }
        SupportKind.DRONE_LAUNCHER -> if (due(a, s, time)) droneLauncherAI(a, s, time)
        SupportKind.FLARE_JAMMER -> {}
    }
}

/** The AI's interval tracker (vanilla's IntervalTracker(min, min + span)). */
private fun VanillaSim.due(a: Agent, s: SupportSystem, time: Float, min: Float = 0.25f, span: Float = 0.25f): Boolean {
    if (s.nextEval < 0f) s.nextEval = time + trackerFirstEval(a.sysRoll, min, min + span)
    if (time < s.nextEval) return false
    s.nextEval = time + min + span * roll(a, "sup", time)
    return true
}

private fun VanillaSim.useSupport(a: Agent, s: SupportSystem, time: Float): Boolean {
    if (travelBlocksSystem(a, time)) return false
    val st = a.stepper
    if (st != null && st.flux + s.info.fluxPerUse > st.maxFlux) return false
    if (s.info.fluxPerUse > 0f) st?.addFlux(s.info.fluxPerUse)
    s.use(time, a.tm())
    a.sysStarts += time
    return true
}

/**
 * Vanilla's flare AI (RC7 ai/system/E.java:39-127): ready, with a missileDir (a bomber fighter: always); unless a
 * dangerous volume is within 1,000 it keeps its last 3 charges; with its shield up and covering the missile (flux < 0.9,
 * a charged launcher) only against a high threat outside the shield; then used when a hostile guided missile is
 * within the flares' range + its radius (+ 500, less the missile's closing speed, for the active launcher) and inside a
 * launcher slot's arc ([flareSlotSees]).
 */
private fun VanillaSim.flareAI(a: Agent, s: SupportSystem, time: Float, incoming: PriorityQueue<Hit>?) {
    if (!s.ready(time) || a.down()) return
    val dir = missileDir(a)
    if (dir.isNaN()) return
    if (s.maxCharges > 0 && s.charges <= 3f && !dangerNear(a, time, incoming, 1000f)) return
    if (s.maxCharges > 0 && a.flux() < 0.9f && shieldCovers(a, dir)) {
        // the threat evaluator's primary threat, not the target (E.java:63-77, RC7: _c57.Ò00000(), as P.java:142 reads it)
        val high = threatLevel(a) > 0.5f
        val p = vsOf(a).primary
        if (!high || p < 0 || shieldCovers(a, angleOf(agents[p].body.x - a.body.x, agents[p].body.y - a.body.y))) return
    }
    val spec = s.flare ?: return
    val active = s.info.id.contains("active")
    val reach = spec.range + a.ship.collisionRadius + (if (active) 500f else 0f)
    val xy = missileXY(a.owner)
    var k = 0
    var found = false
    while (k < xy.size) {
        val dx = xy[k] - a.body.x; val dy = xy[k + 1] - a.body.y
        if (length(dx, dy) <= reach && flareSlotSees(a.body.facing, s.info.slotAngles, angleOf(dx, dy), active)) { found = true; break }
        k += 2
    }
    if (!found || !useSupport(a, s, time)) return
    startCloud(a, s, time, spec)
}

/**
 * The flare AI's launcher-arc test (E.java:96-115, RC7): a missile at world bearing [bearing] lies within 180 deg (a
 * guided missile's arc; 90 for an unguided one) of one of the launcher slots' mid-arc angles ([slotAngles], ship-relative;
 * none known: every direction), or anywhere for an active launcher. The sim's missile list doesn't tell guided from
 * unguided: all take the guided arc. The sim took every direction: rear-launcher Hounds, Buffalo Mk.IIs and Wayfarers
 * flared at missiles from ahead (capture6 hound 0.48 vs 0.26 uses per 10 s).
 */
internal fun flareSlotSees(facing: Float, slotAngles: FloatArray, bearing: Float, active: Boolean): Boolean {
    if (active || slotAngles.isEmpty()) return true
    for (sa in slotAngles) if (abs(shortestRotation(normalizeAngle(facing + sa), bearing)) <= 90f) return true
    return false
}

private fun VanillaSim.startCloud(a: Agent, s: SupportSystem, time: Float, spec: FlareSpec) {
    s.stamp = (a.index + 1) * 4096 + (s.stamp and 4095) + 1
    s.effectFrom = time
    s.effectUntil = time + spec.life / max(0.01f, a.tm())
    // the flares themselves, from the launcher slots ([FlareField]: they hover where they were let go)
    val c = kotlin.math.cos(a.body.facing * DEG_TO_RAD); val sn = kotlin.math.sin(a.body.facing * DEG_TO_RAD)
    val fwd = s.info.slotForward.firstOrNull() ?: 0f; val side = s.info.slotSide.firstOrNull() ?: 0f
    launchFlares(FlareKind.of(s.info.id), a.owner, a.body.x + fwd * c - side * sn, a.body.y + fwd * sn + side * c,
        a.body.vx, a.body.vy, a.body.facing, s.info.slotAngles, spec.flares, time, spec.life, -1, 0f, a.id + "@" + s.stamp,
        spec.chance, spec.effectRange)
}

/**
 * A flare cloud while it lasts (FlareAI.java:38-72): each hostile guided missile within the flares' effect range (300)
 * of the launching ship's area (its radius, + 200 for seeker flares that chase missiles) rolls once against the cloud
 * and is decoyed with 1 - (1 - chance)^flares ([MissileSim.decoy]). Simplified: the flares stay around the ship.
 */
private fun VanillaSim.flareCloud(own: Int, x: Float, y: Float, radius: Float, s: SupportSystem, time: Float) {
    // with flares on the field, each flare lures missiles itself (FlareAI: [stepFlares], [MissileSim.lure])
    if (org.starficz.combataitweaks.config.Tuning.pdFlares != 0f) return
    if (s.effectUntil < 0f || time >= s.effectUntil) return
    val spec = s.flare ?: return
    val p = 1f - (1f - spec.chance).pow(spec.flares)
    val reach = spec.effectRange + radius + (if (s.info.id.contains("active")) 200f else 0f)
    missileDecoy(own, x, y, reach, p, s.stamp)
}

/**
 * A fighter's flares (flarelauncher_fighter / _single, AI type FLARE_JAMMER: RC7 ai/system/_c72.java:38-80): ready,
 * with an enemy ship within 1,000 whose shield (or hull) edge + 75 is 50 to 400 away, it launches its flares there;
 * its flares orbit that ship and lure no missiles (FlareJammerAI).
 */
internal fun VanillaSim.fighterFlares(f: Fighter, s: SupportSystem, time: Float) {
    if (f.dead) return
    s.regen(DT)
    // no cloud: FlareJammerAI lures no missiles (FlareJammerAI.java:45-89, RC7; only FlareAI and SeekerFlareAI do)
    if (time < s.nextEval) return
    s.nextEval = time + 0.25f + 0.25f * (rnd(f.ship.id + (time * 8f).toInt()))
    if (!s.ready(time)) return
    var best: Agent? = null; var bestD = 1000f
    for (e in agents) {
        if (e.owner == f.ship.owner || e.owner !in 0..1 || !alive(e)) continue
        val d = length(e.body.x - f.body.x, e.body.y - f.body.y)
        if (d < bestD) { bestD = d; best = e }
    }
    val e = best ?: return
    val r = (e.def?.hitRadius ?: e.ship.collisionRadius) + 75f
    if (bestD >= r + 400f || bestD <= r - 50f) return
    s.use(time, 1f)
    s.stamp = 1_000_000 + (s.stamp and 4095) + 1
    s.effectFrom = time
    s.effectUntil = time + (s.flare?.life ?: 0f)
    // the flares themselves (FlareJammerAI: each orbits the nearest hostile ship within 1,000 of the fighter)
    s.flare?.let { fs -> launchFlares(FlareKind.of(s.info.id), f.ship.owner, f.body.x, f.body.y, f.body.vx, f.body.vy,
        f.body.facing, s.info.slotAngles, fs.flares, time, fs.life, e.index, r, f.id + "@" + s.stamp) }
}

/**
 * Vanilla's canister flak AI (RC7 ai/system/_c68.java:45-101): enemy fighters within 0.75 x its radius + the flak
 * weapon's range (200) count as near, those closing at over half their speed that arrive within half the canisters'
 * flight time (1 s) too, the rest as far; used when near > far or near > 3, or against a dangerous volume within 1,000 with a
 * missileDir. Its effect: [flakTick].
 */
private fun VanillaSim.flakAI(a: Agent, s: SupportSystem, time: Float, incoming: PriorityQueue<Hit>?) {
    if (!s.ready(time)) return
    val reach = 0.75f * a.ship.collisionRadius + s.flakRange
    var near = 0; var far = 0
    for (f in fighterList) {
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
        val dx = f.body.x - a.body.x; val dy = f.body.y - a.body.y
        val d = length(dx, dy)
        if (d < reach) { near++; continue }
        val v = -(f.body.vx * dx + f.body.vy * dy) / max(1f, d)
        if (v >= 0.5f * length(f.body.vx, f.body.vy)) { if ((d - reach) / max(v, 1f) <= s.flakHalfFlight) near++ else far++ }
    }
    if (!(near > far || near > 3) && !(dangerNear(a, time, incoming, 1000f) && !missileDir(a).isNaN())) return
    if (!useSupport(a, s, time)) return
    s.count = s.flakCount; s.timer = time
}

/**
 * Canister flak's canisters (canister_flak.wpn: 5 HE 200 bomblets, proximity fuse 40, blast 75; the captured weapon's
 * burst size, damage and fuse first; CanisterFlakPlugin: a 0.25-1 s refire, drifting 0.5-2 s): one every 0.6 s, each
 * lingering 1.5 s around the ship (0.75 x its radius + the weapon's range) and spent on the first enemy fighter (the
 * bomblet's HE) or hostile missile (destroyed) that comes within it.
 */
private fun VanillaSim.flakTick(a: Agent, s: SupportSystem, time: Float) {
    if (s.count <= 0 || time < s.timer) return
    val reach = 0.75f * a.ship.collisionRadius + s.flakRange + s.flakFuse
    var hit = false
    for (f in fighterList) {
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
        if (length(f.body.x - a.body.x, f.body.y - a.body.y) > reach) continue
        f.queue += Hit(time, s.flakDamage, s.flakDamage, 0f, DamageKind.HIGH_EXPLOSIVE, Delivery.MISSILE, false, false, a.body.x, a.body.y, a.id)
        hit = true; break
    }
    if (!hit) hit = missileZap(a.owner, a.body.x, a.body.y, reach)
    if (hit || time > s.timer + 1.5f) { s.count--; s.timer = if (hit) time + 0.6f else s.timer + 0.6f }
}

/**
 * Vanilla's fast missile racks AI (FAST_RELOAD, RC7 ai/system/F.java:38-129, every 0.5-1 s): with a target; over its
 * weapons of the spec's weapon types (missiles) whose cooldown is >= 2 s + 5 x the use's flux share, the share of
 * cooldown left (not mid-burst) >= the spec's minFractionToReload (0.5); weights by OP (older snapshots: mount size S1
 * M2 L4) x0.1 PD, x2 STRIKE, x1.5 missiles; flux after the use <= the boosted weapons' weight share (x2 on a target
 * down for 5 s). Effect (systems/E.java): their cooldowns to the charge-up time.
 */
private fun VanillaSim.fastReloadAI(a: Agent, s: SupportSystem, time: Float) {
    if (!s.ready(time) || a.down()) return
    // a ship or a fighter / drone target (F.java:40-56, RC7: the system AI's target)
    val t = sysTgtOf(a) ?: return
    val g = gunFor(a) ?: return
    val st = a.stepper ?: return
    val use = s.info.fluxPerUse / max(1f, st.maxFlux)
    var cd = 0f; var left = 0f; var total = 0f; var boosted = 0f
    for ((k, w) in g.shooter.weapons.withIndex()) {
        // its OP cost (older snapshots: mount size S1 M2 L4)
        var wt = if (w.op >= 0f) w.op else when (w.size) { 3 -> 4f; 2 -> 2f; else -> 1f }
        if (w.pd) wt *= 0.1f
        if (w.strike) wt *= 2f
        if (w.weaponClass == WeaponClass.MISSILE) wt *= 1.5f
        total += wt
        if (!WeaponTypes.has(s.reloadTypes, w.weaponClass, false) || w.cooldown < 2f + use * 5f) continue
        cd += w.cooldown
        if (!g.volley.inBurst(k)) left += g.volley.cooldownLeft(k)
        boosted += wt
    }
    // weapons it can't fire still count (empty launchers, PD_ONLY): F.java iterates every weapon module
    for (w in g.shooter.idle) {
        var wt = w.op.coerceAtLeast(0f)
        if (w.pd) wt *= 0.1f
        if (w.strike) wt *= 2f
        if (w.weaponClass == WeaponClass.MISSILE) wt *= 1.5f
        total += wt
        if (!WeaponTypes.has(s.reloadTypes, w.weaponClass, false) || w.cooldown < 2f + use * 5f) continue
        cd += w.cooldown
        left += w.cooldownLeft
        boosted += wt
    }
    if (cd <= 0f || left <= 0f || total <= 0f) return
    var share = boosted / total
    if (t.disabled(5f, 5f)) share *= 2f
    val flux = a.flux()
    if (use > 1f - flux) return
    if (flux + use > share || (flux + use > 0.9f && use > 0.025f)) return
    if (left / cd < s.minReload(0.5f)) return
    if (!useSupport(a, s, time)) return
    g.volley.reloadTo(s.reloadTypes, s.inTime)
}

/**
 * Vanilla's forge vats AI (AMMO_RELOAD, RC7 ai/system/Q.java:39-140), every 1.5-2.5 s, 10 s after its last use: with a
 * launcher of the spec's weapon types (missiles) empty, the weighted missing ammo share (weights by mount size; a
 * regenerating launcher's share scaled by its time to refill / 60 s; reloadBaseAmmoAmountOnly: a launcher missing its
 * base ammo or more counts as all missing) >= the spec's minFractionToReload (0.6); flux after the use <= 0.99 (or a
 * cheap use), not over 0.7 with a costly use and a high threat. Effect (systems/null.java): those launchers refilled
 * (reloadBaseAmmoAmountOnly: by their base ammo).
 */
private fun VanillaSim.ammoReloadAI(a: Agent, s: SupportSystem, time: Float) {
    if (!s.ready(time) || time - s.lastUse < 10f) return
    val g = gunFor(a) ?: return
    val st = a.stepper ?: return
    var missing = 0f; var weight = 0f; var empty = false
    for ((k, w) in g.shooter.weapons.withIndex()) {
        if (!WeaponTypes.has(s.reloadTypes, w.weaponClass, false) || w.maxAmmo <= 0) continue
        val ammo = g.volley.ammoLeft(k)
        if (ammo < 0) continue
        val wt = when (w.size) { 3 -> 4f; 2 -> 2f; else -> 1f }
        weight += wt
        var miss = (w.maxAmmo - ammo).toFloat()
        if (s.info.reloadBaseOnly && w.baseAmmo > 0 && miss >= w.baseAmmo) miss = w.maxAmmo.toFloat()
        if (miss <= 0f) continue
        val k2 = if (w.ammoPerSecond > 0f) min(1f, miss / w.ammoPerSecond / 60f) else 1f
        if (ammo <= 0) empty = true
        missing += wt * miss / w.maxAmmo * k2
    }
    if (!empty || missing <= 0f || weight <= 0f || missing / weight < s.minReload(0.6f)) return
    val use = s.info.fluxPerUse / max(1f, st.maxFlux)
    val flux = a.flux()
    if (use > 1f - flux || (flux + use > 0.99f && use > 0.025f)) return
    if (flux + use > 0.7f && use > 0.25f && missing / weight < 1f && threatLevel(a) > 0.5f) return
    if (!useSupport(a, s, time)) return
    g.volley.refill(s.reloadTypes, s.info.reloadBaseOnly)
}

/**
 * Vanilla's mine strike AI (RC7 ai/system/nullsuper.java:58-246) at 0.25-0.5 s, flux + the use < 0.95: the best enemy
 * ship within the mine range (its AI info provider's getMineRange: 1,000 x the system range bonus) + its radius + 100 by 1, +2 PD under a third of its
 * weapons, +4 overloaded / venting, +3 high flux (>= 0.75) with 20 % of its hull in damage over 10 s, x2 its own
 * target; mined (a full set of charges, or a score >= 5) at its radius + 100 behind it (moving: ahead along its
 * velocity), the point clear of allies within 500. Or an enemy wing within the range + 200 by its members (x2
 * strike-armed, +3 within 500) over the ships' best (bombers, two or more fighters, or full charges): its fighters
 * within the blast (250) take it. The mine ([SupportSystem.mineInfo]: MineStrikeStats' minelayer2, 2,000 HE,
 * proximity 175, 5 s live) lands as a mine in the sim's missiles after its fuse (getFuseTime, 3 s), live to LIVE_TIME
 * ([VanillaSim.launchMine]).
 */
private fun VanillaSim.mineStrikeAI(a: Agent, s: SupportSystem, time: Float) {
    if (!s.ready(time) || a.down()) return
    val st = a.stepper ?: return
    if (a.flux() + s.info.fluxPerUse / max(1f, st.maxFlux) >= 0.95f) return
    val range = if (s.info.range > 0f) s.info.range else 1000f
    val own = targetOf(a)
    var best = -1; var bestScore = 0f
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
        if (dist(a, e) > range + e.ship.collisionRadius + 100f) continue
        var pd = 0f; var tot = 1e-4f
        for (w in e.shooter?.weapons ?: emptyList()) { if (!w.pd) continue; val wt = when (w.size) { 3 -> 4f; 2 -> 2f; else -> 1f }; pd += wt; tot += wt }
        var sc = 1f
        if (pd / tot < 0.34f) sc += 2f
        if (e.down()) sc += 4f
        val recent = (e.def?.recentDamage ?: 0f).coerceAtLeast(0f) * max(0f, 1f - time / 10f) + recentRaw(e, time)
        if (e.flux() >= 0.75f && recent >= 0.2f * max(1f, e.def?.maxHull ?: 1f)) sc += 3f
        if (e.index == own) sc *= 2f
        if (sc > bestScore && mineSpot(a, e) != null) { bestScore = sc; best = e.index }
    }
    // the fighter-wing branch: wings grouped by their carrier
    var wingScore = 0f; var wingCarrier: String? = null; var wx = 0f; var wy = 0f; var wingSize = 0
    for (f in fighterList) {
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
        val cid = f.ship.carrierId ?: f.ship.id
        if (cid == wingCarrier) continue
        val d = length(f.body.x - a.body.x, f.body.y - a.body.y)
        if (d > range + 200f) continue
        var n = 0f; var strike = false
        for (o in fighterList) if (!o.dead && (o.ship.carrierId ?: o.ship.id) == cid && length(o.body.x - f.body.x, o.body.y - f.body.y) <= 300f) {
            n++; if (strikeFighter(o)) strike = true
        }
        if (strike) n *= 2f
        if (d < 500f) n += 3f
        if (n > wingScore) { wingScore = n; wingCarrier = cid; wx = f.body.x; wy = f.body.y; wingSize = n.toInt() }
    }
    if (wingCarrier != null && wingScore > bestScore && (wingSize >= 2 || s.full)) {
        if (!useSupport(a, s, time)) return
        for (f in fighterList) if (!f.dead && f.ship.owner != a.owner && length(f.body.x - wx, f.body.y - wy) <= 250f)
            f.queue += Hit(time + 1f, s.mineDamage, s.mineDamage, 0f, DamageKind.HIGH_EXPLOSIVE, Delivery.MISSILE, false, false, wx, wy, a.id)
        return
    }
    if (best < 0 || !(s.full || bestScore >= 5f)) return
    val t = agents[best]
    val spot = mineSpot(a, t) ?: return
    if (!useSupport(a, s, time)) return
    launchMine(t, InFlightMissile(spot[0], spot[1], 0f, 0f, 0f, 0f, a.owner, s.mineDamage, 0f, DamageKind.HIGH_EXPLOSIVE, false,
        s.mineInfo ?: return, -s.mineFuse, t.id, sourceId = a.id, hitpoints = s.mineHp, radius = s.mineRadius, spawnX = spot[0], spawnY = spot[1]))
}

/** A mine strike's spot by [t] (nullsuper.java:216-233): r + 100 behind it, or ahead when it moves forward, clear of the user's allies within 500. */
private fun VanillaSim.mineSpot(a: Agent, t: Agent): FloatArray? {
    val r = t.ship.collisionRadius + 100f
    val f = Math.toRadians(t.body.facing.toDouble())
    val fwd = t.body.vx * cos(f).toFloat() + t.body.vy * sin(f).toFloat()
    val sgn = if (fwd > 30f) 1f else -1f
    val x = t.body.x + cos(f).toFloat() * r * sgn; val y = t.body.y + sin(f).toFloat() * r * sgn
    for (e in agents) if (e.owner == a.owner && alive(e) && length(e.body.x - x, e.body.y - y) < 500f) return null
    return floatArrayOf(x, y)
}

/** Raw damage that landed on [e] over the last 10 s of the run. */
private fun VanillaSim.recentRaw(e: Agent, time: Float): Float {
    val i = (time / DT).toInt()
    if (i <= 0) return 0f
    val win = (10f / DT).toInt()
    return e.rawAll[i - 1] - (if (i - 1 - win >= 0) e.rawAll[i - 1 - win] else 0f)
}

/** A fighter armed for strikes: a bomber wing (its bay's WingRole), or STRIKE / DANGEROUS weapons. */
internal fun VanillaSim.strikeFighter(f: Fighter): Boolean =
    f.wing?.bomber == true || inputs.shooterById[f.ship.id]?.weapons?.any { it.strike || it.dangerous } == true

/**
 * Vanilla's interdictor AI (RC7 ai/system/OoOo.java:48-112): on its target (not phased) within 1,000 - 0.75 x the
 * radii, flux + the use <= 0.75 (unless the use alone is 0.75); used when it closes on the target (> 5 su/s) that is
 * faster than it, or an ally near the target (within 1,500 + its radius) closes on it and it is faster than that ally,
 * or the target faces it (within 105 deg) and isn't faster. Effect (InterdictorArrayStats): at the end of the charge-up
 * the target's engines are disabled up to its flameout fraction ([DefenseResolver.Stepper.interdict]).
 */
private fun VanillaSim.interdictorAI(a: Agent, s: SupportSystem, time: Float) {
    if (!s.ready(time) || a.down()) return
    val ti = targetOf(a)
    if (ti < 0) return
    val t = agents[ti]
    val st = a.stepper ?: return
    if (!alive(t) || t.phased) return
    if (dist(a, t) + 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius) > 1000f) return
    val use = s.info.fluxPerUse / max(1f, st.maxFlux)
    if (a.flux() + use > 0.75f && use < 0.75f) return
    val faster = t.ship.cruiseSpeed > a.ship.cruiseSpeed
    var ally: Agent? = null
    for (e in agents) if (e !== a && e.owner == a.owner && alive(e) && e.ship.hullClass != HullClass.FIGHTER &&
        dist(e, t) < 1500f + t.ship.collisionRadius) { ally = e; break }
    val allyChase = ally != null && closing(ally, t) > 5f && t.ship.cruiseSpeed > ally.ship.cruiseSpeed
    val facesMe = abs(shortestRotation(t.body.facing, angleOf(a.body.x - t.body.x, a.body.y - t.body.y))) <= 105f
    if (!((closing(a, t) > 5f && faster) || allyChase || (facesMe && !faster))) return
    if (!useSupport(a, s, time)) return
    s.count = ti
    s.effectFrom = time + s.inTime / max(0.01f, a.tm())
}

/** The engine controller's flameout fraction (ShipEngineController.getFlameoutFraction, H.java:308): the interdictor's limit. */
internal const val INTERDICT_LIMIT = 0.5f

/**
 * The carrier systems' AIs (RC7 ai/system: targeting feed S.java:44-160, reserve deployment _c73.java:42-157, recall
 * device if.java:42-170), over the carrier's wings ([CarrierFighters.wings]: their members in space, M.getWingMembers):
 * DO_NOT_VENT while on (1 s; the recall device 3 s), nothing while cooling down or overloaded / venting, and no use when
 * the flux + the use would pass 0.75 (unless the use alone is 0.75). The effects: [VanillaSim.carrierSystemUsed].
 */
private fun VanillaSim.carrierSystemAI(a: Agent, s: SupportSystem, time: Float) {
    if (s.active(time)) { a.doNotVentUntil = max(a.doNotVentUntil, time + if (s.kind == SupportKind.RECALL_DEVICE) 3f else 1f); return }
    if (!s.ready(time) || a.down()) return
    val st = a.stepper ?: return
    val cf = carriers[a.index] ?: return
    val use = s.info.fluxPerUse / max(1f, st.maxFlux)
    val fluxOk = !(a.flux() + use > 0.75f && use < 0.75f)
    val want = when (s.kind) {
        SupportKind.TARGETING_FEED -> fluxOk && feedWanted(cf)
        SupportKind.RESERVE_DEPLOYMENT -> fluxOk && reserveWanted(a, cf)
        else -> recallWanted(a, cf, s, time, fluxOk)
    }
    if (!want || !useSupport(a, s, time)) return
    a.doNotVentUntil = max(a.doNotVentUntil, time + if (s.kind == SupportKind.RECALL_DEVICE) 3f else 1f)
    carrierSystemUsed(a, cf, s, time)
}

/** A wing's weight in the carrier systems' votes: bombers x2, interceptors x[interceptor]. */
private fun wingWeight(w: Wing, interceptor: Float): Float = when (w.role) { ROLE_BOMBER -> 2f; ROLE_INTERCEPTOR -> interceptor; else -> 1f }

/** The share of a wing's flying members' weapon weight (S1 M2 L4) firing (support and interceptor wings, S.java:79-110). */
private fun VanillaSim.wingFiring(w: Wing): Float {
    var firing = 0f; var total = 0f
    for (f in w.members) {
        if (f.dead || f.returning) continue
        val g = f.gun ?: gunOf[f.id]?.also { f.gun = it } ?: continue
        val ws = g.shooter.weapons
        for (k in ws.indices) {
            val wt = when (ws[k].size) { 3 -> 4f; 2 -> 2f; else -> 1f }
            if (g.volley.cycling(k)) firing += wt
            total += wt
        }
    }
    return firing / max(1f, total)
}

/**
 * The targeting feed's vote (S.java:63-152): its wings' members in space (weighted), those of wings whose leader is in
 * an attack run or that are support (or interceptors firing), at least half of them and of the full wings.
 */
private fun VanillaSim.feedWanted(cf: CarrierFighters): Boolean {
    var att = 0f; var cur = 0f; var full = 0f
    for (w in cf.wings) {
        val k = wingWeight(w, 0.5f)
        var m = w.flying * k; var n = w.size * k
        var fire = 0f
        if (w.role == ROLE_SUPPORT || w.role == ROLE_INTERCEPTOR) {
            fire = wingFiring(w)
            if (fire > 0.45f) { m *= 0.4f; n *= 0.4f } else { m = 0f; n = 0f }
        }
        if (w.inRun || w.role == ROLE_SUPPORT || (w.role == ROLE_INTERCEPTOR && fire > 0.45f)) att += m
        cur += m; full += n
    }
    return att / max(1f, cur) >= 0.5f && att / max(1f, full) >= 0.5f
}

/**
 * The reserve deployment's vote (_c73.java:61-143): a target (a ship or a fighter) within its shortest wing range; at most half its
 * members (and of the full wings) in attack runs; the extra craft already out at most a quarter of what it can add.
 */
private fun VanillaSim.reserveWanted(a: Agent, cf: CarrierFighters): Boolean {
    // a ship or a fighter / drone target (_c73.java:63-67, RC7: the system AI's target)
    val t = sysTgtOf(a) ?: return false
    var range = Float.MAX_VALUE
    for (w in cf.wings) if (w.range > 0f && w.range < range) range = w.range
    if (dist(a, t) > range) return false
    var att = 0f; var cur = 0f; var full = 0f; var extra = 0f; var add = 0f
    for (w in cf.wings) {
        val k = wingWeight(w, 0.5f)
        val m = w.flying * k
        if (w.inRun) att += m
        cur += m; full += w.size * k
        extra += max(0, w.flying - w.size) * k
        if (w.extraCraft) add += w.size * k
    }
    cur = max(1f, cur); full = max(1f, full); add = max(1f, add)
    return att / cur <= 0.5f && att / full <= 0.5f && extra / add <= 0.25f
}

/**
 * The recall device's vote (if.java:63-166): with a target (a ship or a fighter), over its fighters in space (weight 1, bombers 2,
 * interceptors 0.1) those needing a refit (M.fighterNeedsRefit, or under 40 % hull); used when three quarters of them
 * and a third of the full wings' weight need one, or once its timer runs out: 5 s from the last check with over 60 % /
 * 40 % (the timer starts at 100,000 s and is reset to that by a use).
 */
private fun VanillaSim.recallWanted(a: Agent, cf: CarrierFighters, s: SupportSystem, time: Float, fluxOk: Boolean): Boolean {
    if (s.timer == 0f) s.timer = RECALL_TIMER
    // a ship or a fighter / drone target (if.java:65, RC7)
    if (sysTgtOf(a) == null) return false
    var need = 0f; var all = 0f; var n = 0; var full = 0f
    for (w in cf.wings) {
        val k = wingWeight(w, 0.1f)
        full += w.size * k
        for (f in w.members) {
            if (f.dead) continue
            n++
            all += k
            if (f.hp < 0.4f * f.maxHp || needsRefit(f, w, cf, a)) need += k
        }
    }
    if (n <= 0) return false
    val r1 = max(0.1f, need) / max(0.1f, all); val r2 = max(0.1f, need) / max(0.1f, full)
    if (!fluxOk) return false
    if (time < s.timer) {
        if (r1 > 0.6f && r2 > 0.4f) s.timer = time + 5f
        if (r1 < 0.75f || r2 < 0.33f) return false
    }
    s.timer = time + RECALL_TIMER
    return true
}

/** The recall device AI's idle timer (if.java:30: 100,000 s, effectively never). */
private const val RECALL_TIMER = 100000f

/**
 * Vanilla's drone launcher AI (DRONE_LAUNCHER_PD / _STANDARD, RC7 ai/system/int.java:47-110) over its drones (its
 * fighters in space): recall (1) when their mean hull is under half and a high threat stands (the PD variant: no
 * missileDir), deploy (0) when two or more are missing or under a high threat or when they are healthy, else recall
 * without some threat. Effect: [VanillaSim.droneOrder].
 */
private fun VanillaSim.droneLauncherAI(a: Agent, s: SupportSystem, time: Float) {
    var hull = 0f; var n = 0f; var all = 0
    for (f in fighterList) {
        if (f.wing?.carrier !== a) continue
        all++
        if (f.dead || f.landAt >= 0f) continue
        hull += f.hp / max(1f, f.maxHp); n++
    }
    val lvl = threatLevel(a)
    val pd = s.info.aiType != "DRONE_LAUNCHER_STANDARD"
    val weak = n > 0f && hull / n < 0.5f
    val healthy = hull * 1.05f >= n
    val order = when {
        (!pd || missileDir(a).isNaN()) && lvl > 0.5f && weak -> 1
        n < all - 2 || lvl > 0.5f || healthy -> 0
        lvl <= 0.1f -> 1
        else -> -1
    }
    // (stamp: the last order + 1; 0 none yet)
    if (order >= 0 && order + 1 != s.stamp) { s.stamp = order + 1; droneOrder(a, order, time) }
}
