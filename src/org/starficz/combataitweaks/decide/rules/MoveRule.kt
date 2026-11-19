package org.starficz.combataitweaks.decide

// Pure: no game API, compiled into the unit tests with `sim` (test/run-unit-tests.ps1).

/** The movement states (plan §8.2). The names are published as BEHAVIOR_STATE. */
enum class MoveState { ADVANCE, HOLD, BACK_OFF, DISENGAGE, VENTING }

/** What a movement option does with the ship. */
enum class MoveKind { HOLD, ADVANCE, BACK_OFF }

/**
 * What an option trades over the horizon (plan §13.3), in shares of each ship so sizes compare:
 * - damage: cost (hull x 3 + armor) lost / the ship's worth (max hull x 3 + armor rating). Permanent.
 * - flux: net flux gained / max flux, its own firing included; an overload counts as 1. Recoverable.
 *
 * Taken is the ship's own; dealt is summed over the enemies it fires at, from its fire and its side's.
 */
class Trade(val dealtDamage: Float, val takenDamage: Float, val dealtFlux: Float, val takenFlux: Float)

/** One option's predicted outcome over the rest of the horizon (plan §8.2). */
class MoveOption(
    val name: String,
    val kind: MoveKind,
    /** Uses the ship's mobility system now. */
    val system: Boolean,
    val hullLost: Float,
    /** Worst regional armor drop, in armor points. */
    val armorLost: Float,
    /** Seconds until the ship overloads, or -1 when it doesn't within the horizon. */
    val overloadsIn: Float,
    /** Flux and hard flux levels (0..1) at the end of the horizon. */
    val endFlux: Float,
    val endHardFlux: Float,
    /**
     * Judged as "do it for the reaction time, then escape" (named `HOLD~`, `ADVANCE~`): ok means the ship can still
     * get out once it changes its mind. False: kept up for the whole horizon (plain `HOLD`, back-offs).
     */
    val escape: Boolean = false,
    /** What it trades (plan §13.3); null when not predicted (then it counts as favourable). */
    val trade: Trade? = null,
    /**
     * The standoff `HOLD` (plan §13.4): it keeps out of reach for the whole horizon, so its own branch is both its
     * safety and its flux. Wins over `HOLD~` and plain `HOLD` (then kept for the vent) in judging the `HOLD` state.
     */
    val standoff: Boolean = false,
    /**
     * Uses the ship's defensive system now (plan §11b, `+DEFENSE`): a variant of the option with the same name
     * without the suffix. Picked over it only when it clearly saves something ([MoveRule.withDefense]).
     */
    val defense: Boolean = false,
    /** Seconds until the ship first loses armor or hull, or overloads (Float.MAX_VALUE: not within the horizon). */
    val troubleIn: Float = Float.MAX_VALUE,
) {
    val cost get() = MoveRule.cost(armorLost, hullLost)
}

class MoveInputs(
    val options: List<MoveOption>,
    val venting: Boolean,
    /** While venting: the movement option the vent decision chose (plan §8.1), if CAT ordered the vent. */
    val ventOption: String?,
    val fluxLevel: Float,
    /** Hull lost over the horizon above this makes an option not ok. */
    val hullLimit: Float,
    /** The state driven last time (before hysteresis). */
    val previous: MoveState?,
    /** How far the ship is outside the range `ADVANCE` closes to (0 when at or inside it). */
    val advanceGap: Float,
    val forceAdvanceIfFluxBelowLevel: Float,
    val backoffIfFluxAboveLevel: Float,
    val backoffIfHardfluxAboveLevel: Float,
    val reengageIfFluxDropsBelowLevel: Float,
    /** The ship burns its system to advance only while the advance keeps flux at or below this. */
    val maxFluxLevelRaiseToHarass: Float,
    /**
     * How long before the trouble a `+DEFENSE` variant saves from the defensive system is used: its charge-up, a
     * buffer against mispredicted timing, and the decision's latency ([MoveRule.withDefense]). 0: as soon as it saves.
     */
    val defenseLead: Float = 0f,
    /**
     * The ship's own outcome in the fleet forecast (everyone advancing on their nearest enemy, each enemy's fire
     * landing once), as an `ADVANCE` option; null without one (then only the worst case counts).
     */
    val fleetAdvance: MoveOption? = null,
    /**
     * The danger call: the ship's own outcome backing off now while its friends hold and each enemy fires at its
     * nearest ship, as a `BACK_OFF` option; null without one. When it is ok the ship isn't in danger (it can still
     * get out), so it may advance or hold; when it isn't, it backs off.
     */
    val fleetEscape: MoveOption? = null,
    /**
     * How much the worst case counts against the fleet forecasts ([fleetEscape] for safety, [fleetAdvance] for flux
     * and trade), by the officer's personality: 1 is the worst case only (today's CAT), 0 the fleet forecasts only.
     */
    val worstCaseWeight: Float = 1f,
    /**
     * The fleet plan's choice for this ship ([org.starficz.combataitweaks.sim.FleetPlanner]): true advance, false
     * hold, null without a plan (then the ship's own trade test decides). It replaces the trade test and the kiting
     * check; the danger call and the flux limit still apply.
     */
    val fleetPlanAdvance: Boolean? = null,
    /** The commit plan's order for this ship now (null: off): advance, or fall back (retreat, vent). */
    val commit: org.starficz.combataitweaks.sim.CommitOrder? = null,
)

