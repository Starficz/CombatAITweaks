package org.starficz.combataitweaks.sim.vanilla

import org.starficz.combataitweaks.plan.BestDps
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.CollisionGuard
import org.starficz.combataitweaks.plan.ControlCommands
import org.starficz.combataitweaks.plan.ControlInput
import org.starficz.combataitweaks.plan.DirectAction
import org.starficz.combataitweaks.plan.DirectController
import org.starficz.combataitweaks.plan.DirectFacing
import org.starficz.combataitweaks.plan.DirectShip
import org.starficz.combataitweaks.plan.FireRole
import org.starficz.combataitweaks.plan.FireRoles
import org.starficz.combataitweaks.plan.FleetShield
import org.starficz.combataitweaks.plan.Launches
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.FireMode
import org.starficz.combataitweaks.sim.model.ShieldKind
import org.starficz.combataitweaks.sim.model.SimWeapon

/**
 * The executor's sim host (controller #4, [DirectController], docs/oracle-design.md §4 draft 3): each steered CAT
 * ship's [DirectShip] (best-dps angle, fire roles against the enemy fleet's mean shield, its action), its inputs each
 * step, and its fire: the stance's roles on autofire (the game regroups its weapons into those groups and switches
 * groups), missiles only by launch command (forced at the first ready step from their time, the game's force-fire),
 * vanilla's manual missile fire off (the game blocks FIRE). [log]: one line per late launch, drop and override.
 */
internal class DirectSim(private val sim: VanillaSim, policy: CatPolicy, steers: (Agent) -> Boolean, t0: Float) {
    private val agents = sim.agents
    val ships = arrayOfNulls<DirectShip>(agents.size)
    /** Per agent: its weapons' slot ids to weapon index; the forced-missile aim per weapon (the volley's aimAt). */
    private val slotIdx = arrayOfNulls<Map<String, Int>>(agents.size)
    private val aim = arrayOfNulls<IntArray>(agents.size)
    private val enabled = arrayOfNulls<BooleanArray>(agents.size)
    /** Per agent: its focus target (agent index, -1 none) this step. */
    val tgt = IntArray(agents.size) { -1 }
    var log: ((String) -> Unit)? = org.starficz.combataitweaks.sim.SimDebug.directLog
    private val ci = ControlInput()
    val out = ControlCommands()
    private val acc = FloatArray(2)

    init {
        for (a in agents) if (steers(a)) build(a, policy.direct(a.id) ?: DirectAction(), t0)
    }

    private fun build(a: Agent, action: DirectAction, t0: Float) {
        val d = DirectShip(a.id)
        val ws = a.shooter?.weapons ?: emptyList()
        val defs = agents.filter { e -> e.owner != a.owner && e.owner in 0..1 && sim.alive(e) }.mapNotNull { it.def }
        val s = DirectSetup.of(ws, defs, sim.inputs.rules.shieldMult)
        d.offset = s.best.offset; d.dpsWidth = s.best.width; d.gunRange = s.gunRange
        d.roles = s.roles
        d.ensure(agents.size)
        d.set(action, t0)
        ships[a.index] = d
        slotIdx[a.index] = ws.withIndex().associate { (k, w) -> w.slotId to k }
        aim[a.index] = IntArray(ws.size) { -1 }
        enabled[a.index] = BooleanArray(ws.size)
    }

    fun flies(a: Agent): Boolean = ships[a.index] != null

    /** A new action for [a] at sim time [time] (the search, between steps). */
    fun set(a: Agent, action: DirectAction, time: Float) { ships[a.index]?.set(action, time) }

    /** [a]'s focus target now: the action's while it lives, else the closest live enemy. */
    fun target(a: Agent): Int {
        val d = ships[a.index] ?: return -1
        val id = d.action.target
        var t = -1
        if (id != null) for (e in agents) if (e.id == id) { if (sim.alive(e)) t = e.index; break }
        if (t < 0) {
            var best = Float.MAX_VALUE
            for (e in agents) {
                if (e.owner == a.owner || e.owner !in 0..1 || !sim.alive(e)) continue
                val dd = sim.dist(a, e) - e.ship.collisionRadius
                if (dd < best) { best = dd; t = e.index }
            }
        }
        tgt[a.index] = t
        return t
    }

