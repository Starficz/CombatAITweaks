package org.starficz.combataitweaks.sim

// Unit test (2026-11-24, vv-systems): a phased ship can't use its EMP emitter (the cloak blocks the system command,
// systems/return.java:431-439; it cuts a running emitter to cooldown, systems/P.java:82-90). The sim used it phased:
// Shades 0.35 uses per 10 s vs 0.15 real on vv-capture9.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.empSlot

internal fun empPhaseTests() {
    fun defOf(id: String, own: Int) = SimDefense(
        shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 60f, timeMult = 1f,
        shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
        unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
        ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 5000f, maxHull = 5000f,
        modules = emptyList(), owner = own, system = null,
    )
    val emp = SystemThreat(0f, 8f, Int.MAX_VALUE, 100f, 500f, DamageKind.ENERGY, 600f, 360f, 0f, 100000f, id = "emp",
        aiType = "EMP", inTime = 0.5f, activeDur = 4f, outTime = 0.5f, cooldownDur = 3f, sysRange = 500f)
    // P (an EMP emitter) 300 su from E, whose engines face it; P phased (a cloak it can hold) or not
    fun firstUse(phased: Boolean): Float {
        val cloak = PhaseInfo(fluxPerSecond = 0f, fluxPerUse = 0f, cooldown = 30f, cooldownLeft = 30f, phasedNow = phased)
        val vi = VanillaInfo(personality = "steady", recklessMode = false, weapons = emptyList(), threatRange = 1500f,
            projectileSpeed = 300f, automated = false, flags = emptyList(), phase = cloak)
        val snap = Snapshot(
            time = 0f, ships = listOf(ship("P", 0), ship("E", 1, y = 300f, facing = 90f)),
            params = SimParams(5), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
            inputs = DamageInputs(listOf(SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, emptyList(), systemThreat = emp)),
                emptyList(), emptyList(), mapOf("P" to defOf("P", 0), "E" to defOf("E", 1))),
            cat = emptySet(), vanilla = mapOf("P" to vi),
        )
        return VanillaSim(snap).run()["P"]?.sysStarts?.firstOrNull() ?: Float.MAX_VALUE
    }
    val open = firstUse(false); val cloaked = firstUse(true)
    check(open < 1f, "emp phase: an unphased emitter uses it on engines in reach") { "$open" }
    check(cloaked > open + 0.3f, "emp phase: a phased emitter waits until it uncloaks") { "open $open, phased $cloaked" }
}

// Unit test (2026-11-24, vv-systems): the EMP emitter measures its reach from the hull's first SYSTEM slot
// (systems/D.java:188-230; SystemThreat.slotForward / slotSide, captured from capture10 on), the centre without them.
internal fun empSlotTests() {
    fun t(fw: FloatArray, sd: FloatArray) = SystemThreat(0f, 8f, Int.MAX_VALUE, 100f, 500f, DamageKind.ENERGY, 600f, 360f, 0f,
        100000f, id = "emp", aiType = "EMP", inTime = 0.5f, activeDur = 4f, outTime = 0.5f, cooldownDur = 3f, sysRange = 500f,
        slotForward = fw, slotSide = sd)
    val none = empSlot(t(FloatArray(0), FloatArray(0)), 0, 10f, 20f, 90f)
    check(none[0] == 10f && none[1] == 20f, "emp slot: no captured slots, the centre")
    // facing 90 (+y): 35 forward is +y; 10 to port is -x
    val p = empSlot(t(floatArrayOf(35f), floatArrayOf(10f)), 0, 0f, 0f, 90f)
    near(p[0], -10f, 1e-3f, "emp slot: port offset turned by the facing (x)")
    near(p[1], 35f, 1e-3f, "emp slot: forward offset turned by the facing (y)")
    val q = empSlot(t(floatArrayOf(35f, -20f), floatArrayOf(0f, 5f)), 1, 100f, 0f, 0f)
    near(q[0], 80f, 1e-3f, "emp slot: the second slot (x)"); near(q[1], 5f, 1e-3f, "emp slot: the second slot (y)")
}
