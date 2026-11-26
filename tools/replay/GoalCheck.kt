package org.starficz.combataitweaks.replay

import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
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
 * player side taken as CAT) for the snapshot's horizon, and each CAT ship's achieved range, bearing (in its target's
 * frame), reach and facing over the window (REPLAY_GOALCHECK_FROM s to the end, default 5) are compared with what
 * the goal commands. Switches:
 * - REPLAY_GOALS: goal codes ([TacticalGoal.code]), comma separated (default [DEFAULT_GOALS]);
 * - REPLAY_GOALCHECK_EVERY: every k-th snapshot (default 5); REPLAY_FROM: skip snapshots before (default 30 s, the fly-in);
 * - REPLAY_GOALCHECK_OUT: one JSON line per (snapshot, ship, goal) there (else stdout only); REPLAY_SALT.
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
    // REPLAY_GOALCHECK_STEPS: the horizon flown (steps of 0.05 s; default the snapshot's own)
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
            val press = VanillaSim(s, VanillaSimParams(rollSalt = salt), catPolicy = CatPolicy()).run()
            for (g in goals) {
                val r = VanillaSim(s, VanillaSimParams(rollSalt = salt),
                    catPolicy = CatPolicy(controller = GoalController, goals = s.cat.associateWith { g })).run()
                for (id in s.cat) {
                    val row = measure(s, id, g, r, press, window) ?: continue
                    val acc = sums.getOrPut(g.code) { DoubleArray(ROW.size + 1) }
                    acc[0] += 1.0
                    for (k in row.indices) if (!row[k].isNaN()) acc[k + 1] += row[k] else acc[k + 1] += 0.0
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

/** The default goals: every band straight in, the orbits, the out-of-reach ones, the facing modes, fire, shield. */
const val DEFAULT_GOALS = "b0s0d0f-1w0p0,b1s0d0f-1w0p0,b2s0d0f-1w0p0,b0s3d0f-1w0p0,b0s4d0f-1w0p0,b1s1d0f-1w0p0," +
    "b2s2d0f-1w0p0,b0s5d0f-1w0p0,b3s0d1f-1w0p0,b3s0d0f-1w0p0,b3s3d1f-1w0p0,b2s0d0f0w0p0,b2s0d0f1w0p0,b2s0d0f2w0p0," +
    "b2s0d0f3w0p0,b0s0d0f-1w1p0,b0s0d0f-1w2p0,b0s0d0f-1w0p1,b0s0d0f-1w0p2"

/**
 * One row's fields: range error (mean |d - R| / R over the window), range bias ((d - R) / R), bearing error (mean
 * |deg| off the wanted bearing; NaN without one), out of the target's reach (share of the window), the target's
 * bearing off the nose (mean signed deg), fired (as a share of CAT's press on the same snapshot), shield up (share),
 * the commanded range R, the share of the window it held the same target; the start distance over R; the arc flown
 * round the target over the run in the goal's direction (deg; NaN without a side); the target's own turn over the
 * window (|deg|); out of reach at the end (1/0); the share of its sustained dps the goal's fire discipline holds; the
 * slot centre a broadside mode puts the target on (NaN: not a broadside goal, or no side-arc weapons there).
 */
private val ROW = listOf("rangeErr", "rangeBias", "bearErr", "outShare", "relBear", "firedRatio", "shieldUp", "R", "sameTgt",
    "d0", "arc", "tgtTurn", "outEnd", "heldShare", "broadSlot", "vt", "spd", "bearGain")

/** [s] with its CAT ships, or for a vanilla-vs-vanilla capture the player side's (owner 0) combat ships, as CAT. */
private fun asCat(s: Snapshot, steps: Int): Snapshot {
    if (s.cat.isNotEmpty() && steps <= 0) return s
    val cat = if (s.cat.isNotEmpty()) s.cat
        else s.ships.filter { it.owner == 0 && !it.isFighter && !it.isModule && kotlin.math.abs(it.x) < 8500f }.map { it.id }.toSet()
    return Snapshot(s.time, s.ships, if (steps > 0) org.starficz.combataitweaks.sim.model.SimParams(steps) else s.params, s.targetingRadius, s.ownTargetRadius, s.inputs, cat, s.extraDefenses,
        s.extraPointDefense, s.settings, s.vanilla, s.mapHalfW, s.mapHalfH, s.obstacles, s.avoid0, s.avoid1, s.aitSettings,
        s.objectives)
}

private fun measure(s: Snapshot, id: String, g: TacticalGoal, r: Map<String, VanillaSim.Result>, press: Map<String, VanillaSim.Result>,
                    window: Float): DoubleArray? {
    val me = s.ships.firstOrNull { it.id == id } ?: return null
    val res = r[id] ?: return null
    val tl = res.timeline
    val targets = res.targets ?: return null
    val o = res.outcome
    if (o != null && (res.defense?.hull ?: 1f) - o.hullLost[tl.steps - 1] <= 0f) return null
    val i0 = (window / DT).toInt().coerceAtMost(tl.steps - 1)
    var n = 0; var rangeErr = 0.0; var rangeBias = 0.0; var bearErr = 0.0; var bearN = 0; var outN = 0; var rel = 0.0
    var rSum = 0.0; var same = 0
    val last = targets[tl.steps - 1]
    val want = TacticalGoal.bearingOf(g.side)
    for (k in i0 until tl.steps) {
        val tid = targets[k] ?: continue
        val tr = r[tid] ?: continue
        val ts = s.ships.firstOrNull { it.id == tid } ?: continue
        val dx = tl.x[k] - tr.timeline.x[k]; val dy = tl.y[k] - tr.timeline.y[k]
        val d = hypot(dx, dy)
        val R = commanded(g, me, ts)
        rangeErr += abs(d - R) / R; rangeBias += (d - R) / R; rSum += R
        if (!want.isNaN()) {
            val b = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            bearErr += abs(shortestRotation(b, tr.timeline.facing[k] + want)); bearN++
        }
        if (d > ts.gunReach + ts.collisionRadius + me.collisionRadius) outN++
        val toT = Math.toDegrees(atan2(-dy.toDouble(), -dx.toDouble())).toFloat()
        rel += shortestRotation(tl.facing[k], toT)
        if (tid == last) same++
        n++
    }
    if (n == 0) return null
    val t0 = targets[0]?.let { r[it] }; val tLast = last?.let { r[it] }
    val d0 = if (t0 != null) hypot(tl.x[0] - t0.timeline.x[0], tl.y[0] - t0.timeline.y[0]).toDouble() / (rSum / n) else Double.NaN
    // the arc round its last target, in the goal's direction (left: counter-clockwise), from the start to the end
    // (straight in: its size either way, CAT's strafing round the ring)
    val arc = if (tLast == null) Double.NaN else {
        var sum = 0.0
        for (k in 1 until tl.steps) {
            val a0 = Math.toDegrees(atan2((tl.y[k - 1] - tLast.timeline.y[k - 1]).toDouble(), (tl.x[k - 1] - tLast.timeline.x[k - 1]).toDouble()))
            val a1 = Math.toDegrees(atan2((tl.y[k] - tLast.timeline.y[k]).toDouble(), (tl.x[k] - tLast.timeline.x[k]).toDouble()))
            sum += shortestRotation(a0.toFloat(), a1.toFloat())
        }
        if (want.isNaN()) abs(sum) else if (want < 0f) -sum else sum
    }
    // how much nearer the wanted bearing (target frame) it ends than it started, against its last target (deg)
    val bearGain = if (want.isNaN() || tLast == null) Double.NaN else {
        fun off(k: Int) = abs(shortestRotation(Math.toDegrees(atan2((tl.y[k] - tLast.timeline.y[k]).toDouble(),
            (tl.x[k] - tLast.timeline.x[k]).toDouble())).toFloat(), tLast.timeline.facing[k] + want)).toDouble()
        off(0) - off(tl.steps - 1)
    }
    val turn = if (tLast == null) Double.NaN else abs(shortestRotation(tLast.timeline.facing[i0], tLast.timeline.facing[tl.steps - 1])).toDouble()
    val ke = tl.steps - 1
    val outEnd = if (tLast == null) Double.NaN else {
        val ts = s.ships.firstOrNull { it.id == last } ?: return null
        if (hypot(tl.x[ke] - tLast.timeline.x[ke], tl.y[ke] - tLast.timeline.y[ke]) > ts.gunReach + ts.collisionRadius + me.collisionRadius) 1.0 else 0.0
    }
    val ws = s.inputs.shooterById[id]?.weapons ?: emptyList()
    val dpsAll = ws.sumOf { it.sustainedDps.toDouble() }
    val held = ws.filter { org.starficz.combataitweaks.plan.FireHold.held(g.fire, it.pd, it.fluxCost, it.specFluxPerDam) }.sumOf { it.sustainedDps.toDouble() }
    val broad = if (g.face != TacticalGoal.BROAD_L && g.face != TacticalGoal.BROAD_R) Double.NaN else {
        val fs = org.starficz.combataitweaks.plan.FacingShip(ws.size, 1)
        for (w in ws) if (!w.pd && !w.noAim) fs.addWeapon(w.slotAngle, w.arc, w.sustainedDps, 0f, w.turnRate, w.range)
        val sign = if (g.face == TacticalGoal.BROAD_L) 1f else -1f
        if (!org.starficz.combataitweaks.plan.GoalFacing.hasBroadside(fs, sign)) Double.NaN else {
            var cx = 0.0; var cy = 0.0
            for (k in 0 until fs.n) {
                val a = shortestRotation(0f, fs.slot[k]) * sign
                if (a < org.starficz.combataitweaks.config.GoalTuning.goalBroadMin || a > 180f - org.starficz.combataitweaks.config.GoalTuning.goalBroadMin) continue
                val rad = Math.toRadians(fs.slot[k].toDouble()); cx += kotlin.math.cos(rad) * fs.dps[k]; cy += kotlin.math.sin(rad) * fs.dps[k]
            }
            Math.toDegrees(atan2(cy, cx))
        }
    }
    // mean speed, and tangential speed round the last target in the goal's direction (su/s) over the run
    var vtS = 0.0; var spS = 0.0
    if (tLast != null) for (k in 1 until tl.steps) {
        val vx = (tl.x[k] - tl.x[k - 1]) / DT; val vy = (tl.y[k] - tl.y[k - 1]) / DT
        val rx = tl.x[k] - tLast.timeline.x[k]; val ry = tl.y[k] - tLast.timeline.y[k]
        val rr = kotlin.math.max(1f, hypot(rx, ry))
        val tvx = (tLast.timeline.x[k] - tLast.timeline.x[k - 1]) / DT; val tvy = (tLast.timeline.y[k] - tLast.timeline.y[k - 1]) / DT
        vtS += ((vx - tvx) * -ry + (vy - tvy) * rx) / rr; spS += hypot(vx, vy)
    }
    val vtM = if (tLast == null) Double.NaN else (if (want.isNaN()) abs(vtS) else if (want < 0f) -vtS else vtS) / (tl.steps - 1)
    val fired = res.fired?.sum() ?: 0f
    val pf = press[id]?.fired?.sum() ?: 0f
    val up = o?.shieldUp?.let { a -> if (a.isEmpty()) Double.NaN else a.count { it }.toDouble() / a.size } ?: Double.NaN
    return doubleArrayOf(rangeErr / n, rangeBias / n, if (bearN > 0) bearErr / bearN else Double.NaN, outN.toDouble() / n,
        rel / n, if (pf > 0f) (fired / pf).toDouble() else Double.NaN, up, rSum / n, same.toDouble() / n,
        d0, arc, turn, outEnd, if (dpsAll > 0.0) held / dpsAll else Double.NaN, broad, vtM, spS / (tl.steps - 1), bearGain)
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
