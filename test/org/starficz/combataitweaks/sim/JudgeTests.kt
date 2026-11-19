package org.starficz.combataitweaks.sim

// Unit tests for the v3 judge's vent-now branch (sim/v3/Judge.kt, the two-branch search in sim/v3/Search.kt).

import org.starficz.combataitweaks.sim.v3.Judge

private fun judgeDefense(shield: ShieldKind = ShieldKind.FRONT, unfoldTime: Float = 0.5f) = SimDefense(
    shipId = "P", hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = shield, shieldArc = 90f, shieldOffset = 0f, shieldOn = true, shieldActiveArc = 90f,
    unfoldTime = unfoldTime, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 500f, hardFlux = 500f, maxFlux = 1000f, dissipation = 100f, hardFluxDissipationFraction = 0f,
    ventRate = 250f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(0), hull = 1000f, maxHull = 1000f,
    modules = emptyList(), owner = 0, system = null,
)

/** One ship's sim result over 10 s: a vent from [ventStart] to [ventEnd], an overload at [overload] (-1: none). */
private fun judgeResult(ventStart: Float = -1f, ventEnd: Float = -1f, overload: Float = -1f, armorEnd: Float = 0f,
                        hullEnd: Float = 0f): Map<String, org.starficz.combataitweaks.sim.VanillaSim.Result> {
    val steps = 200
    val o = DefenseOutcome(steps)
    o.ventStart = ventStart; o.ventEnd = ventEnd; o.overloadStart = overload
    o.armorLost[steps - 1] = armorEnd; o.hullLost[steps - 1] = hullEnd
    val r = org.starficz.combataitweaks.sim.VanillaSim.Result(0, Timeline(steps), o, 1000f, emptyList(),
        defense = judgeDefense(), rawAll = FloatArray(steps), dealtAll = FloatArray(steps))
    return mapOf("P" to r)
}

internal fun judgeTests() {
    // vent branch: judged from the vent's end + the raise time (0.5 s) to the horizon
    near(Judge.ventTrouble("P", judgeResult(0f, 2f, overload = 6f), 1f, 0f), 6f, 1e-4f,
        "judge: vent branch, an overload after the vent is trouble")
    near(Judge.ventTrouble("P", judgeResult(0f, 2f, overload = 2.3f), 1f, 0f), -1f, 1e-4f,
        "judge: vent branch, nothing counts before the shield is back up")
    near(Judge.ventTrouble("P", judgeResult(0f, -1f, overload = -1f), 1f, 0f), -1f, 1e-4f,
        "judge: vent branch, a vent running past the horizon is no trouble")
    near(Judge.ventTrouble("P", judgeResult(-1f, -1f, overload = 4f), 1f, 0f), 4f, 1e-4f,
        "judge: vent branch, a vent that never started is judged as holding")
    // hold branch: counts only until its sim vent starts (unchanged)
    near(Judge.trouble("P", judgeResult(3f, 6f, overload = 7f), 1f, 0f), -1f, 1e-4f,
        "judge: hold branch, an overload after its sim vent starts isn't counted")
    near(Judge.trouble("P", judgeResult(-1f, -1f, overload = 4f), 1f, 0f), 4f, 1e-4f,
        "judge: hold branch, an overload is trouble")
    // the branches' measure: armor + hull lost by the horizon's end
    near(Judge.lostAtEnd("P", judgeResult(armorEnd = 120f, hullEnd = 300f)), 420f, 1e-3f,
        "judge: lost at end is armor + hull")
    check(Judge.lostAtEnd("Q", judgeResult()) == Float.MAX_VALUE, "judge: a ship not simmed loses everything")

    // a death in the sim is trouble (Tuning.v3DeathTrouble): hull 1000 all gone from 3 s, no overload
    run {
        val r = judgeResult()
        val o = r["P"]!!.outcome!!
        for (i in 60 until o.steps) o.hullLost[i] = 1000f
        near(Judge.deathTime("P", r), 61 * DT, 1e-4f, "judge: death time is the first step with the hull gone")
        Tuning.reset()
        near(Judge.trouble("P", r, 1f, 0f), 61 * DT, 1e-4f, "judge: dying without an overload is trouble")
        near(Judge.ventTrouble("P", judgeResult(0f, 2f).also { m ->
            val oo = m["P"]!!.outcome!!; for (i in 60 until oo.steps) oo.hullLost[i] = 1000f
        }, 1f, 0f), 61 * DT, 1e-4f, "judge: dying in the vent branch is trouble too")
        val early = judgeResult(overload = 2f)
        val oe = early["P"]!!.outcome!!; for (i in 60 until oe.steps) oe.hullLost[i] = 1000f
        near(Judge.trouble("P", early, 1f, 0f), 2f, 1e-4f, "judge: an earlier overload stays the trouble time")
        Tuning.set("v3DeathTrouble", 0f)
        near(Judge.trouble("P", r, 1f, 0f), -1f, 1e-4f, "judge: switched off, a death alone isn't trouble")
        Tuning.reset()
        // judgeResult sets only the last step: hull 999.5 of 1000 lost at the horizon's end counts as dead there
        near(Judge.deathTime("P", judgeResult(hullEnd = 999.5f)), 200 * DT, 1e-4f,
            "judge: hull within 1 of gone counts as dead (as ownCost)")
        near(Judge.deathTime("P", judgeResult(hullEnd = 900f)), -1f, 1e-4f, "judge: a damaged ship isn't dead")
    }
}