    /** The controller's commands for [a] this step ([out]; [DirectShip.duty] holds the thrust duty). */
    fun control(a: Agent, time: Float): ControlCommands {
        val d = ships[a.index]!!
        val b = a.body
        // the parity test's schedule (absolute time: the snapshot's plus sim time), as the frame AI flies it
        val tf = d.action.testFrom
        if (!tf.isNaN()) d.action.move = DirectAction.testMove(d.action.testBase, sim.snap.time + time - tf)
        var n = 0
        var cMin = Float.POSITIVE_INFINITY; var cx = 0f; var cy = 0f
        val r = a.ship.collisionRadius
        for (e in agents) {
            if (e === a || !sim.alive(e)) continue
            val eb = e.body
            val tc = CollisionGuard.contact(b.x, b.y, b.vx, b.vy, r, eb.x, eb.y, eb.vx, eb.vy, e.ship.collisionRadius)
            if (tc < cMin) { cMin = tc; cx = eb.x; cy = eb.y }
            if (e.owner == a.owner || e.owner !in 0..1) continue
            d.ex[n] = eb.x; d.ey[n] = eb.y
            d.inRange[n] = DirectFacing.inRange(sim.dist(a, e), d.gunRange, r, e.ship.collisionRadius)
            n++
        }
        d.n = n
        val t = target(a)
        ci.direct = d
        ci.selfX = b.x; ci.selfY = b.y; ci.facing = b.facing
        ci.focusX = if (t >= 0) agents[t].body.x else Float.NaN; ci.focusY = if (t >= 0) agents[t].body.y else Float.NaN
        val def = a.def
        ci.spreadArc = if (def != null && def.shield == ShieldKind.FRONT) def.shieldArc else d.dpsWidth
        ci.accel = a.lim.acceleration; ci.decel = a.lim.deceleration; ci.strafe = a.lim.strafeFactor
        ci.dt = DT
        ci.contact = cMin; ci.contactX = cx; ci.contactY = cy
        val before = d.overrides
        DirectController.control(ci, out)
        if (d.overrides != before) log?.invoke("override t %.2f %s contact %.2f s -> %s".format(time, a.id, cMin, d.flown))
        org.starficz.combataitweaks.sim.SimDebug.directStep?.invoke(a.id, time, b.facing, out.heading, d.flown.angle, b.vx, b.vy, a.lim.maxSpeed)
        return out
    }

    /** The parity test's launches: at each tick every missile weapon at the focus target (sim time). */
    private fun testLaunches(a: Agent, d: DirectShip, time: Float) {
        val tf = d.action.testFrom
        if (tf.isNaN()) return
        val abs = sim.snap.time + time
        val tick = DirectAction.testLaunchTick(tf, abs - DT, abs)
        if (tick.isNaN()) return
        val t = tgt[a.index].takeIf { it >= 0 }?.let { agents[it].id } ?: return
        for (w in a.shooter?.weapons ?: emptyList()) if (w.missile != null && w.slotId.isNotEmpty())
            d.addLaunch(org.starficz.combataitweaks.plan.MissileLaunch(w.slotId, tick - sim.snap.time, t))
    }

    /** The step's world acceleration for [a]'s duty into the returned array. */
    fun accel(a: Agent): FloatArray {
        val d = ships[a.index]!!
        org.starficz.combataitweaks.plan.ThrustPwm.accel(d.duty, a.body.facing, a.lim.acceleration, a.lim.deceleration, a.lim.strafeFactor, acc)
        return acc
    }

