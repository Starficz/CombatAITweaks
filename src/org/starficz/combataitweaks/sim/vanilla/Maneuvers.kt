package org.starficz.combataitweaks.sim.vanilla

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.DropRule
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.RETARGET_STEPS
import org.starficz.combataitweaks.plan.STEER_STEPS
import org.starficz.combataitweaks.plan.Steer
import org.starficz.combataitweaks.plan.SteerMode
import org.starficz.combataitweaks.plan.SteerView
import org.starficz.combataitweaks.plan.TargetRule
import org.starficz.combataitweaks.plan.TargetScene
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.VanillaSim.Cmd
import org.starficz.combataitweaks.sim.VanillaSim.Companion.CORNER_STANDOFF
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.weapons.*

// Target picking, the maneuver choice and the strafe maneuver: hold, press, back off, escape (docs/vanilla-ai/decisions.md, movement.md); CAT ships' shadow strafe.
// Part of the vanilla-mimic sim ([VanillaSim]): extension functions on it, moved out of VanillaSim.kt in v3.5
// (pure code motion; the per-ship state is [VanillaSim.Agent]). Translation of obfuscated code: see the specs.

// ---------------------------------------------------------------------------------------------- decisions

internal fun VanillaSim.decide(a: Agent, time: Float) {
    val dt = DT * a.tm()
    sampleStats(a, time)
    stalledBackOff(a, time)
    // the vent module (decisions.md §5.1): high-flux timer every step, the checks every 0.5-1 s
    if (a.flux() > 0.7f) a.highT += dt else a.highT = 0f
    if (time >= a.nextVentCheck) {
        a.nextVentCheck = time + 0.75f
        ventModule(a, time)
    }
    // the maneuver: a new pick when it ends (decisions.md §1)
    a.maneuverLeft -= dt
    val tgtGone = a.target < 0 || agents[a.target].stepper?.let { it.hull <= 0f } == true
    if (a.maneuverLeft <= 0f || tgtGone) pickManeuver(a, time)
    if (a.target < 0) { Motion.step(a.body, a.lim, 0f, 0f, true, DT); return }
    // inside the strafe: re-pick every 0.5-1 s (§1.2), slow geometry every 0.5-1 s (movement.md §4.1)
    if (time >= a.nextRepick) {
        a.nextRepick = time + 0.75f
        cluster(a)?.let { (t, bad) -> if (t != a.target) a.target = t; a.badTarget = bad }
    }
    if (time >= a.nextSlow) {
        a.nextSlow = time + 0.75f
        slowGeometry(a, time)
    }
    if (a.inPursuit) pursue(a, time) else strafe(a, time)
}

/** decisions.md §2.1: the cluster picker. Returns (target, badTarget) or null when it has no say. */
internal fun VanillaSim.cluster(a: Agent): Pair<Int, Boolean>? {
    val cands = agents.filter { e ->
        e.owner != a.owner && e.owner in 0..1 && alive(e) &&
            (e.ord() >= a.ord() - 2 || e.ship.hullClass == HullClass.DESTROYER) && dist(a, e) < 2200f
    }
    if (cands.size < 2) return null
    var sx = 0f; var sy = 0f; var sw = 0f
    for (e in cands) { val w = sizeNum(e); sx += e.body.x * w; sy += e.body.y * w; sw += w }
    val cx = sx / sw; val cy = sy / sw
    var nearest = cands[0]
    for (e in cands) if (dist(a, e) < dist(a, nearest)) nearest = e
    var facing: Agent? = null; var bestDiff = Float.MAX_VALUE
    var nearestMinDot = 1f
    for (e in cands) {
        var exposed = true; var minDot = 1f
        val ux = cx - e.body.x; val uy = cy - e.body.y; val ul = max(1e-3f, length(ux, uy))
        for (e2 in cands) {
            if (e2 === e) continue
            val vx = e2.body.x - e.body.x; val vy = e2.body.y - e.body.y; val vl = max(1e-3f, length(vx, vy))
            val d = (ux * vx + uy * vy) / (ul * vl)
            minDot = min(minDot, d)
            if (d <= 0f) exposed = false
        }
        if (e === nearest) nearestMinDot = minDot
        if (exposed) {
            val diff = abs(shortestRotation(angleOf(e.body.x - cx, e.body.y - cy), angleOf(a.body.x - e.body.x, a.body.y - e.body.y)))
            if (diff < bestDiff) { bestDiff = diff; facing = e }
        }
    }
    var tgt = facing ?: nearest
    var bad = nearestMinDot < 0.5f
    if (facing != null && facing.index != a.target && nearest !== facing) { tgt = nearest; bad = true }
    if (a.reckless) bad = false
    return tgt.index to bad
}

/** The nearest-first fallbacks of pickManeuver (decisions.md §2.2). */
internal fun VanillaSim.fallbackTarget(a: Agent): Int {
    val big = a.ship.hullClass == HullClass.CRUISER || a.ship.hullClass == HullClass.CAPITAL
    var best = -1; var bestD = Float.MAX_VALUE
    if (big) for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        if (e.ship.hullClass != HullClass.CRUISER && e.ship.hullClass != HullClass.CAPITAL) continue
        val d = dist(a, e); if (d < bestD) { bestD = d; best = e.index }
    }
    if (best >= 0) return best
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        val d = dist(a, e); if (d < bestD) { bestD = d; best = e.index }
    }
    return best
}

