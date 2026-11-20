package org.starficz.combataitweaks.sim

// Unit tests for CAT's facing scorer (plan/Facing.kt).

import kotlin.math.abs
import kotlin.math.atan2
import org.starficz.combataitweaks.plan.Facing
import org.starficz.combataitweaks.plan.FacingShip
import org.starficz.combataitweaks.sim.weapons.leadTime

internal fun facingTests() {
    fun ship(): FacingShip = FacingShip(8, 8).apply { radius = 50f; maxTurnRate = 1000f; turnAccel = 10000f }

    // target ahead, nothing else: the nose (forward turrets) on it
    run {
        val s = ship()
        s.addWeapon(0f, 120f, 100f, 800f, 1000f, 1000f)
        val h = Facing.choose(s, 0f, 0f, 0f, 0f, 30f, 1, 800f, 0f, 0f, 0f, 50f)
        check(abs(shortestRotation(h, 0f)) <= 60f, "facing: target ahead, forward turret -> the target in its arc") { "$h" }
    }

    // target ahead (east), threat from the north, front shield 90: a heading covering both (45..60)
    run {
        val s = ship()
        s.addWeapon(0f, 120f, 100f, 800f, 1000f, 1000f)
        s.frontShield = true; s.shieldArc = 90f
        s.addThreat(90f, 100f)
        val h = Facing.choose(s, 0f, 0f, 0f, 0f, 0f, 1, 800f, 0f, 0f, 0f, 50f)
        check(h in 44f..61f, "facing: target ahead, threat to the side -> the compromise that covers both") { "$h" }
        // without the shield's say (omni / no shield) the threat changes nothing: the weapons pick
        val o = ship(); o.addWeapon(0f, 120f, 100f, 800f, 1000f, 1000f); o.addThreat(90f, 100f)
        val ho = Facing.choose(o, 0f, 0f, 0f, 0f, 0f, 1, 800f, 0f, 0f, 0f, 50f)
        check(abs(shortestRotation(ho, 0f)) <= 1f, "facing: no front shield -> the threat doesn't move the facing") { "$ho" }
    }

    // a hardpoint leads: the nose on the intercept point of a crossing target
    run {
        val s = ship()
        s.addWeapon(0f, 0f, 200f, 500f, 0f, 1500f)
        val h = Facing.choose(s, 0f, 0f, 0f, 0f, 0f, 1, 1000f, 0f, 0f, 100f, 50f)
        val t = leadTime(1000f - 0.75f * 100f, 0f, 500f, 1f)
        val want = Math.toDegrees(atan2(100.0 * t, 1000.0)).toFloat()
        check(want > 3f && abs(shortestRotation(h, want)) <= 1f, "facing: hardpoint -> the nose on the lead point") { "$h vs $want" }
    }

    // a broadside ship puts the target on its broadside
    run {
        val s = ship()
        s.addWeapon(90f, 30f, 300f, 800f, 30f, 1000f)
        s.addWeapon(0f, 10f, 20f, 800f, 30f, 1000f)
        val h = Facing.choose(s, 0f, 0f, 0f, 0f, -80f, 1, 800f, 0f, 0f, 0f, 50f)
        check(abs(shortestRotation(h, -90f)) <= 15f, "facing: broadside ship -> the target on its broadside") { "$h" }
    }

    // the turning cost: of two equal broadsides, the one it is nearer to; hysteresis: a slightly better other side
    // doesn't flip it
    run {
        val s = FacingShip(8, 8).apply { radius = 50f; maxTurnRate = 20f; turnAccel = 20f }
        s.addWeapon(90f, 20f, 100f, 800f, 30f, 1000f)
        s.addWeapon(-90f, 20f, 100f, 800f, 30f, 1000f)
        val h = Facing.choose(s, 0f, 0f, 0f, 0f, 80f, 1, 800f, 0f, 0f, 0f, 50f)
        check(abs(shortestRotation(h, 90f)) <= 10f, "facing: two equal broadsides -> the nearer one (turn cost)") { "$h" }
        // the far side now 2 % better, the ship already on the near one: it stays (stick 5 % of total dps)
        val s2 = FacingShip(8, 8).apply { radius = 50f; maxTurnRate = 1000f; turnAccel = 10000f }
        // (heading 90 puts the target at ship-local -90, the -90 slot; heading -90 on the +90 slot)
        s2.addWeapon(90f, 20f, 102f, 800f, 30f, 1000f)
        s2.addWeapon(-90f, 20f, 100f, 800f, 30f, 1000f)
        s2.offset = shortestRotation(0f, 90f); s2.forTarget = 1
        val h2 = Facing.choose(s2, 0f, 0f, 0f, 0f, 90f, 1, 800f, 0f, 0f, 0f, 50f)
        check(abs(shortestRotation(h2, 90f)) <= 10f, "facing: a slightly better far side doesn't flip it (hysteresis)") { "$h2" }
        // a new target drops the hysteresis
        val h3 = Facing.choose(s2, 0f, 0f, 0f, 0f, 90f, 2, 800f, 0f, 0f, 0f, 50f)
        check(abs(shortestRotation(h3, -90f)) <= 10f, "facing: a new target picks afresh") { "$h3" }
    }

    // the turn controller: vanilla's facing rule
    check(Facing.turnCommand(0f, 0f, 50f, 30f) == 1, "facing: at rest, wanted to the left -> TURN_LEFT")
    check(Facing.turnCommand(0f, 0f, 50f, -30f) == -1, "facing: at rest, wanted to the right -> TURN_RIGHT")
    check(Facing.turnCommand(25f, 60f, 50f, 30f) == -1, "facing: spinning past the wanted heading -> brakes against the spin")
    check(Facing.turnCommand(30f, 0f, 50f, 30.5f) == 0, "facing: on the heading -> no command")
    check(Facing.turnTime(90f, 30f, 30f) > Facing.turnTime(45f, 30f, 30f), "facing: a bigger turn takes longer")
}
