package org.starficz.combataitweaks.oracle

// Offline only. The Lanchester strength-ratio value (docs/oracle-design.md §5.6, draft 3; REPLAY_ORACLE_VALUE=lanchester):
//   V = ln S_own - ln S_enemy, a side's strength S = (sum of its live ships' dps) x (sum of their effective hit points).
// - Ships: owner 0/1, no fighters, no modules (the sim's agents), alive (hull > 0). Own: the CAT side.
// - dps: a ship's summed sustainedDps of its non-PD weapons, as plan2's Options.scene reads it off the snapshot's
//   shooters; constant over a run, a dead ship's 0.
// - Effective HP: TargetScene.effectiveHp(hull, armor left, shielded, down, max flux, flux per damage x the shield
//   damage-taken mult), read off the run's live defence state when V is evaluated (user, 2026-11-27):
//   - armor left: the sum of the ship's live armor cells (the armor points DefenseOutcome.armorHpLost counts, the
//     game's totalDamageToArmor unit; TerminalFeatures.armorLevel's sum, not its level); modules excluded;
//   - shield: its full capacity (max flux / flux per damage) x w, w = max(0, 1 - down time left / H) (user,
//     2026-11-27): H the oracle's horizon; down time left the overload's time left, or (venting) the vent's time left
//     (flux / vent rate, the stepper's ventLeft) plus the shield's raise time (unfoldTime); not down, w = 1; without a
//     shield 0. The current flux doesn't enter.
// - A run's value: V at the horizon - V at the root, each side's S floored at [FLOOR_SHARE] x its S at the root (a
//   wiped-out side: a large but finite drop). Per engagement cluster in the oracle (its CAT ships vs its enemies: the
//   bandits record their cluster's value). A side without strength at the root (no ships, or no non-PD dps) stays
//   without it over the run (dps is constant): its term is 0.
// - Fighters' damage is not in dps (a known gap); the old terminal value is not added.

import kotlin.math.ln
import kotlin.math.max
import org.starficz.combataitweaks.plan.TargetScene
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.model.ShieldKind
import org.starficz.combataitweaks.sim.model.SimDefense
import org.starficz.combataitweaks.sim.model.Snapshot

internal object Lanchester {
    /** The floor on a side's strength, as a share of its strength at the run's start (§5.6). */
    const val FLOOR_SHARE = 1e-3

    /** Each ship's dps (non-PD sustained, Options.scene's) by ship id. */
    fun dpsById(snap: Snapshot): Map<String, Float> =
        snap.inputs.shooters.associate { sh -> sh.shipId to sh.weapons.filter { !it.pd }.sumOf { it.sustainedDps.toDouble() }.toFloat() }

    /** [dpsById] in the order of [ids] (a run's agent order), 0 for a ship without shooters. */
    fun dpsOf(snap: Snapshot, ids: List<String>): FloatArray { val m = dpsById(snap); return FloatArray(ids.size) { m[ids[it]] ?: 0f } }

    /**
     * A ship's effective hit points (TargetScene.effectiveHp) at [hull] and [armorLeft] (its armor cells' sum): the
     * shield's full capacity weighted by [shieldWeight] of [downLeft] over [horizon].
     */
    fun effHp(d: SimDefense, hull: Float, armorLeft: Float, downLeft: Float, horizon: Float): Float =
        TargetScene.effectiveHp(hull, armorLeft, d.shield != ShieldKind.NONE, false, d.maxFlux * shieldWeight(downLeft, horizon),
            d.fluxPerDamage * d.shieldDamageTakenMult)

    /** The shield term's weight: 1 when not down, else how soon the shield comes back within [horizon], max(0, 1 - left / H). */
    fun shieldWeight(downLeft: Float, horizon: Float): Float = if (downLeft <= 0f) 1f else max(0f, 1f - downLeft / max(1e-3f, horizon))

    /** Seconds until the shield can be up again: the overload's time left, else (venting) the vent's left plus the raise time; 0: not down. */
    fun downLeft(d: SimDefense, overloadLeft: Float, venting: Boolean, ventLeft: Float): Float = when {
        overloadLeft > 0f -> overloadLeft
        venting -> ventLeft + d.unfoldTime
        else -> 0f
    }

    /** The sum of an armor grid's cells (0 without armor). */
    fun cellSum(cells: FloatArray?): Float { if (cells == null) return 0f; var t = 0f; for (c in cells) t += c; return t }

    /** Strength (sum dps x sum effective HP) of the live ships among [agents] of [run], [dps] by agent index. */
    fun strength(run: VanillaSim.Run, agents: IntArray, dps: FloatArray, horizon: Float): Double {
        val sim = run.sim
        var sd = 0.0; var sh = 0.0
        for (k in agents) {
            val a = sim.agents[k]
            if (!sim.alive(a)) continue
            sd += dps[k]
            sh += agentHp(a, horizon)
        }
        return sd * sh
    }

