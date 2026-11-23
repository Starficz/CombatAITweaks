package org.starficz.combataitweaks.plan

// Pure: no game API. The planner's search (docs/v3-design.md §7, §14), shared by the game's planner thread and the
// detached runner's `v3plan` models so the runner replays exactly what the planner does.

import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.NEVER
import org.starficz.combataitweaks.sim.model.ShieldKind
import org.starficz.combataitweaks.sim.model.SimShip
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.config.SystemTuning
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import kotlin.math.hypot
import kotlin.math.min
/** What a CAT ship does at the snapshot besides its retreat time: one of the search's branches. */
enum class Branch(val code: String) {
    /** CAT's shield rule ([CatShield]: up under threat, else down); the sim vent only in a quiet gap after retreating. */
    HOLD("h"),
    /**
     * As [HOLD], with the shield held down for [Tuning.bleedShort] s from t = 0 (hard flux drains; guns keep firing),
     * then the rule again: an alternative to venting (the user, 2026-11-20; vanilla's behaviour module bleeds so too).
     */
    BLEED_SHORT("b"),
    /** As [BLEED_SHORT], held down [Tuning.bleedLong] s. */
    BLEED_LONG("B"),
    /** Vents at t = 0. */
    VENT("v");

    /** Seconds the branch holds the shield down from t = 0 (0: none). */
    fun bleed(): Float = when (this) {
        BLEED_SHORT -> Tuning.bleedShort
        BLEED_LONG -> Tuning.bleedLong
        else -> 0f
    }
}


/**
 * The net-value gain a switch needs (docs/v3-design.md §14 "Net value and target rules"), given
 * the size of the incumbent's numbers [scale] (dealt + own cost, [Judge.netScale]): a floor of [Tuning.switchMinGain]
 * and a share [Tuning.switchGainShare], so the sims' noise (dealt depends on what every other ship does) can't flip a
 * choice.
 */
/** A ship published to retreat at [published] (relative to that snapshot) is retreating [dt] s later (the frame AI's rule). */
fun retreatingBy(published: Float, dt: Float): Boolean = published < NEVER && published - dt < Tuning.retreatBuffer

/** [t] as published for a ship that [wasRetreating]: it resumes advancing only when [t] is [Tuning.retreatResume] away. */
fun resumeHeld(t: Float, wasRetreating: Boolean): Float =
    if (Tuning.retreatResume > 0f && wasRetreating && t < Tuning.retreatResume) 0f else t

fun netMargin(scale: Float): Float = maxOf(Tuning.switchMinGain, Tuning.switchGainShare * scale)

/**
 * A ship's best branch other than hold, worth [best], gives way to hold (worth [hold], net scale [holdScale]) when it
 * doesn't beat it by [netMargin] ([Tuning.switchMarginOnce] 0, today's), or doesn't beat it at all
 * ([Tuning.switchMarginOnce] 1: the margin is paid once, in verification's cluster sim).
 */
fun keepsHold(best: Float, hold: Float, holdScale: Float): Boolean =
    best < hold + if (Tuning.switchMarginOnce != 0f) 0f else netMargin(holdScale)

/**
 * Whether a target-rule move is kept (docs/v3-design.md §14): the cluster's net value with it, [cand], beats the
 * incumbent plan's, [base], by [netMargin] of the incumbent's [scale]; a move only back to [TargetRule.CLOSEST] (the
 * default) needs any gain, as a branch switch back to hold does.
 */
fun ruleAccepted(base: Double, cand: Double, scale: Float, toClosest: Boolean): Boolean =
    cand > base + if (toClosest) 0f else netMargin(scale)

/** The flux tie-break's band ([fluxTie]) for an incumbent whose numbers (dealt + own cost) are [scale]. */
fun tieBand(scale: Float): Float = maxOf(Tuning.tieBand, Tuning.tieBandShare * scale)

/**
 * The flux tie-break ([Tuning.fluxTieBreak], docs/v3-design.md §14 "Flux trade tie-break"): an incumbent worth [base]
 * (net value) with flux trade [baseTrade] against a candidate worth [cand] with [candTrade], the incumbent's numbers
 * [scale]. When both are trouble-free ([troubleFree]) and the net values are within [tieBand] of each other, the flux
 * trade decides: true, the candidate wins (its trade is better by more than [Tuning.tieTradeMin]); false, the
 * incumbent stays. Null: no tie (the switch is off, trouble, or the net values are apart): net value decides as before.
 */
fun fluxTie(base: Double, cand: Double, baseTrade: Double, candTrade: Double, scale: Float, troubleFree: Boolean): Boolean? {
    if (Tuning.fluxTieBreak == 0f || !troubleFree) return null
    if (kotlin.math.abs(cand - base) > tieBand(scale)) return null
    return candTrade > baseTrade + Tuning.tieTradeMin
}

/** The safe retarget test's verdict on one ship ([safeVerdict]); [kept]: the ship flies the safe rule, advancing. */
enum class SafeVerdict(val kept: Boolean) {
    /** The ship, or an ally of its cluster the plan's own sim has out of trouble, gets into trouble. */
    TROUBLE(false),
    /** The cluster's net value is worse than the plan's by more than the tie band. */
    WORSE(false),
    /** Within the tie band, the flux trade (or, with [Tuning.fluxTieBreak] off, net value) didn't improve. */
    TIED_LOST(false),
    /** Better than the plan's net value by more than the tie band. */
    KEPT(true),
    /** Within the tie band, kept on the flux trade (or, the switch off, any net gain). */
    KEPT_TIED(true),
}

/**
 * The safe retarget test's verdict (docs/v3-design.md §14 "Safe retarget"): the moved ship has no trouble advancing
 * ([shipOk]) and no ally of its cluster gets trouble the plan's own sim doesn't have ([alliesOk]); its cluster's net
 * value with the move, [cand], is not worse than the plan's, [base], by more than [tieBand] of the plan's numbers
 * [scale]; better by more than the band, kept; within it the flux trade decides ([candTrade] over [baseTrade] by
 * [Tuning.tieTradeMin]; with [Tuning.fluxTieBreak] off, any net gain), so a ship idling at a trade of ~0 loses to one
 * pressuring a shield.
 */
fun safeVerdict(shipOk: Boolean, alliesOk: Boolean, base: Double, cand: Double, baseTrade: Double, candTrade: Double,
                scale: Float, divertedIdle: Boolean = false): SafeVerdict {
    if (!shipOk || !alliesOk) return SafeVerdict.TROUBLE
    val band = tieBand(scale)
    if (cand < base - band) return SafeVerdict.WORSE
    if (cand > base + band) return SafeVerdict.KEPT
    val win = if (Tuning.fluxTieBreak != 0f) candTrade > baseTrade + Tuning.tieTradeMin else cand > base
    // an idle ship (out of every enemy's gun reach) whose safe rule switches to a different target may still be in
    // transit during safeAdvance, so a trouble-free tie within the net-value band breaks the stalemate
    return if (win || divertedIdle) SafeVerdict.KEPT_TIED else SafeVerdict.TIED_LOST
}
/**
 * Each CAT ship's plan search over successive snapshots (docs/v3-design.md §14 "Three branches"). The decision is
 * retreat time x branch; the plan is redone every snapshot, so only what the ship does now is a branch (hold, bleed
 * 1.5 s or 3 s, vent now) and the space splits into one retreat-time bisection per branch ([Bracket], carried across snapshots).
 *
 * - Rounds (the user's design, 2026-11-19): each round runs up to as many sims as the most branches a ship has, at
 *   once ([pool]). Its first sim flies every ship's chosen branch; in each other sim some ships fly another branch
 *   ([deviation]: unfinished branches first, then the fewest tries this snapshot, then the ship that deviated longest
 *   ago, carried across snapshots), no two of them sharing an enemy ([couplings]), every other ship its chosen one.
 *   Every branch has one retreat try a round, flown in every sim of the round. Updates are applied in sim order after
 *   the round, so the decisions don't depend on how many sims ran at once. A branch is done when validated on the
 *   snapshot and settled; rounds go until every branch is done or [maxSims]. Before 2026-11-19 (the round-robin, gone
 *   in v3.5): in sim j ship i flew branch (i + j) mod (its branch count), so about half
 *   the fleet flew branches it doesn't fly in every sim, and outcomes are bimodal on what the others do: n66 seed 1's
 *   enforcer (8b17, snap 143.63) scored "lost 6900, net -93,600" on its flown drop branch from the one sim behind that
 *   try (five allies on drop branches they didn't fly, one venting) while all five sims of the plan showed it
 *   untouched, as it really was; trade audits found 14-35 such death-sized rows a run (scratchpad branchbug.py).
 * - Clean evidence: a ship's result in a sim is clean when no ship sharing an enemy with it ([couplings]) flies a
 *   branch it doesn't fly there. Only clean results move its retreat bracket ([Bracket.update],
 *   the unsaveable mark included) and its last sim per branch ([lastBy]: vent gaps, the shield forecast, the frame AI's
 *   flux path); its branch records keep clean and other results apart and read the clean ones when a try has any
 *   ([recAt]). Verification's sims are recorded too ([recordVerify]).
 * - Each sim records each ship's armor + hull lost ([Judge.lostAtEnd]) and net value ([Judge.net]: dealt less its own
 *   cost) by the horizon's end per branch and retreat try; a ship's best branch is the one with the highest net
 *   value at its own published retreat time.
 * - Verification ([verify]): a ship whose best branch isn't the one it flies switches only when a sim of the published
 *   plan with it switched (everyone else unchanged) does better over its cluster of CAT ships (net value) than the
 *   plan's own sim. One candidate per cluster per sim; the sims run at once. The clusters are allies within
 *   [Tuning.clusterRange] ([clusters]).
 * - Target rules ([TargetRule]): each ship flies a rule, carried across snapshots like its
 *   branch. With the verification's sims, up to [Tuning.ruleSims] sims each test one move per cluster (one ship
 *   changing rule, or the whole cluster switching to focus together), rotated across snapshots; a move is kept when
 *   the cluster's net value beats the plan's own sim by [netMargin] ([ruleAccepted]): iterated best response, warm
 *   started by the carried rules.
 *
 * Not thread-safe: one owner (the sims themselves run on [pool]).
 */
