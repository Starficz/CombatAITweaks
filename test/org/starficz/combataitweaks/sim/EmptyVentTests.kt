package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.sim.v3.CatPolicy
import kotlin.math.hypot

// VanillaSimParams.emptyVentKeepsRetreat: a CAT ship retreating at zero flux keeps retreating after its planned vent
// (Search.ventTimes puts it at once: nothing to vent), as the frame AI does; with flux to vent, the vent still ends it.

private fun ventDefense(id: String, owner: Int, flux: Float) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = ShieldKind.FRONT, shieldArc = 90f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
    unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = 0f, maxFlux = 1000f, dissipation = 100f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
    modules = emptyList(), owner = owner, system = null,
)

internal fun emptyVentTests() {
    // CAT frigate P at zero flux, 1,500 from an unarmed, parked enemy E: beyond its reach + radii + closing, so a
    // retreating P holds there; an advancing one closes to its hold range
    fun endDistance(flux: Float, keep: Boolean): Float {
        val p = ship("P", owner = 0, x = 0f, maxSpeed = 150f)
        val e = ship("E", owner = 1, x = 1500f, facing = 180f)
        val inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            mapOf("P" to ventDefense("P", 0, flux), "E" to ventDefense("E", 1, 0f)))
        val snap = Snapshot(0f, listOf(p, e), SimParams(200), emptyMap(), emptyMap(), inputs, setOf("P"))
        // retreat now, vent now (what Search.ventTimes gives a ship retreating at zero flux)
        val policy = CatPolicy(mapOf("P" to 0f), mapOf("P" to 0f))
        val r = VanillaSim(snap, VanillaSimParams(friendlyFireHold = true).apply { emptyVentKeepsRetreat = keep },
            catPolicy = policy).run()
        val tp = r["P"]!!.timeline; val te = r["E"]!!.timeline
        val k = tp.steps - 1
        return hypot(tp.x[k] - te.x[k], tp.y[k] - te.y[k])
    }
    val keep = endDistance(0f, true)
    val old = endDistance(0f, false)
    check(keep > 1350f, "empty vent: a zero-flux retreat goes on after its empty vent") { "end distance $keep" }
    check(old < keep - 200f, "empty vent: switched off, it turns back and closes after the empty vent") { "end distance $old vs $keep" }
    // with flux to vent (40 %), the vent is real: it ends the retreat either way and the ship advances again
    val vented = endDistance(400f, true)
    check(vented < keep - 200f, "empty vent: a real vent still ends the retreat") { "end distance $vented vs $keep" }
}