class MoveChoice(
    val state: MoveState,
    /** The option to drive; null when there is none of the needed kind. */
    val option: MoveOption?,
    /** One line with the numbers behind the choice, for the decision trace (plan §8.6). */
    val reason: String,
)

/**
 * The movement decision (plan §8.2). Over the horizon an option is ok with no overload and hull lost within the
 * limit; its cost is hull x 3 + armor. `ADVANCE` has two branches, one per question:
 * - safety reads the "then escape" variant (`ADVANCE~`): doing it for the reaction time and then backing off must
 *   still be ok (the ship re-decides every tick, so that is the real risk);
 * - the flux limits read the plain one (`ADVANCE`: close to range and stay), the flux it builds if it keeps doing it.
 *
 * `HOLD` is the standoff (plan §13.4, `STANDOFF`): just outside every enemy's gun reach, so its one branch answers
 * both. Without one (no target) it falls back to `HOLD~` for safety and keeping still (`HOLD`) for flux.
 *
 * | state       | when                                                                  | drives                     |
 * |-------------|-----------------------------------------------------------------------|----------------------------|
 * | `ADVANCE`   | `ADVANCE~` ok, `ADVANCE` end flux <= forceAdvance, end hard flux <= its level, `ADVANCE` trades favourably ([favourable]) | `ADVANCE~` (+system to close a gap at low flux) |
 * | `HOLD`      | `STANDOFF` ok, its end flux <= backoff level, end hard flux <= its level | `STANDOFF`          |
 * | `BACK_OFF`  | some back-off ok                                                      | the cheapest ok one        |
 * | `DISENGAGE` | nothing ok; kept until flux < reengage level                          | the cheapest back-off      |
 *
 * Nothing ok means running, even from a ship it can't outrun: player ships would rather not die, and running toward
 * friendly ships ([ALLY_BACK_OFF], preferred on a tie) gives them the chance to bail it out, which the worst case
 * doesn't count.
 * | `VENTING`   | while venting                                                         | the vent's option          |
 */
object MoveRule {
    /** A system variant must cost at most this fraction of the plain option, and save [SYSTEM_MIN_SAVING]. */
    val SYSTEM_GAIN get() = org.starficz.combataitweaks.sim.Tuning.systemGain
    val SYSTEM_MIN_SAVING get() = org.starficz.combataitweaks.sim.Tuning.systemMinSaving
    /** The system is used to advance only from this far outside the advance range. */
    const val ADVANCE_SYSTEM_GAP = 300f
    /** The back-off flown by vanilla's flags; the 4b directions are named `BACK_OFF@<degrees>`. */
    const val VANILLA_BACK_OFF = "BACK_OFF"
    /** The back-off toward the nearby friendly ships. */
    const val ALLY_BACK_OFF = "BACK_OFF@ally"
    /** Shares below this are nothing (a stray hit, flux noise). */
    const val TRADE_EPS = 0.01f
    /** Suffix of an option's variant with the ship's defensive system used now (plan §11b). */
    const val DEFENSE_SUFFIX = "+DEFENSE"

    fun cost(armor: Float, hull: Float) = VentRule.cost(armor, hull)

    fun ok(o: MoveOption, hullLimit: Float) = o.overloadsIn < 0f && o.hullLost <= hullLimit

