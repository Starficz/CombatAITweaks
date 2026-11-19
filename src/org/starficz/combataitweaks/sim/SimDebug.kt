package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.sim.model.*

// Pure. A debugging aid for the detached runner: one ship's weapon states printed during a sim run. Off (null) in
// the game; the runner sets it from REPLAY_DEBUG_SHIP for the snapshot it wants (REPLAY_DEBUG_SNAP).

object SimDebug {
    /** Id prefix of the ship whose weapons are printed, or null (off). */
    @Volatile @JvmField var ship: String? = null
    /** Per weapon of the debug ship: [shots, damage] fired in the current sim run (thread-confined: one replay thread). */
    @JvmField val firedByWeapon = java.util.IdentityHashMap<SimWeapon, FloatArray>()
    /** Where the lines go. */
    @JvmField var out: (String) -> Unit = { println(it) }
}
