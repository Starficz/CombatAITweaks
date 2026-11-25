package org.starficz.combataitweaks.sim

// Unit tests for the field's shots in flight (sim/weapons/ShotField.kt) and vanilla's incoming-damage scan rules on it
// (sim/vanilla/IncomingScan.kt: C.java:452-680, RC7).

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.incomingCounts
import org.starficz.combataitweaks.sim.vanilla.incomingDamage
import org.starficz.combataitweaks.sim.vanilla.incomingGeometry
import org.starficz.combataitweaks.sim.weapons.ShotField

internal fun shotFieldTests() {
    // who counts (C.java:452-467): the other side always; own side only with a friendly-fire class; never one's own
    check(incomingCounts(0, 1, false, false, false, false), "incoming scan: a hostile shot counts")
    check(incomingCounts(0, 0, true, false, false, false), "incoming scan: an ally's PROJECTILE_FF shot counts")
    check(!incomingCounts(0, 0, false, false, false, false), "incoming scan: an ally fighter's / NO_FF shot doesn't")
    check(!incomingCounts(0, 0, true, true, false, false), "incoming scan: the ship's own shot doesn't")
    check(incomingCounts(0, 0, true, true, true, false), "incoming scan: its own fizzling missile does")
    check(incomingCounts(0, 0, false, true, false, true), "incoming scan: a mine minding friendly fire always does")

    val out = FloatArray(2)
    // a shot 600 su out closing at 600 su/s head-on on a ship of radius 100: ETA (600 - 100) / 600, t = 1 s
    check(incomingGeometry(600f, 0f, 600f, 0f, 600f, 100f, 0f, false, -1f, 0f, 1e6f, out), "incoming scan: a head-on shot counts")
    near(out[0], 500f / 600f, 1e-4f, "incoming scan: ETA to the radius")
    near(out[1], 1f, 1e-4f, "incoming scan: t = d / closing, at least 1")
    // the same shot passing 200 to the side (line 200 > 1.25 x 100): skipped; 120 to the side: counted
    check(!incomingGeometry(600f, 200f, 600f, 0f, 600f, 100f, 0f, false, -1f, 0f, 1e6f, out), "incoming scan: a shot whose line passes 1.25 R wide is skipped")
    check(incomingGeometry(600f, 120f, 600f, 0f, 600f, 100f, 0f, false, -1f, 0f, 1e6f, out), "incoming scan: a shot passing within 1.25 R counts")
    // receding (closing <= 1) outside the radius: skipped; inside the radius it counts with closing = R
    check(!incomingGeometry(600f, 0f, -300f, 0f, 300f, 100f, 0f, false, -1f, 0f, 1e6f, out), "incoming scan: a receding shot is skipped")
    check(incomingGeometry(50f, 0f, -300f, 0f, 300f, 100f, 0f, false, -1f, 0f, 1e6f, out), "incoming scan: inside the radius it counts")
    near(out[0], 0f, 1e-4f, "incoming scan: inside the radius ETA 0")
    // beyond maxEta: skipped
    check(!incomingGeometry(2000f, 0f, 200f, 0f, 200f, 100f, 0f, false, -1f, 0f, 5f, out), "incoming scan: an ETA over the limit is skipped")
    // a guided agile missile at this ship: closing at least half its speed, no path test (crossing at 400 su/s)
    check(incomingGeometry(800f, 0f, 0f, 400f, 400f, 100f, 0f, true, -1f, 0f, 1e6f, out), "incoming scan: a homing missile crossing still counts")
    near(out[0], 700f / 200f, 1e-3f, "incoming scan: a homing missile's closing is half its speed")
    // a waiting DEM (negative ETA modifier): no path test, ETA shifted by it
    check(incomingGeometry(800f, 300f, 400f, 0f, 400f, 100f, -1f, false, -1f, 0f, 1e6f, out), "incoming scan: a waiting DEM skips the path test")
    // a primed mine within its reach going off in 0.5 s: closes as max(100, d - reach) / 0.5
    check(incomingGeometry(200f, 0f, 0f, 0f, 0f, 100f, 0f, false, 250f, 0.5f, 1e6f, out), "incoming scan: a primed mine in reach counts")
    near(out[0], (200f - 100f) / 200f, 1e-4f, "incoming scan: a primed mine's closing from its blast timer")

    // weights (C.java:619-660): t = 1 -> w 0.8; 100 HE vs 0 armor -> 100 x 0.8 x 2; 50 EMP -> 40 flux; per second 100 / 3
    val d = FloatArray(2)
    near(incomingDamage(100f, 50f, 2f, false, 1f, 0f, 0f, d), 100f * 0.8f * 2f + 40f, 1e-3f, "incoming scan: armor damage x proximity + flux")
    near(d[0], 100f / 3f, 1e-3f, "incoming scan: non-kinetic per second over at least 3 s")
    near(d[1], 40f, 1e-3f, "incoming scan: the flux component")
    incomingDamage(100f, 0f, 0.5f, true, 1f, 0f, 0f, d)
    near(d[0], 100f, 1e-3f, "incoming scan: kinetic per second over at least 1 s")
    near(incomingDamage(100f, 0f, 1f, false, 5f, 0f, 0f, d), 0f, 1e-4f, "incoming scan: 5 s or more out weighs nothing")
    near(incomingDamage(100f, 0f, 1f, false, 5f, -1f, 0f, d), 50f, 1e-3f, "incoming scan: a waiting DEM weighs at least half")
    // armor: 100 armor damage against 300 armor keeps 1 - 300 / 400
    near(incomingDamage(100f, 0f, 1f, false, 0f, 0f, 300f, d), 25f, 1e-3f, "incoming scan: after the armor reduction")

    // the field's damage bands and its life
    check(ShotField.band(1f) == 0 && ShotField.band(2f) == 1 && ShotField.band(100f) == 6 && ShotField.band(1e5f) == ShotField.TOP,
        "shot field: log2 bands")
    check(ShotField.bandAbove(6, 100f) && !ShotField.bandAbove(5, 100f) && ShotField.bandAbove(ShotField.TOP, 1e9f),
        "shot field: a band is scanned when its upper bound is over the threshold")
    near(ShotField.rangeLife(900f, 600f), 1.5f, 1e-4f, "shot field: in flight for range / speed")
    val f = ShotField()
    f.add(0f, 0f, 600f, 0f, 0f, 1.5f, 1, 0, 100f, 0f, DamageKind.HIGH_EXPLOSIVE, 0)
    f.add(0f, 0f, 600f, 0f, 0f, 0.4f, 1, 0, 20f, 0f, DamageKind.FRAGMENTATION, 0)
    f.add(0f, 0f, 600f, 0f, 0f, 3f, 1, 0, 50f, 0f, DamageKind.KINETIC, ShotField.FROM_MISSILE)
    check(f.size() == 3 && f.bands[ShotField.band(200f)].n == 1 && f.bands[ShotField.ALWAYS].n == 1, "shot field: shots go to their band")
    f.compact(0.5f)
    check(f.size() == 2, "shot field: an ended shot is dropped") { "size ${f.size()}" }
    f.compact(2f)
    check(f.size() == 1 && f.bands[ShotField.ALWAYS].n == 1, "shot field: the missile's warhead lasts its own life")
}
