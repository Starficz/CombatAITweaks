package org.starficz.combataitweaks.sim

// The executor (controller #4, plan/Direct.kt, docs/oracle-design.md §4 draft 3, brief A): each channel's pure rule,
// then the sim host flying it (thrust angles, facing, fire stances, missile launches on command, the late window).

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.*
import org.starficz.combataitweaks.sim.model.*

internal fun directTests() {
    try {
        Tuning.reset()
        directBestDpsTests()
        directFacingTests()
        directThrustTests()
        directRoleTests()
        directLaunchTests()
        directScheduleTests()
        directCollisionTests()
        directSimTests()
    } finally {
        Tuning.reset()
        SimDebug.directLog = null
    }
}

private fun directBestDpsTests() {
    // a front turret all round and a left hardpoint: the left hardpoint's 10 degrees
    var r = BestDps.of(2, floatArrayOf(0f, 90f), floatArrayOf(360f, 10f), floatArrayOf(100f, 200f))
    check(abs(r.offset - 90f) < 0.01f && abs(r.width - 10f) < 0.01f && abs(r.dps - 300f) < 0.01f, "direct dps: the left hardpoint's arc") {
        "${r.offset} ${r.width} ${r.dps}" }
    // two overlapping arcs: their overlap's centre
    r = BestDps.of(2, floatArrayOf(0f, 30f), floatArrayOf(60f, 60f), floatArrayOf(50f, 50f))
    check(abs(r.offset - 15f) < 0.01f && abs(r.width - 30f) < 0.01f, "direct dps: the overlap of two arcs, at its centre") { "${r.offset} ${r.width}" }
    // a tie between two disjoint arcs: the widest wins
    r = BestDps.of(2, floatArrayOf(-90f, 90f), floatArrayOf(20f, 40f), floatArrayOf(50f, 50f))
    check(abs(r.offset - 90f) < 0.01f && abs(r.width - 40f) < 0.01f, "direct dps: a tie goes to the widest arc's centre") { "${r.offset} ${r.width}" }
    // an arc across the tail (wraps -180/180)
    r = BestDps.of(1, floatArrayOf(180f), floatArrayOf(40f), floatArrayOf(50f))
    check(abs(abs(r.offset) - 180f) < 0.01f && abs(r.width - 40f) < 0.01f, "direct dps: an arc across the tail") { "${r.offset} ${r.width}" }
    // two fixed hardpoints at 0 (arc 0): the nose, width 0
    r = BestDps.of(2, floatArrayOf(0f, 0f), floatArrayOf(0f, 0f), floatArrayOf(50f, 50f))
    check(abs(r.offset) < 0.01f && r.width < 0.01f && abs(r.dps - 100f) < 0.01f, "direct dps: fixed hardpoints, the nose") { "${r.offset} ${r.width}" }
    r = BestDps.of(0, FloatArray(0), FloatArray(0), FloatArray(0))
    check(r.offset == 0f && r.width == 360f, "direct dps: no guns, the nose")
}