/** decisions.md §2.2-3.5: the target, the range R, the strafe's range argument and its duration. */
internal fun VanillaSim.pickManeuver(a: Agent, time: Float) {
    // the first pick of the run takes the live target the snapshot captured (maneuverLeft is already below 0 by
    // then: the step decrements it first, so "== 0" never held and every vanilla ship ignored its live target,
    // n46 seed 6: an Eagle fighting a Hammerhead 900 away switched to a cruiser 2,900 away and vented)
    val first = a.target < 0 && !a.picked
    a.picked = true
    val live = if (first) a.ship.maneuverTargetId?.let { id -> agents.firstOrNull { it.id == id && it.owner != a.owner } } else null
    val pick = cluster(a)
    if (live != null) { a.target = live.index; a.badTarget = pick?.takeIf { it.first == live.index }?.second ?: false }
    else if (pick != null) { a.target = pick.first; a.badTarget = pick.second }
    else { a.target = fallbackTarget(a); a.badTarget = false }
    if (a.target < 0) return
    val t = agents[a.target]
    val r = a.ranges!!
    val d = dist(a, t)
    val radii = radii(a, t)
    val tThreat = t.threatRange()
    val selfDown = a.down()
    val selfHigh = a.flux() > 0.7f
    val fluxAdv = a.fluxAvailable() >= t.fluxAvailable()
    val tgtHigh = t.flux() > 0.8f
    val tgtDown = t.disabled(5f, 5f)
    val smaller = a.ord() < t.ord()
    // R (§3.4)
    var harass = (a.personality == "cautious" || a.personality == "timid") && !a.aggressive && a.ord() <= t.ord()
    val pressHard = a.aggressive
    if (pressHard || a.info?.automated == true) harass = false
    var range = r.base
    if (!selfDown && r.hasGuns && (tgtDown || (!selfHigh && (fluxAdv || tgtHigh)))) range = r.minWeapon
    range = min(range, tThreat + 200f)
    if (harass) range = tThreat + if (r.maxGun <= tThreat) 200f else (0.7f * (r.maxGun - tThreat)).coerceIn(50f, 200f)
    if (pressHard) range = max(100f, min(max(0.7f * r.shortestForward, r.shortestForward - 200f), range))
    if (!pressHard && !harass) range -= 100f
    // branches (§3.5); durations ±0.5 s by a stable per-ship roll
    val jitter = (hash(a.id + d.toInt() / 100) % 1000) / 1000f - 0.5f
    val enemyAhead = arcWeight(a, t, enemies = true, arc = 120f, within = d + 1000f)
    val friendAhead = arcWeight(a, t, enemies = false, arc = 150f, within = d + 1500f)
    val cautiousAdvance = !a.reckless && (
        (enemyAhead > friendAhead + max(5f, a.weight()) && d < max(tThreat, range) + radii + 750f) ||
            rearEnemy(a, d, 170f))
    val far = d > range + radii + min(range, 1000f)
    val (arg, dur) = when {
        selfDown -> max(range, d - 200f - radii) to 3f
        selfHigh && (!fluxAdv || smaller) && !tgtDown -> range to 3f
        tgtDown -> max(200f, 0.5f * range) to 2f
        cautiousAdvance -> max(range, d - 200f - radii) to 2f
        far -> max(range, min(tThreat + 500f, d - 300f - radii)) to 2f
        else -> range to 8f
    }
    a.range = arg
    a.maneuverLeft = max(0.5f, dur + jitter)
    val farBranch = far && !selfDown && !(selfHigh && (!fluxAdv || smaller) && !tgtDown) && !tgtDown && !cautiousAdvance
    // the far branch pursues (BasicShipAI.java:1321-1386, RC7) unless backing off: when behind the target (dot of
    // its facing and the line to us < -0.25), at a frigate on a coin flip, or when not a frigate and not under heavy
    // threat (the threat evaluator's gate, approximated: enemy weight in reach under half our own); 1.5 s (3 s vs a
    // frigate). Otherwise the strafe at range (the sim's only far-branch move before v3.5 4b)
    a.inPursuit = false
    if (farBranch && time >= a.backOffFlagUntil) {
        val tf = Math.toRadians(t.body.facing.toDouble())
        val behind = (cos(tf).toFloat() * (a.body.x - t.body.x) + sin(tf).toFloat() * (a.body.y - t.body.y)) / max(1f, d) < -0.25f
        val tFrigate = t.ship.hullClass == HullClass.FRIGATE
        val coin = (hash(a.id + "pursue" + (time * 2f).toInt()) % 1000) / 1000f > 0.5f
        var threat = 0f
        for (e in agents) if (e.owner != a.owner && e.owner in 0..1 && alive(e) &&
            dist(a, e) < e.threatRange() + e.ship.collisionRadius + a.ship.collisionRadius) threat += e.weight()
        val calm = threat <= 0.5f * a.weight()
        if (behind || (tFrigate && coin) || (calm && a.ship.hullClass != HullClass.FRIGATE)) {
            a.inPursuit = true
            a.maneuverLeft = max(0.5f, (if (tFrigate) 3f else 1.5f) + jitter)
        }
    }
    // vanilla's pursuit sets PURSUING every frame (0.5 s)
    a.pursuing = a.inPursuit
}

/**
 * Vanilla's pursuit maneuver (movement.md 6.1; maneuvers/_c71.java, RC7), each step: face the lead point and thrust
 * toward it while beyond the hold distance (hold0 = 0.75 x the attack range + 0.75 x both radii; hold = between
 * 0.75 x the gun range + 0.75 radii and 1000 + 0.75 radii, at least hold0): forward while farther than 1.5 x hold0
 * (unless the target is two or more sizes bigger), or farther than both the gun range + 0.75 radii and hold0; no thrust
 * inside the hold; backwards when overloaded or venting. Not ported: the side bias toward allies, matching the
 * target's lateral drift, the retreat flag.
 */
internal fun VanillaSim.pursue(a: Agent, time: Float) {
    val t = agents[a.target]
    val dt = DT * a.tm()
    val r = a.ranges!!
    val d = dist(a, t)
    val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
    val hold0 = 0.75f * r.base + rr
    val heading = leadBearing(a, t)
    a.backingOff = false
    mobility(a, time, d > hold0 + 500f)
    val cmd = strafeCmd
    cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false
    if (a.down()) cmd.back = true
    else {
        val muchBigger = t.ord() - a.ord() >= 2
        if ((d > 1.5f * hold0 && !muchBigger) || (d > r.maxGun + rr && d > hold0)) {
            val hx = cos(Math.toRadians(heading.toDouble())).toFloat(); val hy = sin(Math.toRadians(heading.toDouble())).toFloat()
            if (hx * a.body.vx + hy * a.body.vy < 1.05f * a.lim.maxSpeed) cmd.fwd = true
        }
    }
    applyAndTurn(a, cmd, heading, dt, time)
}

