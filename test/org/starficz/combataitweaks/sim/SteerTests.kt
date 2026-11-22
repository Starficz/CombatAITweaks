package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.Steer
import org.starficz.combataitweaks.plan.SteerMode
import org.starficz.combataitweaks.plan.SteerView
import kotlin.math.abs
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.motion.*

// Unit tests for v3's steering (docs/v3-design.md §6).

internal fun steerTests() {
    steerLeadTests()
    steerInterpTests()
    val out = FloatArray(3)

    // a retreating ally's path: a ship holding at its goal right in it steps aside (no collision within the look-ahead)
    run {
        val v = SteerView(8)
        val me = v.add(700f, 0f, 0f, 0f, 50f, 0)
        val ally = v.add(0f, 0f, 200f, 0f, 50f, 0)
        val enemy = v.add(700f, 3000f, 0f, 0f, 50f, 1)
        v.retreating[ally] = true
        Steer.velocity(v, me, SteerMode.ADVANCE, enemy, 3000f, 150f, out)
        check(abs(out[1]) > 30f, "steer: steps out of a retreating ally's path") { "v=(${out[0]}, ${out[1]})" }
    }

    // advancing on a target far to the east: full speed east, facing it
    run {
        val v = SteerView(8)
        val me = v.add(0f, 0f, 0f, 0f, 50f, 0)
        val t = v.add(3000f, 0f, 0f, 0f, 50f, 1)
        v.target[me] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(out[0] > 140f && abs(out[1]) < 20f, "steer: advance closes on the target") { "v=(${out[0]}, ${out[1]})" }
        near(out[2], 0f, 1f, "steer: advance faces the target")
    }

    // a wreck (an obstacle) dead ahead: goes around it, not through it
    run {
        val v = SteerView(8)
        val me = v.add(0f, 0f, 0f, 0f, 50f, 0)
        val t = v.add(3000f, 0f, 0f, 0f, 50f, 1)
        v.add(200f, 0f, 0f, 0f, 80f, SteerView.OBSTACLE)
        v.target[me] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(abs(out[1]) > 20f, "steer: a wreck ahead is steered around") { "v=(${out[0]}, ${out[1]})" }
    }

    // retreating with an asteroid close by and an enemy to the east: flees the enemy, not the asteroid
    run {
        val v = SteerView(8)
        val me = v.add(0f, 0f, 0f, 0f, 50f, 0)
        v.add(1000f, 0f, 0f, 0f, 50f, 1)
        v.add(0f, 400f, 0f, 0f, 60f, SteerView.OBSTACLE)
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[0] < -100f, "steer: a retreat runs from the enemy, not from an asteroid") { "v=(${out[0]}, ${out[1]})" }
        near(out[2], 0f, 1f, "steer: a retreat faces the enemy, not the asteroid")
    }

    // already on the range ring: without strafing it stays roughly put; with it, it moves along the ring
    run {
        val v = SteerView(8)
        val me = v.add(2300f, 0f, 0f, 0f, 50f, 0)
        val t = v.add(3000f, 0f, 0f, 0f, 50f, 1)
        v.target[me] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(abs(out[1]) > 60f && abs(out[0]) < 60f, "steer strafe: on the ring it strafes sideways") { "v=(${out[0]}, ${out[1]})" }
        near(out[2], 0f, 1f, "steer strafe: still faces the target")
        // already strafing clockwise (-y here): keeps that way
        v.vy[me] = -80f
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(out[1] < -60f, "steer strafe: keeps strafing the way it goes") { "v=(${out[0]}, ${out[1]})" }
        v.vy[me] = 80f
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(out[1] > 60f, "steer strafe: either way") { "v=(${out[0]}, ${out[1]})" }
    }

    // strafing picks the side away from an ally near the target, and flips when that side is blocked
    run {
        val v = SteerView(8)
        val me = v.add(2300f, 0f, 0f, 0f, 50f, 0)
        val t = v.add(3000f, 0f, 0f, 0f, 50f, 1)
        v.add(2350f, 600f, 0f, 0f, 50f, 0)   // an ally on the +y side
        v.target[me] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(out[1] < -60f, "steer strafe: goes the side away from an ally") { "v=(${out[0]}, ${out[1]})" }
        val v2 = SteerView(8)
        val me2 = v2.add(2300f, 0f, 0f, 0f, 50f, 0)
        val t2 = v2.add(3000f, 0f, 0f, 0f, 50f, 1)
        v2.add(2330f, -140f, 0f, 0f, 60f, SteerView.OBSTACLE)   // a wreck right on the clockwise side
        v2.target[me2] = t2
        v2.vy[me2] = -30f   // heading clockwise, into it
        Steer.velocity(v2, me2, SteerMode.ADVANCE, t2, 700f, 150f, out)
        check(out[1] > 20f, "steer strafe: blocked one way, it strafes the other") { "v=(${out[0]}, ${out[1]})" }
    }

    // far from the ring: no strafing, a straight approach
    run {
        check(Steer.strafeWeight(3000f, 700f) == 0f, "steer strafe: none far off the ring")
        check(Steer.strafeWeight(760f, 700f) == 1f, "steer strafe: full on the ring")
        val w = Steer.strafeWeight(1000f, 700f)
        check(w > 0f && w < 1f, "steer strafe: fades in near the ring") { "w=$w" }
    }

    // an ally parked dead ahead: goes around it, not through it
    run {
        val v = SteerView(8)
        val me = v.add(0f, 0f, 0f, 0f, 100f, 0)
        v.add(300f, 0f, 0f, 0f, 100f, 0)
        val t = v.add(3000f, 0f, 0f, 0f, 50f, 1)
        v.target[me] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(abs(out[1]) > 40f, "steer: sidesteps an ally in the way") { "v=(${out[0]}, ${out[1]})" }
        check(out[0] >= -20f, "steer: still heads toward the target while sidestepping") { "v=(${out[0]}, ${out[1]})" }
    }

    // an ally firing east at y = 0 from behind us: we leave its line of fire
    run {
        val v = SteerView(8)
        val me = v.add(1500f, 0f, 0f, 0f, 60f, 0)
        val ally = v.add(0f, 0f, 0f, 0f, 60f, 0)
        val t = v.add(3000f, 0f, 0f, 0f, 60f, 1)
        v.target[me] = t; v.target[ally] = t
        val clear = Steer.score(v, me, 0f, 150f, 3000f, 0f)
        val blocking = Steer.score(v, me, 0f, 0f, 3000f, 0f)
        check(clear > blocking, "steer: stepping out of an ally's line of fire is worth the detour") {
            "clear $clear, blocking $blocking" }
    }

    // retreating: away from the enemies, facing the nearest
    run {
        val v = SteerView(8)
        val me = v.add(0f, 0f, 0f, 0f, 50f, 0)
        v.add(1000f, 0f, 0f, 0f, 50f, 1)
        v.add(1200f, 300f, 0f, 0f, 50f, 1)
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[0] < -100f, "steer: retreat moves away from the enemies") { "v=(${out[0]}, ${out[1]})" }
        near(abs(out[2]), 0f, 1f, "steer: retreat faces the nearest enemy")
    }

    // a head-on enemy rushing in: a candidate on a collision course scores below a clear one
    run {
        val v = SteerView(8)
        val me = v.add(0f, 0f, 0f, 0f, 50f, 0)
        v.add(400f, 0f, -200f, 0f, 50f, 1)
        val into = Steer.score(v, me, 150f, 0f, 3000f, 0f)
        val aside = Steer.score(v, me, 0f, 150f, 3000f, 0f)
        check(aside > into, "steer: a collision ranks below a clear path") { "into $into, aside $aside" }
    }

    // the retreat field (RetreatField ported to v3): leaves an enemy's reach, holds once beyond the buffer
    run {
        val v = SteerView(8)
        val me = v.add(-500f, 0f, 0f, 0f, 50f, 0)
        val e = v.add(0f, 0f, 0f, 0f, 50f, 1)
        v.retreating[me] = true
        v.field(me, 650f, 2f, 300f, false, 1f, 0f)
        v.field(e, 650f, 2f, 300f, true, 1f, 0f)
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[0] < -140f && abs(out[1]) < 20f, "steer field: a retreat inside an enemy's reach heads straight out") { "v=(${out[0]}, ${out[1]})" }
        near(out[2], 0f, 1f, "steer field: a retreat faces the enemy")
        v.x[me] = -1500f   // reach 650 + radius 50 + closing 300 = 1,000: beyond the buffer
        check(Steer.beyondBuffer(v, me), "steer field: 1,500 out is beyond the buffer")
        Tuning.set("retreatFlank", 0f)
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(abs(out[0]) < 1f && abs(out[1]) < 1f, "steer field: beyond the buffer it holds (retreatFlank=0)") { "v=(${out[0]}, ${out[1]})" }
        Tuning.reset()
    }

    // retreating toward allies (Tuning.retreatToAllies): no pull within the comfort distance, a pull beyond it; a lone
    // ship beyond the enemy's reach heads home instead of holding; the pull never drags it into an enemy's reach
    run {
        val v = SteerView(8)
        val me = v.add(-1500f, 0f, 0f, 0f, 50f, 0)
        val e = v.add(0f, 0f, 0f, 0f, 50f, 1)
        val ally = v.add(-1500f, 6000f, 0f, 0f, 80f, 0)
        v.retreating[me] = true
        v.field(me, 650f, 2f, 300f, false, 1f, 0f)
        v.field(e, 650f, 2f, 300f, true, 1f, 0f)
        v.field(ally, 650f, 2f, 300f, true, 1f, 0f)
        near(Steer.allyPull(v, me, -1500f, 6000f - 1000f), 0f, 1e-6f, "steer field: no ally pull within the comfort distance")
        near(Steer.allyPull(v, me, -1500f, 0f), Tuning.retreatAllyPull * (6000f - Tuning.retreatAllyComfort) / 1000f, 1e-3f,
            "steer field: the ally pull grows past the comfort distance")
        check(Steer.beyondBuffer(v, me), "steer field: the lone ship is beyond the enemy's buffer")
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[1] > 100f, "steer field: a lone ship beyond the buffer heads for its allies, not holding") { "v=(${out[0]}, ${out[1]})" }
        v.y[ally] = 1500f   // an ally within the comfort distance: holds with retreatFlank=0
        Tuning.set("retreatFlank", 0f)
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(abs(out[0]) < 1f && abs(out[1]) < 1f, "steer field: near an ally, beyond the buffer, it holds (retreatFlank=0)") { "v=(${out[0]}, ${out[1]})" }
        Tuning.set("retreatFlank", 1f)
        // inside the enemy's reach with the allies far beyond the enemy: it still leaves the reach first
        v.x[me] = -500f; v.x[ally] = 6000f; v.y[ally] = 0f
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[0] < -100f, "steer field: the ally pull doesn't drag a retreat through the enemy's reach") { "v=(${out[0]}, ${out[1]})" }
        Tuning.set("retreatToAllies", 0f); Tuning.set("retreatFlank", 0f)
        v.x[me] = -1500f; v.x[ally] = -1500f; v.y[ally] = 6000f
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(abs(out[0]) < 1f && abs(out[1]) < 1f, "steer field: switched off, the lone ship holds as before") { "v=(${out[0]}, ${out[1]})" }
        Tuning.reset()
    }

    // an enemy's guns don't count behind an ally in their way, but do beside it
    run {
        val v = SteerView(8)
        val me = v.add(-700f, 0f, 0f, 0f, 50f, 0)
        val ally = v.add(-300f, 0f, 0f, 0f, 80f, 0)
        val e = v.add(0f, 0f, 0f, 0f, 50f, 1)
        v.field(me, 650f, 1f, 2000f, false, 1f, 0f)
        v.field(ally, 650f, 1f, 2000f, true, 1f, 0f)
        v.field(e, 650f, 1f, 2000f, true, 1f, 0f)
        val behind = Steer.fieldValue(v, me, -700f, 0f)
        val beside = Steer.fieldValue(v, me, 0f, -700f)
        near(behind, 1e-4f * 700f, 1e-3f, "steer field: no pit behind an ally in the enemy's line of fire")
        near(beside, 1e-4f * 700f - 200f / 900f, 1e-3f, "steer field: the full pit beside it")
        v.cover[ally] = false
        near(Steer.fieldValue(v, me, -700f, 0f), Steer.fieldValue(v, me, 0f, -700f), 1e-3f, "steer field: an ally not holding the line shadows nothing")
    }

    // retreating inside an enemy's reach with an ally holding the line off to one side: it slips into the ally's shadow
    run {
        val v = SteerView(8)
        val me = v.add(-500f, 0f, 0f, 0f, 50f, 0)
        val ally = v.add(-300f, -150f, 0f, 0f, 100f, 0)
        val e = v.add(0f, 0f, 0f, 0f, 50f, 1)
        v.retreating[me] = true
        v.field(me, 650f, 1f, 2000f, false, 1f, 0f)
        v.field(ally, 650f, 1f, 2000f, true, 1f, 0f)
        v.field(e, 650f, 1f, 2000f, true, 1f, 0f)
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[1] < -20f, "steer field: a retreat bends into a covering ally's shadow") { "v=(${out[0]}, ${out[1]})" }
    }

    // a moving pack: the ship at the back keeps flying (the crowding cost of n55 froze it)
    run {
        val v = SteerView(8)
        val me = v.add(0f, 0f, 100f, 0f, 50f, 0)
        val ally = v.add(160f, 60f, 100f, 0f, 50f, 0)
        val t = v.add(4000f, 0f, 0f, 0f, 50f, 1)
        v.target[me] = t; v.target[ally] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 1000f, 100f, out)
        check(out[0] > 50f, "steer lane: the ship behind an advancing ally keeps coming") { "v=(${out[0]}, ${out[1]})" }
    }

    // the ship in front, holding near its goal in an advancing ally's lane (off its line of fire), steps further aside
    run {
        val v = SteerView(8)
        val me = v.add(300f, 110f, 0f, 0f, 50f, 0)
        val ally = v.add(0f, 0f, 100f, 0f, 50f, 0)
        val t = v.add(1300f, 110f, 0f, 0f, 50f, 1)
        v.target[me] = t; v.target[ally] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 1000f, 150f, out)
        check(out[1] > 20f, "steer lane: the ship in front steps out of an advancing ally's lane") { "v=(${out[0]}, ${out[1]})" }
    }

    // the map edge: beyond the buffer near an edge, a retreating cruiser moves off it instead of holding
    run {
        val v = SteerView(8)
        val me = v.add(3700f, 0f, 0f, 0f, 80f, 0)
        val e = v.add(2200f, 0f, 0f, 0f, 50f, 1)
        v.retreating[me] = true
        v.field(me, 650f, 3f, 300f, false, 1f, 0f)
        v.field(e, 650f, 2f, 300f, true, 1f, 0f)
        check(Steer.beyondBuffer(v, me), "steer edge: the setup is beyond the buffer")
        Tuning.set("retreatFlank", 0f)
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(abs(out[0]) < 1f && abs(out[1]) < 1f, "steer edge: map size unknown: it holds (retreatFlank=0)") { "v=(${out[0]}, ${out[1]})" }
        Tuning.reset()
        v.halfW = 5000f; v.halfH = 5000f   // 1,300 from the east edge: inside the ramp
        check(Steer.edgePit(v, me, 3700f, 0f) > 0f, "steer edge: 1,300 from the edge is in the pit's ramp")
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[0] < -20f, "steer edge: near the edge it moves off it") { "v=(${out[0]}, ${out[1]})" }
        v.weight[me] = 1f   // a frigate: never flagged by the engine
        near(Steer.edgePit(v, me, 4500f, 0f), 0f, 1e-6f, "steer edge: no pit for frigates")
        v.weight[me] = 4f
        near(Steer.edgePit(v, me, 3000f, 2500f), 1f + org.starficz.combataitweaks.config.Tuning.edgeSlope, 1e-5f,
            "steer edge: a capital 500 inside a corner zone: the full pit + the slope over 500")
        check(Steer.edgePit(v, me, 3500f, 3000f) > Steer.edgePit(v, me, 3000f, 2500f),
            "steer edge: deeper in the zone is deeper in the pit (a way out)")
    }

    // a damaged retreating ship keeps its death explosion's radius from its allies
    run {
        val v = SteerView(8)
        val me = v.add(0f, 0f, 0f, 0f, 50f, 0)
        val ally = v.add(-500f, 0f, 0f, 0f, 50f, 0)
        val e = v.add(700f, 0f, 0f, 0f, 50f, 1)
        v.retreating[me] = true
        v.field(me, 650f, 1f, 300f, false, 1f, 400f)
        v.field(ally, 650f, 1f, 300f, true, 1f, 0f)
        v.field(e, 650f, 1f, 300f, true, 1f, 0f)
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[0] < -140f && abs(out[1]) < 20f, "steer field: healthy, it retreats straight past the ally's side") { "v=(${out[0]}, ${out[1]})" }
        v.field(me, 650f, 1f, 300f, false, 0.2f, 400f)
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(!(out[0] < -140f && abs(out[1]) < 20f), "steer field: damaged, it doesn't run into its explosion's reach of the ally") { "v=(${out[0]}, ${out[1]})" }
    }

    near(Steer.segmentDist2(5f, 3f, 0f, 0f, 10f, 0f), 9f, 1e-3f, "steer: segment distance, middle")
    near(Steer.segmentDist2(-4f, 3f, 0f, 0f, 10f, 0f), 25f, 1e-3f, "steer: segment distance, past an end")
    steerFlankStrafeTests()
}

