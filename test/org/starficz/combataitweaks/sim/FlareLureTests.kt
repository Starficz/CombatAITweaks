package org.starficz.combataitweaks.sim

// Unit tests for flares against missiles (2026-11-25, vv-weapons17):
// - FlareAI / SeekerFlareAI lure hostile guided missiles (FlareAI.java:49-70, RC7): a lured missile flies at the flare
//   and runs into it (D.java:63-80: the missile is the damager, it ends with fate FLARE and the flare takes its damage);
//   a failed roll makes it immune to that flare; FlareJammerAI (fighters' flares) lures nothing;
// - any missile that crosses a hostile flare collides with it, its own side's flares are passed;
// - the PD flare-ignore test (private.java:409-411): the captured pd_ignores_flares stat, the IGNORES_FLARES hint,
//   and the stand-ins when not captured; ECCM against the lure roll.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.FlareKind
import org.starficz.combataitweaks.sim.weapons.MissileSim
import org.starficz.combataitweaks.sim.weapons.PdWeapon
import org.starficz.combataitweaks.sim.weapons.ShotField
import org.starficz.combataitweaks.sim.weapons.eccmOf
import org.starficz.combataitweaks.sim.weapons.pdIgnoresFlares

private fun lureDef() = SimDefense(
    shipId = "E", hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 60f, timeMult = 1f,
    shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
    unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 5000f, maxHull = 5000f,
    modules = emptyList(), owner = 0, system = null,
)

private fun lureInfo(ai: String) = MissileInfo(maxSpeed = 400f, acceleration = 1000f, maxTurnRate = if (ai == "ROCKET") 0f else 180f,
    turnAcceleration = if (ai == "ROCKET") 0f else 720f, launchSpeed = 100f, maxFlightTime = 4f, flameoutTime = 1f, fadeTime = 0.5f,
    armingTime = 0f, noCollisionWhileFading = false, reduceDamageWhileFading = false, aiType = ai)

