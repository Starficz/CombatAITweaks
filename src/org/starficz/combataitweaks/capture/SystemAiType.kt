package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.ShipSystemSpecAPI
/**
 * A ship system's vanilla AI type ("BURN_DRIVE", "BURN_DRIVE_TOGGLE", "MANEUVERING_JETS", "PHASE_DISPLACER",
 * "DRONE_STRIKE", ...): the `aiType` of its .system file, which picks the AI the game runs for it, so a modded system
 * with a vanilla AI type behaves as that AI. "CUSTOM": the system brings its own AI script; "": unknown.
 *
 * Read from the spec object first: the API has no getter, but the game's spec class has a public getAiType() whose
 * enum constants are the .system strings (parsed with Enum.valueOf: obf loading/O0OO.java:286-299). The .system JSON is
 * the last resort. Cached per system id.
 */
object SystemAiType {
    private val cache = HashMap<String, String>()

    @Synchronized
    fun of(spec: ShipSystemSpecAPI): String = cache.getOrPut(spec.id) { read(spec) }

    private fun read(spec: ShipSystemSpecAPI): String {
        if (!spec.aiScriptClassName.isNullOrBlank()) return "CUSTOM"
        runCatching {
            val m = spec.javaClass.getMethod("getAiType")
            m.invoke(spec)?.toString()?.let { return it }
        }
        return runCatching {
            Global.getSettings().loadJSON("data/shipsystems/${spec.id}.system").optString("aiType", "")
        }.getOrDefault("")
    }
}