/** The advance's lead (Steer.leadTime, Tuning.steerLead): the ring centred where a crossing target will be. */
private fun steerLeadTests() {
    val T = org.starficz.combataitweaks.config.Tuning
    // a target 1,400 off crossing at 300 su/s; ring 600, top speed 200: (1400 - 600) / 200 = 4 s, capped at 2 s, so
    // the ring's centre is 600 ahead of it (the 16 sampled headings: the goal's bearing goes from 0 to ~23 deg)
    fun advance(): FloatArray {
        val v = SteerView(8)
        val me = v.add(0f, 0f, 0f, 0f, 50f, 0)
        val t = v.add(1400f, 0f, 0f, 300f, 50f, 1)
        v.target[me] = t
        val out = FloatArray(3)
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 600f, 200f, out)
        return out
    }
    try {
        near(Steer.leadTime(3000f, 600f, 200f, 0f), T.steerLeadCap, 1e-5f, "steer lead: capped at steerLeadCap")
        near(Steer.leadTime(800f, 600f, 200f, 0f), 1f, 1e-5f, "steer lead: the gap over the closing speed")
        near(Steer.leadTime(800f, 600f, 200f, -100f), 2f, 1e-5f, "steer lead: a fleeing target closes slower")
        near(Steer.leadTime(500f, 600f, 200f, 0f), 0f, 0f, "steer lead: none on or inside the ring")
        val led = advance()
        check(led[1] > 20f, "steer lead: a crossing target gets a goal ahead of it (velocity leads it)") { "v=(${led[0]}, ${led[1]})" }
        T.set("steerLead", 0f)
        near(Steer.leadTime(3000f, 600f, 200f, 0f), 0f, 0f, "steer lead off: no lead")
        val old = advance()
        check(abs(old[1]) < 1f && old[0] > 100f, "steer lead off: straight at the target's current position, as before") {
            "v=(${old[0]}, ${old[1]})" }
        check(near2(old[2], led[2]), "steer lead: the facing stays on the target either way")
    } finally {
        T.reset()
    }
}

