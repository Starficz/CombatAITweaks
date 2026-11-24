package org.starficz.combataitweaks

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.input.InputEventAPI
import org.starficz.combataitweaks.trace.FlightRecorder
import org.starficz.combataitweaks.trace.TraceRecorder
import org.starficz.combataitweaks.ui.ConfigDialog.Companion.ENABLE_CAT_AI_TAG
import org.starficz.combataitweaks.frame.V3Ships
import org.starficz.combataitweaks.planner.Planner
/**
 * CAT's one combat plugin (registered in data/config/settings.json): gives CAT ships v3's AI, runs the fleet planner,
 * and feeds the test-game recorders. Until v3.5 it lived in predictor/PredictorManager.kt and also ran v2.
 */
class CatCombatPlugin : BaseEveryFrameCombatPlugin() {

    override fun advance(amount: Float, events: List<InputEventAPI>?) {
        val engine = Global.getCombatEngine() ?: return

        // v3 (docs/v3-design.md): a frame AI wrapping vanilla's, checked every frame (it re-wraps if replaced)
        for (ship in engine.ships) {
            if (ship.isFighter || ship.isHulk || !ship.isAlive) continue
            if (wantsCatAI(ship)) V3Ships.install(engine, ship)
        }

        if (engine.isPaused) return
        Planner.get(engine).advance(engine)
        // battle trace for offline analysis (dev mode or -Dcat.trace=true); also in battles without CAT ships, so the
        // same ships can be compared under vanilla's AI
        TraceRecorder.get(engine)?.advance(engine)
        FlightRecorder.get(engine)?.advance()
    }

    /**
     * Every player-side ship (owner 0: the player's fleet and allies, in the campaign, missions and the simulator;
     * the flagship only while on autopilot, V3Ships.install), plus ships enabled in the refit dialog and every
     * SCY hull on any side. Phase ships keep vanilla's AI (CAT doesn't fly phase cloaks).
     */
    private fun wantsCatAI(ship: ShipAPI): Boolean {
        if (System.getProperty("cat.vanilla") == "true") return false
        if (ship.hullSpec.isPhase) return false
        return ship.owner == 0 || ship.variant.hasTag(ENABLE_CAT_AI_TAG) || ship.hullSpec.sourceMod?.id == "SCY"
    }
}
