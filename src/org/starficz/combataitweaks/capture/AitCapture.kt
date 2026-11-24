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

    /**
     * The LunaLib settings the sim reads (sim/VanillaSim.kt, Attack.kt, AitFacing.kt, PointDefense.kt): key -> getter.
     * Dev tooling reads the rest itself ([readSettings] with its own list).
     */
    val SETTING_GETTERS = listOf(
        "aitweaks_staggered_fire_threshold" to "getDouble",
        "aitweaks_enable_needler_fix" to "getBoolean",
        "aitweaks_strict_use_less_vs_shields" to "getBoolean",
        "aitweaks_allow_beams_through_shields" to "getBoolean",
        "aitweaks_use_vanilla_ai" to "getBoolean",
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

    /** Reads AI Tweaks' LunaLib settings ([keys]: key -> getter) via reflection, sorted by key; empty when unavailable. */
    fun readSettings(keys: List<Pair<String, String>> = SETTING_GETTERS): Map<String, String> {
        val mgr = Global.getSettings().modManager
        if (!mgr.isModEnabled(MOD_ID) || !mgr.isModEnabled("lunalib")) return emptyMap()
        return runCatching {
            val cls = Class.forName("lunalib.lunaSettings.LunaSettings", false, Global.getSettings().scriptClassLoader)
            val out = TreeMap<String, String>()
            for ((key, getter) in keys) {
                val v = ReflectionUtils.invoke(cls, getter, MOD_ID, key) ?: continue
                out[key] = v.toString()
            }
            out
        }.getOrElse { emptyMap() }
    }
}
