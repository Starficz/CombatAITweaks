package org.starficz.combataitweaks.sim.motion

import kotlin.math.max
import kotlin.math.min
import org.starficz.combataitweaks.sim.model.*

/**
 * How close a ship closes on its target when it advances. Until v3.5 this was v2's enemy plan "commit and kill"
 * (which enemies commit to a ship, their hold ranges, their pursuit); only the advance range is still used.
 */
object Pursuit {

    /** Vanilla presses up to 200 units closer when the target has more flux; the worst case always does. */
    const val PRESS_IN = 200f
    /** Inside the main group's fire reach by this much: drift doesn't take it out of range. */
    const val HOLD_MARGIN = 50f

    /**
     * Centre-to-centre distance [ship] closes to on its target (radius [targetRadius]) when it advances: its own
     * engagement range + radii, pressed in by [PRESS_IN] (without vanilla's live range, which CAT's own range flags
     * would distort), and no farther than where its main group really fires.
     */
    fun approachDistance(ship: SimShip, targetRadius: Float): Float {
        val radii = ship.collisionRadius + targetRadius
        val hold = ship.engagementRange + radii - PRESS_IN
        // no farther than where its shortest non-PD weapons really fire (even vs unshielded ~0.6r hulls), less a margin for drift
        val fires = if (ship.fireRange > 0f) ship.fireRange + targetRadius * (if (ship.fireBeam) 0.4f else 0.6f) - HOLD_MARGIN
            else Float.MAX_VALUE
        return max(200f + radii, min(hold, fires))
    }
}