    /** An agent's effective HP now (live defence state and timers); 1 without a defence (as Options.scene). */
    fun agentHp(a: VanillaSim.Agent, horizon: Float): Float {
        val d = a.def ?: return 1f
        val st = a.stepper ?: return 1f
        return effHp(d, st.hull, cellSum(st.armorCells), downLeft(d, st.overloadLeft, st.venting, st.ventLeft), horizon)
    }

    /** One side's strength from per-ship values: [alive], [dps], [hp] (the pure form the tests and the snapshot reader use). */
    fun strength(alive: BooleanArray, dps: FloatArray, hp: FloatArray, members: IntArray): Double {
        var sd = 0.0; var sh = 0.0
        for (k in members) if (alive[k]) { sd += dps[k]; sh += hp[k] }
        return sd * sh
    }

    /** V = ln S_own - ln S_enemy, each floored at [FLOOR_SHARE] x its value [own0] / [enemy0] (null: no floor). */
    fun v(own: Double, enemy: Double, own0: Double? = null, enemy0: Double? = null): Double =
        ln(floored(own, own0)) - ln(floored(enemy, enemy0))

    private fun floored(s: Double, s0: Double?): Double = if (s0 == null) s else max(s, FLOOR_SHARE * s0)

    /** One side's part of a run's value: ln of its strength at the end (floored) over its strength at the start; 0 without one. */
    fun term(s0: Double, s1: Double): Double = if (s0 <= 0.0) 0.0 else ln(max(s1, FLOOR_SHARE * s0) / s0)

    /** A run's value: V at the end - V at the start, from the sides' strengths at the start ([own0], [enemy0]) and the end. */
    fun delta(own0: Double, enemy0: Double, own1: Double, enemy1: Double): Double = term(own0, own1) - term(enemy0, enemy1)

    /** Per cluster of [st]: its CAT ships' strength, then its enemies' (2 x clusters), on [run] now ([horizon]: H, s). */
    fun clusters(run: VanillaSim.Run, st: OracleState, dps: FloatArray, horizon: Float): DoubleArray {
        val out = DoubleArray(2 * st.clusters)
        for (c in 0 until st.clusters) {
            out[2 * c] = strength(run, st.clusterShips[c], dps, horizon)
            out[2 * c + 1] = strength(run, st.clusterEnemies[c], dps, horizon)
        }
        return out
    }

    /** Per cluster: the run's value from the strengths at its start ([s0]) and end ([s1]), both from [clusters]. */
    fun deltas(s0: DoubleArray, s1: DoubleArray): DoubleArray =
        DoubleArray(s0.size / 2) { c -> delta(s0[2 * c], s0[2 * c + 1], s1[2 * c], s1[2 * c + 1]) }

    /**
     * A captured snapshot's sides (the real state, sanity checks): per ship of [snap] (owner 0/1, no fighters, no
     * modules) its alive flag, dps and effective HP from the captured defence (Options.scene's inputs).
     */
    class SnapSides(val ids: List<String>, val owner: IntArray, val alive: BooleanArray, val dps: FloatArray, val hp: FloatArray,
                    val hull: FloatArray, val armor: FloatArray) {
        fun side(o: Int): Double = strength(alive, dps, hp, owner.indices.filter { owner[it] == o }.toIntArray())
    }

    /**
     * The captured timers: the overload's time left as captured; a vent's time left from the captured flux over the
     * vent rate (no captured vent timer: the sim's own stepper starts its ventLeft the same way).
     */
    fun snapSides(snap: Snapshot, horizon: Float): SnapSides {
        val defs = snap.fullInputs().defenses
        val dps = dpsById(snap)
        val ships = snap.ships.filter { !it.isFighter && !it.isModule && it.owner in 0..1 }
        val n = ships.size
        val alive = BooleanArray(n); val d = FloatArray(n); val hp = FloatArray(n); val hull = FloatArray(n); val armor = FloatArray(n)
        for ((k, s) in ships.withIndex()) {
            val df = defs[s.id]
            alive[k] = df == null || df.hull > 0f
            d[k] = dps[s.id] ?: 0f
            armor[k] = cellSum(df?.armor?.cells)
            hp[k] = if (df == null) 1f else effHp(df, df.hull, armor[k],
                downLeft(df, df.overloadLeft, df.isVenting, if (df.isVenting) df.flux / df.ventRate.coerceAtLeast(1f) else 0f), horizon)
            hull[k] = df?.hull ?: 0f
        }
        return SnapSides(ships.map { it.id }, IntArray(n) { ships[it].owner }, alive, d, hp, hull, armor)
    }
}
