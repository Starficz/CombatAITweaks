package org.starficz.combataitweaks.replay

import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import org.starficz.combataitweaks.config.GoalTuning
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.GoalController
import org.starficz.combataitweaks.plan.SteerView
import org.starficz.combataitweaks.plan.TacticalGoal
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.SimShip
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.sim.motion.Pursuit
import org.starficz.combataitweaks.sim.shortestRotation

/**
 * REPLAY_MODELS=goal-check: the goal controller's offline check (docs/oracle-design.md §4.10, O1). Each sampled
 * snapshot of each trace folder is flown under each goal (every CAT ship the same goal; a vanilla-vs-vanilla capture's
 * player side taken as CAT; a flank goal names each ship's nearest CAT ally on the same nearest enemy, [flankAlly])
 * for the horizon, and each CAT ship's achieved range, lateral speed, flank angle, reach, facing and fire over the
 * window (REPLAY_GOALCHECK_FROM s to the end, default 5) are compared with what the goal commands. Switches:
 * - REPLAY_GOALS: goal codes ([TacticalGoal.code]), comma separated (default [DEFAULT_GOALS]);
 * - REPLAY_GOALCHECK_EVERY: every k-th snapshot (default 5); REPLAY_FROM: skip snapshots before (default 30 s, the fly-in);
 * - REPLAY_GOALCHECK_STEPS: the horizon (steps; default the snapshot's own);
 * - REPLAY_GOALCHECK_OUT: one JSON line per (snapshot, ship, goal) there (else stdout only); REPLAY_SALT; REPLAY_TUNE.
 * One "GOALCHECK" summary line per goal to stdout. Aggregate the lines across seeds with scratch goalagg.py.
 */
fun goalCheckMain(args: Array<String>) {
    org.starficz.combataitweaks.sim.SimDebug.diagnostics = true
    val goals = (System.getenv("REPLAY_GOALS")?.takeIf { it.isNotBlank() } ?: DEFAULT_GOALS).split(',')
        .mapNotNull { TacticalGoal.parse(it) ?: run { System.err.println("not a goal code: $it"); null } }
    val every = System.getenv("REPLAY_GOALCHECK_EVERY")?.toIntOrNull() ?: 5
    val from = System.getenv("REPLAY_FROM")?.toFloatOrNull() ?: 30f
    val window = System.getenv("REPLAY_GOALCHECK_FROM")?.toFloatOrNull() ?: 5f
    val salt = System.getenv("REPLAY_SALT")?.toIntOrNull() ?: 0
    val steps = System.getenv("REPLAY_GOALCHECK_STEPS")?.toIntOrNull() ?: 0
    val out = System.getenv("REPLAY_GOALCHECK_OUT")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true)) }
    val sums = LinkedHashMap<String, DoubleArray>()
    for (arg in args) {
        val folder = File(arg)
        val snaps = loadSnapshots(folder).filter { it.time >= from && it.vanilla.isNotEmpty() }
        for ((n, s0) in snaps.withIndex()) {
            if (n % every != 0) continue
            if (s0.settings.isNotEmpty()) Tuning.apply(s0.settings)
            // REPLAY_TUNE="key=value ...": overrides over the snapshot's own tuning (as the replay's)
            for (pr in (System.getenv("REPLAY_TUNE") ?: "").trim().split(Regex("\\s+"))) pr.substringAfter('=', "").toFloatOrNull()?.let { Tuning.set(pr.substringBefore('='), it) }
            val s = asCat(s0, steps)
            if (s.cat.isEmpty()) continue
            val allies = s.cat.associateWith { flankAlly(s, it) }
            val press = VanillaSim(s, VanillaSimParams(rollSalt = salt), catPolicy = CatPolicy()).run()
            for (g in goals) {
                val per = if (g.flanks) flankGoals(s, g, allies) else s.cat.associateWith { g }
                val r = VanillaSim(s, VanillaSimParams(rollSalt = salt), catPolicy = CatPolicy(controller = GoalController, goals = per)).run()
                for (id in s.cat) {
                    // a flank goal: only the flankers' rows (their allies, the anchors, press)
                    if (g.flanks && !per[id]!!.flanks) continue
                    val row = measure(s, id, per[id]!!, r, press, window) ?: continue
                    val acc = sums.getOrPut(g.code) { DoubleArray(ROW.size + 1) }
                    acc[0] += 1.0
                    for (k in row.indices) if (!row[k].isNaN()) acc[k + 1] += row[k]
                    out?.println("{\"f\":\"${folder.name}\",\"s\":${s.time},\"id\":\"$id\",\"g\":\"${g.code}\"," +
                        ROW.indices.joinToString(",") { "\"${ROW[it]}\":${if (row[it].isNaN()) "null" else "%.4f".format(row[it])}" } + "}")
                }
            }
            out?.flush()
        }
    }
    out?.close()
    for ((code, a) in sums) println("GOALCHECK $code n ${a[0].toInt()} " + ROW.indices.joinToString(" ") { "${ROW[it]} %.3f".format(a[it + 1] / a[0]) })
}

