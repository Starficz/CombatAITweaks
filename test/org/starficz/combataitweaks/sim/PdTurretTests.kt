package org.starficz.combataitweaks.sim

// Unit tests for the point defense's gun twin (sim/weapons/PointDefense.kt): one shot of an ammo-regenerating weapon
// carries one round (pdPerAmmo).

import org.starficz.combataitweaks.sim.model.*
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

}
