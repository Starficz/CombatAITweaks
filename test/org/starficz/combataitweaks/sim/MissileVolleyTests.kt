package org.starficz.combataitweaks.sim

// Unit tests for vanilla's kill volley less the missiles in flight (sim/vanilla/Attack.kt volleyLessInFlight;
// AttackAIModule.java:921-934, RC7).

import org.starficz.combataitweaks.sim.vanilla.strikeOneShot
import org.starficz.combataitweaks.sim.vanilla.volleyLessInFlight

internal fun missileVolleyTests() {
    check(volleyLessInFlight(5, 0, 0f, false) == 5, "volley: nothing in flight -> the full kill volley")
    check(volleyLessInFlight(5, 2, 0f, false) == 3, "volley: heavy missiles in flight are subtracted")
    check(volleyLessInFlight(3, 3, 0f, false) <= 0, "volley: enough already flying -> no volley")
    // defenceless over 2 s: in-flight counted x0.75 (floor), at least 1
    check(volleyLessInFlight(5, 4, 3f, false) == 2, "volley: defenceless target counts in-flight x0.75") {
        "${volleyLessInFlight(5, 4, 3f, false)}" }
    check(volleyLessInFlight(5, 1, 3f, false) == 4, "volley: defenceless, one in flight still counts 1")
    check(volleyLessInFlight(5, 4, 1.5f, false) == 1, "volley: defenceless 2 s or less: no discount")
    // a frigate without shield or phase cloak: at most 2, after the subtraction
    check(volleyLessInFlight(6, 1, 0f, true) == 2, "volley: bare frigate capped at 2")
    check(volleyLessInFlight(2, 2, 0f, true) <= 0, "volley: bare frigate, covered -> no volley")

    // torpedoes (STRIKE): one shot with 5 or fewer rounds, unless the target stays defenceless until it lands
    check(strikeOneShot(4, true, false, 0f, 3f), "strike: 4 rounds, target not defenceless -> one shot")
    check(!strikeOneShot(8, true, false, 0f, 3f), "strike: more than 5 rounds -> a full volley")
    check(!strikeOneShot(4, true, false, 5f, 3f), "strike: target still venting when it lands -> a full volley")
    check(!strikeOneShot(4, true, true, 0f, 3f), "strike: using its missiles up -> a full volley")
    check(!strikeOneShot(4, false, false, 0f, 3f), "strike: DO_NOT_CONSERVE -> a full volley")
}