/** The default goals: the bands with CAT's strafe, none and both strafes, flanks, disengage, facing, fire, shield. */
const val DEFAULT_GOALS = "b0s0d0f-1w0p0,b1s0d0f-1w0p0,b2s0d0f-1w0p0,b0s1d0f-1w0p0,b0s2d0f-1w0p0,b0s3d0f-1w0p0," +
    "b2s2d0f-1w0p0,b2s3d0f-1w0p0,b0s4d0f-1w0p0,b0s5d0f-1w0p0,b2s4d0f-1w0p0,b3s0d1f-1w0p0,b3s0d0f-1w0p0,b3s2d1f-1w0p0," +
    "b2s0d0f0w0p0,b2s0d0f1w0p0,b2s0d0f2w0p0,b2s0d0f3w0p0,b0s0d0f-1w1p0,b0s0d0f-1w2p0,b0s0d0f-1w0p1,b0s0d0f-1w0p2"

/**
 * One row's fields:
 * - range: error (mean |d - R| / R over the window), bias ((d - R) / R), the commanded R, the start distance over R;
 * - out of the target's reach: share of the window, and at the end;
 * - lateral: tangential speed round the last target relative to it, mean over the run (su/s; signed in the strafe's
 *   direction for strafe and flank goals, left positive for a left flank; else its size), and mean speed;
 * - flank: mean |angle target-to-ship off the wanted 90 from target-to-ally| over the window (deg), the ally's own
 *   displacement over the run (su); NaN for other goals;
 * - the target's bearing off the nose (mean signed deg), and for broadsides the side-slot centre it should sit at;
 * - fire: fired (share of CAT's press on the same snapshot), own flux spent on fire, enemy shield flux its hits raised,
 *   raw damage it landed (all over the run);
 * - shield-up share; the share of the window on its last target.
 */
private val ROW = listOf("rangeErr", "rangeBias", "R", "d0", "outShare", "outEnd", "latV", "spd", "flankErr", "allyMove",
    "relBear", "broadSlot", "firedRatio", "fluxSpent", "shieldRaised", "dealt", "shieldUp", "sameTgt")

/** [s] with its CAT ships, or for a vanilla-vs-vanilla capture the player side's (owner 0) combat ships, as CAT. */
private fun asCat(s: Snapshot, steps: Int): Snapshot {
    if (s.cat.isNotEmpty() && steps <= 0) return s
    val cat = if (s.cat.isNotEmpty()) s.cat
        else s.ships.filter { it.owner == 0 && !it.isFighter && !it.isModule && abs(it.x) < 8500f }.map { it.id }.toSet()
    return Snapshot(s.time, s.ships, if (steps > 0) org.starficz.combataitweaks.sim.model.SimParams(steps) else s.params, s.targetingRadius,
        s.ownTargetRadius, s.inputs, cat, s.extraDefenses,
        s.extraPointDefense, s.settings, s.vanilla, s.mapHalfW, s.mapHalfH, s.obstacles, s.avoid0, s.avoid1, s.aitSettings,
        s.objectives)
}

/** [id]'s closest enemy (centre distance less its radius, the sim's default pick) in [s]; null: none. */
private fun nearestEnemy(s: Snapshot, me: SimShip): SimShip? =
    s.ships.filter { it.owner != me.owner && it.owner in 0..1 && !it.isFighter && !it.isModule }
        .minByOrNull { hypot(it.x - me.x, it.y - me.y) - it.collisionRadius }

/**
 * [id]'s flank ally at the snapshot: the nearest other CAT ship within [GoalTuning.goalAllyRange] whose closest enemy is
 * [id]'s (its cluster mate on the same target, §4.1); null: none.
 */