    /**
     * Whether a trade is worth making (plan §13.3), any of:
     * - free: the ship takes nothing (closing in from out of reach);
     * - damage: it deals more damage share than it takes (permanent loss must be a win);
     * - flux: it deals at least the flux share it takes (an even flux trade is enough, or nobody engages first while
     *   shields absorb everything).
     */
    fun favourable(t: Trade?): Boolean {
        if (t == null) return true
        if (t.takenDamage <= TRADE_EPS && t.takenFlux <= TRADE_EPS) return true
        if (t.dealtDamage > TRADE_EPS && t.dealtDamage > t.takenDamage) return true
        return t.dealtFlux > TRADE_EPS && t.dealtFlux >= t.takenFlux
    }

    /**
     * Kiting (plan §13.4): the standoff [hold] deals damage or flux while taking no damage, closing in ([advance],
     * kept up the whole horizon) takes more, and it doesn't beat its trade: more net damage share (dealt - taken), or more
     * net flux share at no worse net damage. Then holding at the standoff wins over advancing into the enemy's guns.
     */
    fun kitesBetter(hold: MoveOption, advance: MoveOption?): Boolean {
        if (!hold.standoff) return false
        val s = hold.trade ?: return false
        if (s.takenDamage > TRADE_EPS || (s.dealtDamage <= TRADE_EPS && s.dealtFlux <= TRADE_EPS)) return false
        val a = advance?.trade ?: return true
        // closing in costs nothing more (nothing reaches it there either): no reason to hang back
        if (a.takenDamage <= s.takenDamage + TRADE_EPS && a.takenFlux <= s.takenFlux + TRADE_EPS) return false
        val dS = s.dealtDamage - s.takenDamage; val dA = a.dealtDamage - a.takenDamage
        val fS = s.dealtFlux - s.takenFlux; val fA = a.dealtFlux - a.takenFlux
        val advanceBetter = dA > dS + TRADE_EPS || (dA >= dS - TRADE_EPS && fA > fS + TRADE_EPS)
        return !advanceBetter
    }

    /** The state the rule wants now, with its option (before hysteresis). */
    fun decide(i: MoveInputs): MoveChoice = choose(wanted(i), i)

    private fun wanted(i: MoveInputs): MoveState {
        if (i.venting) return MoveState.VENTING
        // the commit plan decides: advance, or back off (to vent on the way)
        when (i.commit) {
            org.starficz.combataitweaks.sim.CommitOrder.ADVANCE -> return MoveState.ADVANCE
            org.starficz.combataitweaks.sim.CommitOrder.RETREAT, org.starficz.combataitweaks.sim.CommitOrder.VENT ->
                return MoveState.BACK_OFF
            null -> {}
        }
        if (i.previous == MoveState.DISENGAGE && i.fluxLevel > i.reengageIfFluxDropsBelowLevel) return MoveState.DISENGAGE
        val stand = stand(i)
        val advance = judged(i, MoveKind.ADVANCE)
        val advanceFlux = keepingOn(i, MoveKind.ADVANCE) ?: stand ?: advance
        val hold = judged(i, MoveKind.HOLD)
        val holdFlux = if (hold?.standoff == true) hold else stand ?: hold
        val holdDefense = hold?.let { defenseOf(i, it) }
        val fleet = i.fleetAdvance
        val escape = i.fleetEscape
        // the officer's personality: how much the worst case counts against the fleet forecasts (worstCaseWeight w:
        // 1 = worst case only, as before; 0 = fleet forecasts only)
        val w = if (fleet == null && escape == null) 1f else i.worstCaseWeight.coerceIn(0f, 1f)
        // the danger call: is it still safe to stay in the fight? On the worst case, the option's own branch; on the
        // fleet forecast, the escape (backing off now, friends holding, each enemy on its nearest ship): while that
        // gets out fine, nothing forces the ship back yet. Blended by w.
        fun safeOn(worst: MoveOption?): Boolean = when {
            escape == null -> worst != null && ok(worst, i.hullLimit)
            worst == null -> w < 0.5f && ok(escape, i.hullLimit)
            else -> blendedOk(worst, escape, w, i.hullLimit)
        }
        val holdOk = (safeOn(hold) && blendedFluxBelow(holdFlux ?: escape, escape, w, i.backoffIfFluxAboveLevel, i)) ||
            (holdDefense != null && ok(holdDefense, i.hullLimit) && fluxBelow(holdDefense, i.backoffIfFluxAboveLevel, i))
        val fullAdvance = keepingOn(i, MoveKind.ADVANCE)
        val safe = advance != null && safeOn(advance)
        // the flux and trade tests can be switched off (sim/Tuning, the "advance unless unsafe" experiment): then the
        // ship advances whenever it is safe and its current flux is under the back-off level, and backs off to vent
        // from there. Kiting (a standoff that deals damage for free) still wins over closing in.
        val fluxOk = if (org.starficz.combataitweaks.sim.Tuning.advanceNeedsFlux >= 0.5f) {
            val worst = advanceFlux
            if (worst == null) fleet != null && fluxBelow(fleet, i.forceAdvanceIfFluxBelowLevel, i)
            else blendedFluxBelow(worst, fleet, w, i.forceAdvanceIfFluxBelowLevel, i)
        } else i.fluxLevel <= i.backoffIfFluxAboveLevel
        val tradeOk = org.starficz.combataitweaks.sim.Tuning.advanceNeedsTrade < 0.5f ||
            favourable(blendTrade(fullAdvance?.trade, fleet?.trade, w))
        val planned = i.fleetPlanAdvance
        if (planned != null) {
            if (planned && safe && fluxOk) return MoveState.ADVANCE
        } else if (safe && fluxOk && tradeOk && !(holdOk && kitesBetter(hold!!, fullAdvance))) {
            return MoveState.ADVANCE
        }
        if (holdOk) return MoveState.HOLD
        if (i.options.any { it.kind == MoveKind.BACK_OFF && ok(it, i.hullLimit) }) return MoveState.BACK_OFF
        return MoveState.DISENGAGE
    }

