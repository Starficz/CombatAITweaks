package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.sim.v3.FluxTrip

// Unit tests for the frame's flux trip (Tuning.v3FluxTrip, docs/v3-design.md §14 "Flux trip").

internal fun fluxTripTests() {
    Tuning.reset()
    // off by default since n66; these test the rule itself
    Tuning.set("v3FluxTrip", 1f)
    val bin = 0.25f
    // a plan from t = 10 predicting flux level 0.5 rising to 0.6 over 4 s (0.025 a second)
    val path = FloatArray(17) { 0.5f + 0.1f * it / 16f }

    // real flux rose 0.5 -> 0.8 between 10.5 and 12.5 (plan: +0.05): 0.25 over the forecast, at 0.8 -> trips
    run {
        val trip = FluxTrip(bin)
        trip.plan(10f, path)
        var t = 10f
        while (t <= 12.5f + 1e-4f) {
            val level = if (t < 10.5f) 0.5f else 0.5f + 0.3f * (t - 10.5f) / 2f
            trip.sample(t, level); t += 0.1f
        }
        check(trip.trips(12.5f, 0.8f), "flux trip: a rise 0.25 past the plan at 0.8 flux trips")
        check(trip.down(12.5f, 0.8f), "flux trip: the shield goes down")
        check(trip.down(13.5f, 0.8f), "flux trip: and stays down for the drop time")
        check(!trip.down(14.5f, 0.85f), "flux trip: then up, not re-tripped before the re-arm")
    }

    // the same rise under the floor (0.4 -> 0.65): no trip
    run {
        val trip = FluxTrip(bin)
        trip.plan(10f, path)
        var t = 10f
        while (t <= 12.5f + 1e-4f) { trip.sample(t, 0.4f + 0.25f * ((t - 10f) / 2.5f)); t += 0.1f }
        check(!trip.trips(12.5f, 0.65f), "flux trip: under the 0.7 floor it doesn't trip")
    }

    // a rise the plan predicted (plan +0.3 over the window): no trip
    run {
        val trip = FluxTrip(bin)
        val steep = FloatArray(17) { 0.5f + 0.6f * it / 16f }   // +0.15 a second
        trip.plan(10f, steep)
        var t = 10f
        while (t <= 12.5f + 1e-4f) { trip.sample(t, 0.5f + 0.15f * (t - 10f)); t += 0.1f }
        check(!trip.trips(12.5f, 0.875f), "flux trip: a predicted rise doesn't trip")
    }

    // no plan from before the window's start (or a stale one): no trip
    run {
        val trip = FluxTrip(bin)
        trip.plan(7f, path)   // 3.5 s before the window's start at 10.5: stale
        var t = 10f
        while (t <= 12.5f + 1e-4f) { trip.sample(t, 0.5f + 0.3f * ((t - 10f) / 2.5f)); t += 0.1f }
        check(!trip.trips(12.5f, 0.8f), "flux trip: a stale plan doesn't count")
        Tuning.set("v3FluxTrip", 0f)
        check(!FluxTrip(bin).trips(12.5f, 0.9f), "flux trip: switched off")
    }
    Tuning.reset()
    check(Tuning.v3FluxTrip < 0.5f, "flux trip: off by default (n66)")
}
