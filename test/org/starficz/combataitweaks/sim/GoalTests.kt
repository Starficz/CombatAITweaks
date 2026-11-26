package org.starficz.combataitweaks.sim

// The goal controller (#3, plan/Goal.kt, docs/oracle-design.md §4.1-4.4, §4.10): today's stances flown as before,
// each movement goal's geometry on a small kinematic loop, the facing modes, fire discipline and shield posture, and
// the goal flown in the sim (identity without goals, fire holds, orbit, broadside).

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.GoalTuning
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.RetreatField

internal fun goalTests() {
    try {
        Tuning.reset()
        goalCodeTests()
        goalStanceTests()
        goalGeometryTests()
        goalFacingTests()
        goalFireTests()
        goalShieldTests()
        goalSimTests()
    } finally {
        Tuning.reset()
    }
}

private fun goalCodeTests() {
    val g = TacticalGoal(TacticalGoal.EDGE, TacticalGoal.L90, TacticalGoal.ALLIES, TacticalGoal.BROAD_R, TacticalGoal.FIRE_HOLD_FLUX,
        TacticalGoal.SHIELD_CONSERVATIVE)
    check(TacticalGoal.parse(g.code) == g && TacticalGoal.parse("b-1s0d0f-1w0p0")?.band == TacticalGoal.NONE &&
        TacticalGoal.parse("press") == null, "goal: the code reads back") { g.code }
    check(TacticalGoal.MOVES.size == 25 && TacticalGoal.MOVES.toSet().size == 25, "goal: 25 movement goals (§4.1)")
    Tuning.set("goalTestBand", 2f); Tuning.set("goalTestSide", 3f)
    val a = TacticalGoal.fromTuning()
    check(a.band == 2 && a.side == 3 && TacticalGoal.fromTuning() === a, "goal: the test goal from the tuning, cached")
    Tuning.set("goalTestSide", 4f)
    check(TacticalGoal.fromTuning().side == 4, "goal: a changed knob gives a new test goal")
    Tuning.reset()
    check(Tuning.knobs.filter { it.group == Tuning.Group.GOAL }.size >= 20 && GoalTuning.goalController == 0f,
        "goal: GoalTuning registered, the controller off by default")
}

/** A view: ship 0 (CAT, owner 0) at ([sx], [sy]) moving ([vx], [vy]), target 1 at the origin facing [tf]; field filled. */
private fun goalView(sx: Float, sy: Float, vx: Float, vy: Float, tf: Float, ally: FloatArray? = null): SteerView {
    val v = SteerView(4)
    v.add(sx, sy, vx, vy, 50f, 0)
    val t = v.add(0f, 0f, 0f, 0f, 50f, 1, 0); v.facing[t] = tf
    v.target[0] = 1
    val w = RetreatField.weight(HullClass.FRIGATE)
    v.field(0, 850f, w, 0f, true, 1f, 0f)
    v.field(1, 750f, w, 0f, true, 1f, 0f)
    if (ally != null) { val k = v.add(ally[0], ally[1], 0f, 0f, 50f, 0); v.field(k, 850f, w, 0f, true, 1f, 0f) }
    return v
}

private fun goalStanceTests() {
    // no band: exactly CAT's steering, press and back; the approach band straight in = CAT's press at the approach
    // range; out of reach toward allies = CAT's back-off
    val v = goalView(1400f, 300f, 20f, -10f, 180f)
    for ((stance, goal) in listOf(ControlIntent.PRESS to null, ControlIntent.BACK to null,
            ControlIntent.PRESS to TacticalGoal(TacticalGoal.APPROACH), ControlIntent.BACK to TacticalGoal(TacticalGoal.OUT))) {
        val inp = ControlInput()
        inp.view = v; inp.self = 0; inp.range = 600f; inp.approach = 600f; inp.maxSpeed = 200f
        inp.intent.target = 1; inp.intent.stance = stance
        goal?.applyTo(inp.intent)
        val a = ControlCommands(); val b = ControlCommands()
        CatSteerController.control(inp, a)
        GoalController.control(inp, b)
        check(a.vx == b.vx && a.vy == b.vy && a.heading == b.heading && b.facing.isNaN() && b.fire == TacticalGoal.FIRE_ALL &&
            b.shieldPosture == TacticalGoal.SHIELD_DEFAULT,
            "goal stance: ${goal?.code ?: "none"} at stance $stance flies as CAT's steering") { "${a.vx},${a.vy} vs ${b.vx},${b.vy}" }
    }
    check(Controllers.byName("goal") === GoalController && Controllers.inGame(GoalController) === GoalController &&
        GoalController.flyGoals && !CatSteerController.flyGoals, "goal controller: selectable by name, allowed in game")
    // the bands' ranges in order
    val r = (0..3).map { GoalController.bandRange(it, v, 0, 1, 600f) }
    check(r[0] == 600f && r[2] == 850f + 50f - GoalTuning.goalEdgeIn && abs(r[1] - 0.5f * (r[0] + r[2])) < 0.01f &&
        r[3] == 750f + 50f + GoalTuning.goalOutMargin, "goal bands: approach < mid < edge (gun reach) < out of the target's reach") { "$r" }
}

