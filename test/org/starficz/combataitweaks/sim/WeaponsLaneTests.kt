package org.starficz.combataitweaks.sim

// Unit tests for the weapons lane's missile rules (2026-11-24, vv-capture8):
// - MissileTwoStageSecondUnguidedAI (Squall, Atropos): a captured one past its aiming flies a fixed heading;
// - SquallOnFireEffect: +150 base damage on the Squall's shield hits, carried by the Hit (reset when pooled) and counted in
//   the trace's raw when the shield is up.

import org.starficz.combataitweaks.sim.damage.SourceMods
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.Gunnery
import org.starficz.combataitweaks.sim.weapons.HitShape
import org.starficz.combataitweaks.sim.weapons.barrelOffset
import org.starficz.combataitweaks.sim.weapons.leadTerms
import org.starficz.combataitweaks.sim.weapons.MissileBounds
import org.starficz.combataitweaks.sim.weapons.MissileScreen
import org.starficz.combataitweaks.sim.weapons.PdFire
import org.starficz.combataitweaks.sim.weapons.PdWeapon
import org.starficz.combataitweaks.sim.weapons.MissileSim
import org.starficz.combataitweaks.sim.weapons.fliesStraight
import org.starficz.combataitweaks.sim.weapons.twoStageLocked

internal fun weaponsLaneTests() {
    fun info(ai: String, bonus: Float = 0f) = MissileInfo(maxSpeed = 500f, acceleration = 500f, maxTurnRate = 120f,
        turnAcceleration = 240f, launchSpeed = 50f, maxFlightTime = 5f, flameoutTime = 0f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, aiType = ai, shieldBonus = bonus)
    fun msl(ai: String, flight: Float, target: String?) = InFlightMissile(0f, 0f, 0f, 0f, 0f, 0f, 0, 100f, 0f,
        DamageKind.KINETIC, false, info(ai), flight, target)
    // MissileTwoStageSecondUnguidedAI.seekTarget holds the flight time at 0 while it aims: one that flew longer is locked
    check(msl("MISSILE_TWO_STAGE_SECOND_UNGUIDED", 1f, "T").twoStageLocked(), "two-stage: past its aiming -> locked")
    check(!msl("MISSILE_TWO_STAGE_SECOND_UNGUIDED", 0f, "T").twoStageLocked(), "two-stage: still aiming -> guided")
    check(!msl("MISSILE", 1f, "T").twoStageLocked(), "two-stage: a MissileAI missile never locks")
    check(msl("MISSILE_TWO_STAGE_SECOND_UNGUIDED", 1f, "T").fliesStraight(), "two-stage: locked flies straight")
    check(msl("ROCKET", 1f, null).fliesStraight(), "no target: flies straight")
    check(!msl("MISSILE", 1f, "T").fliesStraight(), "guided with a target: homes")

    // the Squall's shield bonus: in the trace's raw only on a shield hit, and a pooled hit starts without it
    val h = Hit(0f, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.MISSILE, false, false, 0f, 0f, "S")
    h.shieldBonus = 150f
    near(SourceMods.traceRaw(h, null, HullClass.DESTROYER, null, 0f, 0f, 50f, shieldUp = true), 250f, 1e-3f,
        "squall: shield hit counts base + 150")
    near(SourceMods.traceRaw(h, null, HullClass.DESTROYER, null, 0f, 0f, 50f, shieldUp = false), 100f, 1e-3f,
        "squall: hull hit counts the base")
    val s = Scratch()
    val p = s.hit(0f, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.MISSILE, false, false, 0f, 0f, "S")
    p.shieldBonus = 150f
    s.reset()
    val q = s.hit(0f, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.MISSILE, false, false, 0f, 0f, "S")
    near(q.shieldBonus, 0f, 1e-6f, "squall: a reused pooled hit has no bonus")

    // collision radius (2026-11-24, vv-capture8): a rocket crossing 40 su off a ship's centre hits its 60 su hit circle
    // but misses a 20 su hull (the shield down on that side); hits land within the radius without the AI's +10 pad
    fun rocketDef() = SimDefense(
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
    fun rocketInfo(sw: Float = 0f, sh: Float = 0f) = MissileInfo(maxSpeed = 400f, acceleration = 1000f, maxTurnRate = 0f,
            turnAcceleration = 0f, launchSpeed = 100f, maxFlightTime = 4f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f,
            noCollisionWhileFading = false, reduceDamageWhileFading = false, aiType = "ROCKET", spriteW = sw, spriteH = sh)
    fun rocketHits(shape: HitShape?): Int {
        val def = rocketDef(); val rocket = rocketInfo()
        val ms = MissileSim(def, 0, Timeline(60))
        ms.hitShape = shape
        ms.run(listOf(InFlightMissile(-300f, 40f, 400f, 0f, 0f, 0f, 1, 200f, 0f, DamageKind.HIGH_EXPLOSIVE, false, rocket,
            0.5f, "E", radius = 12f)))
        return ms.hits.size
    }
    check(rocketHits(null) == 1, "collision: no shape, the hit circle takes it")
    check(rocketHits(HitShape { _, _, _ -> 20f }) == 0, "collision: a 20 su hull misses a rocket 40 su off")
    check(rocketHits(HitShape { _, _, _ -> 35f }) == 1, "collision: a 35 su hull + the rocket's 12 takes it")

    // MISSILE_SPREAD (MissileTwoStageSecondUnguidedAI.java:167-184): a salvo aims across the target, 0.67 x its hull
    // radius toward the side (here 300) times a roll in [-1, 1], so most of ten Squall-like shots miss a 30 su hull;
    // without the hint all ten hit
    fun spreadHits(spread: Boolean): Int {
        val def = rocketDef()
        val two = MissileInfo(maxSpeed = 500f, acceleration = 1000f, maxTurnRate = 120f, turnAcceleration = 600f,
            launchSpeed = 50f, maxFlightTime = 4f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f,
            noCollisionWhileFading = false, reduceDamageWhileFading = false, aiType = "MISSILE_TWO_STAGE_SECOND_UNGUIDED")
        var n = 0
        for (k in 0 until 10) {
            val ms = MissileSim(def, 0, Timeline(120))
            ms.hitShape = HitShape { _, _, _ -> 30f }
            ms.aimShape = HitShape { _, _, _ -> 300f }
            ms.run(listOf(InFlightMissile(-1000f, k * 0.37f, 0f, 0f, 0f, 0f, 1, 200f, 0f, DamageKind.HIGH_EXPLOSIVE, false,
                two, 0f, "E", radius = 12f, spreadAim = spread)))
            n += ms.hits.size
        }
        return n
    }
    check(spreadHits(false) == 10, "spread: without the hint every shot hits") { "${spreadHits(false)}" }
    check(spreadHits(true) <= 5, "spread: the hint's aim offsets miss a narrow hull") { "${spreadHits(true)}" }

    // gunfire on the line of fire (combat/E/A.java:53-56, 63-68): a beam or a projectile aimed past a hostile rocket in
    // its path is stopped by it and the rocket is lost; one 40 su off the line passes
    fun screened(salt: Int? = null, sw: Float = 0f, sh: Float = 0f, fire: (MissileScreen) -> Float): Pair<Float, Int> {
        val ms = MissileSim(rocketDef(), 0, Timeline(60))
        ms.launch(InFlightMissile(300f, 0f, -400f, 0f, 180f, 0f, 1, 200f, 0f, DamageKind.HIGH_EXPLOSIVE, false, rocketInfo(sw, sh),
            0.5f, "E", radius = 12f, hitpoints = 50f))
        ms.advanceTo(0)
        val pass = fire(MissileScreen(arrayOf(ms), salt))
        ms.advanceTo(10)
        return pass to ms.intercepted
    }
    screened { it.beam(0, 0, -100f, 0f, 600f, 0f, 100f) }.let { (pass, lost) ->
        near(pass, 0f, 1e-6f, "screen: the beam stops at the rocket"); check(lost == 1, "screen: the beam kills the rocket") }
    screened { it.beam(0, 0, -100f, 40f, 600f, 40f, 100f) }.let { (pass, lost) ->
        near(pass, 1f, 1e-6f, "screen: a beam 40 su off passes"); check(lost == 0, "screen: the rocket off the beam lives") }
    screened { it.beam(1, 0, -100f, 0f, 600f, 0f, 100f) }.let { (pass, _) -> near(pass, 1f, 1e-6f, "screen: own side's missiles don't block") }
    screened { it.projectile(0, 0, -100f, 0f, 1000f, 0f, 1f, 0f, 100f) }.let { (pass, lost) ->
        near(pass, 0f, 1e-6f, "screen: the shot meets the rocket head-on"); check(lost == 1, "screen: the shot kills it") }
    screened { it.projectile(0, 0, -100f, 0f, 1000f, 0f, 1f, 0f, 20f) }.let { (_, lost) -> check(lost == 0, "screen: 20 of 50 hp leaves it flying") }
    // a spread cone wider than the rocket: an expected share passes, or with real rolls (VanillaSimParams.realRolls) all
    // or nothing, the same draw for the same salt
    screened { it.projectile(0, 0, -100f, 0f, 1000f, 0f, 1f, 0.1f, 100f) }.let { (pass, _) ->
        check(pass > 0.3f && pass < 0.8f, "screen: expected share passes a wide cone ($pass)") }
    val rolled = (0 until 8).map { k -> screened(k) { it.projectile(0, 0, -100f, 0f, 1000f, 0f, 1f, 0.1f, 100f) } }
    check(rolled.all { (pass, lost) -> (pass == 0f && lost == 1) || (pass == 1f && lost == 0) }, "screen rolls: whole shots")
    check(rolled.any { it.first == 0f } && rolled.any { it.first == 1f }, "screen rolls: salts draw both outcomes")
    check(screened(3) { it.projectile(0, 0, -100f, 0f, 1000f, 0f, 1f, 0.1f, 100f) } == rolled[3], "screen rolls: same salt, same draw")

    // barrel angle offsets (Weapon.fireProjectile, O0oO.java:300-337, RC7): each shot at its barrel's offset, in order,
    // wrapping; none captured -> 0
    fun gun(offsets: FloatArray) = SimWeapon(
        0f, 0f, 0f, 180f, 360f, 0f, 900f, FireMode.PROJECTILE, 200f, 0f, DamageKind.HIGH_EXPLOSIVE,
        softFlux = false, chargeUp = 0f, burstSize = 5, burstDelay = 0.2f, burstDuration = 0f, cooldown = 1f,
        fluxCost = 0f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 400f, spread = 0f,
        conservative = false, noAim = false, missile = null, sustainedDps = 200f, group = 0, aitAutofire = false,
        angleOffsets = offsets)
    val ann = gun(floatArrayOf(-7f, 7f, 0f, -3.5f, 3.5f))
    val st = Gunnery.WeaponState(ann)
    val seq = (0 until 7).map { barrelOffset(ann, st) }
    check(seq == listOf(-7f, 7f, 0f, -3.5f, 3.5f, -7f, 7f), "barrels: Annihilator offsets in order, wrapping ($seq)")
    val plain = gun(FloatArray(0))
    near(barrelOffset(plain, Gunnery.WeaponState(plain)), 0f, 0f, "barrels: no offsets captured -> 0")

    // missile guidance (MissileAI.java:216-221, MissileTwoStageSecondUnguidedAI.java:160-165): lead mult 1.5 - 0.5 g,
    // extra g x half the max speed (two-stage: the full max speed), g = min(1, stat); not captured -> 1 and half
    val lt = FloatArray(2)
    leadTerms(-1f, 400f, false, lt); near(lt[0], 1f, 1e-6f, "guidance: unknown mult 1"); near(lt[1], 200f, 1e-3f, "guidance: unknown extra half")
    leadTerms(-1f, 400f, true, lt); near(lt[1], 200f, 1e-3f, "guidance: unknown two-stage extra half (today's)")
    leadTerms(0f, 400f, false, lt); near(lt[0], 1.5f, 1e-6f, "guidance 0: mult 1.5"); near(lt[1], 0f, 1e-3f, "guidance 0: no extra")
    leadTerms(0f, 400f, true, lt); near(lt[1], 400f, 1e-3f, "guidance 0: two-stage full max speed")
    leadTerms(0.5f, 400f, false, lt); near(lt[0], 1.25f, 1e-6f, "guidance 0.5: mult 1.25"); near(lt[1], 100f, 1e-3f, "guidance 0.5: extra 100")
    leadTerms(2f, 400f, false, lt); near(lt[0], 1f, 1e-6f, "guidance 2: capped at 1"); near(lt[1], 200f, 1e-3f, "guidance 2: extra half")

    // missile bounds (entities/Missile.java:286-299, RC7): a triangle scaled to the collision radius by the sprite; a
    // Harpoon (R 16, sprite 10 x 22) is +-5.45 su across its facing and +-12 along it
    val bb = FloatArray(2)
    MissileBounds.across(16f, 10f, 22f, 0f, 0f, 1f, 0f, bb)
    near(bb[0], -5.4545f, 1e-3f, "bounds: Harpoon across, left"); near(bb[1], 5.4545f, 1e-3f, "bounds: Harpoon across, right")
    MissileBounds.across(16f, 10f, 22f, 0f, 1f, 0f, 1f, bb)
    near(bb[0], -13f, 1e-3f, "bounds: Harpoon along (+1 pad), tail"); near(bb[1], 13f, 1e-3f, "bounds: Harpoon along (+1 pad), nose")
    MissileBounds.across(16f, 10f, 22f, 90f, 1f, 0f, 0f, bb)
    near(bb[1], 5.4545f, 1e-3f, "bounds: turned 90 deg, across is x")
    // a projectile's bounds (BallisticProjectile.java:95-106): its trailing segment (speed x 0.1) spans the band when its
    // facing crosses the relative path
    MissileBounds.shotSpan(0.6f, 0.8f, 1f, 0f, 100f, 1.5f, bb)
    near(bb[0], -60f, 1e-3f, "shot span: the tail 100 back"); near(bb[1], 2.1f, 1e-3f, "shot span: nose + crossbar")
    MissileBounds.shotSpan(0f, 1f, 1f, 0f, 100f, 1.5f, bb)
    near(bb[0], -1.5f, 1e-4f, "shot span: along its path, the crossbar only"); near(bb[1], 1.5f, 1e-4f, "shot span: +crossbar")
    near(MissileBounds.share(-5f, 5f, 0.5f), 1f, 0f, "bounds share: a point shot on the line hits")
    near(MissileBounds.share(2f, 5f, 0.5f), 0f, 0f, "bounds share: a point shot off it misses")
    near(MissileBounds.share(-5f, 5f, 20f), 0.25f, 1e-6f, "bounds share: 10 su of a 40 su spread")
    // a beam 8 su off a rocket's line: inside its 12 su circle, outside its triangle (sprite 6 x 20: +-2.7 across)
    screened { it.beam(0, 0, -100f, 8f, 600f, 8f, 100f) }.let { (_, lost) -> check(lost == 1, "screen circle: 8 su off blocks") }
    screened(sw = 6f, sh = 20f) { it.beam(0, 0, -100f, 8f, 600f, 8f, 100f) }.let { (pass, lost) ->
        near(pass, 1f, 1e-6f, "screen triangle: 8 su off passes"); check(lost == 0, "screen triangle: the rocket lives") }
    screened(sw = 6f, sh = 20f) { it.beam(0, 0, -100f, 2f, 600f, 2f, 100f) }.let { (_, lost) -> check(lost == 1, "screen triangle: 2 su off blocks") }

    // PD on the triangle: a head-on missile under a wide spread is hit less often than its circle (+5 shot radius)
    val pdw = PdWeapon(0f, 0f, 0f, 360f, 1000f, 600f, 1000f, 20f, 100f, 1f)
    val o1 = FloatArray(1)
    val pCircle = PdFire.hitChance(pdw, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 50f, 400f, 0f, -400f, 0f, 0f, 0f, 16f, o1)
    val pTri = PdFire.hitChance(pdw, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 50f, 400f, 0f, -400f, 0f, 0f, 0f, 16f, o1, 10f, 22f, 180f)
    check(pTri > 0f && pTri < pCircle * 0.5f, "pd triangle: head-on Harpoon narrower than its circle ($pTri vs $pCircle)")
    // vanilla's lead (OO0O.java:3103-3182): a missile moving away at 600 leads far out (k 2, shots 1000), one closing barely
    check(PdFire.leadTime(2f, 1000f, 0f, 0f, 50f, 500f, 0f, 600f, 0f, 10f) > 1.3f, "pd lead: a departing missile leads > 1.3 s")
    check(PdFire.leadTime(2f, 1000f, 0f, 0f, 50f, 500f, 0f, -600f, 0f, 10f) < 0.15f, "pd lead: a closing one < 0.15 s")
    near(PdFire.leadTime(2f, PdWeapon.BEAM_SPEED, 0f, 0f, 50f, 500f, 0f, 600f, 0f, 10f), 0f, 0f, "pd lead: beams don't lead")
}
