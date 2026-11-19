package org.starficz.combataitweaks.runtime

import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.CombatFleetManagerAPI
import org.starficz.combataitweaks.ReflectionUtils.invoke

/**
 * Game calls with no API, for the tuning harness (native-smoke/live/check-mod, Java: it can't use java.lang.reflect in
 * a mod, nor ReflectionUtils' @JvmSynthetic extensions). Nothing in CAT itself uses these.
 */
object HarnessHooks {
    /** Opens the tactical view (the war room, what Tab does: CombatState.showWarroom). False when it couldn't. */
    @JvmStatic
    fun showWarroom(engine: CombatEngineAPI): Boolean {
        val ui = engine.combatUI ?: return false
        if (ui.isShowingCommandUI) return true
        return runCatching { ui.invoke("showWarroom"); true }.getOrDefault(false)
    }

    /**
     * Deploys every ship in [fleetManager]'s reserves as vanilla does at a battle's start (CombatFleetManager.deployAll:
     * vanilla's formation, the initial deployment burn), with its deploy line [edgeOffset] in from the map edge. Vanilla
     * passes (map height - standoff range) / 2 for both sides when no deployment dialog is shown (CombatState, a
     * translation of obfuscated code). False when it couldn't.
     */
    @JvmStatic
    fun deployAll(fleetManager: CombatFleetManagerAPI, edgeOffset: Float): Boolean =
        runCatching { fleetManager.invoke("deployAll", edgeOffset); true }.getOrDefault(false)
}
