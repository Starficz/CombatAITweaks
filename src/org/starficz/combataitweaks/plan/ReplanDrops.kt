package org.starficz.combataitweaks.plan

// Pure: no game API (the sim's CAT ships call it, VanillaSim.catReplan; the unit tests check the rules).

import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.model.DT
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The forecast's later re-plans ([Tuning.replanDrops]; the user's design, 2026-11-20). In game the planner re-plans
 * every ~0.11 s: any plan whose vent test passes starts a vent (FrameAI.shouldVent, Orders.ventOk), and a bleed branch
 * holds the shield down for its seconds from the newest plan's snapshot (FrameAI.bleeding), so a ship that stays on
 * the branch keeps bleeding. A sim forecasts one plan, whose only deliberate drops were its own: one bleed from t = 0
 * and at most one sim vent, so its ships held their shields into overloads the real ones vented before (base5: 7.2 %
 * of the raw landing on CAT ships overloaded in the sim, 1.1 % real; 3.4 % venting, 10.9 % real).
 *
 * Here a sim's CAT ship decides again at every re-plan point ([isReplan]) as those later plans would, from the
 * forecast the snapshot's search already has (no new sim: the raw landing on it in its last hold sim, as the vent test
 * reads it, [CatShield.Forecast.rawIn]) with the vent test's own judge ([Judge.quiet], [Judge.tooShort]) on its
 * state in this sim (flux, hard flux); a bleed branch's drop is renewed against the load of the drop the search chose
 * ([bleed]). Only renewals: a bleed a later plan would start on a ship holding now is not modelled (base5: most of the
 * real raw landing on bleeding CAT ships, 6.1 % of 7.8 %, came on ships flying hold at the snapshot), nor a vent a
 * later plan's net value picks under fire (the vent branch). The forecast came from a sim in which the ship didn't vent later; what a vent
 * changes after it isn't in it (accepted: the planner's own vent test reads the same thing), and since it is the
 * search's, computed before the plan's sims, a plan sim's drops never feed its own forecast.
 */
object ReplanDrops {
    /** Steps between re-plan points: [Tuning.replanEvery] in whole sim steps, at least one. */
    fun every(): Int = max(1, (Tuning.replanEvery / DT).roundToInt())

    /** Sim step [i] is a re-plan point: every [every] steps after the snapshot (t = 0 is the plan itself). */
    fun isReplan(i: Int, every: Int): Boolean = i > 0 && i % every == 0

    /** Whether a sim gets the re-plans: [searchTry], a search round's try (level 2), else a published plan's (level 1). */
    fun on(searchTry: Boolean): Boolean = Tuning.replanDrops >= if (searchTry) 2f else 1f

    /**
     * A later plan's vent test on one CAT ship at a re-plan point (Search.ventTest's candidate test): free to vent
     * ([free]: not venting or overloaded; [canVent]: a vent rate), flux worth venting ([Tuning.noFlux] of [maxFlux]), and
     * a quiet vent window in the forecast: [windowRaw], the raw landing over the vent ([length] s at the flux now) plus
     * the shield's raise time, at most [Tuning.quietRaw] ([Judge.quiet]); a vent no longer than [Tuning.minVentInRange]
     * not while a weapon reaches an enemy ship ([inRange], asked only then). Null [windowRaw] (no forecast covers the
     * point): no vent.
     */
    inline fun vent(flux: Float, maxFlux: Float, free: Boolean, canVent: Boolean, length: Float, windowRaw: Float?,
                    inRange: () -> Boolean): Boolean {
        if (!free || !canVent || windowRaw == null || flux < Tuning.noFlux * maxFlux) return false
        if (Judge.tooShort(length) && inRange()) return false
        return Judge.quiet(windowRaw)
    }

    /**
     * A later plan keeping a bleed branch ([Branch.BLEED_SHORT], [Branch.BLEED_LONG], [bleed] s): the drop renewed for
     * [bleed] s from the re-plan point when the ship is [free] (not venting or overloaded, no system holding its shield),
     * has a [shield], still has hard flux to bleed (the branch's offer gate, [Tuning.bleedBranchFlux] of [maxFlux]), and
     * the drop isn't riskier than the one the search chose: [windowRaw], the forecast's raw over the renewed drop plus
     * the raise time, at most [accepted], the raw over the branch's own drop in the same forecast (the bleed sim the
     * search picked the branch on), or quiet ([Judge.quiet]). In game the branch stays chosen across re-plans until a
     * verified switch moves it, which takes a better branch: fire heavier than when it was chosen. Null [windowRaw]:
     * no renewal.
     */
    fun bleed(bleed: Float, hardFlux: Float, maxFlux: Float, free: Boolean, shield: Boolean, windowRaw: Float?,
              accepted: Float): Boolean =
        bleed > 0f && free && shield && windowRaw != null && hardFlux >= Tuning.bleedBranchFlux * maxFlux &&
            (windowRaw <= accepted || Judge.quiet(windowRaw))
}
