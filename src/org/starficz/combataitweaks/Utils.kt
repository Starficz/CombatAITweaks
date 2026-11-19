package org.starficz.combataitweaks

import com.fs.starfarer.api.combat.ShipSystemAPI
import org.starficz.combataitweaks.ReflectionUtils.invoke

/**
 * Calculates the on time remaining (IN + ACTIVE + OUT) for a ShipSystem.
 * Returns full time if not currently active.
 */
fun ShipSystemAPI.getOnTimeRemaining(): Float {
    return when (this.state) {
        ShipSystemAPI.SystemState.IN -> {
            val remainingIn = this.chargeUpDur * (1f - this.effectLevel)
            val activeDur = if (this.specAPI.isToggle) 1000000f else this.chargeActiveDur

            remainingIn + activeDur + this.chargeDownDur
        }

        ShipSystemAPI.SystemState.ACTIVE -> {
            val chargeUp = this.chargeUpDur
            val activeDur = if (this.specAPI.isToggle) 1000000f else this.chargeActiveDur
            val totalDur = chargeUp + activeDur

            // Algebraically solve for float_6 (elapsedActive) using the vanilla ChargeTracker formula:
            // DisplayedLevel = (ChargeUp + Elapsed) / (ChargeUp + Active)
            val elapsedActive = if (totalDur > 0f) {
                (this.invoke("getDisplayedChargeLevel") as Float * totalDur) - chargeUp
            } else {
                0f
            }

            val remainingActive = (activeDur - elapsedActive).coerceAtLeast(0f)

            remainingActive + this.chargeDownDur
        }

        ShipSystemAPI.SystemState.OUT -> this.chargeDownDur * this.effectLevel
        ShipSystemAPI.SystemState.IDLE -> this.chargeUpDur + this.chargeActiveDur + this.chargeDownDur
        ShipSystemAPI.SystemState.COOLDOWN -> this.chargeUpDur + this.chargeActiveDur + this.chargeDownDur
    }
}