/** Every 0.5-1 s: enemies behind, the enemy-centroid side, the orbit side (movement.md §4.2). */
internal fun VanillaSim.slowGeometry(a: Agent, time: Float) {
    val t = agents[a.target]
    val d = dist(a, t)
    a.enemiesBehind = rearEnemy(a, d, 150f)
    // the enemy centroid (size >= own - 2) within 2200: which side of the bearing it lies
    var sx = 0f; var sy = 0f; var n = 0
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ord() < a.ord() - 2 || dist(a, e) > 2200f) continue
        sx += e.body.x; sy += e.body.y; n++
    }
    a.sideCentroid = if (n < 2) 0 else {
        val turn = shortestRotation(angleOf(t.body.x - a.body.x, t.body.y - a.body.y), angleOf(sx / n - a.body.x, sy / n - a.body.y))
        if (turn > 1f) 1 else if (turn < -1f) -1 else 0
    }
    a.covers = shieldCovers(a, t)
    a.inDanger = inDanger(a, time)
    if (aheadOfFriends(a, t)) a.backOffFlagUntil = max(a.backOffFlagUntil, time + 1f)
    val rvx = t.body.vx - a.body.vx; val rvy = t.body.vy - a.body.vy
    if (length(rvx, rvy) > 10f) {
        // +1 when the target drifts to our right
        val rightX = cos(Math.toRadians((a.body.facing - 90f).toDouble())).toFloat()
        val rightY = sin(Math.toRadians((a.body.facing - 90f).toDouble())).toFloat()
        a.orbitSide = if (rvx * rightX + rvy * rightY >= 0f) 1 else -1
    }
}

/**
 * The strafe's in-danger flag (StrafeTargetManeuverV2.java:462-543, RC7), on the slow update: overloaded or venting for
 * over 2 s more; low hull (under 150 x size) with flux >= 0.8 or the shield down; a shield that is down (not in a safe
 * vent hold); or no shield at over 0.95 flux. Only in some enemy's reach (vanilla: the biggest threat's, with the
 * threat evaluator's incoming damage); a front shield needs armor over 50 x size, a phase ship flux >= 0.85, a ship with
 * neither shield nor cloak a 25 % roll. It blocks the close-in branch and backs the ship off.
 */
internal fun VanillaSim.inDanger(a: Agent, time: Float): Boolean {
    val st = a.stepper ?: return false
    val def = a.def ?: return false
    val shield = def.shield != ShieldKind.NONE
    val flux = a.flux()
    val lowHull = st.hull < 150f * a.ord()
    val over = a.overloadLeft() > 2f || (a.venting() && a.ventLeft() > 2f)
    var d = over || (lowHull && (flux >= 0.8f || !st.shieldUp)) ||
        (shield && !st.shieldUp && time >= a.safeVentUntil) || (!shield && flux > 0.95f)
    if (!d) return false
    if (def.shield == ShieldKind.FRONT && (def.armor?.rating ?: 0f) <= 50f * a.ord()) return false
    if (a.ship.isPhaseShip && flux < 0.85f) return false
    if (!shield && !a.ship.isPhaseShip) {
        val h = ((a.index * 92821) xor ((time * 4f).toInt() * 68917)) and 0xFFFF
        if (h / 65535f >= 0.25f) return false
    }
    return inEnemyReach(a)
}

