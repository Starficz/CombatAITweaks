package org.starficz.combataitweaks.sim

// Unit tests for CatPolicy's retreat lead (plan/Policy.kt): the flown plan's sims retreat CAT ships as the frame AI
// does, the retreat buffer before the published time; the search's own tries keep the exact time.

import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.sim.model.NEVER

internal fun policyTests() {
    val exact = CatPolicy(retreatAt = mapOf("a" to 4f))
    near(exact.retreatAt("a"), 4f, 1e-6f, "policy: a try retreats at its exact time (no lead)")
    val flown = CatPolicy(retreatAt = mapOf("a" to 4f, "b" to 0.5f), retreatLead = 1f)
    near(flown.retreatAt("a"), 3f, 1e-6f, "policy: the flown plan retreats the buffer early")
    check(flown.retreatAt("b") < 0f, "policy: a retreat due within the buffer starts at once")
    check(flown.retreatAt("c") >= NEVER, "policy: no retreat stays never, lead or not")
}