private fun directFacingTests() {
    val sc = FloatArray(16)
    fun h(n: Int, ex: FloatArray, ey: FloatArray, inr: BooleanArray, cover: Cover, offset: Float = 0f, arc: Float = 60f,
          fx: Float = 1000f, fy: Float = 0f) = DirectFacing.heading(0f, 0f, offset, arc, n, ex, ey, inr, fx, fy, cover, sc)
    // none in range: the focus target at the best-dps angle
    near(h(1, floatArrayOf(0f), floatArrayOf(5000f), booleanArrayOf(false), Cover.MIDDLE, offset = 90f), -90f, 0.01f,
        "direct facing: none in range, the focus target at the best-dps angle")
    // one in range: it
    near(h(1, floatArrayOf(0f), floatArrayOf(1000f), booleanArrayOf(true), Cover.LEFT), 90f, 0.01f, "direct facing: one in range, it")
    // two within the shield arc (bearings 10 and 40, arc 60): the middle
    val ex = floatArrayOf(1000f * cosd(10f), 1000f * cosd(40f)); val ey = floatArrayOf(1000f * sind(10f), 1000f * sind(40f))
    near(h(2, ex, ey, booleanArrayOf(true, true), Cover.LEFT), 25f, 0.01f, "direct facing: a spread under the arc, the middle")
    // two wider than the arc (bearings -50 and 50, arc 60): left covers the left end, right the right end
    val wx = floatArrayOf(1000f * cosd(-50f), 1000f * cosd(50f)); val wy = floatArrayOf(1000f * sind(-50f), 1000f * sind(50f))
    near(h(2, wx, wy, booleanArrayOf(true, true), Cover.LEFT), 20f, 0.01f, "direct facing: wide, cover left (left end at the arc's edge)")
    near(h(2, wx, wy, booleanArrayOf(true, true), Cover.RIGHT), -20f, 0.01f, "direct facing: wide, cover right")
    near(h(2, wx, wy, booleanArrayOf(true, true), Cover.MIDDLE), 0f, 0.01f, "direct facing: wide, the middle")
    // a span across the tail (170 and -170): the middle is 180, not 0
    val tx = floatArrayOf(1000f * cosd(170f), 1000f * cosd(-170f)); val ty = floatArrayOf(1000f * sind(170f), 1000f * sind(-170f))
    near(abs(h(2, tx, ty, booleanArrayOf(true, true), Cover.MIDDLE)), 180f, 0.01f, "direct facing: a span across the tail")
    check(DirectFacing.inRange(800f, 700f, 50f, 125f) && !DirectFacing.inRange(810f, 700f, 50f, 125f), "direct facing: in range = range + radii - 75")
}

private fun cosd(a: Float) = kotlin.math.cos(Math.toRadians(a.toDouble())).toFloat()
private fun sind(a: Float) = kotlin.math.sin(Math.toRadians(a.toDouble())).toFloat()

/** The achieved direction (deg off the facing) of [dir] flown by per-frame commands through vanilla's engine ([Thrust.step]). */
internal fun pwmAngle(dir: MoveDir, accel: Float, decel: Float, strafe: Float, maxSpeed: Float, seconds: Float = 20f): Float {
    val st = ThrustPwm.State(); val duty = FloatArray(2); val v = FloatArray(2)
    ThrustPwm.duty(dir.angle, accel, decel, strafe, duty)
    var vx = 0f; var vy = 0f
    val dt = 1f / 60f
    var sx = 0f; var sy = 0f
    val frames = (seconds / dt).toInt()
    for (f in 0 until frames) {
        val bits = ThrustPwm.frame(st, duty, dt)
        Thrust.step(vx, vy, 0f, bits, accel, decel, maxSpeed, strafe, dt, v)
        vx = v[0]; vy = v[1]
        if (f >= frames / 2) { sx += vx; sy += vy }
    }
    return Math.toDegrees(atan2(sy.toDouble(), sx.toDouble())).toFloat()
}

private fun directThrustTests() {
    val d = FloatArray(2)
    ThrustPwm.duty(45f, 100f, 50f, 1f, d)
    check(abs(d[0] - 1f) < 1e-4f && abs(d[1] - 1f) < 1e-4f, "direct thrust: a frigate's 45 is both at full") { d.joinToString() }
    ThrustPwm.duty(45f, 100f, 50f, 0.25f, d)
    check(abs(d[0] - 0.25f) < 1e-4f && abs(d[1] - 1f) < 1e-4f, "direct thrust: a capital's 45: forward at the strafe's share") { d.joinToString() }
    ThrustPwm.duty(135f, 100f, 50f, 1f, d)
    check(abs(d[0] + 1f) < 1e-4f && abs(d[1] - 0.5f) < 1e-4f, "direct thrust: back-left with weaker backwards: strafe pulsed") { d.joinToString() }
    ThrustPwm.duty(270f, 100f, 50f, 0.5f, d)
    check(d[0] == 0f && d[1] == -1f, "direct thrust: right is strafe right only")
    // the sigma-delta's long-run share is the duty
    val st = ThrustPwm.State(); var on = 0
    val du = floatArrayOf(0.3f, 0f)
    repeat(1000) { if (ThrustPwm.frame(st, du, 1f / 60f) and Thrust.ACCELERATE != 0) on++ }
    check(abs(on - 300) <= 1, "direct thrust: 30 % duty fires 300 of 1000 frames") { "$on" }
    // achieved direction through vanilla's engine, per hull class (strafe 1 / 0.75 / 0.5 / 0.25)
    for (strafe in floatArrayOf(1f, 0.75f, 0.5f, 0.25f)) for (dir in MoveDir.entries) {
        val got = pwmAngle(dir, 60f, 40f, strafe, 80f)
        val err = abs(shortestRotation(got, dir.angle))
        check(err <= 3f, "direct thrust: ${dir.name} at strafe $strafe within 3 deg through the engine") { "got $got err $err" }
    }
}