private fun flankAlly(s: Snapshot, id: String): String? {
    val me = s.ships.firstOrNull { it.id == id } ?: return null
    val t = nearestEnemy(s, me) ?: return null
    return s.ships.filter { it.id != id && it.id in s.cat && hypot(it.x - me.x, it.y - me.y) <= GoalTuning.goalAllyRange &&
        nearestEnemy(s, it)?.id == t.id }.minByOrNull { hypot(it.x - me.x, it.y - me.y) }?.id
}

/**
 * A flank goal per CAT ship: each ship with a flank ally that is neither flanking nor anchoring yet flanks with it, and
 * that ally (its anchor) presses at the same band with CAT's own strafe; the rest press too.
 */
private fun flankGoals(s: Snapshot, g: TacticalGoal, allies: Map<String, String?>): Map<String, TacticalGoal> {
    val out = HashMap<String, TacticalGoal>()
    for (id in s.cat.sorted()) {
        if (id in out) continue
        val a = allies[id]
        if (a != null && a !in out) {
            out[id] = TacticalGoal(g.band, g.side, g.disengage, g.face, g.fire, g.shield, a)
            out[a] = TacticalGoal(g.band, TacticalGoal.AUTO, g.disengage, g.face, g.fire, g.shield)
        }
    }
    for (id in s.cat) if (id !in out) out[id] = TacticalGoal(g.band, TacticalGoal.AUTO, g.disengage, g.face, g.fire, g.shield)
    return out
}

private fun deg(y: Float, x: Float) = Math.toDegrees(atan2(y.toDouble(), x.toDouble())).toFloat()