/**
 * [goal] flown for [seconds] on a kinematic ship (top speed 200, accel 150 su/s^2) from ([sx], [sy]) round a parked
 * target at the origin facing [tf], re-steered every 0.25 s as the sim; returns its path (x, y per step).
 */
private fun flyGoal(goal: TacticalGoal, sx: Float, sy: Float, tf: Float, seconds: Float = 20f, ally: FloatArray? = null): Array<FloatArray> {
    var x = sx; var y = sy; var vx = 0f; var vy = 0f
    val n = (seconds / DT).toInt()
    val px = FloatArray(n); val py = FloatArray(n)
    var dvx = 0f; var dvy = 0f
    val inp = ControlInput(); val out = ControlCommands()
    for (i in 0 until n) {
        if (i % STEER_STEPS == 0) {
            val v = goalView(x, y, vx, vy, tf, ally)
            inp.view = v; inp.self = 0; inp.range = 600f; inp.approach = 600f; inp.maxSpeed = 200f
            inp.intent.target = 1; inp.intent.stance = if (goal.band == TacticalGoal.OUT) ControlIntent.BACK else ControlIntent.PRESS
            goal.applyTo(inp.intent)
            GoalController.control(inp, out)
            dvx = out.vx; dvy = out.vy
        }
        val ex = dvx - vx; val ey = dvy - vy
        val e = sqrt(ex * ex + ey * ey)
        val k = if (e > 150f * DT) 150f * DT / e else 1f
        vx += ex * k; vy += ey * k
        val sp = sqrt(vx * vx + vy * vy)
        if (sp > 200f) { vx *= 200f / sp; vy *= 200f / sp }
        x += vx * DT; y += vy * DT
        px[i] = x; py[i] = y
    }
    return arrayOf(px, py)
}

private fun bearingDeg(x: Float, y: Float) = Math.toDegrees(atan2(y.toDouble(), x.toDouble())).toFloat()