private fun directRoleTests() {
    val fleet = FleetShield()
    // one enemy: shield flux per damage 1 x kinetic mult 2 (kind 0)
    fleet.add(floatArrayOf(2f, 0.5f, 0.25f, 1f, 1f), floatArrayOf(1f, 1f, 1f), 1f, 1f)
    check(FireRoles.of(true, false, 10f, 2f, 3, 0, fleet) == FireRole.ALWAYS, "direct roles: PD always")
    check(FireRoles.of(false, false, 0f, -1f, 3, 0, fleet) == FireRole.ALWAYS, "direct roles: a flux-free gun always")
    check(FireRoles.of(false, true, 0f, -1f, 1, 2, fleet) == FireRole.MISSILE, "direct roles: a missile")
    check(FireRoles.of(false, false, 10f, 1.5f, 0, 0, fleet) == FireRole.EFFICIENT, "direct roles: kinetic 1.5 flux/dam vs 2 x 1: efficient")
    check(FireRoles.of(false, false, 10f, 1.5f, 1, 0, fleet) == FireRole.INEFFICIENT, "direct roles: HE 1.5 flux/dam vs 0.5 x 1: inefficient")
    check(FireRoles.of(false, false, 10f, -1f, 1, 0, fleet) == FireRole.EFFICIENT, "direct roles: unknown flux per damage: efficient")
    val none = FleetShield()
    check(FireRoles.of(false, false, 10f, 0.9f, 1, 0, none) == FireRole.EFFICIENT && FireRoles.of(false, false, 10f, 1.1f, 1, 0, none) == FireRole.INEFFICIENT,
        "direct roles: no shielded enemy, the hull rule (damage per flux >= 1)")
    check(FireRole.ALWAYS.on(FireStance.HOLD) && !FireRole.EFFICIENT.on(FireStance.HOLD) && FireRole.EFFICIENT.on(FireStance.EFFICIENT) &&
        !FireRole.INEFFICIENT.on(FireStance.EFFICIENT) && FireRole.INEFFICIENT.on(FireStance.ALL) && FireStance.entries.none { FireRole.MISSILE.on(it) },
        "direct roles: ALL 1-3, EFFICIENT 1-2, HOLD 1, missiles never")
    val l = FireRoles.layout(arrayOf(FireRole.MISSILE, FireRole.ALWAYS, FireRole.INEFFICIENT, FireRole.ALWAYS))
    check(l.contentEquals(intArrayOf(0, -1, 1, 2)), "direct roles: the layout, one group per role present, in role order") { l.joinToString() }
}

private fun directLaunchTests() {
    check(Launches.decide(8.9f, 10f, true) == Launches.WAIT && Launches.decide(9.5f, 10f, true) == Launches.AIM &&
        Launches.decide(10f, 10f, true) == Launches.FIRE && Launches.decide(10.3f, 10f, false) == Launches.AIM &&
        Launches.decide(10.3f, 10f, true) == Launches.FIRE && Launches.decide(10.6f, 10f, false) == Launches.DROP,
        "direct launch: wait, aim 1 s ahead, fire when ready, late within 0.5 s, then drop")
    val o = FloatArray(2)
    Launches.lead(0f, 0f, 1000f, 0f, 0f, 100f, 500f, o)
    check(abs(o[0] - 1000f) < 0.01f && abs(o[1] - 200f) < 0.01f, "direct launch: first-order lead")
}

