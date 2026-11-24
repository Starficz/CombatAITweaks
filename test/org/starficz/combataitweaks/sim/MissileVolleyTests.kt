package org.starficz.combataitweaks.sim

// Unit tests for vanilla's kill volley less the missiles in flight (sim/vanilla/Attack.kt volleyLessInFlight;
// AttackAIModule.java:921-934, RC7).

import org.starficz.combataitweaks.sim.vanilla.strikeOneShot
import org.starficz.combataitweaks.sim.vanilla.missilePanic
import org.starficz.combataitweaks.sim.vanilla.useMissilesUp
import org.starficz.combataitweaks.sim.vanilla.specPhase
import org.starficz.combataitweaks.sim.vanilla.useItDefended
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

    // panic (var44): hull under min(500, half), or under half undefended, or a phase ship under 3/4
    check(missilePanic(400f, 2000f, true, false), "panic: hull under 500")
    check(!missilePanic(900f, 2000f, true, false), "panic: shielded ship at 45 % hull, over 500 -> no")
    check(missilePanic(900f, 2000f, false, false), "panic: shieldless ship under half hull")
    check(missilePanic(1400f, 2000f, true, true), "panic: phase ship under 3/4 hull")
    // a Vanguard: a damper in its phase slot (defended for var42) but not a phase ship by its hull spec
    check(!specPhase(true, false) && specPhase(true, true) && specPhase(true, null), "phase ship: the hull spec's, not the slot's")
    check(!missilePanic(2000f, 3300f, true, specPhase(true, false)), "panic: a Vanguard at 61 % hull doesn't panic")
    check(!useItDefended(false, true, false) && useItDefended(false, true, true) && useItDefended(true, false, false),
        "use it: a damper slot isn't a defence, a phase cloak or a shield is")
    // use-it (var101): ammo fraction above 1.5x hull level (shielded: 0.75x hull + (1.5 - hard flux) / 2)
    check(useMissilesUp(true, 1, 10, 1f, 0f, true, 0.9f), "use it: panic")
    check(useMissilesUp(false, 10, 10, 0.6f, 0f, false, 0.9f), "use it: full ammo, 60 % hull, undefended")
    check(!useMissilesUp(false, 10, 10, 0.9f, 0f, false, 0.9f), "use it: full ammo, 90 % hull -> conserve")
    // shielded at 90 % hull: bar min(1.35, 0.675 + (1.5 - 0.9) / 2 = 0.975): full ammo (1.0) uses it at 90 % hard flux
    check(useMissilesUp(false, 10, 10, 0.9f, 0.9f, true, 0.9f), "use it: shielded, high hard flux, full ammo")
    check(!useMissilesUp(false, 10, 10, 0.9f, 0f, true, 0.9f), "use it: shielded, no hard flux -> conserve")
    check(!useMissilesUp(false, 1, 1, 0.1f, 0f, false, 0.5f), "use it: the last round only on a 10 % roll")
    check(useMissilesUp(false, 1, 1, 0.1f, 0f, false, 0.05f), "use it: the last round on the roll")
}