private fun goalGeometryTests() {
    val v0 = goalView(0f, 0f, 0f, 0f, 0f)
    val edge = GoalController.bandRange(TacticalGoal.EDGE, v0, 0, 1, 600f)
    val out = GoalController.bandRange(TacticalGoal.OUT, v0, 0, 1, 600f)
    // orbits: from in front of the target (its facing 0, the ship east of it, 900 outside the ring), to each bearing in
    // its frame; after 20 s (the rear: a 1,900 su half circle at 200 su/s) within 12 deg of the bearing and 10 % of the
    // band's range for 5 s
    for ((side, band) in listOf(TacticalGoal.L90 to TacticalGoal.APPROACH, TacticalGoal.R90 to TacticalGoal.APPROACH,
            TacticalGoal.L45 to TacticalGoal.EDGE, TacticalGoal.R45 to TacticalGoal.MID, TacticalGoal.REAR to TacticalGoal.APPROACH,
            TacticalGoal.L90 to TacticalGoal.OUT)) {
        val g = TacticalGoal(band, side, TacticalGoal.AWAY)
        val p = flyGoal(g, 1500f, 0f, 0f, seconds = 25f)
        val want = TacticalGoal.bearingOf(side)
        val r = GoalController.bandRange(band, v0, 0, 1, 600f)
        var worstB = 0f; var worstR = 0f
        for (i in p[0].size - 100 until p[0].size) {
            worstB = maxOf(worstB, abs(shortestRotation(bearingDeg(p[0][i], p[1][i]), want)))
            worstR = maxOf(worstR, abs(hypot(p[0][i], p[1][i]) - r) / r)
        }
        check(worstB <= 12f && worstR <= 0.10f, "goal orbit: ${g.code} holds bearing $want and range ${r.toInt()}") {
            "worst bearing off $worstB, range off ${worstR * 100} %" }
    }
    // the orbit is in the target's frame: a target facing north puts "left 90" west of it
    run {
        val p = flyGoal(TacticalGoal(TacticalGoal.APPROACH, TacticalGoal.L90), 0f, 1500f, 90f)
        val b = bearingDeg(p[0].last(), p[1].last())
        check(abs(shortestRotation(b, 180f)) <= 12f, "goal orbit: bearings in the target's frame (facing north: left is west)") { "$b" }
    }
    // the orbit goes round, not through: the ship never comes closer than 85 % of the ring on its way to the rear
    run {
        val p = flyGoal(TacticalGoal(TacticalGoal.APPROACH, TacticalGoal.REAR), 650f, 0f, 0f)
        var closest = Float.MAX_VALUE
        for (i in p[0].indices) closest = min(closest, hypot(p[0][i], p[1][i]))
        check(closest >= 0.85f * 600f, "goal orbit: to the rear round the ring, not across the target") { "closest $closest" }
    }
    // range bands straight in: from far, the band's range held over the last 5 s within 15 % (CAT's press: it strafes
    // round the ring, Tuning.strafeBand)
    for (band in listOf(TacticalGoal.APPROACH, TacticalGoal.MID, TacticalGoal.EDGE)) {
        val p = flyGoal(TacticalGoal(band), 2500f, 400f, 0f)
        val r = GoalController.bandRange(band, v0, 0, 1, 600f)
        var worst = 0f
        for (i in p[0].size - 100 until p[0].size) worst = maxOf(worst, abs(hypot(p[0][i], p[1][i]) - r) / r)
        check(worst <= 0.15f, "goal band: ${TacticalGoal(band).code} straight in holds range ${r.toInt()}") { "off ${worst * 100} %" }
    }
    // disengage away: from inside the target's reach, straight out (the first 2 s radial) and out of reach after
    run {
        val p = flyGoal(TacticalGoal(TacticalGoal.OUT, TacticalGoal.DIRECT, TacticalGoal.AWAY), 400f, 300f, 0f, seconds = 10f)
        val k = (2f / DT).toInt()
        val dx = p[0][k] - 400f; val dy = p[1][k] - 300f
        val cos = (dx * 0.8f + dy * 0.6f) / hypot(dx, dy)
        val end = hypot(p[0].last(), p[1].last())
        check(cos > 0.9f && end >= 750f + 50f && end <= out * 1.1f, "goal disengage away: straight out of the target's reach") {
            "cos $cos end $end out $out" }
    }
    // disengage toward allies (CAT's retreat field): out of reach, and nearer the ally than going straight away
    run {
        val ally = floatArrayOf(0f, 3500f)
        val pa = flyGoal(TacticalGoal(TacticalGoal.OUT, TacticalGoal.DIRECT, TacticalGoal.ALLIES), 500f, 0f, 0f, 15f, ally)
        val pw = flyGoal(TacticalGoal(TacticalGoal.OUT, TacticalGoal.DIRECT, TacticalGoal.AWAY), 500f, 0f, 0f, 15f, ally)
        val endA = hypot(pa[0].last(), pa[1].last())
        val toAllyA = hypot(pa[0].last() - ally[0], pa[1].last() - ally[1])
        val toAllyW = hypot(pw[0].last() - ally[0], pw[1].last() - ally[1])
        check(endA >= 750f + 50f && toAllyA < toAllyW, "goal disengage allies: out of reach, toward the ally") {
            "end $endA to ally $toAllyA vs away $toAllyW" }
    }
    check(edge < out, "goal bands: edge inside out")
}

private fun facingShip(): FacingShip = FacingShip(8, 8).apply { radius = 50f; maxTurnRate = 1000f; turnAccel = 10000f }