/** The strafe maneuver each step: hold, press, back-off, then the movement branch (movement.md §4.3-4.6). */
internal fun VanillaSim.strafe(a: Agent, time: Float) {
    val t = agents[a.target]
    val dt = DT * a.tm()
    val d = dist(a, t)
    val radii = radii(a, t)
    val holdBase = a.range + radii
    val helplessT = t.disabled(3f, 4f)
    val cr = a.ship.backOff?.crOffset ?: 0f
    val (base, step, floor) = a.backOffTraits
    var thr = base
    val sizeDiff = t.ord() - a.ord()
    if (sizeDiff > 0) thr = max(floor, base - step * sizeDiff)
    if (a.ship.isPhaseShip) thr = min(thr + 0.1f, 0.8f)
    thr += cr
    val corner = a.cornerTarget != null && t.id == a.cornerTarget
    var backOff = time < a.backOffFlagUntil || corner
    if ((a.flux() > 0.9f + 0.2f * cr || a.hard() > thr) && !helplessT) backOff = true
    if (a.badTarget) backOff = true
    var fluxDisadv = false
    if (!helplessT) {
        if (a.flux() > t.flux() + 0.1f + cr && a.flux() > 0.5f + cr) fluxDisadv = true
        val tSmaller = t.ord() < a.ord()
        if (a.hard() > t.hard() + 0.25f + cr && !tSmaller && a.flux() > t.flux() + 0.1f) fluxDisadv = true
        // (c) the sticky retreat (StrafeTargetManeuverV2:931-940): backing off over half of the last 5 s and the
        // nearest enemy's distance opening over 10 s or 2 s
        if (a.backingHist.mean(5f) > 0.5f &&
            (a.nearestHist.slope(10f) > 0f || a.nearestHist.slope(2f) > 0f) && !tSmaller && a.flux() > 0.015f &&
            (a.hard() > t.hard() || a.hard() < 0.2f)) fluxDisadv = true
    }
    val covers = a.covers || a.reckless
    if (a.enemiesBehind && !a.reckless && (fluxDisadv || !covers)) backOff = true
    if (a.info?.automated == true && !a.down()) backOff = false
    if (a.down() && !a.doNotBackOff(time)) backOff = true
    if (a.doNotBackOff(time)) { backOff = false; fluxDisadv = false }
    // the safe-vent hold: steady and bolder ships about to vent park just outside the target's reach (§4.5)
    var ventHold = false
    if ((a.aggressive || a.personality == "steady") && time < a.safeVentUntil && a.flux() > 0.1f &&
        !a.badTarget && covers) {
        ventHold = true
        backOff = false; fluxDisadv = false
    }
    // the hold distance, pressing in when the target's flux is above ours (×0.25 for defensive personalities)
    var hold = holdBase
    if (ventHold) hold = max(t.threatRange() + radii, holdBase.coerceAtMost(t.threatRange() + radii))
    else if (!backOff) {
        val k = when { sizeDiff <= 0 -> 4f; sizeDiff == 1 -> 2f; else -> 1f }
        var press = 200f * min(1f, max(0f, t.flux() - a.flux()) * k)
        if (a.defensive) press *= 0.25f
        hold = max(200f + radii, holdBase - press)
    }
    // BACK_OFF_MIN_RANGE clamps the hold (movement.md:265)
    if (corner) hold = max(hold, CORNER_STANDOFF + max(0f, a.ship.wingRange - 1500f))
    // facing: the lead point, offset toward the broadside, capped (§4.8)
    val lead = leadBearing(a, t)
    val cap = if (d > holdBase) max(30f, 80f - 30f * (d - holdBase) / max(1f, a.ship.collisionRadius)) else 80f
    val desiredFacing = lead + a.ship.bestFacingOffset.coerceIn(-cap, cap)
    val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    val big = a.ship.hullClass == HullClass.CRUISER || a.ship.hullClass == HullClass.CAPITAL
    val engage = ventHold || (!backOff && !a.down()) || (d >= hold && big)
    a.backingOff = !engage || backOff
    SimDebug.ship?.let { pre -> if (a.id.startsWith(pre) && ((time / DT).toInt() % 10 == 0)) SimDebug.out(
        "  strafe t+%.1f %s -> %s d %.0f hold %.0f backOff %s (flag %s, flux %.2f hard %.2f thr %.2f, badTarget %s, enemiesBehind %s covers %s fluxDisadv %s) engage %s ventHold %s".format(
        time, a.id.take(8), t.id.take(8), d, hold, backOff, time < a.backOffFlagUntil, a.flux(), a.hard(), thr, a.badTarget,
        a.enemiesBehind, covers, fluxDisadv, engage, ventHold)) }
    mobility(a, time, if (engage) d > hold + 500f else inEnemyReach(a))
    // one command per sim, cleared each use (nothing keeps it past applyAndTurn; perf: one allocation per strafe step)
    val cmd = strafeCmd
    cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false
    if (engage) {
        var strafedToTurn = false
        val off = abs(shortestRotation(a.body.facing, bearing))
        val toBearingLeft = shortestRotation(a.body.facing, bearing) > 0f
        if (helplessT && d > 200f + radii && !a.badTarget && covers && !fluxDisadv) {
            cmd.fwd = true
            if (off > 60f) { if (toBearingLeft) cmd.left = true else cmd.right = true; strafedToTurn = true }
        } else if (d >= hold - 100f && !a.badTarget && covers && !fluxDisadv && !a.inDanger) {
            if (d > hold + 20f) {
                if (off > 60f) { if (toBearingLeft) cmd.left = true else cmd.right = true; strafedToTurn = true }
                if (off < 85f) cmd.fwd = true
            }
        } else if (!a.doNotBackOff(time) && (d < hold - 100f || a.badTarget || !covers || fluxDisadv || a.inDanger)) {
            if (abs(shortestRotation(bearing, a.body.facing)) >= 30f || a.enemiesBehind) {
                moveInDirection(a, bearing + 180f, cmd)
                applyAndTurn(a, cmd, desiredFacing, dt, time)
                return
            }
            cmd.back = true
        }
        if (abs(shortestRotation(desiredFacing, a.body.facing)) <= 45f && !strafedToTurn) {
            val side = strafeSide(a, t, helplessT)
            if (side >= 0) cmd.right = true else cmd.left = true
        }
    } else if (a.enemiesBehind || a.badTarget || !covers) {
        // the escape heading (§4.7, without the gap search): sideways-away, 110° off the target (150° while down)
        var side = a.sideCentroid
        if (side == 0) side = if (shortestRotation(lead, angleOf(a.body.vx - t.body.vx, a.body.vy - t.body.vy)) >= 0f) -1 else 1
        val off = if (a.down()) 60f else if (a.sideCentroid == 0) 45f else 20f
        val want = lead - side * (90f + off)
        moveInDirection(a, escapeHeading(a, t, want, backOff, time), cmd)
    } else {
        val skew = 15f
        val side = if (a.sideCentroid != 0) -a.sideCentroid else a.orbitSide
        moveInDirection(a, lead + 180f + side * skew, cmd)
    }
    applyAndTurn(a, cmd, desiredFacing, dt, time)
}

/**
 * The escape heading's gap search (movement.md §4.7), every 0.5-1 s or when the back-off changes: arcs blocked by
 * allies within 300 + radii (their angular size) and by enemies within 1800 + radii (radius + 200 + min(1000, threat
 * range + distance), no pad within radii + 100, capped at 210 deg), for ships at most two sizes smaller; [want] is
 * clamped into the widest free gap's centre +- a quarter of its width (half for a frigate target). No gap: retried
 * without the padding; still none: [want].
 */
internal fun VanillaSim.escapeHeading(a: Agent, t: Agent, want: Float, backOff: Boolean, time: Float): Float {
    if (time >= a.escapeNext || backOff != a.escapeFor) {
        a.escapeNext = time + 0.5f + 0.5f * a.phase
        a.escapeFor = backOff
        val g = widestGap(a, true) ?: widestGap(a, false)
        a.escapeCentre = g?.first ?: Float.NaN
        a.escapeWidth = g?.second ?: 0f
    }
    val centre = a.escapeCentre
    if (centre.isNaN()) return want
    val width = a.escapeWidth
    val k = if (t.ship.hullClass == HullClass.FRIGATE) 0.5f else 0.25f
    val lim = k * width / 2f
    val diff = shortestRotation(centre, want)
    return centre + diff.coerceIn(-lim, lim)
}

