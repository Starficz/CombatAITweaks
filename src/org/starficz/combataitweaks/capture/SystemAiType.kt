package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipSystemAPI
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

/**
 * Each system's effect on its ship's engine stats, learned from a ship seen with it fully on (effect level 1): the
 * modifiers its stats script applies under "<id> effect" to max speed, acceleration, deceleration, turn acceleration and
 * max turn rate, as [flat, percent, mult] per stat (15 floats). A system with a vanilla AI type but its own stats
 * (a mod's, or microburn_omega / nova_burst / orion_device) then moves the sim's ship by its own numbers. Unseen: null
 * (the sim falls back to vanilla's known values for the AI type, then the system's AI hints).
 */
object EngineEffects {
    private val learned = HashMap<String, FloatArray>()

    @Synchronized
    fun of(systemId: String): FloatArray? = learned[systemId]

    @Synchronized
    fun learn(ship: ShipAPI) {
        val sys = ship.system ?: return
        val id = sys.specAPI?.id ?: return
        if (id in learned) return
        if (sys.state != ShipSystemAPI.SystemState.ACTIVE || sys.effectLevel < 0.999f) return
        val effect = SystemProfiles.effectId(id)
        val st = ship.mutableStats
        val out = FloatArray(15)
        var any = false
        for ((k, stat) in listOf(st.maxSpeed, st.acceleration, st.deceleration, st.turnAcceleration, st.maxTurnRate).withIndex()) {
            val m = StatView.of(stat).modifierOf(effect)
            out[k * 3] = m.flat; out[k * 3 + 1] = m.percent; out[k * 3 + 2] = m.mult
            if (!m.isNone) any = true
        }
        if (!any) return
        learned[id] = out
        Global.getLogger(EngineEffects::class.java).info("CAT learned engine effect of $id: ${out.joinToString(",")}")
    }
}