    private fun fluxBelow(o: MoveOption, level: Float, i: MoveInputs) =
        o.endFlux <= level && o.endHardFlux <= i.backoffIfHardfluxAboveLevel

    /**
     * Advancing is safe on the blend of [worst] (its "then escape" branch) and [fleet] at worst-case weight [w]: the
     * hull lost, weighted, within [hullLimit], and an overload as a weighted vote (blocked at half or more). At w = 1
     * this is [ok] on the worst case; at 0, on the fleet forecast; in between an overload in either blocks it.
     */
    fun blendedOk(worst: MoveOption, fleet: MoveOption, w: Float, hullLimit: Float): Boolean {
        val hull = w * worst.hullLost + (1f - w) * fleet.hullLost
        val overloadVote = w * (if (worst.overloadsIn >= 0f) 1f else 0f) + (1f - w) * (if (fleet.overloadsIn >= 0f) 1f else 0f)
        return hull <= hullLimit && overloadVote < 0.5f
    }

    private fun blendedFluxBelow(worst: MoveOption?, fleet: MoveOption?, w: Float, level: Float, i: MoveInputs): Boolean {
        if (worst == null) return fleet != null && fluxBelow(fleet, level, i)
        if (fleet == null) return fluxBelow(worst, level, i)
        val flux = w * worst.endFlux + (1f - w) * fleet.endFlux
        val hard = w * worst.endHardFlux + (1f - w) * fleet.endHardFlux
        return flux <= level && hard <= i.backoffIfHardfluxAboveLevel
    }

    /** The trade blended at worst-case weight [w]; either alone when the other is missing. */
    fun blendTrade(worst: Trade?, fleet: Trade?, w: Float): Trade? {
        if (fleet == null) return worst
        if (worst == null) return fleet
        fun mix(a: Float, b: Float) = w * a + (1f - w) * b
        return Trade(mix(worst.dealtDamage, fleet.dealtDamage), mix(worst.takenDamage, fleet.takenDamage),
            mix(worst.dealtFlux, fleet.dealtFlux), mix(worst.takenFlux, fleet.takenFlux))
    }

    /** Plain `HOLD`: keeping still for the whole horizon. */
    private fun stand(i: MoveInputs) = keepingOn(i, MoveKind.HOLD)

    /** The plain option of a kind: kept up for the whole horizon (no escape, no system, not the standoff). */
    private fun keepingOn(i: MoveInputs, kind: MoveKind) =
        i.options.firstOrNull { it.kind == kind && !it.system && !it.defense && !it.escape && !it.standoff }

    /**
     * The option a state is judged by: the standoff, else its "then escape" variant when there is one, else the
     * plain one.
     */
    private fun judged(i: MoveInputs, kind: MoveKind): MoveOption? {
        val candidates = i.options.filter { it.kind == kind && !it.system && !it.defense }
        return candidates.firstOrNull { it.standoff } ?: candidates.firstOrNull { it.escape } ?: candidates.firstOrNull()
    }