/** The widest free gap around [a] (1-degree bins): its centre and width in degrees, or null when none. */
internal fun VanillaSim.widestGap(a: Agent, padded: Boolean): Pair<Float, Float>? {
    val blocked = BooleanArray(360)
    val rs = a.ship.collisionRadius
    for (e in agents) {
        if (e === a || !alive(e) || e.ord() < a.ord() - 2) continue
        val r = e.ship.collisionRadius
        val d = dist(a, e)
        val ally = e.owner == a.owner
        if (ally && d > 300f + rs + r) continue
        if (!ally && (e.owner !in 0..1 || d > 1800f + rs + r)) continue
        val pad = if (ally || !padded || d < rs + r + 100f) 0f else 200f + min(1000f, e.threatRange() + d)
        val width = min(210f, 2f * (r + pad) / (2f * Math.PI.toFloat() * max(1f, d)) * 360f)
        val c = angleOf(e.body.x - a.body.x, e.body.y - a.body.y)
        val from = Math.floorMod((c - width / 2f).toInt(), 360)
        val n = ceil(width).toInt().coerceAtLeast(1)
        for (j in 0 until n) blocked[(from + j) % 360] = true
    }
    if (blocked.all { it }) return null
    if (blocked.none { it }) return null
    // the longest circular run of free bins
    val start = blocked.indexOfFirst { it }
    var best = 0; var bestFrom = 0; var run = 0; var runFrom = 0
    for (j in 1..360) {
        val b = (start + j) % 360
        if (!blocked[b]) { if (run == 0) runFrom = b; run++; if (run > best) { best = run; bestFrom = runFrom } } else run = 0
    }
    return normalizeAngle(bestFrom + best / 2f) to best.toFloat()
}

/** movement.md §4.3 shieldCovers: the biggest other threat lies within the shield's cover arc of the target. */
internal fun VanillaSim.shieldCovers(a: Agent, t: Agent): Boolean {
    val def = a.def ?: return true
    if (def.shield == ShieldKind.NONE || def.shieldArc >= 359f) return true
    val lead = leadBearing(a, t)
    val cover = 0.6f * (def.shieldArc - 20f)
    var best: Agent? = null; var bestD = Float.MAX_VALUE
    for (e in agents) {
        if (e === t || e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.down()) continue
        val d = dist(a, e)
        if (d > e.threatRange() + e.ship.collisionRadius + a.ship.collisionRadius) continue
        if (d < bestD) { bestD = d; best = e }
    }
    val b = best ?: return true
    return abs(shortestRotation(lead, angleOf(b.body.x - a.body.x, b.body.y - a.body.y))) <= cover
}

/** decisions.md §4.2: too far ahead of friends fighting the same target (steady, cautious, timid vs bigger ships). */
internal fun VanillaSim.aheadOfFriends(a: Agent, t: Agent): Boolean {
    val lowHull = (a.stepper?.hull ?: Float.MAX_VALUE) < 150f * a.ord()
    if (a.aggressive && !lowHull) return false
    if (a.ship.isPhaseShip || t.ord() <= a.ord() || t.disabled(3f, 4f)) return false
    val behindT = run {
        val dx = a.body.x - t.body.x; val dy = a.body.y - t.body.y; val d = max(1e-3f, length(dx, dy))
        val fx = cos(Math.toRadians(t.body.facing.toDouble())).toFloat(); val fy = sin(Math.toRadians(t.body.facing.toDouble())).toFloat()
        (dx * fx + dy * fy) / d < -0.67f
    }
    if (behindT) return false
    var sw = 0f; var sd = 0f
    for (f in agents) {
        if (f === a || f.owner != a.owner || !alive(f)) continue
        if (f.target >= 0 && f.target != t.index) continue
        val df = dist(f, t)
        if (df > 4000f) continue
        val w = f.weight()
        sw += w; sd += w * (df - (f.ranges?.maxGun ?: f.ship.weaponReach))
    }
    if (sw <= 0f) return false
    val avg = sd / sw
    val mine = dist(a, t) - (a.ranges?.maxGun ?: a.ship.weaponReach)
    var thr = when (a.personality) { "cautious" -> 100f; "timid" -> 10f; else -> 300f }
    if (a.def?.shield == ShieldKind.NONE && !a.ship.isPhaseShip) thr *= 0.5f
    return avg - mine > thr && avg > thr
}

/** movement.md §4.6: which way to strafe (+1 right). */
internal fun VanillaSim.strafeSide(a: Agent, t: Agent, helplessT: Boolean): Int {
    if (a.sideCentroid != 0) return a.sideCentroid
    val fromNose = abs(shortestRotation(angleOf(a.body.x - t.body.x, a.body.y - t.body.y), t.body.facing))
    val muchBigger = t.ord() - a.ord() >= 2
    if (fromNose <= 120f && !muchBigger) {
        val tSmaller = t.ord() < a.ord()
        val sameSize = t.ord() == a.ord()
        val shielded = a.def?.shield != ShieldKind.NONE || a.ship.isPhaseShip
        var offensive = tSmaller || (sameSize && a.flux() <= 0.65f && shielded) ||
            (t.ord() > a.ord() && a.flux() <= 0.35f && t.flux() >= 0.75f && shielded) ||
            (a.fluxAvailable() > t.fluxAvailable() && shielded)
        if (a.aggressive && (!(t.ord() > a.ord()) || helplessT)) offensive = true
        return if (offensive) a.orbitSide else -a.orbitSide
    }
    // behind it, or it is much bigger: strafe toward its rear
    val rel = shortestRotation(t.body.facing, angleOf(a.body.x - t.body.x, a.body.y - t.body.y))
    return if (rel > 0f) 1 else -1
}

