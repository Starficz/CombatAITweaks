package org.starficz.combataitweaks.sim

// Unit tests for the greedy vent's missile / fighter veto (sim/v3/VentThreat.kt).

import org.starficz.combataitweaks.plan.VentThreat
import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.sim.model.*

internal fun ventThreatTests() {
    val r = 130f   // a destroyer's radius + margin
    // guided at the ship and in reach: lands; out of reach in its remaining flight: doesn't
    check(VentThreat.missileLands(1500f, 0f, -300f, 0f, 300f, 6f, r, true, false), "vent threat: guided at us, in reach -> lands")
    check(!VentThreat.missileLands(1500f, 0f, -300f, 0f, 300f, VentThreat.horizon(6f, 9f, 10f), r, true, false),
        "vent threat: guided at us, flight time nearly out -> doesn't reach")
    // guided at another ship: not counted, even next to us
    check(!VentThreat.missileLands(200f, 0f, -300f, 0f, 300f, 6f, r, false, true), "vent threat: guided at another ship -> not counted")
    // unguided rocket on a path through us / passing 400 to the side
    check(VentThreat.missileLands(800f, 50f, -400f, 0f, 400f, 6f, r, false, false), "vent threat: rocket on a path through us -> lands")
    check(!VentThreat.missileLands(800f, 400f, -400f, 0f, 400f, 6f, r, false, false), "vent threat: rocket passing wide -> misses")
    // unguided, flying away: closest approach is now, outside the radius
    check(!VentThreat.missileLands(600f, 0f, 400f, 0f, 400f, 6f, r, false, false), "vent threat: rocket flying away -> misses")
    near(VentThreat.horizon(6f, 1f, 3f), 2.5f, 1e-4f, "vent threat: horizon = remaining flight + fade")
    near(VentThreat.horizon(6f, 1f, 0f), 6f, 1e-4f, "vent threat: no max flight time -> the whole window")
    // damage weights: HE x2 vs armor, frag x0.25, missiles x MISSILE_LAND
    near(VentThreat.missileDamage(750f, DamageKind.HIGH_EXPLOSIVE), 750f * 2f * Tuning.vetoMissileLand, 1e-3f, "vent threat: a harpoon counts HE x2 x land share")
    near(VentThreat.missileDamage(200f, DamageKind.FRAGMENTATION), 200f * 0.25f * Tuning.vetoMissileLand, 1e-3f, "vent threat: a locust counts frag x0.25")
    // the n59 cases against a 500-armor, 5,000-hull hammerhead (threshold 1,000): one hoplon's loaded pods
    // (2 x 5 annihilator rockets, 200 HE) are over it; one SRM isn't; a 4-harpoon salvo is
    val limit = VentThreat.threshold(500f, 5000f)
    near(limit, 1000f, 1e-3f, "vent threat: threshold = max(2 x armor rating, 10 % hull)")
    near(VentThreat.threshold(150f, 4000f), 400f, 1e-3f, "vent threat: thin armor -> 10 % hull")
    val hoplon = 2 * VentThreat.payloadDamage(5, 200f, DamageKind.HIGH_EXPLOSIVE)
    check(hoplon > limit, "vent threat: a hoplon's loaded pods veto") { "$hoplon vs $limit" }
    check(VentThreat.payloadDamage(0, 200f, DamageKind.HIGH_EXPLOSIVE) == 0f, "vent threat: an emptied pod counts nothing")
    check(VentThreat.missileDamage(100f, DamageKind.HIGH_EXPLOSIVE) < limit, "vent threat: a lone SRM doesn't veto")
    check(4 * VentThreat.missileDamage(750f, DamageKind.HIGH_EXPLOSIVE) > limit, "vent threat: a harpoon salvo vetoes")
    // a talon's vulcan (frag, ~250 dps) over a 3 s window: well under a destroyer's threshold
    check(VentThreat.gunDamage(250f, DamageKind.FRAGMENTATION, 3f) < limit, "vent threat: one interceptor's guns don't veto")
    // fighter reach: weapon range + top speed x window
    check(VentThreat.fighterInReach(1500f, r, 200f, 3f, 800f), "vent threat: fighter within speed x window + range")
    check(!VentThreat.fighterInReach(3000f, r, 200f, 3f, 800f), "vent threat: fighter too far to reach")
}