private fun goalFacingTests() {
    // nose: CAT's facing scorer
    run {
        val a = facingShip(); a.addWeapon(0f, 20f, 100f, 800f, 30f, 1000f)
        val b = facingShip(); b.addWeapon(0f, 20f, 100f, 800f, 30f, 1000f)
        val h = GoalFacing.heading(TacticalGoal.NOSE, a, 0f, 0f, 0f, 0f, 30f, 1, 800f, 600f, 0f, 0f, 50f, true)
        val ref = Facing.choose(b, 0f, 0f, 0f, 0f, 30f, 1, 800f, 600f, 0f, 0f, 50f)
        check(h == ref, "goal facing nose: CAT's facing choice") { "$h vs $ref" }
    }
    // broadside left / right: the target on that side's weapons; without side weapons: nose
    run {
        val s = facingShip()
        s.addWeapon(90f, 60f, 300f, 800f, 30f, 1000f); s.addWeapon(-90f, 60f, 100f, 800f, 30f, 1000f); s.addWeapon(0f, 10f, 50f, 800f, 30f, 1000f)
        val l = GoalFacing.heading(TacticalGoal.BROAD_L, s, 0f, 0f, 0f, 0f, 0f, 1, 800f, 0f, 0f, 0f, 50f, true)
        val r = GoalFacing.heading(TacticalGoal.BROAD_R, s, 0f, 0f, 0f, 0f, 0f, 1, 800f, 0f, 0f, 0f, 50f, true)
        check(abs(shortestRotation(l, -90f)) < 0.5f && abs(shortestRotation(r, 90f)) < 0.5f,
            "goal facing broadside: the target on the left / right side-arc weapons") { "$l $r" }
        val n = facingShip(); n.addWeapon(0f, 30f, 100f, 800f, 30f, 1000f)
        check(!GoalFacing.hasBroadside(n, 1f) && GoalFacing.hasBroadside(s, 1f) && GoalFacing.effective(TacticalGoal.BROAD_L, n) == TacticalGoal.NOSE,
            "goal facing broadside: only with side-arc weapons, else nose")
        // held between choices as an offset from the target's bearing: the target moves north, the side follows
        val held = GoalFacing.heading(TacticalGoal.BROAD_L, s, 0f, 0f, 0f, 0f, l, 1, 0f, 800f, 0f, 0f, 50f, false)
        check(abs(shortestRotation(held, 0f)) < 0.5f, "goal facing: held as an offset from the target's bearing") { "$held" }
    }
    // shield toward the main threat (front shield, offset 0): the shield on the dps-weighted fire, not on the target
    run {
        val s = facingShip(); s.addWeapon(0f, 120f, 100f, 800f, 30f, 1000f)
        s.frontShield = true; s.shieldArc = 90f
        s.addThreat(90f, 300f); s.addThreat(60f, 100f)
        val h = GoalFacing.heading(TacticalGoal.SHIELD, s, 0f, 0f, 0f, 0f, 0f, 1, 800f, 0f, 0f, 0f, 50f, true)
        check(h in 80f..86f, "goal facing shield: the front shield centred on the incoming fire") { "$h" }
        val o = facingShip(); o.addWeapon(0f, 120f, 100f, 800f, 30f, 1000f); o.addThreat(90f, 300f)
        check(GoalFacing.effective(TacticalGoal.SHIELD, o) == TacticalGoal.NOSE, "goal facing shield: omni / no shield -> nose")
    }
}

private fun goalFireTests() {
    check(!FireHold.held(TacticalGoal.FIRE_ALL, false, 100f, 2f) && FireHold.held(TacticalGoal.FIRE_HOLD, false, 100f, 0.5f) &&
        !FireHold.held(TacticalGoal.FIRE_HOLD, true, 100f, 2f) && !FireHold.held(TacticalGoal.FIRE_HOLD, false, 0f, 0f),
        "goal fire: hold fire holds every flux-using weapon, not PD, not flux-free ones")
    check(FireHold.held(TacticalGoal.FIRE_HOLD_FLUX, false, 100f, 1.2f) && !FireHold.held(TacticalGoal.FIRE_HOLD_FLUX, false, 100f, 0.6f) &&
        !FireHold.held(TacticalGoal.FIRE_HOLD_FLUX, false, 100f, -1f), "goal fire: hold flux-expensive by spec flux per damage (unknown: fires)")
}

