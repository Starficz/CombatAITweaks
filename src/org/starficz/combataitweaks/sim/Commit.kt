package org.starficz.combataitweaks.sim

// Pure: no game API, compiled into the unit tests with the rest of `sim`.

/** "Never within the horizon" for [Schedule] times. */
const val NEVER = Float.MAX_VALUE

/**
 * One ship's timeline in the commit forecast ([CommitPlanner]), in seconds from the snapshot: it advances (closes on
 * its nearest hostile) until [retreatAt], backs off from then, vents at [ventAt] (shield down, guns silent, flux
 * draining at its vent rate) until about [ventEnd], and after that advances again.
 */
class Schedule(val retreatAt: Float = NEVER, val ventAt: Float = NEVER, val ventEnd: Float = NEVER) {
    /** What it does at time [t]: back off from [retreatAt] until the vent is over, else close. */
    fun plan(t: Float): FleetPlan = if (t >= retreatAt && t < ventEnd) FleetPlan.BACK_OFF else FleetPlan.CLOSE

    override fun toString() = "retreat ${fmt(retreatAt)} vent ${fmt(ventAt)}-${fmt(ventEnd)}"

    private fun fmt(t: Float) = if (t >= NEVER) "-" else "%.2f".format(t)
}

/** What the commit plan has a ship do right now. */
enum class CommitOrder { ADVANCE, RETREAT, VENT }

/**
 * The commit plan (the user's design, 2026-11-16): every CAT ship advances, and the fleet forecast finds, for each,
 * the latest moment it must turn back and the earliest moment on the way back it can vent safely.
 *
 * - A ship's timeline is a [Schedule]: advance until its retreat time t_r, back off, vent at t_v, rejoin.
 * - Trouble: an overload, or hull lost over [Tuning.commitHullLoss] of its hull, before its vent (or over the whole
 *   horizon when it doesn't vent). A vent is unsafe when hull is lost while it's down (vent plus shield raise).
 * - The search bisects every ship's times at once, one fleet forecast per round, since one ship turning back moves
 *   the enemy's fire onto another: t_r between the latest time known safe and the earliest known to end in
 *   trouble, the vent's offset after t_r between the latest known unsafe and the earliest known safe.
 * - Ships already falling back (sticky, until they have vented) have t_r = 0: only their vent is searched.
 * - Order per batch: the whole fleet advancing first; each ship in trouble there gets a solo doom check (it alone
 *   retreats now): still in trouble means doomed, it retreats now. The bisection runs for the rest.
 */
object CommitPlanner {
    /** One CAT ship's brackets over a batch's rounds. */
    class Ship(val id: String, fallback: Boolean, guessRetreat: Float, guessVentOffset: Float) {
        /** Falling back (sticky, or doomed this batch): it retreats now, only its vent is searched. */
        var fallback = fallback
            private set
        /** Latest retreat time known safe, earliest known to end in trouble. */
        var rLo = 0f
        var rHi = NEVER
        var rTry = if (fallback) 0f else guessRetreat.coerceAtLeast(0f)
        /** Vent offset after t_r: latest known unsafe (negative: none), earliest known safe. */
        var vLo = -1f
        var vHi = NEVER
        var vTry = guessVentOffset.coerceAtLeast(0f)
        /** Flux per step from the last round (for the vent's length), or null before the first. */
        var flux: FloatArray? = null

        /** Doomed (even retreating alone now ends in trouble): it retreats now, from here on in this batch. */
        fun doom() {
            fallback = true
            rLo = 0f; rHi = NEVER; rTry = 0f
        }

        /** The retreat time the search settles on: the latest known safe, or never when advancing was fine. */
        fun retreat(): Float = if (rHi >= NEVER) rTry else rLo

        /** The vent offset it settles on: the earliest known safe, or never. */
        fun ventOffset(): Float = vHi
    }

    /** Per-ship results of one round, for [update]. */
    class Judged(val trouble: Float, val ventSafe: Boolean?,
                 /** What the trouble is: "overload", "hull", "armor" (the trade rule), or "" for none. */
                 val kind: String = "")

    /**
     * When [s] gets into trouble under [schedule] (-1: never): an overload or hull lost over [hullLimit] before the
     * vent, or over the whole horizon when it doesn't vent. And whether its vent was safe (null: no vent): hull lost
     * from the vent's start to its end plus the shield's raise is at most [ventHullLimit].
     */
    fun judge(o: DefenseOutcome, schedule: Schedule, hullLimit: Float, ventHullLimit: Float, unfoldTime: Float,
              horizon: Float,
              /** What it has dealt by each step ([dealt]), with the trade rule; else null. */
              dealtArmor: FloatArray? = null, armorSlack: Float = 0f,
              /** Armor lost while venting (the largest regional drop) that makes a vent unsafe, like hull. */
              ventArmorLimit: Float = 1f): Judged {
        val windowEnd = minOf(schedule.ventAt, horizon)
        var trouble = -1f
        var kind = ""
        if (o.overloadStart >= 0f && o.overloadStart < windowEnd) { trouble = o.overloadStart; kind = "overload" }
        for (i in 0 until o.steps) {
            val t = (i + 1) * DT
            if (t >= windowEnd || (trouble >= 0f && t >= trouble)) break
            if (o.hullLost[i] > hullLimit) { trouble = t; kind = "hull"; break }
            // armor trades for armor (or hull, or a kill): more lost than dealt (plus the slack) is a bad trade
            if (dealtArmor != null && o.armorLost[i] > dealtArmor[i] + armorSlack) { trouble = t; kind = "armor"; break }
        }
        var ventSafe: Boolean? = null
        if (schedule.ventAt < horizon) {
            val from = o.at(schedule.ventAt)
            val end = (if (o.ventEnd >= 0f) o.ventEnd else horizon) + unfoldTime
            val to = o.at(minOf(end, horizon))
            val before = if (from > 0) o.hullLost[from - 1] else 0f
            val armorBefore = if (from > 0) o.armorLost[from - 1] else 0f
            // shields down: any hull, and any armor (2026-11-16, the user: a safe vent takes no armor damage either)
            ventSafe = o.hullLost[to] - before <= ventHullLimit && o.armorLost[to] - armorBefore <= ventArmorLimit
        }
        return Judged(trouble, ventSafe, kind)
    }

