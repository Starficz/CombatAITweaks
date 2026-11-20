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

internal fun retreatResumeTests() {
    // the rule with the margin switched on (off by default since the 2026-11-20 A/B round)
    org.starficz.combataitweaks.config.Tuning.set("retreatResume", 3f)
    val resume = org.starficz.combataitweaks.config.Tuning.retreatResume
    check(org.starficz.combataitweaks.plan.retreatingBy(1.5f, 1f), "retreat resume: published 1.5 s, 1 s later: retreating (buffer 1)")
    check(!org.starficz.combataitweaks.plan.retreatingBy(3f, 1f), "retreat resume: published 3 s, 1 s later: still advancing")
    check(!org.starficz.combataitweaks.plan.retreatingBy(NEVER, 5f), "retreat resume: never stays advancing")
    near(org.starficz.combataitweaks.plan.resumeHeld(resume - 0.5f, true), 0f, 1e-6f, "retreat resume: a retreating ship stays retreating under the margin")
    near(org.starficz.combataitweaks.plan.resumeHeld(resume + 0.5f, true), resume + 0.5f, 1e-6f, "retreat resume: past the margin it advances again")
    check(org.starficz.combataitweaks.plan.resumeHeld(NEVER, true) >= NEVER, "retreat resume: never (safe all horizon) advances again")
    near(org.starficz.combataitweaks.plan.resumeHeld(1.5f, false), 1.5f, 1e-6f, "retreat resume: an advancing ship keeps the plan's time")
    org.starficz.combataitweaks.config.Tuning.reset()
}