class Search(private val params: VanillaSimParams = VanillaSimParams(),
             /**
              * Judge shielded ships by the event margin ([Margin]) when [Tuning.marginEvents] is on too; false: by overload
              * alone (offline comparisons).
              */
             private val useMargin: Boolean = true,
             /** Workers for the sims a round or a verification runs at once; null: one after another. */
             private val pool: ExecutorService? = null) {
    /** One sim of a snapshot: its number (1 = the first), the retreat tries and sim vents it ran, and its result. */
    class Step(val sim: Int, val tries: Map<String, Float>, val vents: Map<String, Float>,
               val results: Map<String, VanillaSim.Result>,
               /** Each CAT ship's trouble time in this sim, as the search judged it (seconds; -1: none). */
               val troubles: Map<String, Float> = emptyMap(),
               /** Each CAT ship's branch in this sim. */
               val branch: Map<String, Branch> = emptyMap(),
               /** Each CAT ship's flown branch after this sim. */
               val chosen: Map<String, Branch> = emptyMap(),
               /** "bis" (the search), "base" / "verify" (verification), "rule" (target-rule moves), "vent" (the safe vent test). */
               val kind: String = "bis",
               /** Verification, rule and vent-test sims: the candidates, and those that passed. */
               val cands: Set<String> = emptySet(), val ok: Set<String> = emptySet(),
               /** Each CAT ship's target rule in this sim (absent: [TargetRule.CLOSEST]). */
               val rule: Map<String, TargetRule> = emptyMap(),
               /** Each CAT ship's flown target rule after this sim (absent: [TargetRule.CLOSEST]). */
               val rules: Map<String, TargetRule> = emptyMap(),
               /** Search sims: the ships flying a branch other than their chosen one. */
               val deviators: Set<String> = emptySet())

    private val all = Branch.entries.associateWith { HashMap<String, Bracket>() }
    /** The hold branch's retreat search per ship. */
    val brackets: HashMap<String, Bracket> get() = all[Branch.HOLD]!!
    fun bracket(id: String, b: Branch): Bracket? = all[b]!![id]

    private var lastSnapTime = -1f
    /** The retreat times last published (relative to that snapshot), and the ships they had retreating by now. */
    private var lastPublished: Map<String, Float> = emptyMap()
    private val retreating = HashSet<String>()
    // per ship and branch, the last sim it flew that branch (and that sim's snapshot time): quiet-gap vent times read
    // it, not a sim where it vented at t = 0 and its flux reads low
    private val lastBy = Branch.entries.associateWith { HashMap<String, Map<String, VanillaSim.Result>>() }
    private val lastByTime = Branch.entries.associateWith { HashMap<String, Float>() }

    // this snapshot: each ship's branches; per branch and try [armor + hull lost sum, count, net value sum, net scale
    // sum, flux trade sum, results in trouble] over clean results, then the same over the others ([record], [recAt]);
    // validated branches
    private val options = HashMap<String, List<Branch>>()
    private val lost = Branch.entries.associateWith { HashMap<String, HashMap<Float, FloatArray>>() }
    private val checked = Branch.entries.associateWith { HashSet<String>() }
    private val best = HashMap<String, Branch>()
    /** The branch each ship flies (carried across snapshots; a switch needs [verify]). */
    private val chosen = HashMap<String, Branch>()
    /** The target rule each ship flies (carried across snapshots; a change needs [verify]'s rule test). */
    private val rules = HashMap<String, TargetRule>()
    /**
     * Each ship's target at t = 0 under its flown rule (the published plan's): what the frame AI flies ([targetOf]).
     * [prevTargets]: the same at the previous snapshot, the rules' stickiness for this snapshot's sims.
     */
    private val target0 = HashMap<String, String>()
    private var prevTargets: Map<String, String> = emptyMap()
    /** Rotates the target-rule moves across snapshots, so every move gets tried. */
    private var ruleCursor = 0
    /**
     * The branch deviations' rotation ([deviation]): per ship, the [devClock] reading when
     * it last flew a branch other than its chosen one in a search sim (carried across snapshots, so the ship that
     * deviated longest ago goes first, whatever the clusters are on this snapshot); [lastDevBranch]: the same per ship
     * and branch (id + branch code); [devTries]: this snapshot's deviations per ship and branch.
     */
    private val lastDev = HashMap<String, Long>()
    private val lastDevBranch = HashMap<String, Long>()
    private var devClock = 0L
    private val devTries = HashMap<String, Int>()
    /**
     * This snapshot's ally clusters ([clusters]; ships missing from the snapshot's ship list alone in theirs): the
     * replay's statistics only ([clusterMap]).
     */
    private var clusterOf: Map<String, Int> = emptyMap()
    /** This snapshot's coupling graph ([couplings]): who a deviation reaches. */
    private var coupled: Map<String, Set<String>> = emptyMap()
    /** This snapshot's event margin ([run]; the final unsaveable check in [verify] judges by it too). */
    private var margin: Margin? = null
    /**
     * The final unsaveable check ([verify]), over this search's life: ships marked
     * unsaveable that it re-checked, and those it cleared.
     */
    var finalChecked = 0
        private set
    var finalCleared = 0
        private set
    /** Ships whose best branch the flux tie-break moved in the last [decideBest] ([tieBest]). */
    private val tiePicked = HashSet<String>()
    /**
     * The flux tie-break's statistics over this search's life (the replay sums them over its fresh searches): CAT
     * ship-snapshots whose favoured branch it moved after the search ([tieBest]); verification's branch-switch verdicts
     * and target-rule verdicts it decided against what net value alone would have, and how many of those it kept.
     */
    var tieBestShips = 0
        private set
    var tieSwitch = 0
        private set
    var tieSwitchKept = 0
        private set
    var tieRule = 0
        private set
    var tieRuleKept = 0
        private set
    /** This verification's ally clusters' members ([verify]: the cluster sums read them). */
    private var vMembers: Map<Int, List<String>> = emptyMap()
    /**
     * Ships whose safe retarget was kept on the last snapshot ([keepSafe]): the next [run] doesn't take them as
     * retreating from the captured flag (a capture before the frame AI read the new orders would still show the
     * retreat, and [resumeHeld] would hold it).
     */
    private val released = HashSet<String>()
    /** The safe test's rotation ([safePicks]): per ship the [safeClock] reading when it was last tested (carried across snapshots). */
    private val lastSafe = HashMap<String, Long>()
    private var safeClock = 0L
    /** This verification's safe test candidates out of every enemy's gun reach ([safePicks]; statistics). */
    private val safeIdle = HashSet<String>()
    /**
     * The safe retarget test's statistics over this search's life (the replay sums them): "cands" ship-snapshots the
     * plan had retreating (free to fight), "candsIdle" of them out of every enemy ship's gun reach, "tested" /
     * "testedIdle" those simmed (one per cluster), "skipped" tested in a cluster whose branch switched, then one count
     * per [SafeVerdict], and "keptIdle" the kept ones that were out of reach.
     */
    val safeStats = java.util.TreeMap<String, Int>()
    private fun bump(k: String) { safeStats.merge(k, 1, Int::plus) }
    /**
     * The overkill diversion's kept diversions (docs/v3-design.md §14 "Overkill diversion"): ship -> the doomed enemy its
     * target pick skips ([CatPolicy.avoid], every sim of the plan), carried across snapshots while that enemy still dies
     * in the plan's sim ([divertPicks]).
     */
    private val avoid = HashMap<String, String>()
    /** Walled target skipped by a ship currently flying [TargetRule.SAFE] after a kept safe retarget. */
    private val safeAvoid = HashMap<String, String>()
    /** This snapshot's last search sim with every ship on its chosen branch: the doomed targets' evidence ([divertPicks]). */
    private var lastPlanSim: Map<String, VanillaSim.Result>? = null
    /**
     * The overkill diversion's statistics over this search's life (the replay sums them): "doomed" enemies two or more
     * CAT ships fly at that die in the plan's sim, "cands" trailers with an ally ahead ([divertCandidates]), "tested"
     * (one per cluster), "skipped" (a branch switch or safe retarget kept in that cluster), "SLIPPED" (the enemy no
     * longer dies, or later than [Tuning.divertSlip]), one count per [SafeVerdict], "dropped" carried diversions whose
     * enemy stopped being doomed; [divertSlipSum] / "slipN": the kept ones' change in the enemy's death time (s).
     */
    val divertStats = java.util.TreeMap<String, Int>()
    var divertSlipSum = 0.0
        private set
    private fun bumpD(k: String, n: Int = 1) { if (n > 0) divertStats.merge(k, n, Int::plus) }
    /** Carried multi-frame system orders (`TURN_AND_BURN`) across snapshots until fired or aborted. */
    private val carriedSys = HashMap<String, SysOrder>()
    private val sysOrdersOut = HashMap<String, SysOrder>()
    private val sysResultsOut = HashMap<String, VanillaSim.Result>()
    private val lastSysTest = HashMap<String, Long>()
    private var sysClock = 0L
    val sysStats = java.util.TreeMap<String, Int>()
    private fun bumpS(k: String) { sysStats.merge(k, 1, Int::plus) }
    fun sysOrders(): Map<String, SysOrder> = HashMap(sysOrdersOut)
    fun sysResult(id: String): VanillaSim.Result? = sysResultsOut[id]

    /** Carried last-known net gain `(otherBranch - chosen)` per `id + b.code` and chosen `netScale` per `id`, for search ordering. */
    private val prevGain = HashMap<String, Float>()
    private val prevScale = HashMap<String, Float>()

    private fun snapshotPrevGain(cat: Set<String>) {
        prevGain.keys.retainAll { k -> k.dropLast(1) in cat }
        prevScale.keys.retainAll(cat)
        for ((id, o) in options) {
            if (id !in cat) continue
            val cur = chosenOf(id)
            val baseNet = netOf(id, cur) ?: continue
            at(id, cur, 3)?.let { prevScale[id] = it }
            for (b in o) if (b != cur) netOf(id, b)?.let { prevGain[id + b.code] = it - baseNet }
        }
    }
    /**
     * The search on [snap]: brackets moved to it (warm start), then rounds until every ship's branches settle or
     * [maxSims] have run; [onSim] sees each sim in order. Returns the number of sims run.
     */
    fun run(snap: Snapshot, maxSims: Int, onSim: (Step) -> Unit = {}): Int {
        val dt = if (lastSnapTime < 0f) 0f else snap.time - lastSnapTime
        lastSnapTime = snap.time
        // ships retreating now: as captured from the frame AI, else (older snapshots) the frame AI's rule on the last
        // published times (the replay's search is fresh each snapshot: none)
        retreating.clear()
        for (id in snap.cat) if (snap.vanilla[id]?.catRetreating == true && id !in released) retreating += id
        released.clear()
        lastSafe.keys.retainAll(snap.cat)
        // diversions carried while both ships are on the field (verify drops them once the enemy isn't doomed)
        val present = snap.ships.mapTo(HashSet()) { it.id }
        avoid.entries.removeIf { (id, e) -> id !in snap.cat || e !in present }
        val own = snap.ships.firstOrNull { it.id in snap.cat }?.owner
        val enemies = if (own != null) snap.ships.count { !it.isFighter && !it.isModule && it.owner != own && it.owner in 0..1 } else 0
        if (enemies < 2) safeAvoid.clear()
        else safeAvoid.entries.removeIf { (id, e) -> id !in snap.cat || e !in present || rules[id] != TargetRule.SAFE }
        lastPlanSim = null
        for ((id, p) in lastPublished) if (retreatingBy(p, dt)) retreating += id
        val inputs = snap.fullInputs()
        snapshotPrevGain(snap.cat)
        options.clear()
        for (id in snap.cat) {
            val d = inputs.defenses[id]
            val o = arrayListOf(Branch.HOLD)
            val free = d != null && !d.isVenting && d.overloadLeft <= 0f
            // the bleeds: a shield, and hard flux to bleed
            if (free && d!!.shield != ShieldKind.NONE && d.hardFlux >= Tuning.bleedBranchFlux * d.maxFlux) {
                o += Branch.BLEED_SHORT; o += Branch.BLEED_LONG
            }
            // no vent branch for a ship that can't vent (Safety Overrides: no vent rate)
            if (free && d!!.canVent && d.flux >= Tuning.ventBranchFlux * d.maxFlux) o += Branch.VENT
            options[id] = o
        }
        for (b in Branch.entries) {
            all[b]!!.keys.retainAll { options[it]?.contains(b) == true }
            lastBy[b]!!.keys.retainAll(snap.cat); lastByTime[b]!!.keys.retainAll(snap.cat)
            lost[b]!!.clear(); checked[b]!!.clear()
        }
        for (id in snap.cat) for (b in options[id]!!) {
            val br = all[b]!!.getOrPut(id) { Bracket(Tuning.evidence) }
            if (dt > 0f) br.shift(dt)
        }
        chosen.keys.retainAll(snap.cat)
        for (id in snap.cat) if (chosen[id]?.let { it in options[id]!! } != true) chosen[id] = Branch.HOLD
        rules.keys.retainAll(snap.cat)
        prevTargets = HashMap(target0)
        target0.clear()
        best.clear()
        val byId = snap.ships.associateBy { it.id }
        carriedSys.entries.removeIf { (id, ord) ->
            val s = byId[id]; val d = inputs.defenses[id]; val sys = s?.system
            s == null || d == null || sys == null || id !in snap.cat ||
                chosenOf(id) == Branch.VENT || d.isVenting || d.overloadLeft > 0f ||
                sys.state != 0 || (sys.maxCharges in 1..1000 && sys.charges <= 0) ||
                snap.time - ord.issuedAt > SystemTuning.sysTurnBurnMaxWait
        }
        lastSysTest.keys.retainAll(snap.cat)
        sysOrdersOut.clear(); sysOrdersOut.putAll(carriedSys); sysResultsOut.clear()
        val margin = if (useMargin && Tuning.marginEvents != 0f) Margin(snap) else null
        this.margin = margin
        val order = snap.cat.sorted()
        val patterns = options.values.maxOfOrNull { it.size } ?: 1
        lastDev.keys.retainAll(snap.cat)
        lastDevBranch.keys.retainAll { k -> k.dropLast(1) in snap.cat }
        devTries.clear()
        clusterOf = clusters(snap, byId).let { c -> order.withIndex().associate { (i, id) -> id to (c[id] ?: (-1 - i)) } }
        val nbr = couplings(fightSets(snap, byId))
        coupled = nbr
        var sims = 0
        while (sims < maxSims) {
            val n = min(patterns, maxSims - sims)
            // the round: each ship's branch per sim, the deviating ships per sim, and one try per (ship, branch) in it
            val assign = Array(n) { HashMap<String, Branch>() }
            val dev = Array(n) { HashSet<String>() }
            for (j in 0 until n) for (id in order) assign[j][id] = chosenOf(id)
            // sim 0 flies the chosen branches; each other sim, greedily by the rotation's priority, deviations of ships
            // no deviator shares an enemy with (not a partition: A - B and B - C coupled still lets A and C deviate
            // together), none repeated in the round
            val used = HashSet<String>()
            for (j in 1 until n) while (true) {
                val free = order.filter { id -> id !in dev[j] && dev[j].none { it in (nbr[id] ?: emptySet()) } }
                val (id, b) = deviation(free, used) ?: break
                assign[j][id] = b; dev[j] += id
            }
            val tryOf = HashMap<String, Float>()
            for (id in order) for (j in 0 until n) {
                val b = assign[j][id]!!
                tryOf.getOrPut(id + b.code) {
                    val br = all[b]!![id]!!
                    if (checked[b]!!.add(id)) br.validation() else br.next()
                }
            }
            // the later re-plans in the tries only at level 2: at 1 the tries are the re-plans' forecast (read by the
            // published plan's sims), and each tests its branch at its retreat try alone, as before
            val plans = (0 until n).map { j ->
                planOf(snap, byId, assign[j]) { id, b -> tryOf[id + b.code]!! }.also { it.replan = ReplanDrops.on(searchTry = true) }
            }
            val results = runAll(plans.map { pl -> { VanillaSim(snap, params, catPolicy = pl.policy()).run() } })
            for (j in 0 until n) {
                val pl = plans[j]; val r = results[j]
                sims++
                val troubles = HashMap<String, Float>()
                for (id in order) {
                    val b = assign[j][id]!!
                    val tr = if (b == Branch.VENT) Judge.ventTrouble(id, r, Tuning.tradeRatio, Tuning.tradeSlack, margin)
                        else Judge.trouble(id, r, Tuning.tradeRatio, Tuning.tradeSlack, margin)
                    troubles[id] = tr
                    val t = pl.tries[id]!!
                    val clean = isClean(id, dev[j])
                    // a cluster-mate on a branch it doesn't fly: its retreat bracket and last sim aren't moved by it
                    if (clean) {
                        all[b]!![id]!!.update(t, tr)
                        lastBy[b]!![id] = r; lastByTime[b]!![id] = snap.time
                    }
                    record(b, id, t, r, clean, tr >= 0f)
                    // every ship flies its flown rule here: its t = 0 target is the plan's
                    r[id]?.targets?.getOrNull(0)?.let { target0[id] = it }
                }
                decideBest()
                // a sim with every ship on its chosen branch: the overkill diversion's doomed targets read the last
                if (dev[j].isEmpty()) lastPlanSim = r
                onSim(Step(sims, pl.tries, pl.traceVents(), r, troubles, assign[j], HashMap(chosen), rule = pl.rules,
                    rules = HashMap(rules), deviators = dev[j]))
            }
            if (snap.cat.all { id -> options[id]!!.all { done(id, it) } }) break
        }
        tieBestShips += tiePicked.size
        return sims
    }

    /** Whether [id]'s branch is validated on this snapshot and settled. */
    internal fun done(id: String, b: Branch) = id in checked[b]!! && all[b]!![id]?.settled() == true

    /**
     * One deviation for a search sim: of the ships [ids] (sorted), the (ship,
     * branch other than its chosen one) not yet in this round ([used]) that is unfinished ([done]), then tried least
     * on this snapshot, then whose ship deviated longest ago, then whose branch did ([lastDev], [lastDevBranch],
     * carried across snapshots, so a short search still reaches every ship and every branch over a few snapshots),
     * then the first (ship order, then hold, bleed short, bleed long, vent). Null: none left (the cluster flies its chosen branches in that sim).
     * Records the pick in [used], [devTries], [lastDev] and [lastDevBranch].
     */
    private fun deviation(ids: List<String>, used: MutableSet<String>): Pair<String, Branch>? {
        var pick: Pair<String, Branch>? = null
        var key: LongArray? = null
        for (id in ids) for (b in options[id]!!) {
            val pair = id + b.code
            if (b == chosenOf(id) || pair in used) continue
            val pg = prevGain[pair]
            val ps = prevScale[id]
            val dim = if (pg != null && ps != null && pg < -netMargin(ps)) 1L else 0L
            val k = longArrayOf(if (done(id, b)) 1L else 0L, (devTries[pair] ?: 0).toLong(), dim,
                lastDev[id] ?: -1L, lastDevBranch[pair] ?: -1L)
            val was = key
            if (was == null || k.indices.firstOrNull { k[it] != was[it] }?.let { k[it] < was[it] } == true) {
                pick = id to b; key = k
            }
        }
        val (id, b) = pick ?: return null
        used += id + b.code
        devTries.merge(id + b.code, 1, Int::plus)
        lastDev[id] = ++devClock; lastDevBranch[id + b.code] = devClock
        return pick
    }

    /**
     * [id]'s result in a sim is clean: none of the sim's other ships off the plan ([dev]: deviating ships, a
     * verification's switched candidates or moved rules) reaches it ([reaches]).
     */
    internal fun isClean(id: String, dev: Set<String>): Boolean {
        if (dev.isEmpty()) return true
        return dev.none { it != id && reaches(it, id) }
    }

    /** Whether a change of [a]'s plan reaches [b]: they share an enemy ([coupled]). */
    private fun reaches(a: String, b: String): Boolean = coupled[a]?.contains(b) == true

    /** How many ships a deviation of [id] reaches, itself included (the replay's statistics). */
    internal fun reachOf(id: String): Int = (coupled[id]?.size ?: 0) + 1

    /**
     * Adds [id]'s result in [r] to its record of branch [b] at try [t]: the clean fields (0-5) or the others (6-11);
     * [troubled]: the judge found trouble for it in [r] (the flux tie-break's trouble-free test).
     */
    internal fun record(b: Branch, id: String, t: Float, r: Map<String, VanillaSim.Result>, clean: Boolean,
                        troubled: Boolean = false) {
        val rec = lost[b]!!.getOrPut(id) { HashMap() }.getOrPut(t) { FloatArray(12) }
        val o = if (clean) 0 else 6
        val dealt = Judge.dealtAtEnd(id, r); val cost = Judge.ownCost(id, r)
        rec[o] += Judge.lostAtEnd(id, r); rec[o + 1] += 1f
        rec[o + 2] += dealt - cost; rec[o + 3] += dealt + if (cost.isFinite()) cost else 0f
        rec[o + 4] += Judge.fluxTrade(id, r); if (troubled) rec[o + 5] += 1f
    }

    /**
     * The mean of field [k] (0 armor + hull lost, 2 net value, 3 net scale, 4 flux trade, 5 share of results in
     * trouble; 1 is the count) in a branch's record at [t]: the exact try, or for "now" the earliest try under
     * [Tuning.retreatNow]; of its clean results when it has any ([record]), else of the others (a ship sharing an enemy
     * on another branch: one verification candidate or rule move).
     */
    private fun recAt(rec: Map<Float, FloatArray>?, t: Float, k: Int): Float? {
        rec ?: return null
        fun mean(a: FloatArray) = if (a[1] > 0f) a[k] / a[1] else a[6 + k] / a[7]
        rec[t]?.let { return mean(it) }
        if (t < Tuning.retreatNow) return rec.entries.filter { it.key < Tuning.retreatNow }.minByOrNull { it.key }?.value?.let { mean(it) }
        return null
    }

    /** Field [k] of a branch's record at its own published retreat time (null: not simmed yet). */
    private fun at(id: String, b: Branch, k: Int): Float? = all[b]!![id]?.let { recAt(lost[b]!![id], it.published(), k) }

    /** A branch's net value at try [t] ([recAt]; null: no record there): the replay's sim-budget study values by it. */
    internal fun netAt(id: String, b: Branch, t: Float): Float? = recAt(lost[b]!![id], t, 2)

    /** A branch's record at its own published retreat time (tests: the clean and other results' sums, [record]). */
    internal fun recordAt(id: String, b: Branch): FloatArray? = all[b]!![id]?.let { lost[b]!![id]?.get(it.published()) }

    /** A branch's loss at its own published retreat time, from this snapshot's sims (null: not simmed yet). */
    fun lossOf(id: String, b: Branch): Float? = at(id, b, 0)

    /** A branch's net value ([Judge.net]) at its own published retreat time (null: not simmed yet). */
    fun netOf(id: String, b: Branch): Float? = at(id, b, 2)

    /**
     * A branch's dealt ([Judge.dealtAtEnd]) at its own published retreat time, from the net value and net scale
     * records ((net + scale) / 2 = dealt); null: not simmed yet. The replay's dealt audit compares it with the
     * published plan's own sim and the trace (the in-game trade audit read this number, n63).
     */
    fun dealtOf(id: String, b: Branch): Float? {
        val n = at(id, b, 2) ?: return null
        val sc = at(id, b, 3) ?: return null
        return if (n.isFinite() && sc.isFinite()) (n + sc) / 2f else null
    }

    private fun decideBest() {
        best.clear()
        tiePicked.clear()
        for ((id, o) in options) {
            var bb: Branch? = null; var bv = -Float.MAX_VALUE
            // ties keep the flown branch, then the earlier one (hold, bleed short, bleed long, vent)
            val cur = chosen[id]
            for (b in listOfNotNull(cur) + o.filter { it != cur }) {
                val v = netOf(id, b) ?: continue
                if (v > bv) { bv = v; bb = b }
            }
            // bleeding or venting must beat holding by a margin, not by the sims' noise (n59: 46 % of greedy vents and
            // many drops rode a saving under 5 % or 30, and real losses were 1.5-2x the prediction; agents/greedy59,
            // drop59); by net value, the same share of hold's dealt + cost ([keepsHold]: or only verification's, A/B)
            val hold = netOf(id, Branch.HOLD)
            if (bb != null && bb != Branch.HOLD && hold != null && keepsHold(bv, hold, at(id, Branch.HOLD, 3) ?: 0f)) bb = Branch.HOLD
            if (bb != null && Tuning.fluxTieBreak != 0f) bb = tieBest(id, o, bb)
            bb?.let { best[id] = it }
        }
    }

    /**
     * The flux tie-break on a ship's best branch ([fluxTie]): of the trouble-free branches whose net value at their
     * published retreat time is tied with [inc]'s (the net value's pick), the one with the best flux trade, if it beats
     * [inc]'s by [Tuning.tieTradeMin]; else [inc]. Marks the ship in [tiePicked] when the pick moved.
     */
    private fun tieBest(id: String, o: List<Branch>, inc: Branch): Branch {
        val v0 = netOf(id, inc) ?: return inc
        val t0 = at(id, inc, 4) ?: return inc
        val free0 = at(id, inc, 5) == 0f
        val sc = at(id, inc, 3) ?: 0f
        var pick = inc; var pickTrade = t0
        for (b in o) {
            if (b == inc) continue
            val v = netOf(id, b) ?: continue
            val t = at(id, b, 4) ?: continue
            if (t > pickTrade && fluxTie(v0.toDouble(), v.toDouble(), t0.toDouble(), t.toDouble(), sc,
                    free0 && at(id, b, 5) == 0f) == true) { pick = b; pickTrade = t }
        }
        if (pick != inc) tiePicked += id
        return pick
    }

    /** A branch's flux trade ([Judge.fluxTrade]) at its own published retreat time (null: not simmed yet). */
    fun tradeOf(id: String, b: Branch): Float? = at(id, b, 4)

    /** The branch each ship flies. */
    fun chosen(): Map<String, Branch> = HashMap(chosen)
    fun chosenOf(id: String): Branch = chosen[id] ?: Branch.HOLD

    /** The branch the search's numbers favour (null: not known yet). */
    fun bestOf(id: String): Branch? = best[id]
    /** Ships flying the vent-now branch: they vent now. */
    fun greedy(): Set<String> = chosen.filterValues { it == Branch.VENT }.keys.toHashSet()
    /** Ships flying a bleed branch -> seconds it holds their shield down from the snapshot. */
    fun bleeds(): Map<String, Float> {
        val out = HashMap<String, Float>()
        for ((id, b) in chosen) if (b.bleed() > 0f) out[id] = b.bleed()
        return out
    }
    /** The target rule each ship flies (absent: [TargetRule.CLOSEST]). */
    fun rules(): Map<String, TargetRule> = HashMap(rules)
    fun ruleOf(id: String): TargetRule = rules[id] ?: TargetRule.CLOSEST
    /**
     * The enemy [id] flies at now: its t = 0 target in this snapshot's sims of its flown rule (null: not simmed yet).
     * The frame AI flies this, not the target of whichever sim published last (a rule test's may differ).
     */
    fun targetOf(id: String): String? = target0[id]

    private fun flown(id: String): Bracket? = all[chosenOf(id)]!![id] ?: brackets[id]

    /** Each ship's published retreat time (seconds from the current snapshot; [NEVER]: none), in its flown branch. */
    fun published(): Map<String, Float> =
        brackets.keys.associateWith { resumeHeld(it, flown(it)!!.published()) }.also { lastPublished = it }

    /**
     * [t] as published: a ship the last plan had retreating stays retreating ("now") unless [t] is at least
     * [Tuning.retreatResume] away ([NEVER] included), so a retreat isn't undone by the next snapshot seeing it safer.
     */
    internal fun resumeHeld(id: String, t: Float): Float = resumeHeld(t, id in retreating)

    fun unsaveable(id: String): Boolean = flown(id)?.unsaveable == true

    /** The trace's search state: each branch's bracket and loss, the flown branch (*) and the favoured one (+). */
    fun describe(id: String): String {
        val o = options[id] ?: return brackets[id]?.toString() ?: ""
        fun f(x: Float?) = x?.let { "%.0f".format(it) } ?: "?"
        return o.joinToString(" | ") { b ->
            "${b.code}${if (chosen[id] == b) "*" else ""}${if (best[id] == b) "+" else ""} ${all[b]!![id]} lost ${f(lossOf(id, b))}" +
                " net ${f(netOf(id, b))}"
        } + " | tg ${ruleOf(id).code}"
    }

    /**
     * One sim's CAT plan: retreat tries, vents (each ship's quiet gap, vent-branch ships at t = 0), bleeds (seconds
     * the shield is held down from t = 0), target rules, the previous snapshot's targets (the rules' stickiness) and
     * each ship's incoming-fire forecast (its shield rule's predicted fire).
     */
    private class Plan(val tries: Map<String, Float>, val vents: Map<String, Float>, val bleed: Map<String, Float>,
                       val rules: Map<String, TargetRule>, val previous: Map<String, String>,
                       val incoming: Map<String, CatShield.Forecast> = emptyMap(),
                       /** Ships diverted off a doomed enemy -> that enemy ([CatPolicy.avoid]). */
                       val avoid: Map<String, String> = emptyMap(),
                       /** Each ship's hold forecast for the later re-plans' vent test ([CatPolicy.holdForecast]). */
                       val hold: Map<String, CatShield.Forecast> = emptyMap(),
                       /** Ships on [Branch.VENT] starting a t = 0 vent independently of any later post-retreat vent. */
                       val ventNow: Set<String> = emptySet(),
                       /** Active-search t = 0 mobility system commands. */
                       val sysOrders: Map<String, SysOrder> = emptyMap()) {
        /** Seconds CAT ships retreat before their tries ([CatPolicy] retreatLead): the flown plan's sims only. */
        var lead = 0f
        /** The sims get the later re-plans ([ReplanDrops], [CatPolicy.replan]). */
        var replan = false
        fun policy(vents: Map<String, Float> = this.vents, ventNow: Set<String> = this.ventNow) =
            CatPolicy(tries, vents, bleed, rules, previous, incoming, lead, avoid, replan,
                if (replan) hold else emptyMap(), ventNow, sysOrders)
        fun traceVents(): Map<String, Float> = if (ventNow.isEmpty()) vents else vents + ventNow.associateWith { 0f }
    }

    /**
     * The planner's incoming fire for ship [id] on branch [b] as its shield rule reads it in a sim of [snap]
     * ([CatShield.Forecast]): the raw landing on it in its last sim of that branch (else its last hold sim, else of
     * any branch), moved over to this snapshot, as the frame AI reads the newest orders. Null: none yet.
     */
    private fun shieldForecast(snap: Snapshot, id: String, b: Branch): CatShield.Forecast? {
        for (k in -2 until Branch.entries.size) {
            val src = when (k) { -2 -> b; -1 -> Branch.HOLD; else -> Branch.entries[k] }
            val raw = lastBy[src]!![id]?.get(id)?.rawAll ?: continue
            return CatShield.Forecast(raw, snap.time - lastByTime[src]!![id]!!)
        }
        return null
    }

    private fun planOf(snap: Snapshot, byId: Map<String, SimShip>, branch: Map<String, Branch>,
                       rule: Map<String, TargetRule> = rules, avoids: Map<String, String> = avoid,
                       sysOverride: Map<String, SysOrder> = emptyMap(),
                       tryOf: (String, Branch) -> Float): Plan {
        val tries = HashMap<String, Float>()
        val bleed = HashMap<String, Float>()
        val incoming = HashMap<String, CatShield.Forecast>()
        val hold = HashMap<String, CatShield.Forecast>()
        for (id in snap.cat) {
            val b = branch[id] ?: Branch.HOLD
            tries[id] = tryOf(id, b)
            if (b.bleed() > 0f) bleed[id] = b.bleed()
            shieldForecast(snap, id, b)?.let { incoming[id] = it }
            // the later re-plans' vent test reads the hold sim, as [ventTest] does
            (if (b == Branch.HOLD) incoming[id] else shieldForecast(snap, id, Branch.HOLD))?.let { hold[id] = it }
        }
        val defs = snap.inputs.defenses
        val mergedAvoids = safeAvoid.filter { (k, _) -> rule[k] == TargetRule.SAFE } + avoids
        val vents = HashMap(ventTimes(snap, tries, byId, branch))
        // a ship that can't vent (Safety Overrides) gets no sim vent: its retreat isn't ended by one
        vents.keys.removeAll { defs[it]?.canVent == false }
        val ventNow = snap.cat.filterTo(HashSet()) { branch[it] == Branch.VENT && defs[it]?.canVent != false }
        val mergedSys = if (carriedSys.isEmpty() && sysOverride.isEmpty()) emptyMap()
            else (carriedSys + sysOverride).filterValues { it.action != SysAction.HOLD }
        return Plan(tries, vents, bleed, HashMap(rule), prevTargets, incoming, HashMap(mergedAvoids), hold, ventNow, mergedSys)
    }

    /**
     * The published plan: each ship on its flown branch at that branch's published retreat time (with [switch]), on
     * its flown target rule (with [ruleSwitch]).
     */
    private fun publishedPlan(snap: Snapshot, byId: Map<String, SimShip>, switch: Map<String, Branch> = emptyMap(),
                              ruleSwitch: Map<String, TargetRule> = emptyMap(), advance: Set<String> = emptySet(),
                              avoidSwitch: Map<String, String> = emptyMap(),
                              sysOverride: Map<String, SysOrder> = emptyMap()): Plan {
        val branch = HashMap<String, Branch>()
        for (id in snap.cat) branch[id] = switch[id] ?: chosenOf(id)
        return planOf(snap, byId, branch, if (ruleSwitch.isEmpty()) rules else rules + ruleSwitch,
            if (avoidSwitch.isEmpty()) avoid else avoid + avoidSwitch, sysOverride) { id, b ->
            // [advance]: the safe retarget test's ships, at its retreat time (not held: [keepSafe] releases them)
            if (id in advance) safeTry() else resumeHeld(id, (all[b]!![id] ?: brackets[id])?.published() ?: NEVER)
        }.also {
            it.lead = Tuning.retreatBuffer   // the frame AI retreats this much before the published time
            it.replan = ReplanDrops.on(searchTry = false)
        }
    }

    /**
     * The branch switches' and target rules' check: candidates (best branch differs from the flown one), largest
     * claimed gain first, packed at most one per cluster into up to [Tuning.verifySims] sims of the published plan
     * with them switched ([packSwitches]); target-rule moves ([ruleMoves], one per cluster per sim, rotated across
     * snapshots, [ruleMovesFor]) in up to [Tuning.ruleSims] more (fewer when the packs take the workers, at least one);
     * all of them and the plan's own sim run at once. A candidate switches when its cluster's CAT ships do better by
     * the horizon's end than in the plan's sim (net value; [switchesKept]); a rule move is kept by [ruleAccepted]
     * ([keepRuleMoves]: the best kept move per cluster; none in a cluster whose branch switched, so one change at a
     * time is judged). Near-ties in net value go to the better flux trade ([fluxTie]). Returns the sims run (0:
     * nothing to test).
     */
    fun verify(snap: Snapshot, firstSim: Int, onSim: (Step) -> Unit = {}): Int {
        val cands = snap.cat.filter { id -> best[id]?.let { it != chosenOf(id) } == true }
        val byId = snap.ships.associateBy { it.id }
        val cluster = clusters(snap, byId)
        val members = cluster.entries.groupBy({ it.value }, { it.key }).mapValues { (_, ids) -> ids.sorted() }
        vMembers = members
        val packs = packSwitches(cands, cluster)
        val moves = ruleMovesFor(members, packs.size)
        val safe = if (Tuning.safeRetarget != 0f) safePicks(snap, byId, members) else emptyMap()
        val divert = if (Tuning.overkillDivert != 0f) divertPicks(snap, byId, cluster) else emptyMap()
        val sysPacks = sysPicks(snap, byId)
        // the final unsaveable check needs the plan's own sim; with nothing else to test it runs alone
        val marked = snap.cat.filter { id -> flown(id)?.let { it.unsaveable || it.carried } == true }
        if (cands.isEmpty() && moves.isEmpty() && marked.isEmpty() && safe.isEmpty() && divert.isEmpty() && sysPacks.isEmpty()) return 0
        val base = publishedPlan(snap, byId)
        val tests = packs.map { p -> publishedPlan(snap, byId, p.values.associateWith { best[it]!! }) }
        val ruleTests = moves.map { m ->
            val sw = HashMap<String, TargetRule>()
            for (mv in m.values) sw.putAll(mv)
            publishedPlan(snap, byId, ruleSwitch = sw)
        }
        // the safe retarget test: one candidate per cluster on the safe rule, advancing (skipping its walled target if another exists)
        val safeTest = safePlan(snap, byId, safe)
        // the overkill diversion test: one trailer per cluster on the safe rule, skipping its doomed target
        val divertTest = if (divert.isEmpty()) null else publishedPlan(snap, byId,
            ruleSwitch = divert.values.associate { it.first to TargetRule.SAFE }, avoidSwitch = divert.values.associate { it })
        val sysPlans = sysPlansFor(snap, byId, sysPacks)
        val results = runAll((listOf(base) + tests + ruleTests + listOfNotNull(safeTest, divertTest) + sysPlans)
            .map { pl -> { VanillaSim(snap, params, catPolicy = pl.policy()).run() } })
        val flown = snap.cat.associateWith { chosenOf(it) }
        val need = Tuning.fluxTieBreak != 0f
        val j0 = judged(results[0], flown, need || safeTest != null || divertTest != null || sysPlans.isNotEmpty())
        val packJ = packs.mapIndexed { k, p -> judged(results[k + 1], flown + p.values.associateWith { best[it]!! }, need) }
        val ruleJ = moves.indices.map { k -> judged(results[1 + packs.size + k], flown, need) }
        var rIdx = 1 + packs.size + moves.size
        val jS = safeTest?.let { judged(results[rIdx++], flown, true) }
        val jD = divertTest?.let { judged(results[rIdx++], flown, true) }
        val sysJ = sysPlans.indices.map { judged(results[rIdx++], flown, true) }
        recordVerifyAll(base, tests, ruleTests, safeTest, divertTest, sysPlans, packs, moves, safe, divert, sysPacks, j0, packJ, ruleJ, jS, jD, sysJ, flown)
        finalCheck(marked, base, j0.r)
        val oks = packs.mapIndexed { k, p -> switchesKept(p, j0, packJ[k]) }
        val switchedShips = oks.flatten().toHashSet()
        val switchedClusters = switchedShips.mapNotNullTo(HashSet()) { cluster[it] }
        for (id in snap.cat) if (id !in target0) j0.r[id]?.targets?.getOrNull(0)?.let { target0[id] = it }
        val safeOk = if (jS == null) emptySet() else keepSafe(snap, safe, jS, j0, switchedShips, safeTest!!.avoid)
        val safeClusters = safeOk.mapNotNullTo(HashSet()) { cluster[it] }
        val divertOk = if (jD == null) emptySet() else keepDivert(divert, jD, j0, switchedClusters + safeClusters)
        val divertClusters = divertOk.mapNotNullTo(HashSet()) { cluster[it] }
        val sysOkPerPack = keepSys(snap, sysPacks, sysJ, j0, switchedShips)
        val sysClusters = sysOkPerPack.flatten().mapNotNullTo(HashSet()) { cluster[it] }
        val ruleOk = keepRuleMoves(moves, ruleJ, j0, switchedClusters + safeClusters + divertClusters + sysClusters)
        return emitVerifySteps(snap, firstSim, base, tests, ruleTests, safeTest, divertTest, sysPlans, packs, moves,
            safe, divert, sysPacks, j0, results, jS, jD, sysJ, oks, ruleOk, safeOk, divertOk, sysOkPerPack, flown, onSim)
    }

    private fun recordVerifyAll(
        base: Plan, tests: List<Plan>, ruleTests: List<Plan>, safeTest: Plan?, divertTest: Plan?, sysPlans: List<Plan>,
        packs: List<Map<Int, String>>, moves: List<Map<Int, Map<String, TargetRule>>>,
        safe: Map<Int, String>, divert: Map<Int, Pair<String, String>>, sysPacks: List<List<SysCand>>,
        j0: Judged, packJ: List<Judged>, ruleJ: List<Judged>, jS: Judged?, jD: Judged?, sysJ: List<Judged>,
        flown: Map<String, Branch>,
    ) {
        recordVerify(base, j0, flown, emptySet(), false)
        for ((k, p) in packs.withIndex())
            recordVerify(tests[k], packJ[k], flown + p.values.associateWith { best[it]!! }, p.values.toSet(), true)
        for ((k, m) in moves.withIndex())
            recordVerify(ruleTests[k], ruleJ[k], flown, m.values.flatMapTo(HashSet()) { it.keys }, false)
        if (safeTest != null) recordVerify(safeTest, jS!!, flown, safe.values.toSet(), false)
        if (divertTest != null) recordVerify(divertTest, jD!!, flown, divert.values.mapTo(HashSet()) { it.first }, false)
        for ((k, p) in sysPacks.withIndex())
            recordVerify(sysPlans[k], sysJ[k], flown, p.mapTo(HashSet()) { it.id }, false)
    }

    private fun emitVerifySteps(
        snap: Snapshot, firstSim: Int, base: Plan, tests: List<Plan>, ruleTests: List<Plan>,
        safeTest: Plan?, divertTest: Plan?, sysPlans: List<Plan>,
        packs: List<Map<Int, String>>, moves: List<Map<Int, Map<String, TargetRule>>>,
        safe: Map<Int, String>, divert: Map<Int, Pair<String, String>>, sysPacks: List<List<SysCand>>,
        j0: Judged, results: List<Map<String, VanillaSim.Result>>, jS: Judged?, jD: Judged?, sysJ: List<Judged>,
        oks: List<Set<String>>, ruleOk: List<HashSet<String>>, safeOk: Set<String>, divertOk: Set<String>,
        sysOkPerPack: List<HashSet<String>>, flown: Map<String, Branch>, onSim: (Step) -> Unit,
    ): Int {
        val before = HashMap(chosen)
        onSim(Step(firstSim, base.tries, base.vents, j0.r, kind = "base", chosen = before,
            branch = snap.cat.associateWith { chosenOf(it) }, rule = base.rules, rules = HashMap(rules)))
        for ((k, p) in packs.withIndex()) {
            for (id in oks[k]) chosen[id] = best[id]!!
            val switched = p.values.toSet()
            onSim(Step(firstSim + 1 + k, tests[k].tries, tests[k].vents, results[k + 1], kind = "verify", cands = switched,
                ok = oks[k], chosen = HashMap(chosen),
                branch = snap.cat.associateWith { if (it in switched) best[it]!! else before[it] ?: Branch.HOLD },
                rule = tests[k].rules, rules = HashMap(rules)))
        }
        for ((k, m) in moves.withIndex()) {
            val pl = ruleTests[k]
            onSim(Step(firstSim + 1 + packs.size + k, pl.tries, pl.vents, results[1 + packs.size + k], kind = "rule",
                cands = m.values.flatMapTo(HashSet()) { it.keys }, ok = ruleOk[k], chosen = HashMap(chosen),
                branch = snap.cat.associateWith { chosenOf(it) }, rule = pl.rules, rules = HashMap(rules)))
        }
        var sim = firstSim + 1 + packs.size + moves.size
        if (safeTest != null) onSim(extraStep(sim++, safeTest, jS!!, "safe", safe.values.toSet(), safeOk, flown))
        if (divertTest != null) onSim(extraStep(sim++, divertTest, jD!!, "divert", divert.values.mapTo(HashSet()) { it.first }, divertOk, flown))
        for ((k, p) in sysPacks.withIndex()) {
            onSim(extraStep(sim++, sysPlans[k], sysJ[k], "sys", p.mapTo(HashSet()) { it.id }, sysOkPerPack[k], flown))
        }
        return sim - firstSim
    }

    /** The trace's step for a safe retarget, overkill diversion, or system test sim ([verify]). */
    private fun extraStep(sim: Int, pl: Plan, j: Judged, kind: String, cands: Set<String>, ok: Set<String>,
                          flown: Map<String, Branch>) =
        Step(sim, pl.tries, pl.traceVents(), j.r, kind = kind, cands = cands, ok = ok, chosen = HashMap(chosen), branch = flown,
            rule = pl.rules, rules = HashMap(rules))

    private fun sysPicks(snap: Snapshot, byId: Map<String, SimShip>): List<List<SysCand>> {
        if (SystemTuning.catMobility < 2f || SystemTuning.sysSearchSims < 1f) return emptyList()
        val unsav = snap.cat.filterTo(HashSet()) { unsaveable(it) }
        val ret = snap.cat.filterTo(HashSet()) { id ->
            id in unsav || resumeHeld(id, flown(id)?.published() ?: NEVER) < Tuning.retreatBuffer
        }
        val tgts = HashMap<String, String>(snap.cat.size)
        for (id in snap.cat) (target0[id] ?: prevTargets[id])?.let { tgts[id] = it }
        return SysSearch.picks(snap, byId, chosen, ret, unsav, lastPlanSim, tgts, carriedSys, coupled,
            lastSysTest, { ++sysClock }, SystemTuning.sysSearchSims.toInt(), margin)
    }

    private fun sysPlansFor(snap: Snapshot, byId: Map<String, SimShip>, sysPacks: List<List<SysCand>>): List<Plan> =
        sysPacks.map { pack -> publishedPlan(snap, byId, sysOverride = pack.associate { it.id to it.order }) }

    private fun endDistToTarget(id: String, tgtId: String?, r: Map<String, VanillaSim.Result>): Float? {
        if (tgtId == null) return null
        val a = r[id]; val t = r[tgtId]
        val sa = a?.timeline ?: return null
        val st = t?.timeline ?: return null
        val idx = min(sa.x.size, st.x.size) - 1
        if (idx < 0) return null
        return hypot(st.x[idx] - sa.x[idx], st.y[idx] - sa.y[idx])
    }

    private fun keepSys(
        snap: Snapshot,
        sysPacks: List<List<SysCand>>,
        sysJ: List<Judged>,
        j0: Judged,
        switchedShips: Set<String>,
    ): List<HashSet<String>> {
        val out = sysPacks.map { HashSet<String>() }
        val accepted = HashSet<String>()
        for ((k, pack) in sysPacks.withIndex()) {
            val jS = sysJ[k]
            for (c in pack) {
                val scope = localScope(c.id, j0.r)
                val branchChanged = best[c.id] == Branch.VENT && c.id in switchedShips
                if (branchChanged || scope.any { it in switchedShips || it in accepted }) { bumpS("skipped"); continue }
                val bTr = j0.tr[c.id] ?: -1f
                val cTr = jS.tr[c.id] ?: -1f
                val alliesOk = scope.none { m -> m != c.id && (jS.tr[m] ?: -1f) >= 0f && (j0.tr[m] ?: -1f) < 0f }
                val tgtId = j0.r[c.id]?.targets?.firstOrNull() ?: target0[c.id]
                val d0 = endDistToTarget(c.id, tgtId, j0.r)
                val d1 = endDistToTarget(c.id, tgtId, jS.r)
                val v = SysSearch.verdict(
                    c, bTr, cTr,
                    Judge.deathTime(c.id, j0.r) >= 0f, Judge.deathTime(c.id, jS.r) >= 0f, alliesOk,
                    scopeNet(j0.r, scope), scopeNet(jS.r, scope),
                    scopeTrade(j0.r, scope), scopeTrade(jS.r, scope),
                    scopeScale(j0.r, scope), if (d0 != null && d1 != null) d0 - d1 else 0f,
                )
                bumpS(v.name)
                if (!v.kept) continue
                out[k] += c.id
                accepted += c.id
                if (c.isAbort) {
                    carriedSys.remove(c.id); sysOrdersOut.remove(c.id)
                } else {
                    sysOrdersOut[c.id] = c.order
                    if (c.order.action == SysAction.TURN_AND_BURN) carriedSys[c.id] = c.order
                }
                val b = chosenOf(c.id)
                lastBy[b]!![c.id] = jS.r; lastByTime[b]!![c.id] = snap.time
                jS.r[c.id]?.let { sysResultsOut[c.id] = it }
            }
        }
        return out
    }

    /**
     * The overkill diversion's candidates (the user, 2026-11-20; [Tuning.overkillDivert]): in this snapshot's plan-like
     * search sim ([lastPlanSim]), each enemy two or more CAT ships fly at (their t = 0 pick) that dies within the
     * horizon is doomed; its trailers ([divertCandidates]: assigned, not in weapon reach yet, an ally ahead on the
     * approach), free to fight (not venting or overloaded) and not diverted already. Per cluster the furthest from its
     * target: cluster -> (ship, enemy). Carried diversions ([avoid]) whose enemy isn't doomed any more are dropped first.
     */
    private fun divertPicks(snap: Snapshot, byId: Map<String, SimShip>, cluster: Map<String, Int>): Map<Int, Pair<String, String>> {
        val pl = lastPlanSim ?: return emptyMap()
        val own = snap.cat.firstNotNullOfOrNull { byId[it]?.owner } ?: return emptyMap()
        // enemy ships (not fighters) that die within the horizon
        val dies = HashSet<String>()
        for ((id, r) in pl) if (r.owner != own && r.owner in 0..1 && byId[id]?.isFighter == false && Judge.deathTime(id, pl) >= 0f) dies += id
        val before = avoid.size
        avoid.entries.removeIf { it.value !in dies }
        bumpD("dropped", before - avoid.size)
        val t0 = snap.cat.associateWith { pl[it]?.targets?.getOrNull(0) }
        val defs = snap.fullInputs().defenses
        val picks = ArrayList<Triple<String, String, Float>>()
        for (e in dies) {
            val ids = t0.filterValues { it == e }.keys
            if (ids.size < 2) continue
            val tgt = byId[e] ?: continue
            bumpD("doomed")
            val ships = snap.cat.mapNotNull { id ->
                val s = byId[id] ?: return@mapNotNull null
                val inRange = hypot(tgt.x - s.x, tgt.y - s.y) - tgt.collisionRadius <= s.weaponReach
                if (id !in ids && !inRange) null else DivertShip(id, s.x, s.y, s.weaponReach, id in ids)
            }
            for (id in divertCandidates(tgt.x, tgt.y, tgt.collisionRadius, ships)) {
                val d = defs[id] ?: continue
                if (d.isVenting || d.overloadLeft > 0f || id in avoid) continue
                bumpD("cands")
                val s = byId[id]!!
                picks += Triple(id, e, hypot(tgt.x - s.x, tgt.y - s.y))
            }
        }
        val out = HashMap<Int, Pair<String, String>>()
        for ((id, e, _) in picks.sortedByDescending { it.third }) {
            val c = cluster[id] ?: continue
            if (c !in out) { out[c] = id to e; bumpD("tested") }
        }
        return out
    }

    /**
     * The overkill diversion's verdicts on its sim [jD] against the plan's own [j0], per cluster not in [excluded]: the
     * doomed enemy must still die, at most [Tuning.divertSlip] later than in the plan's sim (when it dies there), then
     * the safe test's rule ([safeVerdict]). A kept ship flies [TargetRule.SAFE] skipping that enemy ([avoid]), its
     * t = 0 target the test's. Returns the kept ships.
     */
    private fun keepDivert(divert: Map<Int, Pair<String, String>>, jD: Judged, j0: Judged, excluded: Set<Int>): Set<String> {
        val ok = HashSet<String>()
        for ((c, pair) in divert) {
            val (id, e) = pair
            if (c in excluded) { bumpD("skipped"); continue }
            val dT = Judge.deathTime(e, jD.r); val d0 = Judge.deathTime(e, j0.r)
            if (dT < 0f || (d0 >= 0f && dT > d0 + Tuning.divertSlip)) { bumpD("SLIPPED"); continue }
            val shipOk = (jD.tr[id] ?: -1f) < 0f
            val alliesOk = vMembers[c]!!.none { m -> m != id && (jD.tr[m] ?: -1f) >= 0f && (j0.tr[m] ?: -1f) < 0f }
            val v = safeVerdict(shipOk, alliesOk, clusterNet(j0.r, c), clusterNet(jD.r, c), clusterTrade(j0.r, c),
                clusterTrade(jD.r, c), clusterScale(j0.r, c))
            bumpD(v.name)
            if (!v.kept) continue
            ok += id
            if (d0 >= 0f) { divertSlipSum += dT - d0; bumpD("slipN") }
            rules[id] = TargetRule.SAFE
            avoid[id] = e
            jD.r[id]?.targets?.getOrNull(0)?.let { target0[id] = it }
        }
        return ok
    }

    /** The doomed enemy each diverted ship skips (tests and the trace). */
    fun avoids(): Map<String, String> = HashMap(avoid)

    /**
     * The safe retarget test's candidates (docs/v3-design.md §14 "Safe retarget"; [Tuning.safeRetarget]): per cluster
     * of [members], of the CAT ships the published plan has retreating now (published retreat time within
     * [Tuning.retreatBuffer], as the frame AI reads it) and free to fight (not venting or overloaded, not on the vent
     * branch, not marked unsaveable), the one tested longest ago ([lastSafe]), then one out of every enemy's gun reach (parked, guns idle),
     * then the lowest flux level, then the first. Cluster -> ship.
     */
    private fun safePicks(snap: Snapshot, byId: Map<String, SimShip>, members: Map<Int, List<String>>): Map<Int, String> {
        val defs = snap.fullInputs().defenses
        val out = HashMap<Int, String>()
        safeIdle.clear()
        for ((c, ids) in members) {
            var pick: String? = null
            var pk: DoubleArray? = null
            for (id in ids) {
                val d = defs[id] ?: continue
                if (d.isVenting || d.overloadLeft > 0f || chosenOf(id) == Branch.VENT) continue
                if (resumeHeld(id, flown(id)?.published() ?: NEVER) >= Tuning.retreatBuffer) continue
                // marked unsaveable: retreating now already ends in trouble, so the test (no trouble) can't pass
                if (flown(id)?.let { it.unsaveable || it.carried } == true) continue
                val idle = outOfReach(snap, byId, id)
                bump("cands"); if (idle) { bump("candsIdle"); safeIdle += id }
                val k = doubleArrayOf((lastSafe[id] ?: -1L).toDouble(), if (idle) 0.0 else 1.0,
                    (d.flux / maxOf(1f, d.maxFlux)).toDouble())
                val was = pk
                if (was == null || k.indices.firstOrNull { k[it] != was[it] }?.let { k[it] < was[it] } == true) { pick = id; pk = k }
            }
            val id = pick ?: continue
            out[c] = id
            lastSafe[id] = ++safeClock
            bump("tested"); if (id in safeIdle) bump("testedIdle")
        }
        return out
    }

    /** The safe retarget test's retreat try: [Tuning.safeAdvance], [NEVER] at or past the horizon. */
    private fun safeTry(): Float = if (Tuning.safeAdvance >= Tuning.horizon) NEVER else Tuning.safeAdvance

    /** No enemy ship (not fighters) within [id]'s gun reach of its centre at the snapshot (edge distance, as the sim's fire). */
    private fun outOfReach(snap: Snapshot, byId: Map<String, SimShip>, id: String): Boolean {
        val a = byId[id] ?: return false
        return snap.ships.none { e ->
            !e.isFighter && e.owner != a.owner && e.owner in 0..1 &&
                hypot(a.x - e.x, a.y - e.y) - e.collisionRadius <= a.gunReach
        }
    }

    /** Walled target to exclude per safe-retarget candidate when another live enemy is within max safe reach. */
    private fun safeAvoidFor(snap: Snapshot, byId: Map<String, SimShip>, safe: Map<Int, String>): Map<String, String> {
        val out = HashMap<String, String>()
        val maxTime = Tuning.safeReachTime + Tuning.safeUnflankedTime
        for (id in safe.values) {
            val me = byId[id] ?: continue
            val cur = target0[id] ?: prevTargets[id] ?: continue
            val maxClose = maxOf(50f, me.maxSpeed) * maxTime
            val other = snap.ships.any { e ->
                !e.isFighter && !e.isModule && e.owner != me.owner && e.owner in 0..1 && e.id != cur &&
                    hypot(e.x - me.x, e.y - me.y) - e.collisionRadius - me.weaponReach <= maxClose
            }
            if (other) out[id] = cur
        }
        return out
    }

    /** The safe-retarget verification plan, keeping [verify] under the method-size cap. */
    private fun safePlan(snap: Snapshot, byId: Map<String, SimShip>, safe: Map<Int, String>): Plan? =
        if (safe.isEmpty()) null else publishedPlan(snap, byId, ruleSwitch = safe.values.associateWith { TargetRule.SAFE },
            advance = safe.values.toSet(), avoidSwitch = safeAvoidFor(snap, byId, safe))

    private fun localScope(id: String, r0: Map<String, VanillaSim.Result>): List<String> =
        ((coupled[id] ?: emptySet()) + id).filter { it in r0 }

    private fun scopeNet(r: Map<String, VanillaSim.Result>, ids: List<String>) = ids.sumOf { Judge.net(it, r).toDouble() }
    private fun scopeScale(r: Map<String, VanillaSim.Result>, ids: List<String>) = ids.sumOf { Judge.netScale(it, r).toDouble() }.toFloat()
    private fun scopeTrade(r: Map<String, VanillaSim.Result>, ids: List<String>) = ids.sumOf { Judge.fluxTrade(it, r).toDouble() }

    /**
     * The safe retarget test's verdicts ([safeVerdict]) on its sim [jS] against the plan's own [j0], scoped to each
     * candidate's locally coupled allies so noise or switches on faraway flanks don't veto a clean retarget.
     */
    private fun keepSafe(snap: Snapshot, safe: Map<Int, String>, jS: Judged, j0: Judged,
                         switchedShips: Set<String>, safeAvoided: Map<String, String>): Set<String> {
        val ok = HashSet<String>()
        for ((_, id) in safe) {
            val scope = localScope(id, j0.r)
            if (scope.any { it in switchedShips }) { bump("skipped"); continue }
            val shipOk = (jS.tr[id] ?: -1f) < 0f
            val alliesOk = scope.none { m -> m != id && (jS.tr[m] ?: -1f) >= 0f && (j0.tr[m] ?: -1f) < 0f }
            val tS = jS.r[id]?.targets?.getOrNull(0)
            val t0 = j0.r[id]?.targets?.getOrNull(0)
            val divertedIdle = id in safeIdle && tS != null && tS != t0
            val v = safeVerdict(shipOk, alliesOk, scopeNet(j0.r, scope), scopeNet(jS.r, scope),
                scopeTrade(j0.r, scope), scopeTrade(jS.r, scope), scopeScale(j0.r, scope), divertedIdle)
            bump(v.name)
            // when the moved ship's trouble came (whole seconds), or an ally's
            val tr = jS.tr[id] ?: -1f
            if (tr >= 0f) bump("shipTrouble@" + tr.toInt()) else if (!alliesOk) bump("allyTrouble")
            if (!v.kept) continue
            ok += id
            if (id in safeIdle) bump("keptIdle")
            rules[id] = TargetRule.SAFE
            val av = safeAvoided[id]
            if (av != null && tS != av) safeAvoid[id] = av else safeAvoid.remove(id)
            tS?.let { target0[id] = it }
            for (b in Branch.entries) all[b]!!.computeIfPresent(id) { _, _ -> Bracket(Tuning.evidence) }
            flown(id)?.update(safeTry(), -1f)
            val b = chosenOf(id)
            lastBy[b]!![id] = jS.r; lastByTime[b]!![id] = snap.time
            retreating -= id; released += id
        }
        return ok
    }


    /** One verification sim judged: its results and, when [verify] needs them, each CAT ship's trouble time (-1: none). */
    private class Judged(val r: Map<String, VanillaSim.Result>, val tr: Map<String, Float>)

    /** [r] with each CAT ship's trouble on its [branch] in it ([need] false: none read, none computed). */
    private fun judged(r: Map<String, VanillaSim.Result>, branch: Map<String, Branch>, need: Boolean): Judged =
        Judged(r, if (!need) emptyMap() else branch.mapValues { (id, b) -> troubleIn(id, b, r) })

    /** [id]'s trouble time in [r] flying [b], as the search judges it (-1: none). */
    private fun troubleIn(id: String, b: Branch, r: Map<String, VanillaSim.Result>): Float =
        if (b == Branch.VENT) Judge.ventTrouble(id, r, Tuning.tradeRatio, Tuning.tradeSlack, margin)
        else Judge.trouble(id, r, Tuning.tradeRatio, Tuning.tradeSlack, margin)

    private fun clusterNet(r: Map<String, VanillaSim.Result>, c: Int) = vMembers[c]!!.sumOf { Judge.net(it, r).toDouble() }
    private fun clusterScale(r: Map<String, VanillaSim.Result>, c: Int) = vMembers[c]!!.sumOf { Judge.netScale(it, r).toDouble() }.toFloat()
    private fun clusterTrade(r: Map<String, VanillaSim.Result>, c: Int) = vMembers[c]!!.sumOf { Judge.fluxTrade(it, r).toDouble() }
    /** No CAT ship of cluster [c] in trouble in [j]. */
    private fun clusterFree(j: Judged, c: Int) = vMembers[c]!!.none { (j.tr[it] ?: -1f) >= 0f }

    /** The branch switch candidates [cands], largest claimed gain first, at most one per cluster in each of up to [Tuning.verifySims] sims. */
    private fun packSwitches(cands: List<String>, cluster: Map<String, Int>): List<HashMap<Int, String>> {
        fun gain(id: String): Float {
            val from = netOf(id, chosenOf(id)) ?: return Float.MAX_VALUE
            return (netOf(id, best[id]!!) ?: from) - from
        }
        val packs = ArrayList<HashMap<Int, String>>()
        val maxPacks = Tuning.verifySims.toInt().coerceAtLeast(1)
        for (id in cands.sortedByDescending { gain(it) }) {
            val c = cluster[id] ?: continue
            val pack = packs.firstOrNull { c !in it }
                ?: if (packs.size < maxPacks) HashMap<Int, String>().also { packs += it } else null
            pack?.set(c, id)
        }
        return packs
    }

    /**
     * The target-rule moves to test: as many sims as the workers have left after the [packs] (at least one), each
     * with one move per cluster, rotated so every move gets tried over a few snapshots.
     */
    private fun ruleMovesFor(members: Map<Int, List<String>>, packs: Int): List<Map<Int, Map<String, TargetRule>>> {
        val ruleSims = min(Tuning.ruleSims.toInt(), maxOf(1, Tuning.workers.toInt() - 1 - packs))
        val moves = ArrayList<Map<Int, Map<String, TargetRule>>>()
        if (ruleSims <= 0) return moves
        val byCluster = members.mapValues { (_, ids) -> ruleMoves(ids) }
        for (k in 0 until ruleSims) {
            val m = HashMap<Int, Map<String, TargetRule>>()
            for ((c, list) in byCluster) if (k < list.size) m[c] = list[(ruleCursor + k) % list.size]
            if (m.isNotEmpty()) moves += m
        }
        ruleCursor = (ruleCursor + ruleSims) and 0xffffff
        return moves
    }

    /**
     * The switches of pack [p] (cluster -> candidate) its sim [j] confirms against the plan's own sim [j0]: its
     * cluster's net value beats the plan's by [netMargin] (back to hold: any gain), or, tied, by the flux trade
     * ([fluxTie]: which can also keep the plan on a tie a net gain alone would have switched).
     */
    private fun switchesKept(p: Map<Int, String>, j0: Judged, j: Judged): Set<String> {
        val ok = HashSet<String>()
        for ((c, id) in p) {
            val toHold = best[id] == Branch.HOLD
            val was = clusterNet(j0.r, c); val now = clusterNet(j.r, c); val sc = clusterScale(j0.r, c)
            val netPass = now > was + if (toHold) 0f else netMargin(sc)
            val tie = fluxTie(was, now, clusterTrade(j0.r, c), clusterTrade(j.r, c), sc, clusterFree(j0, c) && clusterFree(j, c))
            if (tie != null && tie != netPass) { tieSwitch++; if (tie) tieSwitchKept++ }
            if (tie ?: netPass) ok += id
        }
        return ok
    }

    /**
     * The target-rule moves kept ([ruleAccepted]; near-ties by the flux trade, [fluxTie]): per cluster not in
     * [excluded] the best kept move (kept on net value: the largest gain over the plan's own sim [j0], ahead of those
     * kept on the flux trade: the largest trade gain), applied to [rules] and [target0]. Returns each rule sim's kept
     * ships.
     */
    private fun keepRuleMoves(moves: List<Map<Int, Map<String, TargetRule>>>, ruleJ: List<Judged>, j0: Judged,
                              excluded: Set<Int>): List<HashSet<String>> {
        val ruleOk = moves.map { HashSet<String>() }
        val keep = HashMap<Int, Pair<Int, DoubleArray>>()
        for ((k, m) in moves.withIndex()) {
            val j = ruleJ[k]
            for ((c, mv) in m) {
                if (c in excluded) continue
                val was = clusterNet(j0.r, c); val now = clusterNet(j.r, c); val sc = clusterScale(j0.r, c)
                val netOk = ruleAccepted(was, now, sc, mv.values.all { it == TargetRule.CLOSEST } && mv.keys.none { ruleOf(it) == TargetRule.SAFE })
                val tw = clusterTrade(j0.r, c); val tn = clusterTrade(j.r, c)
                val tie = fluxTie(was, now, tw, tn, sc, clusterFree(j0, c) && clusterFree(j, c))
                if (tie != null && tie != netOk) { tieRule++; if (tie) tieRuleKept++ }
                if (!(tie ?: netOk)) continue
                val score = if (tie == null) doubleArrayOf(1.0, now - was) else doubleArrayOf(0.0, tn - tw)
                val cur = keep[c]?.second
                if (cur != null && (cur[0] > score[0] || (cur[0] == score[0] && score[1] <= cur[1]))) continue
                keep[c] = k to score
            }
        }
        for ((c, kg) in keep) {
            val k = kg.first
            val r = ruleJ[k].r
            for ((id, rule) in moves[k][c]!!) {
                if (rule == TargetRule.CLOSEST) rules.remove(id) else rules[id] = rule
                if (rule != TargetRule.SAFE) safeAvoid.remove(id)
                // its t = 0 target under the new rule (the others' don't depend on it)
                r[id]?.targets?.getOrNull(0)?.let { target0[id] = it }
                ruleOk[k] += id
            }
        }
        return ruleOk
    }

    /**
     * One verification sim [j] of [plan] (each ship on [branch], at the plan's try) into the branch records
     * ([record]): the plan's own sim is clean for every ship; a switch test is clean except for the ships sharing an
     * enemy ([isClean]) with a candidate it switches (the candidates
     * themselves, [changed] with [changedClean], are clean: everyone else flies the plan); a target-rule test is not
     * clean in the clusters whose rules it moves ([changed], the moved ships fly a rule the plan doesn't). The search's
     * clusters, not verification's packing ones, since cleanliness is about who a change reaches, as in the search. They don't move the retreat brackets (the plan's own sim tests the
     * published tries the search already validated; the final unsaveable check reads it, [finalCheck]) and they come
     * after the branch choice, so they only correct the records read after verification: the trace's search string
     * ([describe]) and the trade / dealt audits ([lossOf], [netOf], [dealtOf]); n66 seed 1's enforcer had five plan
     * sims showing it untouched and none of them in its records.
     */
    private fun recordVerify(plan: Plan, j: Judged, branch: Map<String, Branch>,
                             changed: Set<String>, changedClean: Boolean) {
        for ((id, t) in plan.tries) {
            val b = branch[id] ?: continue
            record(b, id, t, j.r, (id !in changed || changedClean) && isClean(id, changed), (j.tr[id] ?: -1f) >= 0f)
        }
    }

    /**
     * The final unsaveable check (the user's design, 2026-11-19; docs/v3-design.md §14 "Final unsaveable check"): a
     * ship is marked unsaveable when retreating now ended in trouble in ANY search sim, where the others fly rotated
     * branch patterns rather than the published plan, and trouble includes the event margin, not just an overload
     * (n64: 40 of 44 CAT overloads came on ships already marked, but the mark came a median 5.4 s early at flux 0.69,
     * and many marked ships sat out 5-30 s retreats losing almost nothing; enforcer n64 seed 1 at 176 and 497 was
     * marked while the published plan's own sim found no trouble; agents/ovl64). Each ship in [marked] whose try in the
     * published plan's own sim [r0] (verification's base sim, [plan]) is "now" is cleared ([Bracket.clearUnsaveable])
     * only when that sim clearly shows it out of trouble: no overload and no event-margin trouble ([Judge.trouble] /
     * [Judge.ventTrouble] with this snapshot's [Margin], as the search judges, and neither anywhere in the horizon,
     * past its sim vent too). Otherwise the mark stands: "the caution
     * is warranted, as it guards against one mispredict overloading a ship".
     *
     * A cleared ship flies retreat-now on this snapshot (its published time, now validated by the plan's own sim), and
     * isn't in the orders' unsaveable set (the frame AI's unconditional retreat); from the next snapshot its search
     * tries later retreat times again instead of re-testing "now" first under the carried verdict.
     */
    private fun finalCheck(marked: List<String>, plan: Plan, r0: Map<String, VanillaSim.Result>) {
        for (id in marked) {
            val br = flown(id) ?: continue
            val t = plan.tries[id] ?: continue
            if (t >= Tuning.retreatNow) continue
            finalChecked++
            val tr = if (chosenOf(id) == Branch.VENT) Judge.ventTrouble(id, r0, Tuning.tradeRatio, Tuning.tradeSlack, margin)
                else Judge.trouble(id, r0, Tuning.tradeRatio, Tuning.tradeSlack, margin)
            if (tr >= 0f) continue
            // clearly: over the whole horizon, not only until its sim vent starts (the judge's "known safe after")
            val o = r0[id]?.outcome ?: continue
            if (o.overloadStart >= 0f) continue
            if (Judge.deathTime(id, r0) >= 0f) continue
            if (r0[id]?.defense?.shield != ShieldKind.NONE && (margin?.troubleTime(id, r0, o.steps * DT) ?: -1f) >= 0f) continue
            br.clearUnsaveable(t)
            finalCleared++
        }
    }

    /**
     * A cluster's target-rule moves (docs/v3-design.md §14), in rotation order, each listing only the ships it
     * changes: the whole cluster to focus together (focus fire only pays when several ships do it, so a one-ship move
     * can't find it), each ship to each other rule, and the whole cluster back to closest (the way back from a joint
     * move). The joint moves need two ships or more to change (else they repeat a one-ship move).
     */
    internal fun ruleMoves(ids: List<String>): List<Map<String, TargetRule>> {
        val out = ArrayList<Map<String, TargetRule>>()
        fun all(rule: TargetRule) = ids.filter {
            ruleOf(it) != rule && !(rule == TargetRule.CLOSEST && ruleOf(it) == TargetRule.SAFE)
        }.takeIf { it.size >= 2 }?.associateWith { rule }
        all(TargetRule.FOCUS)?.let { out += it }
        // not to the safe rule: only the safe retarget test gives it, with the ship advancing ([keepSafe])
        for (id in ids) for (rule in TargetRule.entries) if (rule != ruleOf(id) && rule != TargetRule.SAFE) out += mapOf(id to rule)
        all(TargetRule.CLOSEST)?.let { out += it }
        return out
    }

    /** Sets [id]'s flown target rule (tests and offline models: a warm start). */
    internal fun setRule(id: String, rule: TargetRule) {
        if (rule == TargetRule.CLOSEST) rules.remove(id) else rules[id] = rule
    }

    /**
     * Fight clusters (the user, 2026-11-19: "it should prob be centered around enemies and not allies"; docs/v3-design.md
     * §14 "Fight clusters"): CAT ships whose fights overlap, single linkage over shared enemies: id -> cluster number.
     * A CAT ship's fight is every enemy ship (not fighters or modules) it can reach or that can reach it within [time]
     * seconds of closing: centre distance less both radii within the longer of the two reaches (any weapon, or a
     * carrier's wing range) + both top speeds x [time]; plus its target on the previous snapshot's plan ([targets]) and
     * its vanilla maneuver target. A ship whose fight is empty is alone. Why: a branch deviation reaches another ship
     * through the enemies they share (fire drawn or freed, an enemy killed sooner or later), not through being near:
     * with [Tuning.clusterRange] (3000 su between allies) most of a fleet was one cluster, so one deviation a sim was
     * fleet-wide (n65 / n66: 0.6 clean tries per other branch a snapshot in 7+ ship clusters). O(CAT x ships).
     */
    internal fun fightClusters(snap: Snapshot, byId: Map<String, SimShip>, time: Float = Tuning.fightTime,
                               targets: Map<String, String> = prevTargets,
                               guns: Boolean = true): Map<String, Int> {
        val ids = snap.cat.filter { it in byId }.sorted()
        val parent = IntArray(ids.size) { it }
        fun find(x: Int): Int { var y = x; while (parent[y] != y) y = parent[y]; return y }
        val sets = fightSets(snap, byId, time, targets, guns)
        // each enemy's first CAT ship: later ones sharing it join that one's cluster
        val first = HashMap<String, Int>()
        for ((i, id) in ids.withIndex()) for (e in sets[id] ?: emptySet()) {
            val k = first[e]
            if (k == null) first[e] = i else parent[find(i)] = find(k)
        }
        return ids.withIndex().associate { (i, id) -> id to find(i) }
    }

    /**
     * Each CAT ship's fight ([fightClusters]): the enemy ships (not fighters or modules) it can reach or that can reach
     * it within [time] s of closing, its previous plan's target ([targets]) and its vanilla maneuver target.
     */
    internal fun fightSets(snap: Snapshot, byId: Map<String, SimShip>, time: Float = Tuning.fightTime,
                           targets: Map<String, String> = prevTargets,
                           guns: Boolean = true): Map<String, Set<String>> {
        val wing = HashMap<String, Float>()
        for (sh in snap.ships) if (sh.isFighter) sh.carrierId?.let { c -> wing[c] = maxOf(wing[c] ?: 0f, sh.wingRange) }
        fun reach(sh: SimShip) = maxOf(if (guns) sh.gunReach else sh.weaponReach, wing[sh.id] ?: 0f)
        val ships = snap.ships.filter { !it.isFighter && !it.isModule && it.owner in 0..1 }
        val out = HashMap<String, Set<String>>()
        for (id in snap.cat) {
            val a = byId[id] ?: continue
            val ra = reach(a)
            out[id] = ships.filter { e ->
                e.owner != a.owner && (hypot(a.x - e.x, a.y - e.y) - a.collisionRadius - e.collisionRadius <=
                    maxOf(ra, reach(e)) + (a.maxSpeed + e.maxSpeed) * time || e.id == targets[id] || e.id == a.maneuverTargetId)
            }.mapTo(HashSet()) { it.id }
        }
        return out
    }

    /**
     * The coupling graph: per CAT ship the others sharing an enemy in its fight
     * ([fightSets]). Unlike [fightClusters] it isn't closed under chains: single linkage over shared enemies put 42-65 %
     * of n65 / n66's CAT ship-snapshots in one 7+ ship cluster however tight the reach (guns only, no closing: 42 %),
     * each ship of a line sharing an enemy with the next.
     */
    internal fun couplings(sets: Map<String, Set<String>>): Map<String, Set<String>> {
        val byEnemy = HashMap<String, MutableList<String>>()
        for ((id, es) in sets) for (e in es) byEnemy.getOrPut(e) { ArrayList() } += id
        val out = HashMap<String, MutableSet<String>>()
        for (id in sets.keys) out[id] = HashSet()
        for (ids in byEnemy.values) for (a in ids) for (b in ids) if (a != b) out[a]!! += b
        return out
    }

    /** This snapshot's ally clusters ([run]; tests and the replay's statistics). */
    internal fun clusterMap(): Map<String, Int> = clusterOf

    /** CAT ships within [Tuning.clusterRange] of each other at the snapshot, single linkage: id -> cluster number. */
    internal fun clusters(snap: Snapshot, byId: Map<String, SimShip>): Map<String, Int> {
        val ids = snap.cat.filter { it in byId }.sorted()
        val parent = IntArray(ids.size) { it }
        fun find(x: Int): Int { var y = x; while (parent[y] != y) y = parent[y]; return y }
        val range = Tuning.clusterRange
        for (i in ids.indices) for (j in i + 1 until ids.size) {
            val a = byId[ids[i]]!!; val b = byId[ids[j]]!!
            if (hypot(a.x - b.x, a.y - b.y) <= range) parent[find(i)] = find(j)
        }
        return ids.withIndex().associate { (i, id) -> id to find(i) }
    }

    /**
     * The real vent's test (docs/v3-design.md §7.2): ships with flux to vent whose last hold sim shows a quiet gap
     * starting now vent at t = 0 in one more sim (everyone else on the published plan); returns that sim, the
     * candidates and those that lost no armor or hull while down. Vent-branch ships vent anyway and aren't candidates.
     */
    fun ventTest(snap: Snapshot, sim: Int): Triple<Step, Set<String>, Set<String>>? {
        val byId = snap.ships.associateBy { it.id }
        val inputs = snap.fullInputs()
        val cands = snap.cat.filterTo(HashSet()) { id ->
            val d = inputs.defenses[id] ?: return@filterTo false
            val last = lastBy[Branch.HOLD]!![id] ?: return@filterTo false
            // a quiet gap starting now in its last hold sim (moved over to this snapshot)
            val off = snap.time - lastByTime[Branch.HOLD]!![id]!!
            chosenOf(id) != Branch.VENT && d.canVent && !d.isVenting && d.overloadLeft <= 0f && d.flux >= Tuning.noFlux * d.maxFlux &&
                Judge.ventGap(id, last, byId, off) == off
        }
        if (cands.isEmpty()) return null
        val pl = publishedPlan(snap, byId)
        val r = VanillaSim(snap, params, catPolicy = pl.policy(ventNow = pl.ventNow + cands)).run()
        val ok = cands.filterTo(HashSet()) { Judge.ventSafe(it, r, Tuning.ventArmor, 1f) }
        val vents = pl.traceVents() + cands.associateWith { 0f }
        return Triple(Step(sim, pl.tries, vents, r, kind = "vent", chosen = chosen(), cands = cands, ok = ok), cands, ok)
    }

    /** The published plan's own sim on [snap]: what the plan predicts, for scoring it offline. */
    fun planSim(snap: Snapshot): Step {
        val pl = publishedPlan(snap, snap.ships.associateBy { it.id }, sysOverride = sysOrdersOut)
        return Step(0, pl.tries, pl.traceVents(), VanillaSim(snap, params, catPolicy = pl.policy()).run())
    }

    /**
     * Each retreating ship's sim vent (docs/v3-design.md §5): the first quiet gap after its retreat try in the last
     * sim of its branch ([branch]; hold when absent or no record), moved over to this snapshot. Vent-branch ships start
     * past t = 0 so their t = 0 vent doesn't suppress a later post-retreat vent.
     */
    fun ventTimes(snap: Snapshot, tries: Map<String, Float>, byId: Map<String, SimShip>,
                  branch: Map<String, Branch> = emptyMap()): Map<String, Float> {
        val out = HashMap<String, Float>()
        for ((id, r) in tries) {
            if (r >= NEVER) continue
            val b = branch[id] ?: Branch.HOLD
            val src = if (lastBy[b]!![id] != null) b else Branch.HOLD
            val last = lastBy[src]!![id] ?: continue
            val offset = snap.time - lastByTime[src]!![id]!!
            val from = maxOf(r, if (b == Branch.VENT) DT else 0f) + offset
            val gap = Judge.ventGap(id, last, byId, from)
            if (gap >= NEVER) continue
            out[id] = maxOf(r, gap - offset, 0f)
        }
        return out
    }

    /** Runs [tasks] at once on [pool] (the first on this thread), or one after another; results in order. */
    private fun <T> runAll(tasks: List<() -> T>): List<T> {
        val p = pool
        if (p == null || tasks.size <= 1) return tasks.map { it() }
        val futures = tasks.drop(1).map { t -> p.submit(Callable { t() }) }
        val first = tasks[0]()
        return listOf(first) + futures.map { it.get() }
    }
}
