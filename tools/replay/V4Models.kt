package org.starficz.combataitweaks.replay

import java.io.File
import org.starficz.combataitweaks.plan2.RolloutFeatures
import org.starficz.combataitweaks.plan2.RolloutModel
import org.starficz.combataitweaks.plan2.TerminalFeatures
import org.starficz.combataitweaks.plan2.TerminalModel
import org.starficz.combataitweaks.sim.model.JObj
import org.starficz.combataitweaks.sim.model.JsonR

// Loading the fitted v4 models (offline only: the JSON reader lives in tools/codec, and the game blocks file I/O).

private fun arr(o: JObj, k: String) = o.floats(k).map { it.toDouble() }.toDoubleArray()
@Suppress("UNCHECKED_CAST")
private fun mat(o: JObj, k: String) = (o.map[k] as List<Any?>).map { r -> (r as List<Any?>).map { JObj.toFloat(it).toDouble() }.toDoubleArray() }.toTypedArray()

/** A fitted stand-in (tools/v4/fit_rollout.py's JSON); its feature lists must match [RolloutFeatures]. */
fun loadRolloutModel(file: File): RolloutModel {
    val o = JsonR(file.readText()).parseObj()
    @Suppress("UNCHECKED_CAST")
    require((o.map["base"] as List<Any?>) == RolloutFeatures.BASE && (o.map["cand"] as List<Any?>) == RolloutFeatures.CAND) {
        "rollout model ${file.name}: feature lists differ from RolloutFeatures" }
    return RolloutModel(arr(o, "mean"), arr(o, "std"), mat(o, "stanceW"), arr(o, "stanceB"), mat(o, "fluxW"), arr(o, "fluxB"),
        arr(o, "sysW"), JObj.toFloat(o.map["sysB"]).toDouble(), arr(o, "cMean"), arr(o, "cStd"), arr(o, "candW"), file.name)
}

/** A fitted terminal value (tools/v4/futures.py's JSON); its names must match [TerminalFeatures]. */
fun loadTerminalModel(file: File): TerminalModel {
    val o = JsonR(file.readText()).parseObj()
    @Suppress("UNCHECKED_CAST")
    require((o.map["names"] as List<Any?>) == TerminalFeatures.NAMES) { "terminal model ${file.name}: feature names differ" }
    return TerminalModel(arr(o, "mean"), arr(o, "std"), arr(o, "w"), JObj.toFloat(o.map["b"]).toDouble(),
        JObj.toFloat(o.map["scale"]).toDouble(), file.name)
}
