package org.starficz.combataitweaks.plan2

// Pure: no game API. v4's value and its judging under noise (docs/v4-design.md §6.3, §7).

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.config.V4Tuning
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.sim.VanillaSim

/** Why a candidate was or wasn't accepted ([Score.accept]). */
enum class Verdict(val accepted: Boolean) {
    ACCEPT(true),
    /** Its paired gain was positive in fewer than K - 1 of K draws. */
    FEW_POSITIVE(false),
    /** Its mean gain didn't beat the paired spread ([V4Tuning.v4AcceptZ] standard errors, at least [V4Tuning.v4MinGain]). */
    SPREAD(false),
    /** Its risk-adjusted score wasn't higher (its worst draw cost more than its mean gained). */
    RISK(false),
}

/** One CAT ship's outcome in one draw (sim): its value and whether it was in trouble. */
class ShipDraw(val value: Float, val died: Boolean, val overloaded: Boolean, val trouble: Boolean)

object Score {
    /**
     * [id]'s value in [r] (§7): its net value (dealt - own cost: armor cheap, hull dearer as it runs out, a death at
     * [Tuning.deathCost] x worth, an overload's tail; [Judge.net]) less the risk term's explicit penalties for a death
     * ([V4Tuning.v4DeathRisk]) and an overload begun within the horizon ([V4Tuning.v4OverloadRisk]), both x its worth.
     */
    fun ship(id: String, r: Map<String, VanillaSim.Result>): ShipDraw {
        val me = r[id] ?: return ShipDraw(0f, false, false, false)
        val d = me.defense ?: return ShipDraw(0f, false, false, false)
        val o = me.outcome ?: return ShipDraw(0f, false, false, false)
        val net = Judge.net(id, r).let { if (it.isFinite()) it else 0f }
        val died = Judge.deathTime(id, r) >= 0f
        val ovl = d.overloadLeft <= 0f && o.overloadStart > 0f
        val lostShare = if (o.steps > 0) o.hullLost[o.steps - 1] / max(1f, d.maxHull) else 0f
        val v = net - (if (died) V4Tuning.v4DeathRisk * d.worth else 0f) - (if (ovl) V4Tuning.v4OverloadRisk * d.worth else 0f)
        return ShipDraw(v, died, ovl, died || ovl || lostShare > V4Tuning.v4HullDrop)
    }

    fun mean(v: DoubleArray): Double = if (v.isEmpty()) 0.0 else v.sum() / v.size

    /** Risk-adjusted score of a scope's draws (§6.3): mean - [lambda] x (mean - the worst draw). */
    fun score(v: DoubleArray, lambda: Float = V4Tuning.v4RiskLambda): Double {
        if (v.isEmpty()) return 0.0
        val m = mean(v)
        return m - lambda * (m - v.min())
    }

    /** Sample standard deviation (0 for fewer than two). */
    fun sd(v: DoubleArray): Double {
        if (v.size < 2) return 0.0
        val m = mean(v)
        return sqrt(v.sumOf { (it - m) * (it - m) } / (v.size - 1))
    }

    /** The paired gains of [cand] over [inc], draw by draw (same salts). */
    fun gains(inc: DoubleArray, cand: DoubleArray): DoubleArray = DoubleArray(min(inc.size, cand.size)) { cand[it] - inc[it] }

    /**
     * The paired acceptance rule (§6.3): a candidate replaces the incumbent when its gain is positive in at least K - 1
     * of the K shared draws, its mean gain beats [z] standard errors of the gains (a one-sided test) and [minGain], and
     * its risk-adjusted [score] is higher.
     */
    fun accept(inc: DoubleArray, cand: DoubleArray, z: Float = V4Tuning.v4AcceptZ, minGain: Float = V4Tuning.v4MinGain,
               lambda: Float = V4Tuning.v4RiskLambda): Verdict {
        val g = gains(inc, cand)
        val k = g.size
        if (k == 0) return Verdict.FEW_POSITIVE
        if (g.count { it > 0.0 } < max(1, k - 1)) return Verdict.FEW_POSITIVE
        val m = mean(g)
        if (m <= max(minGain.toDouble(), z * sd(g) / sqrt(k.toDouble()))) return Verdict.SPREAD
        if (score(cand, lambda) <= score(inc, lambda)) return Verdict.RISK
        return Verdict.ACCEPT
    }
}
