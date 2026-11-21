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
        // the A/B switches' defaults (the user's picks after the A/B round of 2026-11-20): margin on, vetoes off,
        // the switch margin paid once at 75 / 0.08, the lead on
        val defaults = mapOf("marginEvents" to 1f, "ventVetoes" to 0f, "switchMarginOnce" to 1f, "steerLead" to 1f, "catTargetOverride" to 0f, "retreatResume" to 0f,
            "switchMinGain" to 75f, "switchGainShare" to 0.08f, "marginWindow" to 1f)
        for ((key, d) in defaults) {
            val k = Tuning.knobs.first { it.key == key }
            check(k.default == d && k.value == d, "tuning: $key defaults to $d") { "${k.default}" }
            check(Tuning.describe().split(' ').contains("$key=$d"), "tuning: $key shows in describe")
        }
        fun group(key: String) = Tuning.knobs.first { it.key == key }.group
        check(group("marginEvents") == Tuning.Group.JUDGE && group("ventVetoes") == Tuning.Group.VENT,
            "tuning: the A/B switches' groups")
        check(Tuning.set("marginEvents", 0f) && Tuning.marginEvents == 0f, "tuning: marginEvents=0 sets it off")
        check(Tuning.set("ventVetoes", 1f) && Tuning.ventVetoes == 1f, "tuning: ventVetoes=1 sets it on")
        check(Tuning.apply("marginEvents=0 ventVetoes=1").isEmpty() && Tuning.marginEvents == 0f && Tuning.ventVetoes == 1f,
            "tuning: both switches through apply (the --set string)")
        Tuning.reset()
        check(Tuning.marginEvents == 1f && Tuning.ventVetoes == 0f, "tuning: reset restores both switches' defaults")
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
        Tuning.reset()
        check(Tuning.crRetreat(0.39f, 1.0f) && !Tuning.crRetreat(0.41f, 1.0f), "tuning: crRetreat caps at 40%")
        check(Tuning.crRetreat(0.34f, 0.70f) && !Tuning.crRetreat(0.36f, 0.70f), "tuning: crRetreat uses half starting CR at 70%")
        check(Tuning.crRetreat(0.14f, 0.30f) && !Tuning.crRetreat(0.16f, 0.30f), "tuning: crRetreat uses half starting CR at 30%")
        check(!Tuning.crRetreat(0f, 0f), "tuning: crRetreat false when starting CR is 0")
    } finally {
        Tuning.reset()
    }
}
