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
    val g = TacticalGoal(TacticalGoal.EDGE, TacticalGoal.FLANK_R, TacticalGoal.ALLIES, TacticalGoal.BROAD_R, TacticalGoal.FIRE_EFFICIENT,
        TacticalGoal.SHIELD_CONSERVATIVE, "ship_12-ab")
    check(TacticalGoal.parse(g.code) == g && TacticalGoal.parse(g.code)?.ally == "ship_12-ab" &&
        TacticalGoal.parse("b-1s0d0f-1w0p0")?.band == TacticalGoal.NONE && TacticalGoal.parse("b0s2d0f-1w0p0")?.ally == null &&
        TacticalGoal.parse("press") == null, "goal: the code reads back, with the flank's ally") { g.code }
    check(TacticalGoal.MOVES.size == 19 && TacticalGoal.MOVES.toSet().size == 19 && TacticalGoal.MOVES.none { it.side == TacticalGoal.AUTO && it.band != TacticalGoal.OUT },
        "goal: 19 movement goals (§4.1: bands x none / strafe left / right, flanks, disengage)")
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
    if (ally != null) { val k = v.add(ally[0], ally[1], 0f, 0f, 50f, 0, 1); v.field(k, 850f, w, 0f, true, 1f, 0f) }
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
private fun flyGoal(goal: TacticalGoal, sx: Float, sy: Float, tf: Float, seconds: Float = 20f, ally: FloatArray? = null,
                    namedAlly: Boolean = true): Array<FloatArray> {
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
            inp.intent.ally = if (ally != null && namedAlly) 2 else -1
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
    // strafe left / right (lateral motion to dodge, a direction): from on the ring, it keeps moving round the target
    // that way at the band's range, at least half its top speed sideways on average; none: it holds its bearing
    for ((side, sign) in listOf(TacticalGoal.STRAFE_L to 1f, TacticalGoal.STRAFE_R to -1f, TacticalGoal.STILL to 0f)) {
        val g = TacticalGoal(TacticalGoal.APPROACH, side)
        val p = flyGoal(g, 600f, 0f, 0f, seconds = 15f)
        var vt = 0f; var worstR = 0f; var nT = 0
        for (i in 100 until p[0].size) {
            val vx = (p[0][i] - p[0][i - 1]) / DT; val vy = (p[1][i] - p[1][i - 1]) / DT
            val r = hypot(p[0][i], p[1][i])
            vt += (vx * -p[1][i] + vy * p[0][i]) / r; nT++
            worstR = maxOf(worstR, abs(r - 600f) / 600f)
        }
        vt /= nT
        val ok = if (sign == 0f) abs(vt) < 15f && abs(bearingDeg(p[0].last(), p[1].last())) < 5f else vt * sign > 100f
        check(ok && worstR <= 0.15f, "goal lateral: ${g.code} (${if (sign > 0f) "left" else if (sign < 0f) "right" else "none"}) at the band's range") {
            "tangential $vt su/s, range off ${worstR * 100} %" }
    }
    // flank with an ally (parked south of the target, bearing -90): left of its line is east (0), right is west (180);
    // from north of the target, reached and held within 12 deg for the last 5 s at the band's range
    val allySouth = floatArrayOf(0f, -1500f)
    for ((side, want) in listOf(TacticalGoal.FLANK_L to 0f, TacticalGoal.FLANK_R to 180f)) {
        for (band in listOf(TacticalGoal.APPROACH, TacticalGoal.EDGE)) {
            val g = TacticalGoal(band, side)
            val p = flyGoal(g, 0f, 1500f, 0f, seconds = 25f, ally = allySouth)
            val r = GoalController.bandRange(band, v0, 0, 1, 600f)
            var worstB = 0f; var worstR = 0f
            for (i in p[0].size - 100 until p[0].size) {
                worstB = maxOf(worstB, abs(shortestRotation(bearingDeg(p[0][i], p[1][i]), want)))
                worstR = maxOf(worstR, abs(hypot(p[0][i], p[1][i]) - r) / r)
            }
            check(worstB <= 12f && worstR <= 0.10f, "goal flank: ${g.code} 90 deg off the ally's line ($want) at range ${r.toInt()}") {
                "worst bearing off $worstB, range off ${worstR * 100} %" }
        }
    }
    // the flank's ally by default: the nearest ally on the same target (none named)
    run {
        val p = flyGoal(TacticalGoal(TacticalGoal.APPROACH, TacticalGoal.FLANK_L), 0f, 1500f, 0f, seconds = 25f, ally = allySouth, namedAlly = false)
        check(abs(shortestRotation(bearingDeg(p[0].last(), p[1].last()), 0f)) <= 12f, "goal flank: no ally named -> the nearest on the target")
        val v = goalView(0f, 1500f, 0f, 0f, 0f, allySouth)
        val c = IntArray(2)
        check(GoalController.allyCandidates(v, 0, 1, 2, c) == 1 && c[0] == 2 && GoalController.autoAlly(v, 0, 1) == 2 &&
            GoalController.flankBearing(v, 0, 1, -1, true).isNaN(), "goal flank: the ally candidates (same side, same target, in range)")
    }
    // the flank goes round, not through: from just east of the target to the west side of an ally's line, never closer
    // than 85 % of the ring
    run {
        val p = flyGoal(TacticalGoal(TacticalGoal.APPROACH, TacticalGoal.FLANK_R), 650f, 0f, 0f, ally = allySouth)
        var closest = Float.MAX_VALUE
        for (i in p[0].indices) closest = min(closest, hypot(p[0][i], p[1][i]))
        check(closest >= 0.85f * 600f, "goal flank: round the ring, not across the target") { "closest $closest" }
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
        val p = flyGoal(TacticalGoal(TacticalGoal.OUT, TacticalGoal.AUTO, TacticalGoal.AWAY), 400f, 300f, 0f, seconds = 10f)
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
        val pa = flyGoal(TacticalGoal(TacticalGoal.OUT, TacticalGoal.AUTO, TacticalGoal.ALLIES), 500f, 0f, 0f, 15f, ally)
        val pw = flyGoal(TacticalGoal(TacticalGoal.OUT, TacticalGoal.AUTO, TacticalGoal.AWAY), 500f, 0f, 0f, 15f, ally)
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
    check(!FireHold.held(TacticalGoal.FIRE_ALL, false, 100f, false) && FireHold.held(TacticalGoal.FIRE_HOLD, false, 100f, true) &&
        !FireHold.held(TacticalGoal.FIRE_HOLD, true, 100f, false) && !FireHold.held(TacticalGoal.FIRE_HOLD, false, 0f, false),
        "goal fire: hold fire holds every flux-using weapon, not PD, not flux-free ones")
    check(FireHold.held(TacticalGoal.FIRE_EFFICIENT, false, 100f, false) && !FireHold.held(TacticalGoal.FIRE_EFFICIENT, false, 100f, true) &&
        !FireHold.held(TacticalGoal.FIRE_EFFICIENT, true, 100f, false) && !FireHold.held(TacticalGoal.FIRE_EFFICIENT, false, 0f, false),
        "goal fire: efficient holds only the inefficient flux-using weapons")
    // against a shield: shield flux raised per own flux (kinetic x2 on a 1-flux-per-damage shield, at 1 flux per damage: 2)
    check(FireHold.efficient(1f, false, true, 2f) && !FireHold.efficient(1.5f, false, true, 1f) && FireHold.efficient(0.5f, false, true, 0.5f) &&
        !FireHold.efficient(1f, false, true, 0.25f), "goal fire efficient: on shields, enemy flux raised over own flux >= 1")
    // against hull / armor: damage per own flux; phased: nothing lands; unknown cost: fires
    check(FireHold.efficient(0.8f, false, false, 0.25f) && !FireHold.efficient(1.2f, false, false, 2f) && !FireHold.efficient(0.5f, true, false, 2f) &&
        FireHold.efficient(-1f, false, true, 0f), "goal fire efficient: on hull damage per flux >= 1, phased never, unknown cost fires")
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
    // efficient on E1's hull (shieldless): 1.5 flux per damage is held, 0.5 fires
    val fluxy = goalSnap(goalGun(100f, 10f, fluxPerDam = 1.5f)); val cheap = goalSnap(goalGun(100f, 10f, fluxPerDam = 0.5f))
    val ef = TacticalGoal(TacticalGoal.APPROACH, fire = TacticalGoal.FIRE_EFFICIENT)
    check(dealt(run(CatPolicy(controller = GoalController, goals = mapOf("P" to ef)), fluxy)) == 0f &&
        dealt(run(CatPolicy(controller = GoalController, goals = mapOf("P" to ef)), cheap)) == dealt(run(CatPolicy(), cheap)),
        "goal sim: efficient holds the gun that costs more flux than its hull damage, fires the cheap one as all-fire")
    // movement: flank with ally Q (a parked CAT ship south of E1): from north of E1 to east of it (left of Q's line)
    run {
        val base = goalSnap(goalGun(100f, 10f))
        val ships = base.ships.map { if (it.id == "P") ship("P", 0, x = 650f, y = 700f, facing = -90f, gunReach = 700f) else it } +
            ship("Q", 0, x = 650f, y = -700f, facing = 90f, maxSpeed = 0f, accel = 0f, decel = 0f)
        val s2 = Snapshot(0f, ships, base.params, emptyMap(), emptyMap(), base.inputs, setOf("P", "Q"))
        val r = run(CatPolicy(controller = GoalController, goals = mapOf("P" to TacticalGoal(TacticalGoal.APPROACH, TacticalGoal.FLANK_L, ally = "Q"))), s2)
        val t = r["P"]!!.timeline; val k = t.steps - 1
        val b = bearingDeg(t.x[k] - 650f, t.y[k])
        val d = hypot(t.x[k] - 650f, t.y[k])
        val approach = org.starficz.combataitweaks.sim.motion.Pursuit.approachDistance(s2.ships[0], 50f)
        check(abs(shortestRotation(b, 0f)) <= 20f && abs(d - approach) <= 0.2f * approach,
            "goal sim: flank left of the ally's line (east of E1) at the approach range") { "bearing $b dist $d approach $approach" }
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