private fun directScheduleTests() {
    Tuning.set("directTestLaunchEvery", 5f)
    check(DirectAction.testLaunchTick(100f, 104.9f, 105.05f) == 105f && DirectAction.testLaunchTick(100f, 105.05f, 105.1f).isNaN() &&
        DirectAction.testLaunchTick(100f, 99f, 100.05f).isNaN(), "direct schedule: a launch tick every 5 s from the start, once each")
    Tuning.set("directTestEvery", 10f); Tuning.set("directTestTurn", 2f)
    check(DirectAction.testMove(MoveDir.FORWARD, 9f) == MoveDir.FORWARD && DirectAction.testMove(MoveDir.FORWARD, 10f) == MoveDir.LEFT &&
        DirectAction.testMove(MoveDir.RIGHT, 25f) == MoveDir.LEFT, "direct schedule: the test direction turns 90 every 10 s")
    Tuning.reset()
    val d = DirectShip("x"); d.set(DirectAction(), 0f)
    d.addLaunch(MissileLaunch("M", 1f, "E")); d.addLaunch(MissileLaunch("N", 2f, "E"))
    check(d.launchState.size == 2 && d.launchFiredAt.all { it.isNaN() } && d.action.launches.size == 2, "direct schedule: launches added to the action under way")
}

private fun directCollisionTests() {
    near(CollisionGuard.contact(0f, 0f, 100f, 0f, 50f, 300f, 0f, 0f, 0f, 50f), 2f, 0.01f, "direct collide: head-on contact time")
    check(CollisionGuard.contact(0f, 0f, -100f, 0f, 50f, 300f, 0f, 0f, 0f, 50f).isInfinite(), "direct collide: moving apart, never")
    check(CollisionGuard.contact(0f, 0f, 0f, 0f, 50f, 90f, 0f, 0f, 0f, 50f) == 0f, "direct collide: touching now")
    check(CollisionGuard.escape(0f, 0f, 0f, 300f, 0f) == MoveDir.BACK && CollisionGuard.escape(90f, 0f, 0f, 300f, 0f) == MoveDir.LEFT,
        "direct collide: the escape points away from the obstacle, relative to the facing")
}

private fun directDefense(id: String, owner: Int, shield: ShieldKind, hull: Float, arc: Float = 360f) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = shield, shieldArc = arc, shieldOffset = 0f, shieldOn = false,
    shieldActiveArc = 0f, unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f,
    shieldDamageTakenMult = 1f, shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 100000f, dissipation = 0f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hull, maxHull = hull,
    modules = emptyList(), owner = owner, system = null,
)

private fun directGun(damage: Float, flux: Float, slot: Float = 0f, arc: Float = 360f, fluxPerDam: Float = -1f, pd: Boolean = false,
                      slotId: String = "G") = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = slot, arc = arc, turnRate = 360f, angle = slot, range = 700f,
    mode = FireMode.PROJECTILE, damage = damage, emp = 0f, kind = DamageKind.ENERGY, softFlux = true,
    chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f, fluxCost = flux,
    phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = -1, maxAmmo = 0,
    ammoPerSecond = 0f, reloadSize = 0f, speed = 1_000_000f, spread = 0f, conservative = false, noAim = false,
    missile = null, sustainedDps = damage, lessVsShields = false, specFluxPerDam = fluxPerDam, pd = pd, slotId = slotId,
)

