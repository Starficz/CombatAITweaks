package org.starficz.combataitweaks.sim

// Unit test (2026-11-24, vv-systems): the strafe's missile cover (StrafeTargetManeuverV2.java:619-660, RC7).

import org.starficz.combataitweaks.sim.vanilla.MSL_FACE
import org.starficz.combataitweaks.sim.vanilla.MSL_NONE
import org.starficz.combataitweaks.sim.vanilla.MSL_REPLACE
import org.starficz.combataitweaks.sim.vanilla.missileCoverCase

internal fun missileCoverTests() {
    check(missileCoverCase(80f, 60f, false, true, false) == MSL_NONE, "missile cover: no danger, outside the cover: none")
    check(missileCoverCase(30f, 60f, false, false, false) == MSL_REPLACE, "missile cover: within the cover: it replaces the other threat")
    check(missileCoverCase(80f, 60f, true, true, false) == MSL_REPLACE, "missile cover: danger outside, the target active: replaces")
    check(missileCoverCase(80f, 60f, true, false, false) == MSL_FACE, "missile cover: danger outside, target not listed: face the missile")
    check(missileCoverCase(30f, 60f, true, false, true) == MSL_FACE, "missile cover: a passive target: face the missile")
}