    /** [base]'s `+DEFENSE` variant, or null. */
    fun defenseOf(i: MoveInputs, base: MoveOption): MoveOption? =
        i.options.firstOrNull { it.defense && it.name == base.name + DEFENSE_SUFFIX }

    /**
     * [base], or its `+DEFENSE` variant when the variant is ok and [base] isn't, or it clearly saves: at most
     * [SYSTEM_GAIN] of [base]'s cost and [SYSTEM_MIN_SAVING] less (the system's uses are kept for when they matter).
     */
    fun withDefense(i: MoveInputs, base: MoveOption?): MoveOption? {
        if (base == null) return null
        val d = defenseOf(i, base) ?: return base
        return if (better(d, base, i.hullLimit) && due(base, i)) d else base
    }

    /**
     * Whether the defensive variant [d] is worth using over [base] (see [withDefense]): ok where [base] isn't, or
     * (both ok, or neither) clearly cheaper.
     */
    private fun better(d: MoveOption, base: MoveOption, hullLimit: Float): Boolean {
        val dOk = ok(d, hullLimit); val baseOk = ok(base, hullLimit)
        if (dOk != baseOk) return dOk
        return d.cost <= base.cost * SYSTEM_GAIN && base.cost - d.cost >= SYSTEM_MIN_SAVING
    }

    /**
     * As late as still covers the trouble: the defensive system is used once [base]'s first armor or hull loss (or
     * overload) is within [MoveInputs.defenseLead]. Until then the plain option is driven and a later decision uses it;
     * the variant still counts for whether the state is ok.
     */
    private fun due(base: MoveOption, i: MoveInputs) = base.troubleIn <= i.defenseLead

    /** [state] with the option it drives and the reason line. */
    fun choose(state: MoveState, i: MoveInputs): MoveChoice {
        val option = when (state) {
            MoveState.ADVANCE -> advanceOption(i)
            MoveState.HOLD -> {
                // the option HOLD is judged by with its defensive system first: that may be what makes HOLD ok
                val held = judged(i, MoveKind.HOLD)
                val d = held?.let { defenseOf(i, it) }
                // the fleet plan said hold: hold where it is and fight from there, as the plan's forecast had it
                // (World.fleet's HOLD), not the standoff out of every enemy's reach
                val inPlace = if (i.fleetPlanAdvance == false &&
                    org.starficz.combataitweaks.sim.Tuning.fleetPlanHoldInPlace >= 0.5f) stand(i) else null
                when {
                    inPlace != null -> withDefense(i, inPlace)
                    held != null && d != null && better(d, held, i.hullLimit) -> if (due(held, i)) d else held
                    else -> withDefense(i, held?.takeIf { ok(it, i.hullLimit) } ?: stand(i) ?: held)
                }
            }
            MoveState.BACK_OFF -> pickBackOff(i.options.filter { it.kind == MoveKind.BACK_OFF && ok(it, i.hullLimit) },
                i.hullLimit, i.defenseLead, i.options) ?: pickBackOff(i.options.filter { it.kind == MoveKind.BACK_OFF },
                i.hullLimit, i.defenseLead, i.options)
            MoveState.DISENGAGE -> pickBackOff(i.options.filter { it.kind == MoveKind.BACK_OFF }, i.hullLimit, i.defenseLead,
                i.options)
            MoveState.VENTING -> i.options.firstOrNull { it.name == i.ventOption && !it.system && !it.defense }
                ?: pickBackOff(i.options.filter { it.kind == MoveKind.BACK_OFF && !it.system && !it.defense })
        }
        val head = if (option != null) "$state ${option.name}" else "$state (no option)"
        return MoveChoice(state, option, if (Explain.enabled) head + ": " + table(i) else head)
    }

    /** `ADVANCE`, or its system variant to close a real gap while keeping still would leave flux low. */
    private fun advanceOption(i: MoveInputs): MoveOption? {
        val plain = judged(i, MoveKind.ADVANCE)
        val sys = i.options.firstOrNull { it.kind == MoveKind.ADVANCE && it.system }
        val flux = (stand(i) ?: sys)?.endFlux ?: 1f
        if (sys != null && ok(sys, i.hullLimit) && i.advanceGap > ADVANCE_SYSTEM_GAP &&
            flux <= i.maxFluxLevelRaiseToHarass) return sys
        return plain
    }