/** The steering's interpolation between its sampled headings and speeds (Steer.best, Tuning.steerInterp). */
private fun steerInterpTests() {
    val T = org.starficz.combataitweaks.config.Tuning
    val out = FloatArray(3)
    // a target 5,000 off at 10 deg (between the 0 and 22.5 deg samples), far beyond its 700 ring: no strafing
    fun far(obstacle: Boolean): Pair<SteerView, Int> {
        val v = SteerView(8)
        val me = v.add(0f, 0f, 0f, 0f, 50f, 0)
        val a = Math.toRadians(10.0)
        val t = v.add((5000 * kotlin.math.cos(a)).toFloat(), (5000 * kotlin.math.sin(a)).toFloat(), 0f, 0f, 50f, 1)
        if (obstacle) v.add(200f, 30f, 0f, 0f, 80f, SteerView.OBSTACLE)
        v.target[me] = t
        return v to t
    }
    fun heading() = Math.toDegrees(kotlin.math.atan2(out[1].toDouble(), out[0].toDouble())).toFloat()
    try {
        val (v, t) = far(false)
        Steer.velocity(v, 0, SteerMode.ADVANCE, t, 700f, 150f, out)
        val h = heading()
        check(h > 3f && h < 19.5f && abs(h - 10f) < 3f, "steer interp: a goal between two headings gets an in-between heading") { "$h" }
        near(sqrt(out[0] * out[0] + out[1] * out[1]), 150f, 1f, "steer interp: still at full speed toward a far goal")
        T.set("steerInterp", 0f)
        Steer.velocity(v, 0, SteerMode.ADVANCE, t, 700f, 150f, out)
        near(heading(), 0f, 1e-3f, "steer interp off: the nearest sampled heading, as before")
        // off: exactly the best of the 33 samples (standing still, 16 headings x full / half speed), first on a tie
        for (obstacle in listOf(false, true)) {
            val (w, tt) = far(obstacle)
            Steer.velocity(w, 0, SteerMode.ADVANCE, tt, 700f, 150f, out)
            val gx = w.x[tt] - 700f * kotlin.math.cos(Math.toRadians(10.0)).toFloat()
            val gy = w.y[tt] - 700f * kotlin.math.sin(Math.toRadians(10.0)).toFloat()
            var bs = -Float.MAX_VALUE; var bx = 0f; var by = 0f
            for (c in 0..Steer.HEADINGS * 2) {
                var cx = 0f; var cy = 0f
                if (c > 0) {
                    val hh = (c - 1) % Steer.HEADINGS
                    val sp = if (c <= Steer.HEADINGS) 150f else 75f
                    cx = kotlin.math.cos(2.0 * Math.PI * hh / Steer.HEADINGS).toFloat() * sp
                    cy = kotlin.math.sin(2.0 * Math.PI * hh / Steer.HEADINGS).toFloat() * sp
                }
                val sc = Steer.score(w, 0, cx, cy, gx, gy)
                if (sc > bs) { bs = sc; bx = cx; by = cy }
            }
            check(out[0] == bx && out[1] == by, "steer interp off: the old pick exactly (obstacle $obstacle)") {
                "got (${out[0]}, ${out[1]}), best sample ($bx, $by)" }
        }
    } finally {
        T.reset()
    }
}