private fun measure(s: Snapshot, id: String, g: TacticalGoal, r: Map<String, VanillaSim.Result>, press: Map<String, VanillaSim.Result>,
                    window: Float): DoubleArray? {
    val me = s.ships.firstOrNull { it.id == id } ?: return null
    val res = r[id] ?: return null
    val tl = res.timeline
    val targets = res.targets ?: return null
    val o = res.outcome
    if (o != null && (res.defense?.hull ?: 1f) - o.hullLost[tl.steps - 1] <= 0f) return null
    val i0 = (window / DT).toInt().coerceAtMost(tl.steps - 1)
    val ke = tl.steps - 1
    val last = targets[ke]
    val tLast = last?.let { r[it] }
    val allyR = g.ally?.let { r[it] }
    val flankWant = when (g.side) { TacticalGoal.FLANK_L -> 90f; TacticalGoal.FLANK_R -> -90f; else -> Float.NaN }
    var n = 0; var rangeErr = 0.0; var rangeBias = 0.0; var outN = 0; var rel = 0.0; var rSum = 0.0; var same = 0
    var fl = 0.0; var flN = 0
    for (k in i0 until tl.steps) {
        val tid = targets[k] ?: continue
        val tr = r[tid] ?: continue
        val ts = s.ships.firstOrNull { it.id == tid } ?: continue
        val dx = tl.x[k] - tr.timeline.x[k]; val dy = tl.y[k] - tr.timeline.y[k]
        val d = hypot(dx, dy)
        val R = commanded(g, me, ts)
        rangeErr += abs(d - R) / R; rangeBias += (d - R) / R; rSum += R
        if (d > ts.gunReach + ts.collisionRadius + me.collisionRadius) outN++
        rel += shortestRotation(tl.facing[k], deg(-dy, -dx))
        if (tid == last) same++
        if (!flankWant.isNaN() && allyR != null) {
            val ab = deg(allyR.timeline.y[k] - tr.timeline.y[k], allyR.timeline.x[k] - tr.timeline.x[k])
            fl += abs(shortestRotation(deg(dy, dx), ab + flankWant)); flN++
        }
        n++
    }
    if (n == 0) return null
    val t0 = targets[0]?.let { r[it] }
    val d0 = if (t0 != null) hypot(tl.x[0] - t0.timeline.x[0], tl.y[0] - t0.timeline.y[0]).toDouble() / (rSum / n) else Double.NaN
    val outEnd = if (tLast == null) Double.NaN else {
        val ts = s.ships.firstOrNull { it.id == last } ?: return null
        if (hypot(tl.x[ke] - tLast.timeline.x[ke], tl.y[ke] - tLast.timeline.y[ke]) > ts.gunReach + ts.collisionRadius + me.collisionRadius) 1.0 else 0.0
    }
    // lateral: tangential speed round the last target, relative to it
    var vtS = 0.0; var spS = 0.0
    if (tLast != null) for (k in 1 until tl.steps) {
        val vx = (tl.x[k] - tl.x[k - 1]) / DT; val vy = (tl.y[k] - tl.y[k - 1]) / DT
        val rx = tl.x[k] - tLast.timeline.x[k]; val ry = tl.y[k] - tLast.timeline.y[k]
        val rr = kotlin.math.max(1f, hypot(rx, ry))
        val tvx = (tLast.timeline.x[k] - tLast.timeline.x[k - 1]) / DT; val tvy = (tLast.timeline.y[k] - tLast.timeline.y[k - 1]) / DT
        vtS += ((vx - tvx) * -ry + (vy - tvy) * rx) / rr; spS += hypot(vx, vy)
    }
    val sign = when (g.side) { TacticalGoal.STRAFE_L, TacticalGoal.FLANK_L -> 1.0; TacticalGoal.STRAFE_R, TacticalGoal.FLANK_R -> -1.0; else -> 0.0 }
    val latV = if (tLast == null) Double.NaN else (if (sign == 0.0) abs(vtS) else sign * vtS) / (tl.steps - 1)
    val allyMove = if (allyR == null) Double.NaN else hypot(allyR.timeline.x[ke] - allyR.timeline.x[0], allyR.timeline.y[ke] - allyR.timeline.y[0]).toDouble()
    val ws = s.inputs.shooterById[id]?.weapons ?: emptyList()
    val broad = if (g.face != TacticalGoal.BROAD_L && g.face != TacticalGoal.BROAD_R) Double.NaN else {
        val fs = org.starficz.combataitweaks.plan.FacingShip(ws.size, 1)
        for (w in ws) if (!w.pd && !w.noAim) fs.addWeapon(w.slotAngle, w.arc, w.sustainedDps, 0f, w.turnRate, w.range)
        val sg = if (g.face == TacticalGoal.BROAD_L) 1f else -1f
        if (!org.starficz.combataitweaks.plan.GoalFacing.hasBroadside(fs, sg)) Double.NaN else {
            var cx = 0.0; var cy = 0.0
            for (k in 0 until fs.n) {
                val a = shortestRotation(0f, fs.slot[k]) * sg
                if (a < GoalTuning.goalBroadMin || a > 180f - GoalTuning.goalBroadMin) continue
                val rad = Math.toRadians(fs.slot[k].toDouble()); cx += kotlin.math.cos(rad) * fs.dps[k]; cy += kotlin.math.sin(rad) * fs.dps[k]
            }
            Math.toDegrees(atan2(cy, cx))
        }
    }
    val fired = res.fired?.sum() ?: 0f
    val pf = press[id]?.fired?.sum() ?: 0f
    val spent = o?.fireFlux?.let { if (it.isEmpty()) Double.NaN else it[it.size - 1].toDouble() } ?: Double.NaN
    val dealt = res.dealtAll?.sum()?.toDouble() ?: 0.0
    val up = o?.shieldUp?.let { a -> if (a.isEmpty()) Double.NaN else a.count { it }.toDouble() / a.size } ?: Double.NaN
    return doubleArrayOf(rangeErr / n, rangeBias / n, rSum / n, d0, outN.toDouble() / n, outEnd, latV, spS / (tl.steps - 1),
        if (flN > 0) fl / flN else Double.NaN, allyMove, rel / n, broad, if (pf > 0f) (fired / pf).toDouble() else Double.NaN,
        spent, res.shieldFluxDealt.toDouble(), dealt, up, same.toDouble() / n)
}

/** The goal's commanded centre distance for [me] on [t] ([GoalController.bandRange] on a two-ship view as the sim fills it). */
private fun commanded(g: TacticalGoal, me: SimShip, t: SimShip): Float {
    val v = SteerView(2)
    v.add(0f, 0f, 0f, 0f, me.collisionRadius, 0); v.add(0f, 0f, 0f, 0f, t.collisionRadius, 1)
    v.field(0, me.gunReach + me.collisionRadius, 1f, 0f, true, 1f, 0f)
    v.field(1, t.gunReach + t.collisionRadius, 1f, 0f, true, 1f, 0f)
    val approach = Pursuit.approachDistance(me, t.collisionRadius)
    return GoalController.bandRange(if (g.band == TacticalGoal.NONE) TacticalGoal.APPROACH else g.band, v, 0, 1, approach)
}
