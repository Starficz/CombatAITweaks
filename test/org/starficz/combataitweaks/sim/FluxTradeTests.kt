package org.starficz.combataitweaks.sim

// The flux trade tie-break (docs/v3-design.md §14 "Flux trade tie-break", 2026-11-20): the sim's per-shooter shield
// flux (DefenseOutcome.shieldBy, VanillaSim.Result.shieldFluxDealt), Judge.fluxTrade, and the pure tie rule
// (tieBand, fluxTie).

import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.fluxTie
import org.starficz.combataitweaks.plan.tieBand
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*

private fun tradeDefense(id: String, owner: Int, shieldOn: Boolean, flux: Float = 0f) = SimDefense(
    shipId = id, hullClass = HullClass.CRUISER, isDrone = false, collisionRadius = 100f, hitRadius = 100f, timeMult = 1f,
    shield = if (shieldOn) ShieldKind.OMNI else ShieldKind.NONE, shieldArc = 360f, shieldOffset = 0f, shieldOn = shieldOn,
    shieldActiveArc = if (shieldOn) 360f else 0f, unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 0.5f,
    shieldDamageTakenMult = 1f, shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = 0f, maxFlux = 100000f, dissipation = 0f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 100000f, maxHull = 100000f,
    modules = emptyList(), owner = owner, system = null,
)

/** A plain 100-damage energy gun, one shot a second, 50 flux a shot. */
private fun tradeGun() = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 360f, angle = 0f, range = 1000f,
    mode = FireMode.PROJECTILE, damage = 100f, emp = 0f, kind = DamageKind.ENERGY, softFlux = true,
    chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f, fluxCost = 50f,
    phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = -1, maxAmmo = 0,
    ammoPerSecond = 0f, reloadSize = 0f, speed = 1_000_000f, spread = 0f, conservative = false, noAim = false,
    missile = null, sustainedDps = 100f, lessVsShields = false,
)

internal fun fluxTradeTests() {
    // the sim's credit: a parked shooter S 600 from a parked cruiser T, 10 s; S is credited the flux T's shield took
    fun run(shieldOn: Boolean): Map<String, VanillaSim.Result> {
        val s = ship("S", owner = 1, x = 600f, facing = 180f, maxSpeed = 0f, hull = HullClass.CRUISER, radius = 100f)
        val t = ship("T", owner = 0, x = 0f, maxSpeed = 0f, hull = HullClass.CRUISER, radius = 100f)
        val shooter = SimShooter("S", 1, 0f, 0f, 100000f, 1000f, 1f, 0f, FloatArray(6) { 1f }, listOf(tradeGun()))
        val inputs = DamageInputs(listOf(shooter), emptyList(), emptyList(),
            mapOf("S" to tradeDefense("S", 1, false), "T" to tradeDefense("T", 0, shieldOn)))
        val snap = Snapshot(0f, listOf(s, t), SimParams(200), emptyMap(), emptyMap(), inputs, emptySet())
        return VanillaSim(snap, VanillaSimParams()).run()
    }
    val up = run(true)
    val taken = up["T"]!!.outcome!!.shieldFluxEnd
    check(taken > 0f && up["S"]!!.shieldFluxDealt == taken, "flux trade: the shooter is credited the flux the shield took") {
        "credited ${up["S"]!!.shieldFluxDealt}, shield took $taken" }
    check(up["T"]!!.shieldFluxDealt == 0f, "flux trade: a ship that didn't fire is credited nothing")
    val down = run(false)
    check((down["T"]!!.rawBy["S"] ?: 0f) > 0f && down["S"]!!.shieldFluxDealt == 0f,
        "flux trade: hits on hull aren't shield pressure (dealt credits them)") { "raw ${down["T"]!!.rawBy["S"]} credited ${down["S"]!!.shieldFluxDealt}" }
    // the trade: shield flux forced less own flux gained (end - start)
    val steps = 200
    val o = DefenseOutcome(steps)
    for (i in 0 until steps) o.flux[i] = 100f + 150f * (i + 1) / steps
    val me = VanillaSim.Result(0, Timeline(steps), o, 1000f, emptyList(), defense = tradeDefense("P", 0, true, flux = 100f),
        shieldFluxDealt = 300f)
    near(Judge.fluxTrade("P", mapOf("P" to me)), 150f, 1e-3f, "flux trade: forced 300, own flux 100 -> 250: +150")
    val o2 = DefenseOutcome(steps)
    for (i in 0 until steps) o2.flux[i] = 0f
    val vented = VanillaSim.Result(0, Timeline(steps), o2, 1000f, emptyList(), defense = tradeDefense("P", 0, true, flux = 400f))
    near(Judge.fluxTrade("P", mapOf("P" to vented)), 400f, 1e-3f, "flux trade: flux shed (vent, dissipation) counts for it")
    near(Judge.fluxTrade("Q", mapOf("P" to me)), 0f, 0f, "flux trade: not simmed is 0")

    // the band: a floor, or a share of the incumbent's numbers
    near(tieBand(0f), Tuning.tieBand, 1e-3f, "tie band: the floor")
    near(tieBand(10000f), Tuning.tieBandShare * 10000f, 1e-2f, "tie band: a share of the numbers when larger")
    // the tie rule: near-equal net values and both trouble-free: the better flux trade (by tieTradeMin) wins
    check(fluxTie(1000.0, 1040.0, 0.0, 200.0, 1000f, true) == true, "flux tie: tied, the candidate's better trade wins")
    check(fluxTie(1000.0, 960.0, 0.0, 200.0, 1000f, true) == true, "flux tie: a tied candidate a little worse in net value wins on trade")
    check(fluxTie(1000.0, 1040.0, 0.0, 30.0, 1000f, true) == false, "flux tie: a trade gain under tieTradeMin keeps the incumbent")
    check(fluxTie(1000.0, 1040.0, 200.0, 0.0, 1000f, true) == false, "flux tie: tied, the incumbent's better trade keeps it")
    check(fluxTie(1000.0, 1200.0, 0.0, 500.0, 1000f, true) == null, "flux tie: net values apart: net value decides")
    check(fluxTie(1000.0, 700.0, 0.0, 5000.0, 1000f, true) == null, "flux tie: a clearly worse candidate isn't saved by its trade")
    check(fluxTie(1000.0, 1040.0, 0.0, 200.0, 1000f, false) == null, "flux tie: trouble on either side: net value decides")
    check(fluxTie(0.0, 0.0, 0.0, 1000.0, 0f, true) == true, "flux tie: two idle-safe options (0 and 0): pressure wins")
    Tuning.set("fluxTieBreak", 0f)
    check(fluxTie(1000.0, 1040.0, 0.0, 200.0, 1000f, true) == null, "flux tie: switch off, net value alone")
    Tuning.set("fluxTieBreak", 1f)
}
