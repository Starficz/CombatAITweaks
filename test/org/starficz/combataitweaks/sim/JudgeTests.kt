package org.starficz.combataitweaks.sim

// Unit tests for the v3 judge's vent-now branch (sim/v3/Judge.kt, the two-branch search in sim/v3/Search.kt).

import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.plan.*
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*

private fun judgeDefense(shield: ShieldKind = ShieldKind.FRONT, unfoldTime: Float = 0.5f,
                         isVenting: Boolean = false, flux: Float = 500f, upkeep: Float = 0f) = SimDefense(
    shipId = "P", hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = shield, shieldArc = 90f, shieldOffset = 0f, shieldOn = !isVenting, shieldActiveArc = if (isVenting) 0f else 90f,
    unfoldTime = unfoldTime, upkeep = upkeep, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = flux, maxFlux = 1000f, dissipation = 100f, hardFluxDissipationFraction = 0f,
    ventRate = 250f, isVenting = isVenting, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(0), hull = 1000f, maxHull = 1000f,
    modules = emptyList(), owner = 0, system = null,
)

/** One ship's sim result over 10 s: a vent from [ventStart] to [ventEnd], an overload at [overload] (-1: none). */
private fun judgeResult(ventStart: Float = -1f, ventEnd: Float = -1f, overload: Float = -1f, armorEnd: Float = 0f,
                        hullEnd: Float = 0f, isVenting: Boolean = false, initVentEnd: Float = -1f): Map<String, VanillaSim.Result> {
    val steps = 200
    val o = DefenseOutcome(steps)
    o.ventStart = ventStart; o.ventEnd = ventEnd; o.initVentEnd = initVentEnd; o.overloadStart = overload
    o.armorLost[steps - 1] = armorEnd; o.hullLost[steps - 1] = hullEnd
    val r = VanillaSim.Result(0, Timeline(steps), o, 1000f, emptyList(),
        defense = judgeDefense(isVenting = isVenting), rawAll = FloatArray(steps), dealtAll = FloatArray(steps))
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
    // hold branch: counts only until its sim vent starts (unchanged), only when the sim vent was safe
    near(Judge.trouble("P", judgeResult(3f, 6f, overload = 7f), 1f, 0f), -1f, 1e-4f,
        "judge: hold branch, an overload after its sim vent starts isn't counted")
    run {
        val r = judgeResult(3f, 6f, overload = 7f)
        val o = r["P"]!!.outcome!!
        for (i in o.at(3.5f) until o.steps) o.hullLost[i] = 50f
        near(Judge.trouble("P", r, 1f, 0f), 7f, 1e-4f,
            "judge: hold branch, an unsafe sim vent does not hide a later overload")
    }
    near(Judge.trouble("P", judgeResult(-1f, -1f, overload = 4f), 1f, 0f), 4f, 1e-4f,
        "judge: hold branch, an overload is trouble")

    // ventGap: a ship already under noFlux at [from] (post-vent 0-flux snapshot) does not trigger a dissipation stop at [from]
    run {
        val steps = 40
        val o = DefenseOutcome(steps)
        val def = judgeDefense()
        for (i in 0 until steps) o.flux[i] = 0f
        val r = mapOf("P" to org.starficz.combataitweaks.sim.VanillaSim.Result(0, Timeline(steps), o, 1000f, emptyList(),
            defense = def, rawAll = FloatArray(steps), dealtAll = FloatArray(steps)))
        val ships = mapOf("P" to ship("P", 0))
        check(Judge.ventGap("P", r, ships, 0.5f) >= NEVER, "judge: ventGap ignores already-sub-noFlux snapshots") {
            "${Judge.ventGap("P", r, ships, 0.5f)}"
        }
        // starting >= noFlux under heavy fire (not quiet) and dissipating below it later returns that dissipation step
        val rawHot = FloatArray(steps) { (it + 1) * 200f }
        for (i in 0..14) o.flux[i] = 200f
        val rHot = mapOf("P" to org.starficz.combataitweaks.sim.VanillaSim.Result(0, Timeline(steps), o, 1000f, emptyList(),
            defense = def, rawAll = rawHot, dealtAll = FloatArray(steps)))
        near(Judge.ventGap("P", rHot, ships, 0.5f), 15 * DT, 1e-4f, "judge: ventGap returns dissipation below noFlux when flux started above")
    }

    // DefenseResolver Stepper: pre-existing vent at t = 0 with ventAt = 0f must not record out.ventStart = 0f
    run {
        val steps = 20
        val tl = Timeline(steps)
        val def0 = judgeDefense()
        val ventingDef = SimDefense(
            shipId = def0.shipId, hullClass = def0.hullClass, isDrone = def0.isDrone, collisionRadius = def0.collisionRadius,
            hitRadius = def0.hitRadius, timeMult = def0.timeMult, shield = def0.shield, shieldArc = def0.shieldArc,
            shieldOffset = def0.shieldOffset, shieldOn = false, shieldActiveArc = 0f, unfoldTime = def0.unfoldTime,
            upkeep = def0.upkeep, fluxPerDamage = def0.fluxPerDamage, shieldDamageTakenMult = def0.shieldDamageTakenMult,
            shieldKindMult = def0.shieldKindMult, shieldDeliveryMult = def0.shieldDeliveryMult,
            flux = 500f, hardFlux = 500f, maxFlux = def0.maxFlux, dissipation = def0.dissipation,
            hardFluxDissipationFraction = def0.hardFluxDissipationFraction, ventRate = def0.ventRate,
            isVenting = true, overloadLeft = 0f, overloadTimeMod = def0.overloadTimeMod,
            kindMult = def0.kindMult, deliveryMult = def0.deliveryMult, armor = def0.armor, rayCells = def0.rayCells,
            hull = def0.hull, maxHull = def0.maxHull, modules = def0.modules, owner = def0.owner, system = def0.system,
        )
        val st = DefenseResolver(ventingDef, DamageRules(), tl, FloatArray(steps) { Float.NaN }, emptyMap())
            .Stepper(ShieldPlan.NORMAL, detail = false, ventAt = 0f, ventMinFlux = Tuning.noFlux)
        for (i in 0 until steps) st.step(i, { null })
        check(st.out.ventStart < 0f && st.out.ventEnd < 0f, "defense stepper: pre-existing vent does not set scheduled ventStart/ventEnd") {
            "ventStart=${st.out.ventStart} ventEnd=${st.out.ventEnd}"
        }
    }
    // the branches' measure: armor + hull lost by the horizon's end
    near(Judge.lostAtEnd("P", judgeResult(armorEnd = 120f, hullEnd = 300f)), 420f, 1e-3f,
        "judge: lost at end is armor + hull")
    check(Judge.lostAtEnd("Q", judgeResult()) == Float.MAX_VALUE, "judge: a ship not simmed loses everything")

    // a death in the sim is trouble: hull 1000 all gone from 3 s, no overload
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
        // judgeResult sets only the last step: hull 999.5 of 1000 lost at the horizon's end counts as dead there
        near(Judge.deathTime("P", judgeResult(hullEnd = 999.5f)), 200 * DT, 1e-4f,
            "judge: hull within 1 of gone counts as dead (as ownCost)")
        near(Judge.deathTime("P", judgeResult(hullEnd = 900f)), -1f, 1e-4f, "judge: a damaged ship isn't dead")
    }

    // pre-existing vent trouble: 0 incoming fire over [0, initVentEnd + unfoldTime] is safe, any incoming fire is trouble
    run {
        fun rawFrom(at: Float): Map<String, VanillaSim.Result> =
            judgeResult(isVenting = true, initVentEnd = 2f).also { m ->
                val raw = m["P"]!!.rawAll!!
                val k = (at / DT).toInt() - 1
                for (i in k until raw.size) raw[i] = 10f
            }
        near(Judge.trouble("P", judgeResult(isVenting = true, initVentEnd = 2f), 1f, 0f), -1f, 1e-4f,
            "judge: pre-existing vent with 0 incoming fire is safe to advance")
        near(Judge.trouble("P", rawFrom(1.0f), 1f, 0f), 1.0f, 1e-4f,
            "judge: pre-existing vent flags incoming fire during vent as trouble")
        near(Judge.trouble("P", rawFrom(2.3f), 1f, 0f), 2.3f, 1e-4f,
            "judge: pre-existing vent flags incoming fire during unfold as trouble")
        near(Judge.trouble("P", rawFrom(3.0f), 1f, 0f), -1f, 1e-4f,
            "judge: pre-existing vent ignores incoming fire after unfold without overload")
        // ventTrouble also flags incoming fire during the vent
        val vtQuiet = judgeResult(ventStart = 0f, ventEnd = 2f)
        near(Judge.ventTrouble("P", vtQuiet, 1f, 0f), -1f, 1e-4f,
            "judge: vent branch with 0 incoming fire is safe")
        val vtHit = judgeResult(ventStart = 0f, ventEnd = 2f).also { m ->
            val raw = m["P"]!!.rawAll!!
            for (i in 19 until raw.size) raw[i] = 10f
        }
        near(Judge.ventTrouble("P", vtHit, 1f, 0f), 1.0f, 1e-4f,
            "judge: vent branch flags incoming fire during vent as trouble")
    }

    // ventGap skips initVent / t=0 scheduled vent and finds a later quiet gap after flux builds
    run {
        val steps = 80
        val ships = mapOf("P" to ship("P", 0))
        val oInit = DefenseOutcome(steps).apply {
            initVentEnd = 2f
            for (i in 0 until 40) flux[i] = 500f
            for (i in 50 until steps) flux[i] = 300f
        }
        val rInit = mapOf("P" to VanillaSim.Result(0, Timeline(steps), oInit, 1000f, emptyList(),
            defense = judgeDefense(isVenting = true), rawAll = FloatArray(steps), dealtAll = FloatArray(steps)))
        near(Judge.ventGap("P", rInit, ships, 0f), 2.5f, 1e-4f,
            "judge: ventGap skips pre-existing vent and finds later quiet gap")

        val oSched = DefenseOutcome(steps).apply {
            ventStart = 0f; ventEnd = 2f
            for (i in 0 until 40) flux[i] = 500f
            for (i in 50 until steps) flux[i] = 300f
        }
        val rSched = mapOf("P" to VanillaSim.Result(0, Timeline(steps), oSched, 1000f, emptyList(),
            defense = judgeDefense(isVenting = false), rawAll = FloatArray(steps), dealtAll = FloatArray(steps)))
        near(Judge.ventGap("P", rSched, ships, DT), 2.5f, 1e-4f,
            "judge: ventGap skips t=0 vent and finds later quiet gap")

        val oLater = DefenseOutcome(steps).apply {
            ventStart = 1f; ventEnd = 2f
            for (i in 20 until 40) flux[i] = 300f
        }
        val rLater = mapOf("P" to VanillaSim.Result(0, Timeline(steps), oLater, 1000f, emptyList(),
            defense = judgeDefense(isVenting = false), rawAll = FloatArray(steps), dealtAll = FloatArray(steps)))
        near(Judge.ventGap("P", rLater, ships, 0.9f), 1.0f, 1e-4f,
            "judge: ventGap still finds a non-zero scheduled vent start time")
    }

    // DefenseResolver.Stepper: initVentEnd recorded cleanly; ventNow + later ventAt both execute without overwriting ventStart/ventEnd
    run {
        val steps = 160
        val tl = Timeline(steps)
        val initDef = judgeDefense(isVenting = true, flux = 500f)
        val stInit = DefenseResolver(initDef, DamageRules(), tl, FloatArray(steps) { Float.NaN }, emptyMap())
            .Stepper(ShieldPlan.NORMAL, detail = false, ventAt = 0f, ventMinFlux = Tuning.noFlux)
        for (i in 0 until steps) stInit.step(i, { null })
        check(stInit.out.initVentEnd > 1.5f && stInit.out.ventStart < 0f,
            "defense stepper: pre-existing vent records initVentEnd without setting ventStart") {
            "initVentEnd=${stInit.out.initVentEnd} ventStart=${stInit.out.ventStart}"
        }

        val defNow = judgeDefense(isVenting = false, flux = 500f)
        val stNow = DefenseResolver(defNow, DamageRules(), tl, FloatArray(steps) { Float.NaN }, emptyMap())
            .Stepper(ShieldPlan.NORMAL, detail = false, ventAt = 5f, ventMinFlux = Tuning.noFlux, ventNow = true)
        var ventedTwice = false
        var finishedFirst = false
        for (i in 0 until steps) {
            stNow.step(i, { null }) { stepIdx, gate ->
                if (stepIdx == 60) gate.spend(300f)
            }
            if (stNow.out.ventEnd > 0f && !stNow.venting) finishedFirst = true
            if (finishedFirst && stNow.venting && i >= 100) ventedTwice = true
        }
        near(stNow.out.ventStart, 0f, 1e-4f, "defense stepper: ventNow records ventStart at 0")
        check(stNow.out.ventEnd in 1.5f..2.5f && ventedTwice,
            "defense stepper: ventNow runs t=0 vent and allows subsequent scheduled vent at 5s") {
            "ventEnd=${stNow.out.ventEnd} ventedTwice=$ventedTwice"
        }
    }

    // VanillaSim: venting ship with retreatAt=NEVER advances, ventNow+later retreat follows schedule, initial vent can still trigger a further vent later
    run {
        fun simSnap(isVenting: Boolean = false, flux: Float = 500f, upkeep: Float = 0f, dist: Float = 3000f): Snapshot {
            val p = ship("P", owner = 0, x = 0f, maxSpeed = 150f, reach = 500f)
            val e = ship("E", owner = 1, x = dist, facing = 180f, maxSpeed = 0f, reach = 500f)
            val defP = judgeDefense(isVenting = isVenting, flux = flux, upkeep = upkeep)
            val defE = judgeDefense(isVenting = false, flux = 0f).let { d ->
                SimDefense("E", d.hullClass, d.isDrone, d.collisionRadius, d.hitRadius, d.timeMult,
                    d.shield, d.shieldArc, d.shieldOffset, d.shieldOn, d.shieldActiveArc, d.unfoldTime,
                    d.upkeep, d.fluxPerDamage, d.shieldDamageTakenMult, d.shieldKindMult, d.shieldDeliveryMult,
                    0f, 0f, d.maxFlux, d.dissipation, d.hardFluxDissipationFraction, d.ventRate,
                    false, 0f, d.overloadTimeMod, d.kindMult, d.deliveryMult, d.armor, d.rayCells,
                    d.hull, d.maxHull, d.modules, 1, d.system)
            }
            return Snapshot(0f, listOf(p, e), SimParams(200), emptyMap(), emptyMap(),
                DamageInputs(emptyList(), emptyList(), emptyList(), mapOf("P" to defP, "E" to defE)), setOf("P"))
        }

        val initAdv = VanillaSim(simSnap(isVenting = true), VanillaSimParams(), catPolicy = CatPolicy()).run()["P"]!!
        check(initAdv.timeline.x[40] > 10f, "sim: pre-existing vent with retreatAt=NEVER advances toward enemy") {
            "x@2s=${initAdv.timeline.x[40]}"
        }

        val ventNowAdv = VanillaSim(simSnap(isVenting = false), VanillaSimParams(),
            catPolicy = CatPolicy(retreatAt = mapOf("P" to 4f), ventNow = setOf("P"))).run()["P"]!!
        val ventNowKeep = VanillaSim(simSnap(isVenting = false), VanillaSimParams(),
            catPolicy = CatPolicy(ventNow = setOf("P"))).run()["P"]!!
        check(ventNowAdv.vents.isNotEmpty() && ventNowAdv.vents[0] <= 0.1f &&
            ventNowAdv.timeline.x[40] > 100f && ventNowAdv.timeline.x[199] < ventNowKeep.timeline.x[199] - 400f,
            "sim: ventNow advances during t=0 vent then retreats at retreatAt=4s") {
            "vents=${ventNowAdv.vents} x@2s=${ventNowAdv.timeline.x[40]} x@10s=${ventNowAdv.timeline.x[199]} keep=${ventNowKeep.timeline.x[199]}"
        }

        val furtherVent = VanillaSim(simSnap(isVenting = true, flux = 50f, upkeep = 300f, dist = 3000f), VanillaSimParams(),
            catPolicy = CatPolicy(incoming = mapOf("P" to CatShield.Forecast(FloatArray(200) { (it + 1) * 10f }, 0f)))).run()["P"]!!
        check(furtherVent.vents.isNotEmpty(),
            "sim: ship that already vented triggers a further safe vent via catFurtherVent when flux rebuilds") {
            "vents=${furtherVent.vents}"
        }
    }
}