    /**
     * [a]'s fire this step on its gun [g] ([targetIndex]: agent index -> the gun's target index): the stance's roles on
     * autofire, missiles off; each due launch forced at its target once the weapon is ready (late within the window,
     * else dropped).
     */
    fun fire(g: VanillaSim.Gun, a: Agent, time: Float, targetIndex: IntArray) {
        val d = ships[a.index] ?: return
        val roles = d.roles ?: return
        testLaunches(a, d, time)
        val en = enabled[a.index]!!
        val stance = d.action.fire
        for (k in en.indices) en[k] = roles[k].on(stance)
        val v = g.volley
        v.catEnabled = en
        val f = g.force
        java.util.Arrays.fill(f, false)
        var any = false
        val ls = d.action.launches
        val st = d.launchState
        val am = aim[a.index]!!
        for (j in ls.indices) {
            if (st[j] != 0) continue
            val l = ls[j]
            val k = slotIdx[a.index]!![l.slotId]
            var ti = -1
            for (e in agents) if (e.id == l.target) { if (sim.alive(e)) ti = targetIndex[e.index]; break }
            if (k == null || ti < 0) { st[j] = 2; log?.invoke("drop t %.2f %s %s: %s".format(time, a.id, l.slotId, if (k == null) "no weapon" else "no target")); continue }
            val ready = !v.isDisabled(k, time) && !v.cycling(k) && v.ammoLeft(k) != 0
            when (Launches.decide(time, l.time, ready)) {
                Launches.FIRE -> {
                    f[k] = true; am[k] = ti; any = true; st[j] = 1; d.launchFiredAt[j] = time
                    log?.invoke("fire t %.2f %s %s at %s planned %.2f late %.2f".format(time, a.id, l.slotId, l.target, l.time, time - l.time))
                }
                Launches.DROP -> { st[j] = 2; log?.invoke("drop t %.2f %s %s: not ready %.2f s after its time".format(time, a.id, l.slotId, time - l.time)) }
                else -> {}
            }
        }
        v.force = if (any) f else null
        v.aimAt = if (any) am else null
    }
}

/**
 * The executor's per-battle setup of one ship, shared by the sim ([DirectSim]) and the game (frame/DirectFrame: from the
 * capture's own conversion of the live ship, so both read the same weapons and defences): the best-dps angle over its
 * non-PD, non-missile weapons ([BestDps]: sustained dps, slot arcs), its gun range (their longest), the enemy fleet's
 * mean shield over the shielded [enemies] ([FleetShield]; [shieldMult]: the damage types' shield multipliers), and each
 * weapon's [FireRole].
 */
object DirectSetup {
    class Result(val best: BestDps.Result, val gunRange: Float, val fleet: FleetShield, val roles: Array<FireRole>)

    fun of(ws: List<SimWeapon>, enemies: List<org.starficz.combataitweaks.sim.model.SimDefense>, shieldMult: FloatArray): Result {
        val n = ws.size
        val ang = FloatArray(n); val arc = FloatArray(n); val dps = FloatArray(n)
        var range = 0f
        for (k in 0 until n) {
            val w = ws[k]
            if (w.pd || w.missile != null) continue
            ang[k] = w.slotAngle; arc[k] = w.arc; dps[k] = w.sustainedDps
            if (w.range > range) range = w.range
        }
        val fleet = FleetShield()
        val km = FloatArray(FleetShield.KINDS)
        for (d in enemies) {
            if (d.shield == ShieldKind.NONE) continue
            for (k in 0 until FleetShield.KINDS) km[k] = shieldMult[k] * d.shieldKindMult[k]
            fleet.add(km, d.shieldDeliveryMult, d.shieldDamageTakenMult, d.fluxPerDamage)
        }
        return Result(BestDps.of(n, ang, arc, dps), range, fleet, Array(n) { k -> roleOf(ws[k], fleet) })
    }

    fun roleOf(w: SimWeapon, fleet: FleetShield): FireRole {
        val del = when {
            w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM -> FleetShield.BEAM
            w.missile != null -> FleetShield.MISSILE
            else -> FleetShield.PROJECTILE
        }
        return FireRoles.of(w.pd, w.missile != null, w.fluxCost, w.specFluxPerDam, w.kind.ordinal, del, fleet)
    }
}
