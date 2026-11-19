package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.config.*

// Unit tests for the one place CAT's behaviour values live (sim/Tuning.kt, docs/v3.5-refactor-plan.md 4.4b).

internal fun tuningTests() {
    try {
        Tuning.reset()
        check(Tuning.knobs.all { it.value == it.default }, "tuning: reset gives the defaults")
        check(Tuning.knobs.all { it.default in it.min..it.max }, "tuning: every default is inside its range") {
            Tuning.knobs.filter { it.default !in it.min..it.max }.joinToString { it.key } }
        check(Tuning.knobs.map { it.key }.toSet().size == Tuning.knobs.size, "tuning: keys are unique")
        // keys from before v3.5 (snapshots and run commands carry them) still set their knob
        check(Tuning.set("v3MaxSims", 12f) && Tuning.maxSims == 12f, "tuning: a legacy key sets its knob")
        check(Tuning.LEGACY.values.all { it in Tuning.names }, "tuning: every legacy key maps to a knob")
        // a snapshot's settings string replays to the same values
        Tuning.set("hullCost", 5f)
        val s = Tuning.describe()
        Tuning.reset()
        check(Tuning.apply(s).isEmpty() && Tuning.hullCost == 5f && Tuning.maxSims == 12f, "tuning: describe / apply round trip")
        // retired switches in old snapshots change nothing and are reported
        val bad = Tuning.apply("v3ClusterSearch=0 ai=3 horizon=8")
        check(bad == listOf("v3ClusterSearch=0", "ai=3") && Tuning.horizon == 8f, "tuning: unknown keys are reported, known ones set") { "$bad" }
    } finally {
        Tuning.reset()
    }
}