private fun goalShieldTests() {
    check(CatShield.window(0.5f, TacticalGoal.SHIELD_DEFAULT) == CatShield.window(0.5f) &&
        CatShield.held(true, 0.3f, TacticalGoal.SHIELD_DEFAULT) == CatShield.held(true, 0.3f) &&
        CatShield.pad(TacticalGoal.SHIELD_DEFAULT) == Tuning.threatPad, "goal shield: the default posture is CAT's rule")
    check(CatShield.window(0.5f, TacticalGoal.SHIELD_AGGRESSIVE) < CatShield.window(0.5f) &&
        CatShield.window(0.5f, TacticalGoal.SHIELD_CONSERVATIVE) > CatShield.window(0.5f) &&
        CatShield.pad(TacticalGoal.SHIELD_AGGRESSIVE) < Tuning.threatPad && CatShield.pad(TacticalGoal.SHIELD_CONSERVATIVE) > Tuning.threatPad &&
        !CatShield.held(true, 0.4f, TacticalGoal.SHIELD_AGGRESSIVE) && CatShield.held(true, 1.2f, TacticalGoal.SHIELD_CONSERVATIVE),
        "goal shield: aggressive raises later and drops sooner, conservative the other way")
}

private fun goalDefense(id: String, owner: Int, shield: ShieldKind, hull: Float) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = shield, shieldArc = 360f, shieldOffset = 0f, shieldOn = false,
    shieldActiveArc = 0f, unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f,
    shieldDamageTakenMult = 1f, shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 100000f, dissipation = 0f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hull, maxHull = hull,
    modules = emptyList(), owner = owner, system = null,
)

private fun goalGun(damage: Float, flux: Float, slot: Float = 0f, arc: Float = 360f, fluxPerDam: Float = -1f) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = slot, arc = arc, turnRate = 360f, angle = slot, range = 700f,
    mode = FireMode.PROJECTILE, damage = damage, emp = 0f, kind = DamageKind.ENERGY, softFlux = true,
    chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f, fluxCost = flux,
    phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = -1, maxAmmo = 0,
    ammoPerSecond = 0f, reloadSize = 0f, speed = 1_000_000f, spread = 0f, conservative = false, noAim = false,
    missile = null, sustainedDps = damage, lessVsShields = false, specFluxPerDam = fluxPerDam,
)

/** CAT frigate P west of a parked, unarmed, shieldless E1 (facing west, at P) in reach; [pGun] P's gun. */
private fun goalSnap(pGun: SimWeapon, steps: Int = 200, pShield: ShieldKind = ShieldKind.NONE, e1Gun: SimWeapon? = null): Snapshot {
    val ships = listOf(ship("P", 0, x = 0f, y = 0f, facing = 0f, gunReach = 700f, maxTurn = 90f, turnAccel = 180f),
        ship("E1", 1, x = 650f, y = 0f, facing = 180f, maxSpeed = 0f))
    val defs = mapOf("P" to goalDefense("P", 0, pShield, 100000f), "E1" to goalDefense("E1", 1, ShieldKind.NONE, 100000f))
    val shooters = listOf(SimShooter("P", 0, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, listOf(pGun))) +
        (if (e1Gun != null) listOf(SimShooter("E1", 1, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, listOf(e1Gun))) else emptyList())
    return Snapshot(0f, ships, SimParams(steps), emptyMap(), emptyMap(), DamageInputs(shooters, emptyList(), emptyList(), defs), setOf("P"))
}

