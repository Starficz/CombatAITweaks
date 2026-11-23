package org.starficz.combataitweaks.config

import org.starficz.combataitweaks.config.Tuning.Group
import org.starficz.combataitweaks.config.Tuning.knob

/**
 * Additional judge/margin behaviour values (`Group.JUDGE`), kept in a separate initializer so
 * [Tuning]'s `<clinit>` stays well under HotSpot's huge-method limit while registering every knob in [Tuning.knobs].
 */
object JudgeTuning {
    /**
     * Extra seconds of missile time-to-impact past [Tuning.marginWindow] over which a not-yet-fired missile
     * launcher's surprise burst fades linearly down to its steady `sustainedDps * marginWindow` (0: hard cutoff at
     * `marginWindow`). Long-range / slow / DEM missiles take many seconds to arrive and are already simulated in
     * flight and on launch by `VanillaSim`.
     */
    val marginMissileFade by knob("marginMissileFade", 1.5f, 0f, 5f, Group.JUDGE)

    /**
     * Hard cap on [org.starficz.combataitweaks.plan.Margin.margin] as a fraction of the ship's `maxFlux`: keeps
     * the event margin a near-cap timing buffer so extreme enemy burst alpha can never declare trouble at 0% flux
     * (real instant overloads from low flux are still caught directly by `overloadStart`).
     */
    val marginMaxFrac by knob("marginMaxFrac", 0.50f, 0.1f, 1f, Group.JUDGE)

    /** Ensures `JudgeTuning`'s knobs are registered in [Tuning] when [Tuning] initializes first. */
    internal fun ensureRegistered() {}
}