    /**
     * What ship [id] has dealt by each step in [ships] (the trade rule's other side): its credited share (by raw
     * damage delivered) of each enemy's armor stripped and hull lost, plus that enemy's whole worth once it dies.
     * Hull and kills count so that armor spent on an enemy with little armor (stripped already, or none) or little
     * hull left still trades.
     */
    fun dealt(ships: Map<String, FleetShip>, id: String): FloatArray? {
        val me = ships[id] ?: return null
        val out = FloatArray(me.outcome.steps)
        for (e in ships.values) {
            if (e.defense.owner == me.defense.owner) continue
            val c = e.creditOf(id)
            if (c <= 0f) continue
            val armor = e.outcome.armorLost
            val hull = e.outcome.hullLost
            val dead = e.defense.hull - 1f
            for (i in out.indices) {
                val k = minOf(i, armor.size - 1)
                out[i] += c * (armor[k] + hull[k] + if (hull[k] >= dead) e.defense.worth else 0f)
            }
        }
        return out
    }

    /** Moves [s]'s brackets by its result [j] and sets its next tries ([resolution] seconds, over [horizon]). */
    fun update(s: Ship, j: Judged, resolution: Float, horizon: Float) {
        if (!s.fallback) {
            val t = s.rTry
            if (j.trouble >= 0f) {
                // too late (or advancing all along): the earliest known trouble moves in; a safe time that is no
                // longer safe (the others moved) starts over from now
                if (t >= NEVER) s.rHi = minOf(s.rHi, j.trouble)
                else {
                    if (t <= s.rLo) s.rLo = 0f
                    s.rHi = minOf(s.rHi, t)
                }
            } else if (t < NEVER) {
                s.rLo = maxOf(s.rLo, t)
                if (s.rHi <= s.rLo) s.rHi = NEVER
            }
            s.rTry = when {
                j.trouble < 0f && t >= NEVER -> NEVER                      // advancing the whole horizon is fine
                s.rHi >= NEVER -> NEVER                                     // known safe so far: try advancing on
                s.rHi - s.rLo <= resolution -> s.rLo                        // settled: the latest safe time
                else -> (s.rLo + s.rHi) / 2f
            }
        }
        // the vent, on the way back (only while it retreats within the horizon)
        val safe = j.ventSafe ?: return
        val o = s.vTry
        if (safe) s.vHi = minOf(s.vHi, o) else s.vLo = maxOf(s.vLo, o)
        if (s.vHi <= s.vLo) s.vHi = NEVER
        val lo = maxOf(s.vLo, -resolution)
        s.vTry = when {
            s.vHi < NEVER && s.vHi - lo <= resolution -> s.vHi              // settled: the earliest safe
            s.vHi < NEVER -> maxOf(0f, (lo + s.vHi) / 2f)
            s.vLo + resolution >= horizon -> NEVER                          // no safe vent within the horizon
            else -> (s.vLo + horizon) / 2f
        }
    }

    /**
     * [s]'s schedule for its next round: advance until its try, then back off, vent at its vent try, until its flux
     * (last round's, else [currentFlux]) has drained at [ventRate].
     */
    fun schedule(s: Ship, currentFlux: Float, ventRate: Float, final: Boolean = false): Schedule {
        val r = if (final) s.retreat() else s.rTry
        if (r >= NEVER) return Schedule()
        val off = if (final) s.ventOffset() else s.vTry
        if (off >= NEVER) return Schedule(r)
        val at = r + off
        val f = s.flux
        val fluxAt = if (f != null && f.isNotEmpty()) f[((at / DT).toInt() - 1).coerceIn(0, f.size - 1)] else currentFlux
        val length = fluxAt / ventRate.coerceAtLeast(1f)
        // a vent shorter than commitMinVentSeconds buys too little to drop the shields for (the user: >2 s); none
        if (length < Tuning.commitMinVentSeconds - 1e-4f) return Schedule(r)
        return Schedule(r, at, at + length)
    }

    /** Whether every ship's search has settled (no further round would change a try by more than [resolution]). */
    fun settled(ships: Collection<Ship>, resolution: Float): Boolean = ships.all { s ->
        (s.fallback || s.rHi >= NEVER || s.rHi - s.rLo <= resolution) &&
            (s.vHi >= NEVER || s.vHi - maxOf(s.vLo, -resolution) <= resolution || s.retreat() >= NEVER)
    }

    /**
     * What a ship does now under [schedule], forecast [age] seconds ago, with [margin] seconds of slack for the plan
     * being late: vent once its vent time is within the margin, retreat once its retreat time is.
     */
    fun order(schedule: Schedule?, age: Float, margin: Float, fallback: Boolean, ventMargin: Float = margin): CommitOrder {
        val now = age + margin
        return when {
            schedule != null && schedule.ventAt <= age + ventMargin -> CommitOrder.VENT
            fallback || (schedule != null && schedule.retreatAt <= now) -> CommitOrder.RETREAT
            else -> CommitOrder.ADVANCE
        }
    }
}
