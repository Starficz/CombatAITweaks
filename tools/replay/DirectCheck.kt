package org.starficz.combataitweaks.replay

import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.DirectAction
import org.starficz.combataitweaks.plan.DirectController
import org.starficz.combataitweaks.plan.FireStance
import org.starficz.combataitweaks.plan.MissileLaunch
import org.starficz.combataitweaks.plan.MoveDir
import org.starficz.combataitweaks.plan.Thrust
import org.starficz.combataitweaks.plan.ThrustPwm
import org.starficz.combataitweaks.sim.SimDebug
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.HullClass
import org.starficz.combataitweaks.sim.model.SimShip
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.sim.shortestRotation
import org.starficz.combataitweaks.sim.weapons.FireAudit

/**
 * REPLAY_MODELS=direct-check: the executor's offline checks (brief A; docs/oracle-design.md §4 draft 3) on captured
 * states. Each sampled snapshot (a vanilla-vs-vanilla capture's player side flown as CAT) is flown by every CAT ship
 * under the same action, and per hull class:
 * - thrust: each of the 8 directions (fire EFFICIENT): the velocity's direction off the facing vs the commanded angle
 *   (steps from 1 s on where the speed is at least 80 % of the top speed), and the game's per-frame modulation through
 *   vanilla's engine ([Thrust.step] at 60 fps, the ship's own acceleration, deceleration, strafe factor and top speed:
 *   the direction the time-averaged velocity reaches);
 * - facing: |facing - the facing rule's heading| from 2 s on (mean, share within 5 deg);
 * - fire per stance (FORWARD): fired damage under EFFICIENT and HOLD over ALL; the PD weapons' damage fired at ships,
 *   and the missile damage that landed on the ship (PD keeps firing under HOLD: same as ALL);
 * - launches: every missile weapon of every CAT ship that is ready at the snapshot told to fire at 2 s at its closest
 *   enemy: fired on time, late (delays), dropped (by reason).
 * Switches: REPLAY_DIRECTCHECK_EVERY (default 5), REPLAY_FROM (default 30 s), REPLAY_SALT, REPLAY_DIRECTCHECK_OUT
 * (one JSON line per snapshot and ship). One "DIRECTCHECK" summary line per hull class and metric to stdout.
 */
fun directCheckMain(args: Array<String>) {
    SimDebug.diagnostics = true
    val every = System.getenv("REPLAY_DIRECTCHECK_EVERY")?.toIntOrNull() ?: 5
    val from = System.getenv("REPLAY_FROM")?.toFloatOrNull() ?: 30f
    val salt = System.getenv("REPLAY_SALT")?.toIntOrNull() ?: 0
    val out = System.getenv("REPLAY_DIRECTCHECK_OUT")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it, true)) }
    val acc = DirectAcc()
    for (arg in args) {
        val folder = File(arg)
        val snaps = loadSnapshots(folder).filter { it.time >= from && it.vanilla.isNotEmpty() }
        for ((n, s0) in snaps.withIndex()) {
            if (n % every != 0) continue
            if (s0.settings.isNotEmpty()) Tuning.apply(s0.settings)
            val s = asCatSide(s0)
            if (s.cat.isEmpty()) continue
            val ships = s.ships.filter { it.id in s.cat }.associateBy { it.id }
            checkSnapshot(s, ships, salt, acc, out, folder.name)
        }
    }
    out?.close()
    acc.print()
}

private var debugLeft = 40
private var burnLeft = 10

/** Per hull class sums: name -> (n, sum, sum of squares, max), and counters. */
private class DirectAcc {
    val m = sortedMapOf<String, DoubleArray>()
    fun add(key: String, v: Double) {
        if (v.isNaN()) return
        val a = m.getOrPut(key) { doubleArrayOf(0.0, 0.0, 0.0, 0.0) }
        a[0] += 1.0; a[1] += v; a[2] += v * v; if (v > a[3]) a[3] = v
    }
    fun print() {
        for ((k, a) in m) println("DIRECTCHECK %-40s n %6d mean %9.3f max %9.3f".format(k, a[0].toInt(), a[1] / a[0], a[3]))
    }
}