private fun directMissile(cooldown: Float = 10f, phase: WeaponPhase = WeaponPhase.READY, left: Float = 0f) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 90f, angle = 0f, range = 1500f, mode = FireMode.GUIDED_MISSILE,
    damage = 500f, emp = 0f, kind = DamageKind.HIGH_EXPLOSIVE, softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f,
    burstDuration = 0f, cooldown = cooldown, fluxCost = 0f, phase = phase, phaseTimeLeft = left, shotsLeftInBurst = 0,
    disabledFor = 0f, ammo = 10, maxAmmo = 10, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 0f,
    conservative = false, noAim = true, sustainedDps = 50f, weaponId = "msl", size = 2, aimHint = 1, slotId = "M",
    missile = MissileInfo(maxSpeed = 1000f, acceleration = 2000f, maxTurnRate = 360f, turnAcceleration = 720f, launchSpeed = 200f,
        maxFlightTime = 8f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f, noCollisionWhileFading = false,
        reduceDamageWhileFading = true, aiType = "MISSILE"),
)

/** CAT frigate P at the origin facing east, a parked unarmed shieldless E1 650 east; [pGuns] P's weapons. */
private fun directSnap(pGuns: List<SimWeapon>, steps: Int = 200, e1Shield: ShieldKind = ShieldKind.NONE, e1x: Float = 650f): Snapshot {
    val ships = listOf(ship("P", 0, x = 0f, y = 0f, facing = 0f, gunReach = 700f, maxTurn = 90f, turnAccel = 180f, accel = 60f, decel = 40f, maxSpeed = 80f),
        ship("E1", 1, x = e1x, y = 0f, facing = 180f, maxSpeed = 0f, accel = 0f, decel = 0f))
    val defs = mapOf("P" to directDefense("P", 0, ShieldKind.NONE, 100000f), "E1" to directDefense("E1", 1, e1Shield, 100000f))
    val shooters = listOf(SimShooter("P", 0, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, pGuns))
    return Snapshot(0f, ships, SimParams(steps), emptyMap(), emptyMap(), DamageInputs(shooters, emptyList(), emptyList(), defs), setOf("P"))
}

