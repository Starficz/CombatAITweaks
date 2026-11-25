package org.starficz.combataitweaks.sim.model

import org.starficz.combataitweaks.sim.weapons.*

/** The damage half of a snapshot: who can shoot, what is already in flight, and the defences of the ships involved. */
class DamageInputs(
    val shooters: List<SimShooter>,
    val shots: List<InFlightShot>,
    val missiles: List<InFlightMissile>,
    /**
     * Captured defences by ship id (modules inside): the protected ships, and the enemy ships near them that their
     * fire is resolved against (plan §13.2).
     */
    val defenses: Map<String, SimDefense>,
    val rules: DamageRules = DamageRules(),
    /** Point defense of the ships with captured defences, by ship id (plan §14): it shoots missiles at them. */
    val pointDefense: Map<String, PointDefense> = emptyMap(),
    /** The flares in flight ([InFlightFlare]); empty in older snapshots (capture15 and before). */
    val flares: List<InFlightFlare> = emptyList(),
) {
    val shooterById: Map<String, SimShooter> = shooters.associateBy { it.shipId }
}