private fun goalSimTests() {
    val snap = goalSnap(goalGun(100f, 10f))
    fun run(p: CatPolicy, s: Snapshot = snap) = VanillaSim(s, VanillaSimParams(), catPolicy = p).run()
    fun same(a: Map<String, VanillaSim.Result>, b: Map<String, VanillaSim.Result>) =
        a["P"]!!.timeline.x.contentEquals(b["P"]!!.timeline.x) && a["P"]!!.timeline.y.contentEquals(b["P"]!!.timeline.y) &&
            a["P"]!!.timeline.facing.contentEquals(b["P"]!!.timeline.facing) && a["E1"]!!.outcome!!.hullLost.contentEquals(b["E1"]!!.outcome!!.hullLost)
    val base = run(CatPolicy())
    // the goal controller without a goal, and with today's press as a goal: the same run as CAT's steering
    check(same(base, run(CatPolicy(controller = GoalController))), "goal sim: the goal controller without goals = CAT's steering")
    check(same(base, run(CatPolicy(controller = GoalController, goals = mapOf("P" to TacticalGoal(TacticalGoal.APPROACH))))),
        "goal sim: the approach band straight in = CAT's press")
    // goals are ignored by CAT's steering
    check(same(base, run(CatPolicy(goals = mapOf("P" to TacticalGoal(TacticalGoal.OUT, fire = TacticalGoal.FIRE_HOLD))))),
        "goal sim: CAT's steering ignores goals")
    // fire discipline: hold fire -> nothing lands on E1; hold flux-expensive by the spec's flux per damage
    fun dealt(r: Map<String, VanillaSim.Result>) = r["E1"]!!.outcome!!.hullLost.last()
    val held = run(CatPolicy(controller = GoalController, goals = mapOf("P" to TacticalGoal(TacticalGoal.APPROACH, fire = TacticalGoal.FIRE_HOLD))))
    check(dealt(base) > 0f && dealt(held) == 0f, "goal sim: hold fire fires nothing") { "${dealt(base)} ${dealt(held)}" }
    val fluxy = goalSnap(goalGun(100f, 10f, fluxPerDam = 1.5f)); val cheap = goalSnap(goalGun(100f, 10f, fluxPerDam = 0.5f))
    val hf = TacticalGoal(TacticalGoal.APPROACH, fire = TacticalGoal.FIRE_HOLD_FLUX)
    check(dealt(run(CatPolicy(controller = GoalController, goals = mapOf("P" to hf)), fluxy)) == 0f &&
        dealt(run(CatPolicy(controller = GoalController, goals = mapOf("P" to hf)), cheap)) > 0f,
        "goal sim: hold flux-expensive holds the fluxy gun, fires the cheap one")
    // movement: orbit to E1's left (its facing west: left is south) at the approach range
    run {
        val r = run(CatPolicy(controller = GoalController, goals = mapOf("P" to TacticalGoal(TacticalGoal.APPROACH, TacticalGoal.L90))))
        val t = r["P"]!!.timeline; val k = t.steps - 1
        val b = bearingDeg(t.x[k] - 650f, t.y[k])
        val d = hypot(t.x[k] - 650f, t.y[k])
        val approach = org.starficz.combataitweaks.sim.motion.Pursuit.approachDistance(snap.ships[0], 50f)
        check(abs(shortestRotation(b, 270f)) <= 20f && abs(d - approach) <= 0.2f * approach,
            "goal sim: orbit left 90 in the target's frame at the approach range") { "bearing $b dist $d approach $approach" }
    }
    // facing: broadside left with a left-side gun turns the target onto it
    run {
        val s = goalSnap(goalGun(100f, 10f, slot = 90f, arc = 60f))
        val r = run(CatPolicy(controller = GoalController, goals = mapOf("P" to TacticalGoal(TacticalGoal.EDGE, face = TacticalGoal.BROAD_L))), s)
        val t = r["P"]!!.timeline; val k = t.steps - 1
        val bearing = bearingDeg(650f - t.x[k], -t.y[k])
        check(abs(shortestRotation(t.facing[k], bearing - 90f)) <= 10f, "goal sim: broadside left puts the target on the left gun") {
            "facing ${t.facing[k]} bearing $bearing" }
    }
    // shield posture: under the same fire, aggressive keeps the shield up less than conservative
    run {
        val s = goalSnap(goalGun(100f, 10f), pShield = ShieldKind.OMNI, e1Gun = goalGun(50f, 0f))
        fun upShare(p: Int): Float {
            val r = run(CatPolicy(controller = GoalController, goals = mapOf("P" to TacticalGoal(TacticalGoal.APPROACH, shield = p))), s)
            val up = r["P"]!!.outcome!!.shieldUp
            return up.count { it }.toFloat() / up.size
        }
        val a = upShare(TacticalGoal.SHIELD_AGGRESSIVE); val d = upShare(TacticalGoal.SHIELD_DEFAULT); val c = upShare(TacticalGoal.SHIELD_CONSERVATIVE)
        check(a < d && d < c, "goal sim: shield posture aggressive < CAT's < conservative shield-up time") { "$a $d $c" }
    }
}
