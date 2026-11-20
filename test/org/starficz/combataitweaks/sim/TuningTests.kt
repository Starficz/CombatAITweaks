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
        // the A/B switches: on by default, settable off and back, listed in the describe string
        for (key in listOf("marginEvents", "ventVetoes")) {
            val k = Tuning.knobs.first { it.key == key }
            check(k.default == 1f && k.value == 1f, "tuning: $key is on (1) by default")
            check(Tuning.describe().split(' ').contains("$key=1.0"), "tuning: $key shows in describe")
        }
        fun group(key: String) = Tuning.knobs.first { it.key == key }.group
        check(group("marginEvents") == Tuning.Group.JUDGE && group("ventVetoes") == Tuning.Group.VENT,
            "tuning: the A/B switches' groups")
        check(Tuning.set("marginEvents", 0f) && Tuning.marginEvents == 0f, "tuning: marginEvents=0 sets it off")
        check(Tuning.set("ventVetoes", 0f) && Tuning.ventVetoes == 0f, "tuning: ventVetoes=0 sets it off")
        check(Tuning.apply("marginEvents=0 ventVetoes=0").isEmpty() && Tuning.marginEvents == 0f && Tuning.ventVetoes == 0f,
            "tuning: both switches through apply (the --set string)")
        Tuning.reset()
        check(Tuning.marginEvents == 1f && Tuning.ventVetoes == 1f, "tuning: reset turns both switches back on")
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