private fun hullName(h: HullClass) = h.name.lowercase()

private fun checkSnapshot(s: Snapshot, ships: Map<String, SimShip>, salt: Int, acc: DirectAcc, out: java.io.PrintWriter?, folder: String) {
    fun policy(f: (String) -> DirectAction) = CatPolicy(controller = DirectController, direct = s.cat.associateWith(f))
    // thrust and facing: the 8 directions
    for (dir in MoveDir.entries) {
        val rec = SimDebug.directStep
        // per ship its last step (time, facing, vx, vy): the acceleration it got and its turn rate
        val last = HashMap<String, FloatArray>()
        SimDebug.directStep = { id, t, facing, heading, flown, vx, vy, top ->
            val sh = ships[id]
            if (sh != null) {
                val h = hullName(sh.hullClass)
                if (t >= 2f && !heading.isNaN()) {
                    val e = abs(shortestRotation(facing, heading)).toDouble()
                    acc.add("facing.err.$h", e); acc.add("facing.within5.$h", if (e <= 5.0) 1.0 else 0.0)
                }
                acc.add("thrust.overrideShare.$h", if (flown != dir.angle) 1.0 else 0.0)
                val p = last[id]
                if (p != null && flown == dir.angle && t - p[0] < 1.5f * DT) {
                    val dvx = vx - p[2]; val dvy = vy - p[3]
                    val sp = hypot(vx, vy)
                    // the step's acceleration off the facing, below this step's top speed (no speed bleed in the step)
                    if (hypot(dvx, dvy) > 1e-3f && sp < 0.95f * top && hypot(p[2], p[3]) < 0.95f * top) {
                        val aa = Math.toDegrees(atan2(dvy.toDouble(), dvx.toDouble())).toFloat()
                        val ea = abs(shortestRotation(aa - p[1], dir.angle))
                        acc.add("thrust.simAccel.err.$h", ea.toDouble())
                        if (ea > 60f && debugLeft > 0 && System.getenv("REPLAY_DIRECTCHECK_DEBUG") != null) {
                            debugLeft--
                            println("DCDEBUG %s %s t %.2f dir %s facing %.1f->%.1f v %.1f,%.1f -> %.1f,%.1f |dv| %.2f sp %.1f max %.1f acc %.1f dec %.1f".format(
                                id, h, t, dir, p[1], facing, p[2], p[3], vx, vy, hypot(dvx, dvy), sp, sh.maxSpeed, sh.acceleration, sh.deceleration))
                        }
                    }
                    // steady flight: at 80 % of top speed or more, turning under 5 deg/s: the velocity off the facing
                    val turn = abs(shortestRotation(p[1], facing)) / (t - p[0])
                    if (t >= 1f && sp >= 0.8f * top && top > 1f && turn < 5f) {
                        val va = Math.toDegrees(atan2(vy.toDouble(), vx.toDouble())).toFloat()
                        acc.add("thrust.simSteadyVel.err.$h", abs(shortestRotation(va - facing, dir.angle)).toDouble())
                    }
                }
                last[id] = floatArrayOf(t, facing, vx, vy)
            }
        }
        val prevLog = SimDebug.directLog
        if (System.getenv("REPLAY_DIRECTCHECK_DEBUG") != null) SimDebug.directLog = { l -> if (l.startsWith("burn") && burnLeft > 0) { burnLeft--; println("DCLOG $l") } }
        try {
            VanillaSim(s, VanillaSimParams(rollSalt = salt), catPolicy = policy { DirectAction().also { a -> a.move = dir; a.fire = FireStance.EFFICIENT } }).run()
        } finally { SimDebug.directStep = rec; SimDebug.directLog = prevLog }
    }
    // the game's per-frame modulation through vanilla's engine, each ship's own engine figures
    for (sh in ships.values) for (dir in MoveDir.entries) {
        if (sh.maxSpeed <= 1f || sh.acceleration <= 0f) continue
        val got = frameAngle(dir, sh.acceleration, sh.deceleration, sh.hullClass.strafeFactor, sh.maxSpeed)
        acc.add("thrust.frames.err.${hullName(sh.hullClass)}", abs(shortestRotation(got, dir.angle)).toDouble())
    }
    // regrouping: the role groups each ship needs against the weapon groups it has (the capture's, non-empty ones)
    for (id in s.cat) {
        val sh = s.inputs.shooterById[id] ?: continue
        val defs = s.ships.filter { it.owner != ships[id]!!.owner && it.owner in 0..1 && !it.isFighter && !it.isModule }
            .mapNotNull { s.inputs.defenses[it.id] ?: s.extraDefenses[it.id] }
        val setup = org.starficz.combataitweaks.sim.vanilla.DirectSetup.of(sh.weapons, defs, s.inputs.rules.shieldMult)
        val need = setup.roles.toSet().size
        val have = sh.weapons.map { it.group }.filter { it >= 0 }.toSet().size
        val h = hullName(ships[id]!!.hullClass)
        acc.add("regroup.lacksGroups.$h", if (have < need) 1.0 else 0.0)
        acc.add("regroup.groupsToAdd.$h", maxOf(0, need - have).toDouble())
        for (r in org.starficz.combataitweaks.plan.FireRole.entries) acc.add("regroup.role.${r.name}.$h", setup.roles.count { it == r }.toDouble())
    }
    // fire per stance
    val fired = HashMap<FireStance, Map<String, DoubleArray>>()
    for (st in FireStance.entries) {
        val audit = FireAudit()
        val r = VanillaSim(s, VanillaSimParams(rollSalt = salt), audit = audit,
            catPolicy = policy { DirectAction().also { a -> a.move = MoveDir.FORWARD; a.fire = st } }).run()
        fired[st] = s.cat.associateWith { id ->
            val f = r[id]?.fired?.sum()?.toDouble() ?: 0.0
            val pd = audit.shots.filter { it.shooter == id && it.weapon.pd }.sumOf { it.damage.toDouble() }
            val msl = r[id]?.rawByDel?.values?.sumOf { it.getOrElse(1) { 0f }.toDouble() } ?: 0.0
            doubleArrayOf(f, pd, msl)
        }
    }
    for (id in s.cat) {
        val h = hullName(ships[id]!!.hullClass)
        val all = fired[FireStance.ALL]!![id]!!
        if (all[0] > 0.0) {
            acc.add("fire.efficientOverAll.$h", fired[FireStance.EFFICIENT]!![id]!![0] / all[0])
            acc.add("fire.holdOverAll.$h", fired[FireStance.HOLD]!![id]!![0] / all[0])
        }
        if (all[1] > 0.0) acc.add("fire.pdHoldOverAll.$h", fired[FireStance.HOLD]!![id]!![1] / all[1])
        if (all[2] > 0.0) acc.add("fire.missileTakenHoldOverAll.$h", fired[FireStance.HOLD]!![id]!![2] / all[2])
        out?.println("{\"f\":\"$folder\",\"s\":${s.time},\"id\":\"$id\",\"h\":\"$h\",\"fired\":[%.1f,%.1f,%.1f],\"pd\":[%.1f,%.1f,%.1f],\"mslTaken\":[%.1f,%.1f,%.1f]}".format(
            all[0], fired[FireStance.EFFICIENT]!![id]!![0], fired[FireStance.HOLD]!![id]!![0],
            all[1], fired[FireStance.EFFICIENT]!![id]!![1], fired[FireStance.HOLD]!![id]!![1],
            all[2], fired[FireStance.EFFICIENT]!![id]!![2], fired[FireStance.HOLD]!![id]!![2]))
    }
    // launches: every missile weapon at 2 s at the closest enemy
    val launchAt = 2f
    val lines = ArrayList<String>()
    val prev = SimDebug.directLog
    SimDebug.directLog = { lines += it }
    try {
        val pol = policy { id ->
            DirectAction().also { a ->
                a.move = MoveDir.FORWARD; a.fire = FireStance.EFFICIENT
                val me = ships[id]
                val t = me?.let { closestEnemy(s, it) }
                val sh = s.inputs.shooterById[id]
                // the weapons ready at the snapshot (READY, ammo, not disabled): nothing else fires them before 2 s
                if (t != null && sh != null) for (w in sh.weapons) if (w.missile != null && w.slotId.isNotEmpty() &&
                    w.phase == org.starficz.combataitweaks.sim.model.WeaponPhase.READY && w.ammo != 0 && w.disabledFor <= 0f)
                    a.launches += MissileLaunch(w.slotId, launchAt, t.id)
            }
        }
        VanillaSim(s, VanillaSimParams(rollSalt = salt), catPolicy = pol).run()
    } finally { SimDebug.directLog = prev }
    for (l in lines) {
        val parts = l.split(' ')
        val id = parts.getOrNull(3) ?: continue
        val h = ships[id]?.let { hullName(it.hullClass) } ?: continue
        when {
            l.startsWith("fire") -> {
                val late = l.substringAfter("late ").trim().toDoubleOrNull() ?: continue
                acc.add("launch.onTime.$h", if (late <= DT + 1e-3) 1.0 else 0.0)
                acc.add("launch.delay.$h", late)
                acc.add("launch.dropped.$h", 0.0)
            }
            l.startsWith("drop") -> {
                acc.add("launch.dropped.$h", 1.0)
                val why = when { "no weapon" in l -> "noWeapon"; "no target" in l -> "noTarget"; else -> "notReady" }
                acc.add("launch.drop.$why.$h", 1.0)
            }
        }
    }
}