/** movement.md §3.1: greedy thruster choice toward [heading] at full speed. */
internal fun VanillaSim.moveInDirection(a: Agent, heading: Float, cmd: Cmd) {
    val b = a.body; val l = a.lim
    val hx = cos(Math.toRadians(heading.toDouble())).toFloat(); val hy = sin(Math.toRadians(heading.toDouble())).toFloat()
    val cur = b.vx * hx + b.vy * hy
    fun gain(dirDeg: Float, acc: Float): Float {
        var vx = b.vx + cos(Math.toRadians(dirDeg.toDouble())).toFloat() * acc / 60f
        var vy = b.vy + sin(Math.toRadians(dirDeg.toDouble())).toFloat() * acc / 60f
        val s = length(vx, vy)
        if (s >= l.maxSpeed && s > 0f) { vx *= l.maxSpeed / s; vy *= l.maxSpeed / s }
        return vx * hx + vy * hy - cur
    }
    val f = b.facing
    val gF = gain(f, l.acceleration); val gB = gain(f + 180f, l.deceleration)
    val gL = gain(f + 90f, l.acceleration * l.strafeFactor); val gR = gain(f - 90f, l.acceleration * l.strafeFactor)
    val best = max(0f, max(max(gF, gB), max(gL, gR)))
    val sum = max(0f, gF) + max(0f, gB) + max(0f, gL) + max(0f, gR)
    fun ok(g: Float) = g > 0f && (g > 0.75f * best || g > 0.33f * sum)
    var n = 0
    if (ok(gF) && gF > gB) { cmd.fwd = true; n++ }
    if (ok(gB) && gB > gF) { cmd.back = true; n++ }
    if (ok(gL) && gL > gR) { cmd.left = true; n++ }
    if (ok(gR) && gR > gL) { cmd.right = true; n++ }
    val speed = b.speed
    if (n < 2 && speed > 1f && (b.vx * hx + b.vy * hy) / speed < 0f) cmd.decel = true
}

/** movement.md §2 (engine physics) and §3.2 (turning to a facing). */
internal fun VanillaSim.applyAndTurn(a: Agent, cmd: Cmd, wantFacing: Float, dt: Float, time: Float) {
    val b = a.body
    var desiredFacing = wantFacing
    a.disp?.let { ds ->
        var fx = 0f; var sx = 0f
        if (cmd.fwd) fx += 1f; if (cmd.back) fx -= 1f; if (cmd.left) sx += 1f; if (cmd.right) sx -= 1f
        displacerAI(a, ds, time, if (fx != 0f || sx != 0f) b.facing + angleOf(fx, sx) else Float.NaN, false, a.target)
    }
    a.mob?.let { run ->
        // the maneuver's wished velocity, from its thrust commands, for the jets AI
        var fx = 0f; var sx = 0f
        if (cmd.fwd) fx += 1f; if (cmd.back) fx -= 1f; if (cmd.left) sx += 1f; if (cmd.right) sx -= 1f
        var dvx = Float.NaN; var dvy = Float.NaN
        if (fx != 0f || sx != 0f) {
            val f = Math.toRadians(b.facing.toDouble()); val sd = Math.toRadians(b.facing + 90.0)
            val x = (fx * cos(f) + sx * cos(sd)).toFloat(); val y = (fx * sin(f) + sx * sin(sd)).toFloat()
            val n = sqrt(x * x + y * y)
            dvx = x / n * a.baseLim.maxSpeed; dvy = y / n * a.baseLim.maxSpeed
        }
        val backOff = a.backingOff || time < a.backOffFlagUntil
        mobilityAI(a, time, a.target, wantFacing, dvx, dvy, !a.backingOff, backOff)
        // burn drive / microburn: forced forward, no strafing; burn drive: no turning
        if (run.forward) { cmd.fwd = true; cmd.back = false; cmd.decel = false }
        if (run.noStrafe) { cmd.left = false; cmd.right = false }
        if (run.noTurn) desiredFacing = b.facing
    }
    val sys = a.ship.system
    val active = a.mob == null && sys != null && time < a.sysActiveUntil
    val base = if (active && sys!!.activeSpeedIncrease > 0f) EngineLimits(a.lim.maxSpeed + sys.activeSpeedIncrease,
        a.lim.acceleration * 2f, a.lim.deceleration * 2f, a.lim.strafeFactor, a.lim.turnAcceleration, a.lim.maxTurnRate)
        else a.lim
    // phased: the ship's own clock runs at x3 (dt above), and PhaseCloakStats cuts its top speed with hard flux
    // (x 0.33 + 0.67 (1 - min(1, hard / 0.5))); a snapshot taken phased has that cut in its captured top speed.
    val l = if (!a.phased || a.info?.phase == null) base
        else EngineLimits(base.maxSpeed * phaseSpeedMult(a.hard()) / a.capturedPhaseSpeedMult, base.acceleration,
            base.deceleration, base.strafeFactor, base.turnAcceleration, base.maxTurnRate)
    fun push(dirDeg: Float, acc: Float, bleed: Float) {
        b.vx += cos(Math.toRadians(dirDeg.toDouble())).toFloat() * acc * dt
        b.vy += sin(Math.toRadians(dirDeg.toDouble())).toFloat() * acc * dt
        val s = b.speed
        if (s > l.maxSpeed) { val ns = max(l.maxSpeed, s - bleed * dt); b.vx *= ns / s; b.vy *= ns / s }
    }
    val bleedFB = 2f * max(l.acceleration, l.deceleration)
    if (cmd.fwd) push(b.facing, l.acceleration, bleedFB)
    if (cmd.back) push(b.facing + 180f, l.deceleration, bleedFB)
    if (cmd.left) push(b.facing + 90f, l.acceleration * l.strafeFactor, 2f * l.acceleration)
    if (cmd.right) push(b.facing - 90f, l.acceleration * l.strafeFactor, 2f * l.acceleration)
    if (cmd.decel) {
        val s = b.speed
        if (s <= 1f || s <= l.deceleration * dt) { b.vx = 0f; b.vy = 0f } else { val ns = s - l.deceleration * dt; b.vx *= ns / s; b.vy *= ns / s }
    }
    if (!cmd.fwd && !cmd.back && !cmd.left && !cmd.right && !cmd.decel) {
        val s = b.speed
        if (s > l.maxSpeed) { val ns = max(l.maxSpeed, s - 2f * l.acceleration * dt); b.vx *= ns / s; b.vy *= ns / s }
    }
    // turning: thrust toward the desired facing unless coasting lands within 1°, brake when it would overshoot
    val turnDecel = 0.5f * l.turnAcceleration
    val w = b.angularVelocity
    val stop = w * w / (2f * turnDecel)
    val predicted = b.facing + Math.signum(w) * stop
    if (abs(shortestRotation(predicted, desiredFacing)) > 1f) {
        var dir = Math.signum(shortestRotation(b.facing, desiredFacing))
        if (Math.signum(w) == dir && stop > abs(shortestRotation(b.facing, desiredFacing))) dir = -dir
        var nw = w + dir * l.turnAcceleration * dt
        if (abs(nw) > l.maxTurnRate) nw = Math.signum(nw) * max(l.maxTurnRate, abs(w) - 2f * l.turnAcceleration * dt)
        b.angularVelocity = nw
    } else {
        val dec = turnDecel * dt
        b.angularVelocity = if (abs(w) <= dec) 0f else w - Math.signum(w) * dec
    }
    b.facing = normalizeAngle(b.facing + b.angularVelocity * dt)
    b.x += b.vx * dt; b.y += b.vy * dt
    // a burst system (burn drive and the like) jumps along the way it is going, spread over its active time
    if (active && sys!!.burstPotential > 0f) {
        val s = b.speed
        if (s > 1f) { val jump = sys.burstPotential / max(sys.activeTime, DT) * dt; b.x += b.vx / s * jump; b.y += b.vy / s * jump }
    }
}