private fun near2(a: Float, b: Float) = abs(a - b) < 1e-3f || (a.isNaN() && b.isNaN())

/** Full-speed ring strafing, ~1k ally push-out/pull-in flanking, comfort deadband, and forced-slowdown flip. */
private fun steerFlankStrafeTests() {
    val out = FloatArray(3)
    fun spd() = sqrt(out[0] * out[0] + out[1] * out[1])

    // 1. Full-speed utilization on the ring, on a moving target, and on a tight ring (maxSpeed * steerLook > range)
    run {
        val v = SteerView(8)
        val me = v.add(2300f, 0f, 0f, 0f, 50f, 0)
        val t = v.add(3000f, 0f, 0f, 0f, 50f, 1)
        v.target[me] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(spd() >= 142f, "steer strafe: full maxSpeed on stationary ring") { "spd=${spd()}" }

        // moving target
        v.vy[t] = 100f
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(spd() >= 142f, "steer strafe: full maxSpeed chasing moving ring") { "spd=${spd()}" }

        // tight ring (range=250, maxSpeed*steerLook=375 > 250)
        v.x[me] = 2750f; v.vx[t] = 0f; v.vy[t] = 0f
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 250f, 250f, out)
        check(spd() >= 237f, "steer strafe: full maxSpeed even on tight ring") { "spd=${spd()}" }
    }

    // 2. Close ally (< 800 su) overrides existing momentum (vt > strafeKeep) and strafes OUT
    run {
        val v = SteerView(8)
        val me = v.add(2300f, 0f, 0f, 60f, 50f, 0) // moving +y (CCW toward ally)
        val t = v.add(3000f, 0f, 0f, 0f, 50f, 1)
        v.add(2350f, 500f, 0f, 0f, 50f, 0)         // close ally on +y side (~502 su < 800)
        v.target[me] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(out[1] < -60f, "steer flank: close ally overrides momentum to fan OUT") { "v=(${out[0]}, ${out[1]})" }
    }

    // 3. Far ally (> 1200 su) overrides existing momentum (vt > strafeKeep) and strafes IN
    run {
        val v = SteerView(8)
        val me = v.add(2300f, 0f, 0f, 60f, 50f, 0) // moving +y (away from ally at -y)
        val t = v.add(3000f, 0f, 0f, 0f, 50f, 1)
        v.add(2350f, -1500f, 0f, 0f, 50f, 0)       // far ally on -y side (~1501 su > 1200)
        v.target[me] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(out[1] < -60f, "steer flank: far ally overrides momentum to pull IN") { "v=(${out[0]}, ${out[1]})" }
    }

    // 4. Inside comfort band (800..1200 su), strafeKeep preserves current direction without dithering
    run {
        val v = SteerView(8)
        val me = v.add(2300f, 0f, 0f, 60f, 50f, 0)
        val t = v.add(3000f, 0f, 0f, 0f, 50f, 1)
        v.add(2350f, 1000f, 0f, 0f, 50f, 0)        // ally at ~1001 su (inside 800..1200 band)
        v.target[me] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(out[1] > 60f, "steer flank: inside comfort band keeps current strafe direction") { "v=(${out[0]}, ${out[1]})" }
    }

    // 5. Blocked side forcing slowdown (even without collision penalty) flips to open side for full speed
    run {
        val v = SteerView(8)
        val me = v.add(2300f, 0f, 0f, -80f, 50f, 0)
        val t = v.add(3000f, 0f, 0f, 0f, 50f, 1)
        v.add(2300f, -200f, 0f, 0f, 60f, SteerView.OBSTACLE) // obstacle blocking -y strafe path -> forces slow or off-goal
        v.target[me] = t
        Steer.velocity(v, me, SteerMode.ADVANCE, t, 700f, 150f, out)
        check(out[1] > 60f && spd() >= 130f, "steer flank: blocked side flips to open full-speed side") {
            "v=(${out[0]}, ${out[1]}), spd=${spd()}"
        }
    }

    // 6. Safe retreat-flanking: orbits at full speed outside beyondBuffer instead of parking at v = 0,0,
    // turns away from the enemy's facing, flips away from another enemy's gun buffer / map edge, and respects ~1k ally spacing
    run {
        // Enemy facing South (-90 deg) at (0, 1500), safeBuf = 650 + 50 + 300 = 1000
        // Ship A slightly East of nose at (300, 0) (dist 1530 >= 1000): CCW (+1) sweeps East & North away from nose
        val v = SteerView(8)
        val me = v.add(300f, 0f, 0f, 0f, 50f, 0)
        val e = v.add(0f, 1500f, 0f, 0f, 50f, 1)
        v.facing[e] = -90f
        v.retreating[me] = true
        v.field(me, 650f, 2f, 300f, false, 1f, 0f)
        v.field(e, 650f, 3f, 300f, true, 1f, 0f)
        Steer.velocity(v, me, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(spd() >= 140f && out[0] > 80f, "retreat flank: East of South-facing nose flanks CCW (+x)") { "v=(${out[0]}, ${out[1]})" }

        // Ship B slightly West of nose at (-300, 0): CW (-1) sweeps West & North away from nose
        val vW = SteerView(8)
        val meW = vW.add(-300f, 0f, 0f, 0f, 50f, 0)
        val eW = vW.add(0f, 1500f, 0f, 0f, 50f, 1)
        vW.facing[eW] = -90f
        vW.retreating[meW] = true
        vW.field(meW, 650f, 2f, 300f, false, 1f, 0f)
        vW.field(eW, 650f, 3f, 300f, true, 1f, 0f)
        Steer.velocity(vW, meW, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(spd() >= 140f && out[0] < -80f, "retreat flank: West of South-facing nose flanks CW (-x)") { "v=(${out[0]}, ${out[1]})" }

        // Preferred CCW (+x) blocked by a second enemy's gun buffer -> flips to CW (-x)
        val vFlip = SteerView(8)
        val meF = vFlip.add(200f, 0f, 0f, 0f, 50f, 0)
        val e1 = vFlip.add(0f, 1500f, 0f, 0f, 50f, 1)
        val e2 = vFlip.add(1050f, 100f, 0f, 0f, 50f, 1) // gun buffer 1000 reaches down to x=50 along +x
        vFlip.facing[e1] = -90f; vFlip.facing[e2] = 180f
        vFlip.retreating[meF] = true
        vFlip.field(meF, 650f, 2f, 300f, false, 1f, 0f)
        vFlip.field(e1, 650f, 3f, 300f, true, 1f, 0f)
        vFlip.field(e2, 650f, 3f, 300f, true, 1f, 0f)
        Steer.velocity(vFlip, meF, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[0] < -80f && spd() >= 130f, "retreat flank: flips away from second enemy's buffer on preferred side") { "v=(${out[0]}, ${out[1]})" }

        // Ally spacing in retreatFlankSide: close ally (< 800) fans OUT; far ally (> 1200) pulls IN
        val vAl = SteerView(8)
        val meA = vAl.add(300f, 0f, 0f, 0f, 50f, 0)
        val eA = vAl.add(0f, 1500f, 0f, 0f, 50f, 1)
        val ally = vAl.add(600f, 0f, 0f, 0f, 50f, 0) // close ally at +300 in +x -> fans OUT to -x
        vAl.facing[eA] = -90f
        vAl.retreating[meA] = true
        vAl.field(meA, 650f, 2f, 300f, false, 1f, 0f)
        vAl.field(eA, 650f, 3f, 300f, true, 1f, 0f)
        vAl.field(ally, 650f, 2f, 300f, true, 1f, 0f)
        Steer.velocity(vAl, meA, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[0] < -80f, "retreat flank: close ally (< 800) fans OUT to opposite flank") { "v=(${out[0]}, ${out[1]})" }

        // Far ally (> 1200) to West (-1100, 0) pulls East-facing ship IN toward -x
        vAl.x[ally] = -1100f // 1400 su away (> 1200, inside 2000 allyPull comfort)
        Steer.velocity(vAl, meA, SteerMode.RETREAT, -1, 0f, 150f, out)
        check(out[0] < -80f, "retreat flank: far ally (> 1200) pulls IN toward allies") { "v=(${out[0]}, ${out[1]})" }
    }
}

