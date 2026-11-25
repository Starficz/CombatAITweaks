package org.starficz.combataitweaks.sim

// Unit tests for the captured attack-module lockouts (SimShooter.attackLocks -> AttackState.lock): a group locked at
// the snapshot stays out of the attack module's choice for the seconds left; uncaptured, every group starts free.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.AttackState
import org.starficz.combataitweaks.sim.vanilla.fluxPerDam
import org.starficz.combataitweaks.sim.vanilla.noFade
import org.starficz.combataitweaks.sim.vanilla.atkNoLead

private fun grouped(group: Int, weaponId: String = "", range: Float = 800f, size: Int = 0) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 30f, turnRate = 90f, angle = 0f, range = range, mode = FireMode.PROJECTILE,
    damage = 100f, emp = 0f, kind = DamageKind.ENERGY, softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0.1f,
    burstDuration = 0f, cooldown = 1f, fluxCost = 0f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0,
    disabledFor = 0f, ammo = -1, maxAmmo = 0, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 0f,
    conservative = false, noAim = false, missile = null, sustainedDps = 100f, group = group, weaponId = weaponId, size = size,
)

private fun fpdWeapon(mode: FireMode, damage: Float, burst: Int, fluxCost: Float, burstDuration: Float = 0f,
                      specFpd: Float = -1f, fade: Float = -1f) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 30f, turnRate = 90f, angle = 0f, range = 800f, mode = mode,
    damage = damage, emp = 0f, kind = DamageKind.KINETIC, softFlux = false, chargeUp = 0f, burstSize = burst, burstDelay = 0.1f,
    burstDuration = burstDuration, cooldown = 1f, fluxCost = fluxCost, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0,
    disabledFor = 0f, ammo = -1, maxAmmo = 0, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 0f,
    conservative = false, noAim = false, missile = null, sustainedDps = 100f, specFluxPerDam = specFpd, fadeRange = fade,
)

internal fun attackLockTests() {
    // the flux vote's flux per damage (WeaponSpreadsheetLoader.java:346/:362/:414): a burst's flux over its damage
    near(fluxPerDam(fpdWeapon(FireMode.PROJECTILE, 100f, 3, 270f)), 0.9f, 1e-5f, "flux per damage: a Heavy Autocannon's burst of 3")
    near(fluxPerDam(fpdWeapon(FireMode.PROJECTILE, 50f, 1, 40f)), 0.8f, 1e-5f, "flux per damage: a single shot")
    near(fluxPerDam(fpdWeapon(FireMode.BEAM, 75f, 1, 60f)), 0.8f, 1e-5f, "flux per damage: a beam, per second over per second")
    near(fluxPerDam(fpdWeapon(FireMode.BURST_BEAM, 200f, 1, 100f, 0.5f)), 1f, 1e-5f, "flux per damage: a burst beam's burst")
    near(fluxPerDam(fpdWeapon(FireMode.BEAM, 75f, 1, 60f, specFpd = 0.5f)), 0.5f, 1e-5f, "flux per damage: the spec's, captured")
    // the group-ready vote's 0.4 x R range cut (AAM.java:527): any weapon without a fade range
    check(noFade(fpdWeapon(FireMode.PROJECTILE, 50f, 1, 40f, fade = 0f)), "no fade: a fadeless shot is cut")
    check(!noFade(fpdWeapon(FireMode.PROJECTILE, 50f, 1, 40f, fade = 120f)), "no fade: a shot with a fade range is not")
    check(noFade(fpdWeapon(FireMode.BEAM, 75f, 1, 60f)), "no fade: older snapshots, a beam")
    check(!noFade(fpdWeapon(FireMode.PROJECTILE, 50f, 1, 40f)), "no fade: older snapshots, a shot is not")
    // the plan's lead point (OO0O.java:3160): none while (closing + speed) x accuracy is under 100
    check(atkNoLead(-100f, 150f, 1.5f), "no lead: a slow missile at a target running away")
    check(!atkNoLead(0f, 150f, 1f), "no lead: a slow missile at a still target leads")
    check(!atkNoLead(-500f, 1e6f, 1f), "no lead: hitscan always leads")
    // the ship's groups 1 and 3 (the attack state orders groups by index: 1 is its first, 3 its second)
    val ws = listOf(grouped(3), grouped(1), grouped(3))
    val free = AttackState(ws)
    check(free.lock.all { it < 0f }, "attack locks: not captured, every group starts free") { free.lock.joinToString() }
    val locked = AttackState(ws, floatArrayOf(0f, 0f, 0f, 4.5f, 0f, 0f, 0f))
    near(locked.lock[1], 4.5f, 1e-6f, "attack locks: a captured lockout holds its group for the seconds left")
    check(locked.lock[0] < 0f, "attack locks: a group free at the snapshot stays free") { locked.lock.joinToString() }
    val short = AttackState(ws, floatArrayOf(0f, 2f))
    near(short.lock[0], 2f, 1e-6f, "attack locks: groups past the captured list's end start free, the rest as captured")
    check(short.lock[1] < 0f, "attack locks: a group index outside the captured list starts free") { short.lock.joinToString() }
    // one weapon type (the attack module's group test): by spec id; older snapshots by structure, range within 5 %
    check(AttackState.sameWeapon(grouped(0, "dragon"), grouped(0, "dragon", 900f)), "same weapon: one spec id is one type")
    check(!AttackState.sameWeapon(grouped(0, "dragon"), grouped(0, "hydra")), "same weapon: different ids differ")
    check(AttackState.sameWeapon(grouped(0, range = 800f), grouped(0, range = 820f)), "same weapon: no ids, ranges within 5 % match")
    check(!AttackState.sameWeapon(grouped(0, range = 800f), grouped(0, range = 900f)), "same weapon: no ids, ranges 12 % apart don't")

    // the selection when nothing is found (AAM.java:664-713): the heaviest group off autofire; all on autofire: none
    // (a missing group past the ship's last scores 1000, over any group on autofire)
    fun sized(group: Int, size: Int) = grouped(group, size = size)
    val gs = AttackState(listOf(sized(0, 1), sized(1, 2), sized(2, 3)))
    check(AttackState.nullPick(gs.groups, listOf(sized(0, 1), sized(1, 2), sized(2, 3))) { false } == 2, "null pick: heaviest manual group")
    check(AttackState.nullPick(gs.groups, listOf(sized(0, 1), sized(1, 2), sized(2, 3))) { it == 2 } == 1, "null pick: autofire groups lose to manual ones")
    check(AttackState.nullPick(gs.groups, listOf(sized(0, 1), sized(1, 2), sized(2, 3))) { true } == -1, "null pick: all on autofire -> none")
}
