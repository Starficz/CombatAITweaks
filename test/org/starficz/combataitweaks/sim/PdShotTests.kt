package org.starficz.combataitweaks.sim

// Unit tests for per-shot point defense's pure geometry (sim/weapons/PdShots.kt: PdGeom): vanilla's missile triangle
// (entities/Missile.java:286-299, RC7), a shot's segment against it, beam rays, the flak fuse's closest approach and
// its burst falloff, and the shot list's compaction.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.PdGeom
import org.starficz.combataitweaks.sim.weapons.PdShots

internal fun pdShotTests() {
    val b = FloatArray(2)
    // a Locust: radius 12, sprite 8 x 14: 1.5 R long (18), 1.5 R 8/14 wide (10.3); the pm records' farthest hit 10.3
    PdGeom.bounds(12f, 8f, 14f, false, b)
    near(b[0], 9f, 1e-4f, "pd bounds: half length 0.75 R h / max")
    near(b[1], 0.75f * 12f * 8f / 14f, 1e-4f, "pd bounds: half width 0.75 R w / max")
    near(PdGeom.reach(12f, b[0], b[1]), 10.366f, 0.01f, "pd bounds: the triangle reaches its corner (pm dc max 10.3)")
    PdGeom.bounds(12f, 8f, 14f, true, b)
    near(b[1], 0.375f * 12f * 8f / 14f, 1e-4f, "pd bounds: minelayer_mine_heavy's triangle is half as wide")
    PdGeom.bounds(12f, 0f, 0f, false, b)
    check(b[0] == 0f && b[1] == 0f, "pd bounds: an unknown sprite collides as its circle")

    check(PdGeom.inTriangle(8f, 4f, 9f, 5f), "pd triangle: near the base corner is inside")
    check(!PdGeom.inTriangle(-8f, 4f, 9f, 5f), "pd triangle: the same offset near the apex is outside")
    check(PdGeom.inTriangle(-8.5f, 0f, 9f, 5f), "pd triangle: on the axis near the apex is inside")

    // facing +x (cos 1, sin 0); a shot from (-100, 0) at 1000 su/s along +x meets the apex at x = -9: t = 0.091
    val t1 = PdGeom.contact(-100f, 0f, 1000f, 0f, 0.2f, 1f, 0f, 12f, 9f, 5f)
    near(t1, 0.091f, 1e-3f, "pd contact: a head-on shot meets the apex")
    // the same shot 4 su off the axis misses the thin apex end but would hit the circle
    check(PdGeom.contact(-100f, 4f, 1000f, 0f, 0.2f, 1f, 0f, 12f, 9f, 5f) > 0f, "pd contact: 4 su off axis it meets a side")
    check(PdGeom.contact(-100f, 6f, 1000f, 0f, 0.2f, 1f, 0f, 12f, 9f, 5f) < 0f, "pd contact: 6 su off axis passes the triangle (5 wide)")
    check(PdGeom.contact(-100f, 6f, 1000f, 0f, 0.2f, 1f, 0f, 12f, 0f, 0f) > 0f, "pd contact: the circle alone would have been hit")
    // crossing broadside (shot along +y past a missile facing +x) within 8 su of the centre hits its flank
    check(PdGeom.contact(8f, -100f, 0f, 1000f, 0.2f, 1f, 0f, 12f, 9f, 5f) > 0f, "pd contact: a broadside shot hits near the base")
    check(PdGeom.contact(-9.5f, -100f, 0f, 1000f, 0.2f, 1f, 0f, 12f, 9f, 5f) < 0f, "pd contact: a broadside shot past the apex misses (in the circle)")
    // too short a step: no contact yet
    check(PdGeom.contact(-100f, 0f, 1000f, 0f, 0.05f, 1f, 0f, 12f, 9f, 5f) < 0f, "pd contact: out of reach within the step")
    // receding: never
    check(PdGeom.contact(-100f, 0f, -1000f, 0f, 1f, 1f, 0f, 12f, 9f, 5f) < 0f, "pd contact: a receding shot never meets it")
    // rotated: the missile faces +y, the shot comes along +x 4 su off its axis (now x = 4): hits near the apex? apex is at
    // y = -9, base at y = +9; a shot along y = 7 (near the base) hits, along y = -8 (the apex) 4 su off the axis misses
    check(PdGeom.contact(-100f, 7f, 1000f, 0f, 0.2f, 0f, 1f, 12f, 9f, 5f) > 0f, "pd contact: rotated, across the wide end hits")
    check(PdGeom.contact(-100f, -8.5f, 1000f, 0f, 0.2f, 0f, 1f, 12f, 9f, 5f) > 0f, "pd contact: rotated, across the apex on its line hits")

    // a beam from the origin along +x, 600 long: a missile at 300 off by 3 is on it; off by 20 isn't; beyond 600 isn't
    near(PdGeom.rayContact(0f, 0f, 1f, 0f, 600f, 300f, 0f, 1f, 0f, 12f, 9f, 5f), 291f, 0.01f, "pd beam: meets the apex 9 short")
    near(PdGeom.rayContact(0f, 0f, 1f, 0f, 600f, 300f, 3f, 1f, 0f, 12f, 9f, 5f), 301.8f, 0.01f, "pd beam: 3 off the axis it meets the side")
    check(PdGeom.rayContact(0f, 0f, 1f, 0f, 600f, 300f, 20f, 1f, 0f, 12f, 9f, 5f) < 0f, "pd beam: passes a missile 20 off the ray")
    check(PdGeom.rayContact(0f, 0f, 1f, 0f, 600f, 700f, 0f, 1f, 0f, 12f, 9f, 5f) < 0f, "pd beam: out of its range")

    // the fuse: a shell passing 30 from a missile's centre comes closest at t 0.1 (fuse 35 + reach: bursts)
    val cl = FloatArray(2)
    PdGeom.closest(-100f, 30f, 1000f, 0f, 0.2f, cl)
    near(cl[0], 0.1f, 1e-4f, "pd fuse: the closest approach's time")
    near(cl[1], 30f, 1e-3f, "pd fuse: the closest approach's distance")
    PdGeom.closest(-500f, 30f, 1000f, 0f, 0.2f, cl)
    near(cl[1], sqrt2(300f, 30f), 1e-2f, "pd fuse: within the step only")
    // the burst (flak: core 35 = fuse range, radius 50): full damage in the core, half at the edge, none beyond
    near(PdGeom.blastDamage(10f, 35f, 50f, 100f), 100f, 1e-4f, "pd flak: full damage in the core")
    near(PdGeom.blastDamage(42.5f, 35f, 50f, 100f), 75f, 1e-4f, "pd flak: three quarters halfway to the edge")
    near(PdGeom.blastDamage(50f, 35f, 50f, 100f), 50f, 1e-4f, "pd flak: half at the edge")
    check(PdGeom.blastDamage(51f, 35f, 50f, 100f) == 0f, "pd flak: none beyond the radius")

    // the shot list: shots end at their tEnd; compaction keeps the live ones
    val s = PdShots()
    s.add(0f, 0f, 1000f, 0f, 0f, 0.5f, 25f, DamageKind.FRAGMENTATION.ordinal, 0, 3, 0f, 0f, "vulcan")
    s.add(0f, 0f, 1000f, 0f, 0f, 0.1f, 25f, DamageKind.FRAGMENTATION.ordinal, 0, 3, 35f, 50f, "flak")
    s.add(0f, 0f, 1000f, 0f, 0.2f, 0.2f, 25f, DamageKind.FRAGMENTATION.ordinal, 0, 3, 0f, 0f, "none")
    check(s.n == 2, "pd shots: a shot with no flight isn't added")
    near(s.armorDmg[0], 25f * DamageRules().armorMult[DamageKind.FRAGMENTATION.ordinal], 1e-4f, "pd shots: armor damage by type")
    s.compact(0.2f)
    check(s.n == 1 && s.who[0] == "vulcan", "pd shots: compaction drops the ended one")
    s.addBeam(0f, 0f, 1f, 0f, 600f, 5f, 0, "pdlaser", 0.05f)
    s.addBeam(0f, 0f, 1f, 0f, 600f, 0f, 0, "none", 0.05f)
    check(s.nb == 1, "pd beams: a tick with no damage isn't added")

    // a shot's collision segment (ShotTail): a ray 30 su long flying +y, sliding sideways (+x, 400 su/s) relative to a
    // missile facing +x; its point 15 su ahead of the missile misses, the segment behind it sweeps across the apex
    check(PdGeom.contact(-20f, 15f, 400f, 0f, 0.1f, 1f, 0f, 12f, 9f, 5f) < 0f, "pd tail: the point alone passes ahead")
    near(PdGeom.sweptContact(-20f, 15f, 400f, 0f, 0.1f, 0f, 1f, 30f, 1f, 0f, 12f, 9f, 5f), 11f / 400f, 0.1f / 64f + 1e-4f,
        "pd tail: the segment meets the apex when it reaches x = -9")
    near(PdGeom.sweptContact(-20f, 15f, 400f, 0f, 0.1f, 0f, 1f, 30f, 1f, 0f, 12f, 0f, 0f), 8f / 400f, 0.1f / 64f + 1e-4f,
        "pd tail: a circle missile is met at its radius")
    check(PdGeom.sweptContact(-20f, 50f, 400f, 0f, 0.1f, 0f, 1f, 30f, 1f, 0f, 12f, 9f, 5f) < 0f, "pd tail: a segment wholly ahead misses")
    near(PdGeom.sweptContact(-100f, 0f, 1000f, 0f, 0.2f, 1f, 0f, 0f, 1f, 0f, 12f, 9f, 5f),
        PdGeom.contact(-100f, 0f, 1000f, 0f, 0.2f, 1f, 0f, 12f, 9f, 5f), 1e-6f, "pd tail: no segment is the point's contact")
    near(org.starficz.combataitweaks.sim.weapons.ShotTail.of("vulcan", 800f, 30f, 3.5f), 30f, 1e-4f, "pd tail: a vulcan ray is its length")
    near(org.starficz.combataitweaks.sim.weapons.ShotTail.of("vulcan", 2400f, 30f, 3.5f), 60f, 1e-4f, "pd tail: or 1.5 frames of flight")
    near(org.starficz.combataitweaks.sim.weapons.ShotTail.of("flak", 800f, 20f, 10f), 80f, 1e-4f, "pd tail: a ballistic shot's bounds: 3 frames at 30 fps")

    // flares (Flares.kt): a fighter's flare flies from its launch, is a target through its flameout, and hovers
    val fk = org.starficz.combataitweaks.sim.weapons.FlareKind
    check(fk.of("flarelauncher_fighter") === fk.FIGHTER && fk.of("flarelauncher_active") === fk.SEEKER &&
        fk.of("flarelauncher") === fk.STANDARD, "flares: kinds by system id")
    val fl = org.starficz.combataitweaks.sim.weapons.FlareField()
    fl.launch(fk.FIGHTER, 1, 0f, 0f, 0f, 0f, 0f, 1f, 6f, -1, 0f, 0.2f)
    check(!fl.live(0, 1f) && fl.live(0, 1.05f) && fl.live(0, 7f) && !fl.live(0, 7.05f), "flares: out from launch to flameout's end")
    near(fl.vx[0], 100f, 1e-3f, "flares: launch speed along its angle")
    near(fl.tPow[0], 6f, 1e-4f, "flares: powered until its flameout")
    fl.fly(0, 0f, 0f, false)
    near(fl.vx[0], 100f - 750f * DT, 1e-3f, "flares: an unsteered flare slows by its acceleration")
    fl.hit(0, 600f)
    fl.compact(1.1f)
    check(fl.n == 0, "flares: shot down, it is dropped")
}

private fun sqrt2(a: Float, b: Float) = kotlin.math.sqrt(a * a + b * b)