/** The direction (deg off the facing) the game's per-frame modulation of [dir] reaches through vanilla's engine at 60 fps. */
internal fun frameAngle(dir: MoveDir, accel: Float, decel: Float, strafe: Float, maxSpeed: Float, seconds: Float = 20f): Float {
    val st = ThrustPwm.State(); val duty = FloatArray(2); val v = FloatArray(2)
    ThrustPwm.duty(dir.angle, accel, decel, strafe, duty)
    var vx = 0f; var vy = 0f
    val dt = 1f / 60f
    var sx = 0f; var sy = 0f
    val frames = (seconds / dt).toInt()
    for (f in 0 until frames) {
        Thrust.step(vx, vy, 0f, ThrustPwm.frame(st, duty, dt), accel, decel, maxSpeed, strafe, dt, v)
        vx = v[0]; vy = v[1]
        if (f >= frames / 2) { sx += vx; sy += vy }
    }
    return Math.toDegrees(atan2(sy.toDouble(), sx.toDouble())).toFloat()
}

private fun closestEnemy(s: Snapshot, me: SimShip): SimShip? =
    s.ships.filter { it.owner != me.owner && it.owner in 0..1 && !it.isFighter && !it.isModule }
        .minByOrNull { hypot(it.x - me.x, it.y - me.y) - it.collisionRadius }

/** [s] with the player side's (owner 0) combat ships as CAT when it has none (a vanilla-vs-vanilla capture). */
private fun asCatSide(s: Snapshot): Snapshot {
    if (s.cat.isNotEmpty()) return s
    val cat = s.ships.filter { it.owner == 0 && !it.isFighter && !it.isModule && abs(it.x) < 8500f }.map { it.id }.toSet()
    return Snapshot(s.time, s.ships, s.params, s.targetingRadius, s.ownTargetRadius, s.inputs, cat, s.extraDefenses,
        s.extraPointDefense, s.settings, s.vanilla, s.mapHalfW, s.mapHalfH, s.obstacles, s.avoid0, s.avoid1, s.aitSettings,
        s.objectives)
}