/**
 * The agent [e] is fighting: its own target, or a CAT ship's steering target (its agent index directly: this used
 * to go index -> id -> indexOfFirst, a string scan per call, and omniAim calls it per shield x enemy x step).
 */
internal fun VanillaSim.targetOf(e: Agent): Int = if (!e.cat) e.target
    else steering?.takeIf { it.steers(e) }?.targetIndex(e) ?: -1

/**
 * What vanilla's strafe would wish for a CAT ship (its shadow BasicShipAI, under CAT's engines): the core move rule
 * on vanilla's own hold range (the base engagement range + radii): close beyond hold + 20, open inside hold - 100,
 * else orbit, at full speed, facing the target. [vx, vy, facing] or null (no target).
 */
internal fun VanillaSim.shadowStrafe(a: Agent, target: Int): FloatArray? {
    if (target < 0) return null
    val t = agents[target]
    if (!alive(t)) return null
    val d = dist(a, t)
    val hold = (a.ranges?.base ?: a.ship.weaponReach) + radii(a, t)
    val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    val dir = when {
        d > hold + 20f -> bearing
        d < hold - 100f -> bearing + 180f
        else -> bearing + 90f * a.orbitSide
    }
    val r = Math.toRadians(dir.toDouble())
    shadowOut[0] = cos(r).toFloat() * a.baseLim.maxSpeed
    shadowOut[1] = sin(r).toFloat() * a.baseLim.maxSpeed
    shadowOut[2] = bearing + a.ship.bestFacingOffset.coerceIn(-80f, 80f)
    return shadowOut
}

/** The target's STRIKE weapons with ammo, weighted S1 M3 L7 (N.oO0000; DANGEROUS hints are not captured). */
internal fun VanillaSim.strikeWeight(t: Agent): Float {
    val w = inputs.shooterById[t.id]?.weapons ?: return 0f
    var sum = 0f
    for (x in w) if (x.strike && x.ammo != 0) sum += when (x.size) { 3 -> 7f; 2 -> 3f; else -> 1f }
    return sum
}

/** The end point 3 x the burning speed ahead is farther from the enemy centroid than the ship by 0.6 x that (A.java var41). */
internal fun VanillaSim.movingAwayFromEnemies(a: Agent, look: Float): Boolean {
    val b = a.body
    val f = Math.toRadians(b.facing.toDouble())
    val ex = b.x + cos(f).toFloat() * look; val ey = b.y + sin(f).toFloat() * look
    var cx = 0f; var cy = 0f; var w = 0f
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
        if (e.ord() < a.ord() - 2 && e.ship.hullClass != HullClass.DESTROYER) continue
        if (length(e.body.x - ex, e.body.y - ey) > 2200f) continue
        val s = sizeNum(e); cx += e.body.x * s; cy += e.body.y * s; w += s
    }
    if (w <= 0f) return false
    cx /= w; cy /= w
    return length(b.x - cx, b.y - cy) < length(ex - cx, ey - cy) - 0.6f * look
}

/**
 * Vanilla's friendly-fire danger of a dash (N.java:404-506): the worst 1 - d / R over allies (not fighters, not the
 * target) within the look-ahead + their radius + their speed x var10 of the ship and within 100 deg of the dash
 * (not beyond the target within 20 deg), d their distance to the dash segment, R = 1.1 r (x0.8 with their shield
 * off) + var10 x 0.75 v + dur x v, v = max(max speed, |vel| + 20), var10 = min(3, dash length / (closing on the
 * target + speed)). The sim's ally test was a 150 su corridor: n49 seed 1, CAT burns 0.30 vs 0.04 real per 10 s.
 */
internal fun VanillaSim.ffDanger(a: Agent, target: Int, ex: Float, ey: Float, speed: Float, dur: Float, look: Float): Float {
    val b = a.body
    val t = if (target >= 0) agents[target] else null
    val len = length(ex - b.x, ey - b.y)
    var v7 = speed; var beyond = len
    if (t != null) { v7 = closing(a, t) + speed; beyond = dist(a, t) + t.ship.collisionRadius }
    val v10 = if (v7 > 0f) min(3f, len / v7) else 3f
    val dir = angleOf(ex - b.x, ey - b.y)
    val l2 = (ex - b.x) * (ex - b.x) + (ey - b.y) * (ey - b.y)
    var best = 0f
    for (e in agents) {
        if (e === a || e.owner != a.owner || !alive(e) || e.ship.hullClass == HullClass.FIGHTER || (t != null && e === t)) continue
        val d = dist(a, e)
        val v = max(e.baseLim.maxSpeed, e.body.speed + 20f)
        if (d > look + e.ship.collisionRadius + v * v10) continue
        val ang = abs(shortestRotation(dir, angleOf(e.body.x - b.x, e.body.y - b.y)))
        if (ang > 100f) continue
        if (d > beyond + e.ship.collisionRadius && ang < 20f) continue
        var r = e.ship.collisionRadius * 1.1f
        if (e.stepper?.shieldUp != true) r *= 0.8f
        r += v10 * v * 0.75f + dur * v
        val u = if (l2 > 0f) (((e.body.x - b.x) * (ex - b.x) + (e.body.y - b.y) * (ey - b.y)) / l2).coerceIn(0f, 1f) else 0f
        val sd = length(e.body.x - (b.x + u * (ex - b.x)), e.body.y - (b.y + u * (ey - b.y)))
        if (sd < r) best = max(best, 1f - sd / r)
    }
    return best
}

