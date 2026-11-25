package org.starficz.combataitweaks.planner

import com.fs.starfarer.api.Global
import org.starficz.combataitweaks.plan2.ModelJson
import org.starficz.combataitweaks.plan2.RolloutModel
import org.starficz.combataitweaks.plan2.TerminalModel

/**
 * v4's fitted models as the mod ships them (docs/v4-design.md §6.1, §7; the measured r1T configuration): the rollout
 * stand-in and the terminal value, read once per game session through the game's own loader from the mod's
 * data/config/combataitweaks/v4/ (the offline copies: tools/v4/fit_rollout.py, tools/v4/futures.py).
 */
object V4Game {
    const val ROLLOUT_PATH = "data/config/combataitweaks/v4/rollout-r1.json"
    const val TERMINAL_PATH = "data/config/combataitweaks/v4/terminal.json"

    /** Both models, or null when either file is missing or unreadable (logged once; the planner then stays on v3.5). */
    class Models(val rollout: RolloutModel, val terminal: TerminalModel)

    @Volatile private var loaded = false
    @Volatile private var models: Models? = null

    /** The models (main thread on the first call: the game's loader). */
    @Synchronized
    fun models(): Models? {
        if (loaded) return models
        loaded = true
        val log = Global.getLogger(V4Game::class.java)
        models = try {
            val s = Global.getSettings()
            Models(ModelJson.rollout(s.loadText(ROLLOUT_PATH), "rollout-r1.json"), ModelJson.terminal(s.loadText(TERMINAL_PATH), "terminal.json"))
                .also { log.info("CAT v4: models loaded (rollout ${it.rollout.name}, terminal ${it.terminal.name})") }
        } catch (e: Throwable) {
            log.error("CAT v4: model load failed ($ROLLOUT_PATH, $TERMINAL_PATH): v3.5's planner runs instead", e)
            null
        }
        return models
    }
}
