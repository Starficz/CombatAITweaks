package org.starficz.combataitweaks.plan2

// Pure: no game API. v4's tactical layer (docs/v4-design.md §6): one decision model for every CAT ship.

/** How a ship moves relative to its target (§6.1). */
enum class Stance(val code: String) {
    /** Close to its approach range ([org.starficz.combataitweaks.sim.motion.Pursuit.approachDistance]) and fight. */
    PRESS("p"),
    /** Keep its current range to the target (at least the approach range, at most its gun reach): no closing in. */
    HOLD("h"),
    /** Retreat from the enemies that reach it (v3's retreat, from t = 0). */
    BACK("b"),
}

/** What a ship does with its flux (§6.1). */
enum class FluxUse(val code: String) {
    /** CAT's shield rule. */
    NORMAL("n"),
    /** The shield held down for [org.starficz.combataitweaks.config.V4Tuning.v4Bleed] s from t = 0: hard flux drains. */
    BLEED("b"),
    /** Vent at t = 0. */
    VENT("v"),
}

/** A CAT-controlled mobility system's use at t = 0 (§6.1). */
enum class SysUse(val code: String) { HOLD("h"), USE("u") }

/** Which part of an intent a candidate changes. */
enum class Part { STANCE, TARGET, FLUX, SYS }

/**
 * One CAT ship's intent, held until the next decision (§6.1). [target]: an enemy ship id, null for its nearest (the
 * sim's closest pick).
 */
data class Intent(
    val stance: Stance = Stance.PRESS,
    val target: String? = null,
    val flux: FluxUse = FluxUse.NORMAL,
    val sys: SysUse = SysUse.HOLD,
    /**
     * A pressing or holding ship's back-off time (s from the decision's snapshot; [org.starficz.combataitweaks.config.V4Tuning.v4BackTimes]):
     * the stance until then, then the back-off; -1: none. Always -1 for [Stance.BACK] (it backs off at 0).
     */
    val backAt: Float = -1f,
) {
    /** Short trace form: stance (with "@t" for a timed back-off), flux, system, then the target's first 8 characters ("-": nearest). */
    fun code(): String = stance.code + (if (backAt >= 0f) "@" + fmtTime(backAt) else "") + flux.code + sys.code + ":" + (target?.take(8) ?: "-")

    private fun fmtTime(t: Float): String = if (t == t.toInt().toFloat()) t.toInt().toString() else t.toString()

    /** The part that differs from [o] (the first, in [Part] order); null when equal. */
    fun changed(o: Intent): Part? = when {
        stance != o.stance || backAt != o.backAt -> Part.STANCE
        target != o.target -> Part.TARGET
        flux != o.flux -> Part.FLUX
        sys != o.sys -> Part.SYS
        else -> null
    }
}

/** One candidate of a coordinate-ascent pass: [id]'s intent changed to [intent] (one part), everyone else as incumbent. */
class Candidate(val id: String, val intent: Intent, val part: Part) {
    /** Its rotation key ([Tactical]'s carried "last tried" clock). */
    val key: String get() = id + "|" + intent.code()
}
