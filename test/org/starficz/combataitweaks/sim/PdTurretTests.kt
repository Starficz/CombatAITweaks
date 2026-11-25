package org.starficz.combataitweaks.sim

// Unit tests for the point defense's gun twin (sim/weapons/PointDefense.kt): one shot of an ammo-regenerating weapon
// carries one round (pdPerAmmo), and the PD turns the weapon's one turret, the gun model's, from its captured angle.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.PdFire
import org.starficz.combataitweaks.sim.weapons.PdWeapon
import org.starficz.combataitweaks.sim.weapons.PointDefense
import org.starficz.combataitweaks.sim.weapons.Volley
import org.starficz.combataitweaks.sim.weapons.pdPerAmmo

private fun pdGun(mode: FireMode, angle: Float = 0f, ammo: Int = -1, ammoPerSecond: Float = 0f) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 20f, angle = angle, range = 600f, mode = mode,
    damage = 100f, emp = 0f, kind = DamageKind.ENERGY, softFlux = true, chargeUp = 0.1f, burstSize = 1, burstDelay = 0.1f,
    burstDuration = 0.4f, cooldown = 0.1f, fluxCost = 50f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0,
    disabledFor = 0f, ammo = ammo, maxAmmo = if (ammo >= 0) 4 else 0, ammoPerSecond = ammoPerSecond, reloadSize = 0f,
    speed = 1e6f, spread = 0f, conservative = false, noAim = false, missile = null, sustainedDps = 64f, pd = true,
)

internal fun pdTurretTests() {
    // a Burst PD Laser: 4 charges, 0.5 a second; a shot is one round, 2 s of its sustained rate
    near(pdPerAmmo(pdGun(FireMode.BURST_BEAM, ammo = 4, ammoPerSecond = 0.5f)), 2f, 1e-6f, "PD shot: an ammo-regen burst beam carries one round")
    check(pdPerAmmo(pdGun(FireMode.BURST_BEAM)) == 0f, "PD shot: unlimited ammo keeps its cycle")
    check(pdPerAmmo(pdGun(FireMode.BEAM, ammo = 4, ammoPerSecond = 0.5f)) == 0f, "PD shot: a continuous beam keeps its cycle")

    // the gun's turret at 40 deg (captured), the slot centre at 0, a missile at 45 deg: the PD slews the gun's turret
    // from 40 (20 deg/s), not a turret of its own from the slot centre
    val steps = 4
    val tl = Timeline(steps)
    val gun = pdGun(FireMode.BURST_BEAM, angle = 40f)
    val shooter = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(gun))
    val v = Volley(shooter, tl, emptyList(), -1)
    val pdW = PdWeapon(mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 20f, range = 600f,
        speed = PdWeapon.BEAM_SPEED, spread = 0f, dps = 64f, inaccuracy = 1f)
    val fire = PdFire(PointDefense(listOf(pdW), 50f), tl, null, stepwise = true)
    fire.gun = v; fire.gunTwin = intArrayOf(0)
    val t = fire.track(300f, 10f)!!
    t.engage(0, 300f, 300f, 0f, 0f, 0f, 0f)
    t.landingAt(1)
    val a = v.angle(0)
    check(a > 40.1f && a <= 45f, "PD turret: slews the gun's own turret from its captured angle") { "$a" }
}
