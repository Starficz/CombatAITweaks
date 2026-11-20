package org.starficz.combataitweaks.sim.systems

import org.starficz.combataitweaks.sim.model.*

// Pure. Vanilla's fortress shield (fortressshield.system, FortressShieldStats, its AI: RC7 combat/ai/system/intsuper.java)
// for the vanilla sim.

/** A system run by vanilla's fortress shield AI (AI type FORTRESS_SHIELD: fortressshield, a mod's); by id for older snapshots. */
fun isFortress(info: SystemInfo) = if (info.aiType.isNotEmpty()) info.aiType == "FORTRESS_SHIELD" else info.id == "fortressshield"

/**
 * One ship's fortress shield: a toggle (IN 1.5 s, ACTIVE until toggled off, OUT 1.5 s, no cooldown, no charges).
 * FortressShieldStats: shield damage taken x (1 - 0.9 x effect level), shield upkeep x0 while the script runs (IN,
 * ACTIVE, OUT); hard flux per second (2.5 % of the base capacity) while IN or ACTIVE; no firing during IN and ACTIVE
 * (the system's restrictions hold while the effect level is 1 or charging up: systems/return.java:409-411, RC7).
 * The level ramps are taken as steps at their midpoints ([stage]: the same integrated effect).
 */
class Fortress(val info: SystemInfo, phase: Float) {
    val inTime = if (info.inTime > 0f) info.inTime else 1.5f
    val outTime = if (info.outTime > 0f) info.outTime else 1.5f
    /** 0 idle, 1 in, 2 active, 3 out. */
    var state = if (info.state in 1..3) info.state else 0
    /** Engine seconds left in IN or OUT. */
    var left = if (info.state == 1 || info.state == 3) info.stateLeft.coerceAtLeast(0f) else 0f
    /** The AI's on-time (IN or ACTIVE), its next evaluation (0.25-0.5 s), the applied stage (-1: none yet). */
    var onTime = if (info.state in 1..2) 1f else 0f
    var nextEval = 0.25f * phase
    var stage = -2
    /** The four stages' defensive values ([Fortress.stages]), built from the ship's defence once. */
    var stages: Array<DefenseSystem>? = null

    val on get() = state == 1 || state == 2

    /** The stage for the current state: 0 first half of IN, 1 its second half and ACTIVE, 2 first half of OUT, 3 its second half, -1 idle. */
    fun stage(): Int = when (state) {
        1 -> if (left > 0.5f * inTime) 0 else 1
        2 -> 1
        3 -> if (left > 0.5f * outTime) 2 else 3
        else -> -1
    }

    /** Advances IN / OUT by [dt] engine seconds. */
    fun advance(dt: Float) {
        if (state == 1) { left -= dt; if (left <= 0f) { state = 2; left = 0f } }
        else if (state == 3) { left -= dt; if (left <= 0f) { state = 0; left = 0f } }
    }

    fun turnOn() { state = 1; left = inTime }
    fun turnOff() { if (state == 1 || state == 2) { state = 3; left = outTime } }

    companion object {
        /** FortressShieldStats.DAMAGE_MULT: shield damage taken x (1 - 0.9 x level). */
        const val DAMAGE_CUT = 0.9f

        /** The stages' defensive values for a ship with [def] (values with the system off) and system flux [fluxPerSecond]. */
        fun stages(def: SimDefense, fluxPerSecond: Float): Array<DefenseSystem> {
            val off = def.shieldDamageTakenMult
            val full = off * (1f - DAMAGE_CUT)
            val armor = def.armor?.armorDamageTakenMult ?: 1f
            val hull = def.armor?.hullDamageTakenMult ?: 1f
            fun s(mult: Float, restricted: Boolean) = DefenseSystem(Float.MAX_VALUE, 0f, mult, armor, hull, 0f,
                noFiring = restricted, fluxPerSecond = if (restricted) fluxPerSecond else 0f, hardFlux = true)
            return arrayOf(s(off, true), s(full, true), s(full, false), s(off, false))
        }
    }
}