/**
 * The ship statistics vanilla's strafe and behaviour module read (oooO.java; entities/I.java, RC7): sampled every ~1 s;
 * the first call prefills them.
 */
internal fun VanillaSim.sampleStats(a: Agent, time: Float) {
    if (time < a.nextStat) return
    val first = a.nextStat == 0f && a.backingHist.size == 0
    a.nextStat = time + 1f
    var near: Agent? = null; var nd = Float.MAX_VALUE
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
        val d = dist(a, e)
        if (d < nd && d <= 3000f) { nd = d; near = e }
    }
    val edge = near?.let { max(0f, nd - 0.75f * (a.ship.collisionRadius + it.ship.collisionRadius)) } ?: 3000f
    val bo = if (a.backingOff) 1f else 0f
    if (first) {
        // unknown history: the captured state held for the last 10 s, the distance on its current trend
        val rate = near?.let { e -> ((a.body.x - e.body.x) * (a.body.vx - e.body.vx) + (a.body.y - e.body.y) * (a.body.vy - e.body.vy)) / max(1f, nd) } ?: 0f
        for (k in 10 downTo 1) { a.backingHist.add(bo, 1f); a.nearestHist.add(max(0f, edge - rate * k), 1f) }
        // hard flux held flat, no damage taken (both unknown before the snapshot)
        for (k in 10 downTo 1) { a.hardHist.add(a.hard(), 1f); a.takenHist.add(0f, 1f) }
        a.takenAtSample = a.rawAllSum
    }
    a.backingHist.add(bo, 1f)
    a.nearestHist.add(edge, 1f)
    a.hardHist.add(a.hard(), 1f)
    a.takenHist.add(a.rawAllSum - a.takenAtSample, 1f)
    a.takenAtSample = a.rawAllSum
}

/**
 * Vanilla's behaviour module, stalled outside range (N.java:227-235, RC7; every 0.25-0.75 s): a ship that hasn't backed
 * off for 5 s (BACKING_OFF mean < 0.01) with its nearest enemy's range neither closing nor opening (slope in (-2, 5) per
 * s), and its target beyond its guns (max gun range + the target's radius + 0.75 x its own + 100)
 * but within 3000, backs off for 1-6 s (BACK_OFF).
 */
internal fun VanillaSim.stalledBackOff(a: Agent, time: Float) {
    if (time < a.nextStall) return
    val h = ((a.index * 40503) xor ((time * 1000f).toInt() * 2654435)) and 0xFFFF
    a.nextStall = time + 0.25f + 0.5f * h / 65535f
    // (vanilla also wants the history full, ~20 s; the sim's prefill stands for the battle before the snapshot)
    if (a.target < 0) return
    if (a.backingHist.mean(5f) >= 0.01f) return
    val slope = a.nearestHist.slope(5f)
    if (slope <= -2f || slope >= 5f) return
    val t = agents[a.target]
    val range = (a.ranges?.maxGun ?: 0f) + t.ship.collisionRadius + 0.75f * a.ship.collisionRadius + 100f
    val d = dist(a, t)
    if (d > range && d < 3000f) a.backOffFlagUntil = max(a.backOffFlagUntil, time + 1f + 5f * (h * 7919 and 0xFFFF) / 65535f)
}

internal fun VanillaSim.sizeNum(e: Agent) = when (e.ship.hullClass) {
    HullClass.CAPITAL -> 4f; HullClass.CRUISER -> 3f; HullClass.DESTROYER -> 2f; else -> 1f
}

/** Closing speed of [e] on [a] (positive: approaching). */
internal fun VanillaSim.closing(e: Agent, a: Agent): Float {
    val dx = a.body.x - e.body.x; val dy = a.body.y - e.body.y; val d = max(1e-3f, length(dx, dy))
    return ((e.body.vx - a.body.vx) * dx + (e.body.vy - a.body.vy) * dy) / d
}

/** Size weight of ships (no fighters) of one side within [arc]° toward [t] and [within] of [a]. */
internal fun VanillaSim.arcWeight(a: Agent, t: Agent, enemies: Boolean, arc: Float, within: Float): Float {
    val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    var w = 0f
    for (e in agents) {
        if (e === a || !alive(e) || e.owner !in 0..1) continue
        if (enemies == (e.owner == a.owner)) continue
        val d = dist(a, e)
        if (d > within) continue
        if (abs(shortestRotation(bearing, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= arc / 2f) w += e.weight()
    }
    return w
}

/** An enemy (size >= own - 2 or a destroyer) in the [arc]° arc behind [a] within max(1500, d + 500). */
internal fun VanillaSim.rearEnemy(a: Agent, d: Float, arc: Float): Boolean {
    val back = a.body.facing + 180f
    val within = max(1500f, d + 500f)
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        if (e.ord() < a.ord() - 2 && e.ship.hullClass != HullClass.DESTROYER) continue
        if (dist(a, e) > within) continue
        if (abs(shortestRotation(back, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= arc / 2f) return true
    }
    return false
}

/** Bearing to the weapon lead point (movement.md §3.4). */
internal fun VanillaSim.leadBearing(a: Agent, t: Agent): Float {
    val d = dist(a, t)
    val dp = max(0f, d - 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius))
    val rvx = t.body.vx - a.body.vx; val rvy = t.body.vy - a.body.vy
    val ux = (a.body.x - t.body.x) / max(1e-3f, d); val uy = (a.body.y - t.body.y) / max(1e-3f, d)
    val close = ux * rvx + uy * rvy
    var spd = close + (a.info?.projectileSpeed ?: 10000f)
    if (spd <= 10f) spd = 20f
    val lt = ((dp - close * (dp / spd)) / spd).coerceIn(0f, 10f)
    return angleOf(t.body.x + rvx * lt - a.body.x, t.body.y + rvy * lt - a.body.y)
}
