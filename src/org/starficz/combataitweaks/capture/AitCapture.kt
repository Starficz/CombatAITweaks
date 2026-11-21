package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.WeaponAPI
import org.starficz.combataitweaks.ReflectionUtils
import java.util.TreeMap

/**
 * Runtime detection and capture for Genir's AI Tweaks (`aitweaks`). Uses class-name string matching because AI
 * Tweaks loads its core classes in its own classloader, and reads its LunaLib settings via reflection so CAT needs
 * no LunaLib dependency.
 */
object AitCapture {
    const val MOD_ID = "aitweaks"
    const val EXTENDED_AI = "com.genir.aitweaks.core.shipai.ExtendedShipAI"
    const val CUSTOM_AI = "com.genir.aitweaks.core.shipai.CustomShipAI"
    const val AUTOFIRE_AI = "com.genir.aitweaks.core.shipai.autofire.AutofireAI"
    const val HEF_AI = "com.genir.aitweaks.launcher.HighEnergyFocus"

    private val SETTING_GETTERS = listOf(
        "aitweaks_enable_fleet_cohesion_ai" to "getBoolean",
        "aitweaks_ai_core_personality" to "getString",
        "aitweaks_fleetwide_search_destroy" to "getBoolean",
        "aitweaks_fleetwide_custom_ai" to "getBoolean",
        "aitweaks_staggered_fire_threshold" to "getDouble",
        "aitweaks_enable_needler_fix" to "getBoolean",
        "aitweaks_enable_beam_sweep" to "getBoolean",
        "aitweaks_strict_use_less_vs_shields" to "getBoolean",
        "aitweaks_allow_beams_through_shields" to "getBoolean",
        "aitweaks_use_vanilla_ai" to "getBoolean",
        "aitweaks_shield_assist_keybind" to "getInt",
        "aitweaks_aim_bot_keybind" to "getInt",
        "aitweaks_aim_bot_rotate_ship" to "getBoolean",
        "aitweaks_aim_bot_target_junk" to "getBoolean",
        "aitweaks_aim_bot_perfect" to "getBoolean",
        "aitweaks_enable_devmode" to "getBoolean",
        "aitweaks_highlight_custom_ai" to "getBoolean",
        "aitweaks_remove_combat_map_grid" to "getBoolean",
        "aitweaks_enable_simulator_custom_ai" to "getBoolean",
        "aitweaks_enable_all_custom_ai" to "getBoolean",
        "aitweaks_enable_title_screen_fire" to "getBoolean",
        "aitweaks_hide_hullmods" to "getBoolean",
    )

    fun isEnabled(): Boolean = Global.getSettings().modManager.isModEnabled(MOD_ID)

    fun shipAiKind(ship: ShipAPI): String = when (ship.shipAI?.javaClass?.name) {
        EXTENDED_AI -> "ext"
        CUSTOM_AI -> "custom"
        else -> ""
    }

    fun isAitAutofire(ship: ShipAPI, w: WeaponAPI): Boolean =
        ship.getWeaponGroupFor(w)?.getAutofirePlugin(w)?.javaClass?.name == AUTOFIRE_AI

    fun isAitHef(ship: ShipAPI): Boolean =
        ship.system?.specAPI?.getAIScriptClassName() == HEF_AI

    fun aitHullmods(ship: ShipAPI): List<String> =
        ship.variant?.hullMods?.filter { it.startsWith("aitweaks_") }?.sorted() ?: emptyList()

    /** Reads AI Tweaks' LunaLib settings via reflection, sorted by key; empty when unavailable. */
    fun readSettings(): Map<String, String> {
        val mgr = Global.getSettings().modManager
        if (!mgr.isModEnabled(MOD_ID) || !mgr.isModEnabled("lunalib")) return emptyMap()
        return runCatching {
            val cls = Class.forName("lunalib.lunaSettings.LunaSettings", false, Global.getSettings().scriptClassLoader)
            val out = TreeMap<String, String>()
            for ((key, getter) in SETTING_GETTERS) {
                val v = ReflectionUtils.invoke(cls, getter, MOD_ID, key) ?: continue
                out[key] = v.toString()
            }
            out
        }.getOrElse { emptyMap() }
    }

    /** Compact per-ship summary string for battle traces when AI Tweaks is enabled. */
    fun shipSummary(ship: ShipAPI, isCat: Boolean): String {
        val aiTag = if (isCat) "cat" else shipAiKind(ship).ifEmpty { "van" }
        var nwAll = 0
        var nwAit = 0
        for (w in ship.allWeapons) {
            if (w.isDecorative || w.slot.isDecorative || w.type == WeaponAPI.WeaponType.MISSILE) continue
            nwAll++
            if (isAitAutofire(ship, w)) nwAit++
        }
        val sb = StringBuilder().append(aiTag).append(" w").append(nwAit).append('/').append(nwAll)
        if (isAitHef(ship)) sb.append(" +hef")
        for (hm in aitHullmods(ship)) sb.append(' ').append(hm)
        return sb.toString()
    }
}