private fun directSimTests() {
    fun run(s: Snapshot, a: DirectAction?, ctl: ShipController = DirectController) =
        VanillaSim(s, VanillaSimParams(), catPolicy = CatPolicy(controller = ctl, direct = if (a != null) mapOf("P" to a) else emptyMap())).run()
    fun dealt(r: Map<String, VanillaSim.Result>) = r["E1"]!!.outcome!!.hullLost.last()
    fun act(f: DirectAction.() -> Unit) = DirectAction().also(f)
    // identity: CAT's steering ignores direct actions
    val s0 = directSnap(listOf(directGun(100f, 10f)))
    val base = VanillaSim(s0, VanillaSimParams(), catPolicy = CatPolicy()).run()
    val ign = run(s0, act { fire = FireStance.HOLD; move = MoveDir.BACK }, CatSteerController)
    check(base["P"]!!.timeline.x.contentEquals(ign["P"]!!.timeline.x) && dealt(base) == dealt(ign), "direct sim: CAT's steering ignores direct actions")
    // movement: each direction (facing held at a far E1, east) moves the ship that way
    val far = directSnap(listOf(directGun(100f, 10f)), steps = 100, e1x = 5000f)
    for (dir in MoveDir.entries) {
        val r = run(far, act { move = dir; fire = FireStance.HOLD })
        val t = r["P"]!!.timeline; val k = t.steps - 1
        val ang = Math.toDegrees(atan2(t.y[k].toDouble(), t.x[k].toDouble())).toFloat()
        check(hypot(t.x[k], t.y[k]) > 100f && abs(shortestRotation(ang, dir.angle)) <= 8f, "direct sim: ${dir.name} moves the ship at ${dir.angle} off its facing") {
            "moved to ${t.x[k]}, ${t.y[k]} (angle $ang)" }
    }
    // facing: a left hardpoint turns E1 onto the ship's left
    run {
        val s = directSnap(listOf(directGun(100f, 10f, slot = 90f, arc = 10f)))
        val r = run(s, act { move = MoveDir.FORWARD; fire = FireStance.HOLD })
        val t = r["P"]!!.timeline; val k = t.steps - 1
        val bearing = Math.toDegrees(atan2((0f - t.y[k]).toDouble(), (650f - t.x[k]).toDouble())).toFloat()
        check(abs(shortestRotation(t.facing[k] + 90f, bearing)) <= 5f, "direct sim: the best-dps angle (a left hardpoint) faces the target") {
            "facing ${t.facing[k]} bearing $bearing" }
    }
    // fire stances on E1's hull (shieldless: the hull rule): a gun at 1.5 flux per damage is inefficient, 0.5 efficient,
    // a flux-free gun and PD always fire
    val still = act { move = MoveDir.LEFT }
    fun withFire(f: FireStance) = still.copy().also { it.fire = f }
    val fluxy = directSnap(listOf(directGun(100f, 10f, fluxPerDam = 1.5f)))
    val cheap = directSnap(listOf(directGun(100f, 10f, fluxPerDam = 0.5f)))
    val free = directSnap(listOf(directGun(100f, 0f)))
    check(dealt(run(fluxy, withFire(FireStance.ALL))) > 0f && dealt(run(fluxy, withFire(FireStance.EFFICIENT))) == 0f,
        "direct sim: an inefficient gun fires under ALL, not EFFICIENT")
    check(dealt(run(cheap, withFire(FireStance.EFFICIENT))) > 0f && dealt(run(cheap, withFire(FireStance.HOLD))) == 0f,
        "direct sim: an efficient gun fires under EFFICIENT, not HOLD")
    check(dealt(run(free, withFire(FireStance.HOLD))) > 0f, "direct sim: a flux-free gun fires under HOLD")
    // missiles: never on autofire; a launch fires at its time, a busy launcher late within the window, else dropped
    val lines = ArrayList<String>()
    SimDebug.directLog = { lines += it }
    try {
        val ms = directSnap(listOf(directMissile()))
        check(dealt(run(ms, act { move = MoveDir.LEFT; fire = FireStance.ALL })) == 0f, "direct sim: missiles never autofire")
        lines.clear()
        val r = run(ms, act { move = MoveDir.LEFT; launches += MissileLaunch("M", 2f, "E1") })
        val fire = lines.firstOrNull { it.startsWith("fire") }
        check(dealt(r) > 0f && fire != null && fire.contains("late 0.00"), "direct sim: a launch fires at its time") { lines.joinToString(" | ") }
        lines.clear()
        val busy = directSnap(listOf(directMissile(phase = WeaponPhase.COOLDOWN, left = 2.3f)))
        run(busy, act { move = MoveDir.LEFT; launches += MissileLaunch("M", 2f, "E1") })
        val late = lines.firstOrNull { it.startsWith("fire") }?.substringAfter("late ")?.trim()?.toFloatOrNull()
        check(late != null && late > 0.2f && late <= 0.5f, "direct sim: a launcher busy at its time fires late, within 0.5 s") { lines.joinToString(" | ") }
        lines.clear()
        val longBusy = directSnap(listOf(directMissile(phase = WeaponPhase.COOLDOWN, left = 3f)))
        val rd = run(longBusy, act { move = MoveDir.LEFT; launches += MissileLaunch("M", 2f, "E1") })
        check(dealt(rd) == 0f && lines.any { it.startsWith("drop") }, "direct sim: not ready within 0.5 s: dropped and logged") { lines.joinToString(" | ") }
        // the parity test's schedule: a launch tick 2 s after its start (the snapshot at 100 s, the test from 98 s, every 4 s)
        lines.clear()
        Tuning.set("directTestLaunchEvery", 4f)
        val base = directSnap(listOf(directMissile()))
        val at100 = Snapshot(100f, base.ships, base.params, emptyMap(), emptyMap(), base.inputs, base.cat)
        val act = DirectAction().also { it.move = MoveDir.LEFT; it.testFrom = 98f; it.testBase = MoveDir.LEFT }
        run(at100, act)
        val tf = lines.firstOrNull { it.startsWith("fire") }
        check(tf != null && tf.contains("planned 2.00") && tf.contains("late 0.00"), "direct sim: the test schedule's launch tick fires on time") { lines.joinToString(" | ") }
        Tuning.reset()
    } finally { SimDebug.directLog = null }
}