    /**
     * The cheapest back-off; on a tie toward the friendly ships ([ALLY_BACK_OFF]), then vanilla's own direction
     * ([VANILLA_BACK_OFF]), then the lowest end flux. A system variant only when it clearly saves something (keep the
     * system for later). The same for a `+DEFENSE` variant ([better]).
     */
    fun pickBackOff(
        candidates: List<MoveOption>, hullLimit: Float = Float.MAX_VALUE, defenseLead: Float = 0f,
        /** Every option, to find a defensive variant's plain twin among those [candidates] left out. */
        all: List<MoveOption> = candidates,
    ): MoveOption? {
        val plain = candidates.filter { !it.system && !it.defense }.minWithOrNull(compareBy<MoveOption>(
            { it.cost },
            { when (it.name) { ALLY_BACK_OFF -> 0; VANILLA_BACK_OFF -> 1; else -> 2 } },
            { it.endFlux },
        ))
        val sys = candidates.filter { it.system }.minByOrNull { it.cost }
        val moving = when {
            plain == null -> sys
            sys == null -> plain
            sys.cost <= plain.cost * SYSTEM_GAIN && plain.cost - sys.cost >= SYSTEM_MIN_SAVING -> sys
            else -> plain
        }
        val d = candidates.filter { it.defense }.minByOrNull { it.cost } ?: return moving
        // its trouble: the plain back-off it replaces (vanilla's direction), else the one it would drive
        val plainOf = all.firstOrNull { !it.defense && d.name == it.name + DEFENSE_SUFFIX } ?: moving
        // not due yet: the plain one (null here makes the caller look among the back-offs that aren't ok)
        if (plainOf != null && plainOf.troubleIn > defenseLead) return moving
        return if (moving == null || better(d, moving, hullLimit)) d else moving
    }

    /**
     * Every option in a few numbers: "ADVANCE ovl 4.2s, HOLD hull 310>80, BACK_OFF cost 85 flux 0.62", with the trade
     * where predicted: "trade d 0.05/0.01 f 0.62/0.40" (damage and flux shares, dealt/taken).
     */
    fun table(i: MoveInputs): String = (if (i.fleetPlanAdvance == null) "" else
        "plan " + (if (i.fleetPlanAdvance) "ADVANCE" else "HOLD") + ", ") +
        (i.options + listOfNotNull(i.fleetAdvance, i.fleetEscape)).joinToString(", ") { o ->
        val head = when {
            o.overloadsIn >= 0f -> "%s ovl %.1fs".format(o.name, o.overloadsIn)
            o.hullLost > i.hullLimit -> "%s hull %.0f>%.0f".format(o.name, o.hullLost, i.hullLimit)
            else -> "%s cost %.0f flux %.2f".format(o.name, o.cost, o.endFlux)
        }
        val t = o.trade ?: return@joinToString head
        head + " trade d %.2f/%.2f f %.2f/%.2f".format(t.dealtDamage, t.takenDamage, t.dealtFlux, t.takenFlux)
    }
}

/**
 * [MoveRule] with hysteresis (plan §8.2): a new state must win for [delay] seconds in a row before the ship switches
 * to it, except into `DISENGAGE` or `VENTING`, and out of `VENTING` (the vent is over).
 */
class MoveDecider(private val delay: Float = 0.5f) {
    var state: MoveState? = null
        private set
    private var pending: MoveState? = null
    private var pendingSince = 0f

    fun decide(now: Float, i: MoveInputs): MoveChoice {
        val wanted = MoveRule.decide(i)
        val current = state
        // the commit plan's orders already carry their margin: no extra delay
        val immediate = current == null || wanted.state == current || wanted.state == MoveState.DISENGAGE ||
            i.commit != null ||
            wanted.state == MoveState.VENTING || current == MoveState.VENTING
        if (immediate) {
            state = wanted.state
            pending = null
            return wanted
        }
        if (pending != wanted.state) {
            pending = wanted.state
            pendingSince = now
        }
        if (now - pendingSince >= delay) {
            state = wanted.state
            pending = null
            return wanted
        }
        val held = MoveRule.choose(current!!, i)
        return MoveChoice(held.state, held.option, if (!Explain.enabled) held.reason
            else held.reason + " (wants %s for %.1fs)".format(wanted.state, now - pendingSince))
    }

    fun reset() {
        state = null
        pending = null
    }
}