internal fun flareLureTests() {
    // one guided missile (side 1) at a ship (side 0) at the origin, a flare of [flareOwner] at (fx, fy); [chance] its lure
    class Run(val hits: Int, val flareHp: Float, val lured: Boolean)
    fun run(ai: String, chance: Float, fx: Float, fy: Float, flareOwner: Int = 0, kind: FlareKind = FlareKind.STANDARD,
            lureAt: Boolean = true): Run {
        val ms = MissileSim(lureDef(), 0, Timeline(60))
        val sf = ShotField()
        ms.shots = sf
        val fl = sf.pd.flares
        fl.launch(kind, flareOwner, fx, fy, 0f, 0f, 0f, -1f, 6f, -1, 0f, 0.5f)
        ms.launch(InFlightMissile(-400f, 0f, 400f, 0f, 0f, 0f, 1, 200f, 0f, DamageKind.HIGH_EXPLOSIVE, false, lureInfo(ai),
            0.5f, "E", radius = 10f, hitpoints = 100f))
        ms.advanceTo(0)
        if (lureAt) ms.lure(fx, fy, 400f, chance, fl.id[0], flareOwner, 0) { null }
        ms.advanceTo(59)
        return Run(ms.hits.size, fl.hp[0], ms.hits.isEmpty())
    }
    // a lured missile turns off its course to the flare 150 su aside and runs into it: no hit on the ship, the flare gone
    val lured = run("MISSILE", 1f, -250f, 150f)
    check(lured.hits == 0 && lured.flareHp <= 0f, "flare lure: a lured missile flies into the flare") { "${lured.hits} ${lured.flareHp}" }
    // a failed roll: immune, it hits the ship and the flare lives
    val missed = run("MISSILE", 0f, -250f, 150f)
    check(missed.hits == 1 && missed.flareHp == 1f, "flare lure: a failed roll leaves it on the ship") { "${missed.hits} ${missed.flareHp}" }
    // a rocket (RocketAI is no GuidedMissileAI) isn't lured
    val rocket = run("ROCKET", 1f, -250f, 150f)
    check(rocket.hits == 1 && rocket.flareHp == 1f, "flare lure: rockets aren't lured") { "${rocket.hits} ${rocket.flareHp}" }
    // a flare on its line: any missile that crosses it collides, the flare takes its damage (500 hp: 300 left)
    val crossed = run("ROCKET", 0f, -200f, 0f, kind = FlareKind.FIGHTER, lureAt = false)
    check(crossed.hits == 0 && crossed.flareHp == 300f, "flare collision: a rocket crossing a hostile flare ends on it") { "${crossed.hits} ${crossed.flareHp}" }
    // its own side's flare is passed
    val own = run("ROCKET", 0f, -200f, 0f, flareOwner = 1, lureAt = false)
    check(own.hits == 1 && own.flareHp == 1f, "flare collision: its own side's flare is passed") { "${own.hits} ${own.flareHp}" }
    // FlareJammerAI lures nothing; FlareAI 0.1, SeekerFlareAI 0.3, within 300
    check(FlareKind.FIGHTER.lureChance == 0f && FlareKind.STANDARD.lureChance == 0.1f && FlareKind.SEEKER.lureChance == 0.3f &&
        FlareKind.STANDARD.lureRange == 300f, "flare lure: chances by kind")
    val ff = ShotField().pd.flares
    ff.launch(FlareKind.FIGHTER, 0, 0f, 0f, 0f, 0f, 0f, 0f, 6f, -1, 0f, 0.5f)
    ff.launch(FlareKind.STANDARD, 0, 0f, 0f, 0f, 0f, 0f, 0f, 6f, -1, 0f, 0.5f, chance = 0.25f)
    check(ff.lureChance[0] == 0f && ff.lureChance[1] == 0.25f && ff.id[0] != ff.id[1], "flare lure: a jammer lures nothing, a launcher its spec's chance")
    ff.hit(0, 600f); ff.compact(0f)
    check(ff.n == 1 && ff.indexOf(ff.id[0]) == 0 && ff.lureChance[0] == 0.25f, "flare lure: ids follow the flares through compaction")

    // PD flare-ignore: the captured stat (Terminator Core too), else Integrated Point Defense AI's best leading
    fun sh(ign: Float, best: Boolean, eccm: Float = -1f, guidance: Float = -1f) = SimShooter("S", 0, 0f, 0f, 5000f, 200f, 1f, 0f,
        FloatArray(6) { 1f }, emptyList(), pdBestLeading = best, pdIgnoresFlares = ign, eccmChance = eccm, missileGuidance = guidance)
    check(pdIgnoresFlares(sh(1f, false)), "pd flares: captured stat 1 ignores (Terminator Core)")
    check(!pdIgnoresFlares(sh(0f, true)), "pd flares: captured stat 0 takes flares")
    check(pdIgnoresFlares(sh(-1f, true)) && !pdIgnoresFlares(sh(-1f, false)), "pd flares: not captured, best leading stands in")
    near(eccmOf(sh(-1f, false, eccm = 1f)), 1f, 1e-6f, "eccm: captured")
    near(eccmOf(sh(-1f, false, guidance = 1f)), 0.5f, 1e-6f, "eccm: not captured, ECCM's guidance stands in")
    near(eccmOf(sh(-1f, false, guidance = 0f)), 0f, 1e-6f, "eccm: none")

    // codec: the new fields round-trip; older snapshots decode to "not captured"
    fun strip(json: String, key: String) = json.replace(Regex(""",?"$key":[-\dE.a-z]+"""), "").replace("{,", "{")
    val sj = JsonW().also { SnapshotCodec.encSimShooter(it, sh(1f, false, eccm = 0.5f)) }.sb.toString()
    val sd = SnapshotCodec.decSimShooter(JsonR(sj).parseObj())
    check(sd.pdIgnoresFlares == 1f && sd.eccmChance == 0.5f, "codec: pd_ignores_flares and ECCM chance round-trip")
    val so = SnapshotCodec.decSimShooter(JsonR(strip(strip(sj, "pdIgnoresFlares"), "eccmChance")).parseObj())
    check(so.pdIgnoresFlares == -1f && so.eccmChance == -1f, "codec: an older shooter has neither")
    val pd = PdWeapon(mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 90f, range = 600f, speed = 800f,
        spread = 5f, dps = 200f, inaccuracy = 1f, ignoresFlares = 1)
    val pj = JsonW().also { SnapshotCodec.encPdWeapon(it, pd) }.sb.toString()
    check(SnapshotCodec.decPdWeapon(JsonR(pj).parseObj()).ignoresFlares == 1, "codec: the IGNORES_FLARES hint round-trips")
    check(SnapshotCodec.decPdWeapon(JsonR(strip(pj, "ignoresFlares")).parseObj()).ignoresFlares == -1, "codec: an older PD weapon: not captured")
}
