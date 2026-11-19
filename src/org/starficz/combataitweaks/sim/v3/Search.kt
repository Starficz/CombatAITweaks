package org.starficz.combataitweaks.sim.v3

// Pure: no game API. The planner's search (docs/v3-design.md §7, §14), shared by the game's planner thread and the
// detached runner's `v3plan` models so the runner replays exactly what the planner does.

import org.starficz.combataitweaks.sim.DT
import org.starficz.combataitweaks.sim.NEVER
import org.starficz.combataitweaks.sim.ShieldKind
import org.starficz.combataitweaks.sim.SimShip
import org.starficz.combataitweaks.sim.Snapshot
import org.starficz.combataitweaks.sim.Tuning
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import kotlin.math.hypot
import kotlin.math.min

/** What a CAT ship does at the snapshot besides its retreat time: one of the search's branches. */
enum class Branch(val code: String) {
    /** Shield up whenever it can be (it can overload); the sim vent only in a quiet gap after retreating. */
    HOLD("h"),
    /** As [HOLD], and the shield also comes down by vanilla's overload-avoidance rule (takes the fire on armor). */
    DROP("d"),
    /** Vents at t = 0. */
    VENT("v"),
}

/** A branch other than hold must save at least this much armor + hull (and [SWITCH_SAVING_FRAC] of hold's loss). */
const val SWITCH_MIN_SAVING = 150f
const val SWITCH_SAVING_FRAC = 0.15f
/** The vent-now branch is offered from this flux level (n59: vents under 10 % flux were 41 %, 0.1-0.9 s, no gain). */
const val VENT_MIN_FLUX = 0.10f

/** The saving a switch away from holding needs, given hold's predicted loss [hold]. */
fun switchMargin(hold: Float): Float = maxOf(SWITCH_MIN_SAVING, SWITCH_SAVING_FRAC * hold)

/**
 * The net-value gain a switch needs ([Tuning.v3NetScore], docs/v3-design.md §14 "Net value and target rules"), given
 * the size of the incumbent's numbers [scale] (dealt + own cost, [Judge.netScale]): the same floor and share as
 * [switchMargin], so the sims' noise (dealt depends on what every other ship does) can't flip a choice.
 */
fun netMargin(scale: Float): Float = maxOf(SWITCH_MIN_SAVING, SWITCH_SAVING_FRAC * scale)

/**
 * Whether a target-rule move is kept (docs/v3-design.md §14): the cluster's net value with it, [cand], beats the
 * incumbent plan's, [base], by [netMargin] of the incumbent's [scale]; a move only back to [TargetRule.CLOSEST] (the
 * default) needs any gain, as a branch switch back to hold does.
 */
fun ruleAccepted(base: Double, cand: Double, scale: Float, toClosest: Boolean): Boolean =
    cand > base + if (toClosest) 0f else netMargin(scale)

/**
 * Each CAT ship's plan search over successive snapshots (docs/v3-design.md §14 "Three branches"). The decision is
 * retreat time x branch; the plan is redone every snapshot, so only what the ship does now is a branch (hold, drop,
 * vent now) and the space splits into one retreat-time bisection per branch ([Bracket], carried across snapshots).
 *
 * - Rounds ([Tuning.v3ClusterSearch], the user's design, 2026-11-19): each round runs up to as many sims as the
 *   most branches a ship has, at once ([pool]). Its first sim flies every ship's chosen branch; in each other sim at
 *   most one ship per cluster of CAT ships flies another branch ([deviation]: unfinished branches first, then the
 *   fewest tries this snapshot, then the ship that deviated longest ago, carried across snapshots), every other ship
 *   its chosen one. The clusters are the ships whose fights overlap ([fightClusters], [Tuning.v3FightClusters]; else
 *   allies within [Tuning.v3ClusterRange], [clusters]). Every branch has one retreat try a round; the first sim flies
 *   them all, and in the deviation sims the others fly their published retreat times ([Tuning.v3DevPublished]; else
 *   the round's tries too), so a deviation is judged against the plan. Updates are applied in sim order after the round, so the decisions don't depend on how many sims
 *   ran at once. A branch is done when validated on the snapshot and settled; rounds go until every branch is done or
 *   [maxSims]. Before (v3ClusterSearch 0): in sim j ship i flew branch (i + j) mod (its branch count), so about half
 *   the fleet flew branches it doesn't fly in every sim, and outcomes are bimodal on what the others do: n66 seed 1's
 *   enforcer (8b17, snap 143.63) scored "lost 6900, net -93,600" on its flown drop branch from the one sim behind that
 *   try (five allies on drop branches they didn't fly, one venting) while all five sims of the plan showed it
 *   untouched, as it really was; trade audits found 14-35 such death-sized rows a run (scratchpad branchbug.py).
 * - Clean evidence: a ship's result in a sim is clean when no other ship of its cluster flies a branch it doesn't fly
 *   there (ships of other clusters barely interact). Only clean results move its retreat bracket ([Bracket.update],
 *   the unsaveable mark included) and its last sim per branch ([lastBy]: vent gaps, the drop forecast, the frame AI's
 *   flux path); its branch records keep clean and other results apart and read the clean ones when a try has any
 *   ([recAt]). Verification's sims are recorded too ([recordVerify]).
 * - Each sim records each ship's armor + hull lost ([Judge.lostAtEnd]) and net value ([Judge.net]: dealt less its own
 *   cost) by the horizon's end per branch and retreat try; a ship's best branch is the one with the highest net value
 *   ([Tuning.v3NetScore]; else the least lost) at its own published retreat time.
 * - Verification ([verify]): a ship whose best branch isn't the one it flies switches only when a sim of the published
 *   plan with it switched (everyone else unchanged) does better over its cluster of CAT ships (net value, or less
 *   lost) than the plan's own sim. One candidate per cluster per sim; the sims run at once. The clusters are allies
 *   within [Tuning.v3ClusterRange] ([clusters]), or with [Tuning.v3FightClusters] 2 the fight clusters.
 * - Target rules ([Tuning.v3TargetRules], [TargetRule]): each ship flies a rule, carried across snapshots like its
 *   branch. With the verification's sims, up to [Tuning.v3RuleSims] sims each test one move per cluster (one ship
 *   changing rule, or the whole cluster switching to focus together), rotated across snapshots; a move is kept when
 *   the cluster's net value beats the plan's own sim by [netMargin] ([ruleAccepted]): iterated best response, warm
 *   started by the carried rules.
 *
 * Not thread-safe: one owner (the sims themselves run on [pool]).
 */
class Search(private val params: VanillaSimParams = VanillaSimParams(friendlyFireHold = true),
             /** Judge shielded ships by the event margin ([Margin]); false: by overload alone (offline comparisons). */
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
               /** Search sims ([Tuning.v3ClusterSearch]): the ships flying a branch other than their chosen one. */
               val deviators: Set<String> = emptySet())

    private val all = Branch.entries.associateWith { HashMap<String, Bracket>() }
    /** The hold branch's retreat search per ship. */
    val brackets: HashMap<String, Bracket> get() = all[Branch.HOLD]!!
    fun bracket(id: String, b: Branch): Bracket? = all[b]!![id]

    private var lastSnapTime = -1f
    // per ship and branch, the last sim it flew that branch (and that sim's snapshot time): quiet-gap vent times read
    // it, not a sim where it vented at t = 0 and its flux reads low
    private val lastBy = Branch.entries.associateWith { HashMap<String, Map<String, VanillaSim.Result>>() }
    private val lastByTime = Branch.entries.associateWith { HashMap<String, Float>() }

    // this snapshot: each ship's branches; per branch and try [armor + hull lost sum, count, net value sum, net scale
    // sum] over clean results, then the same over the others ([record], [recAt]); validated branches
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
     * The branch deviations' rotation ([deviation], [Tuning.v3ClusterSearch]): per ship, the [devClock] reading when
     * it last flew a branch other than its chosen one in a search sim (carried across snapshots, so the ship that
     * deviated longest ago goes first, whatever the clusters are on this snapshot); [lastDevBranch]: the same per ship
     * and branch (id + branch code); [devTries]: this snapshot's deviations per ship and branch.
     */
    private val lastDev = HashMap<String, Long>()
    private val lastDevBranch = HashMap<String, Long>()
    private var devClock = 0L
    private val devTries = HashMap<String, Int>()
    /** This snapshot's clusters ([clusters]; ships missing from the snapshot's ship list alone in theirs). */
    private var clusterOf: Map<String, Int> = emptyMap()
    /** [Tuning.v3ClusterSearch] as this snapshot's search read it (verification records its sims only with it on). */
    private var clusterMode = false
    /** [Tuning.v3DevPublished] (with [clusterMode]) as this snapshot's search read it. */
    private var devPublished = false
    /** This snapshot's coupling graph ([couplings], [Tuning.v3DevCoupling]); null: deviations by [clusterOf]. */
    private var coupled: Map<String, Set<String>>? = null
    /** This snapshot's event margin ([run]; the final unsaveable check in [verify] judges by it too). */
    private var margin: Margin? = null
    /**
     * The final unsaveable check ([verify], [Tuning.v3FinalUCheck]), over this search's life: ships marked
     * unsaveable that it re-checked, and those it cleared.
     */
    var finalChecked = 0
        private set
    var finalCleared = 0
        private set

    /**
     * The search on [snap]: brackets moved to it (warm start), then rounds until every ship's branches settle or
     * [maxSims] have run; [onSim] sees each sim in order. Returns the number of sims run.
     */
    fun run(snap: Snapshot, maxSims: Int, onSim: (Step) -> Unit = {}): Int {
        val dt = if (lastSnapTime < 0f) 0f else snap.time - lastSnapTime
        lastSnapTime = snap.time
        val inputs = snap.fullInputs()
        options.clear()
        for (id in snap.cat) {
            val d = inputs.defenses[id]
            val o = arrayListOf(Branch.HOLD)
            val free = d != null && !d.isVenting && d.overloadLeft <= 0f
            if (Tuning.v3DropBranch >= 0.5f && free && d!!.shield != ShieldKind.NONE) o += Branch.DROP
            if (Tuning.v3GreedyVent >= 0.5f && free && d!!.flux >= VENT_MIN_FLUX * d.maxFlux) o += Branch.VENT
            options[id] = o
        }
        for (b in Branch.entries) {
            all[b]!!.keys.retainAll { options[it]?.contains(b) == true }
            lastBy[b]!!.keys.retainAll(snap.cat); lastByTime[b]!!.keys.retainAll(snap.cat)
            lost[b]!!.clear(); checked[b]!!.clear()
        }
        for (id in snap.cat) for (b in options[id]!!) {
            val br = all[b]!!.getOrPut(id) { Bracket(Tuning.v3Evidence) }
            if (dt > 0f) br.shift(dt)
        }
        chosen.keys.retainAll(snap.cat)
        for (id in snap.cat) if (chosen[id]?.let { it in options[id]!! } != true) chosen[id] = Branch.HOLD
        rules.keys.retainAll(snap.cat)
        if (Tuning.v3TargetRules < 0.5f) rules.clear()
        prevTargets = HashMap(target0)
        target0.clear()
        best.clear()
        val byId = snap.ships.associateBy { it.id }
        val margin = if (useMargin) Margin(snap) else null
        this.margin = margin
        val order = snap.cat.sorted()
        val patterns = options.values.maxOfOrNull { it.size } ?: 1
        clusterMode = Tuning.v3ClusterSearch >= 0.5f
        lastDev.keys.retainAll(snap.cat)
        lastDevBranch.keys.retainAll { k -> k.dropLast(1) in snap.cat }
        devTries.clear()
        devPublished = clusterMode && Tuning.v3DevPublished >= 0.5f
        clusterOf = if (clusterMode) (if (Tuning.v3FightClusters >= 0.5f) fightClusters(snap, byId) else clusters(snap, byId)).let { c ->
            order.withIndex().associate { (i, id) -> id to (c[id] ?: (-1 - i)) } } else emptyMap()
        coupled = if (clusterMode && Tuning.v3DevCoupling >= 0.5f) couplings(fightSets(snap, byId)) else null
        val members = clusterOf.entries.groupBy({ it.value }, { it.key }).toSortedMap().values.map { it.sorted() }
        var sims = 0
        while (sims < maxSims) {
            val n = min(patterns, maxSims - sims)
            // the round: each ship's branch per sim, the deviating ships per sim, and one try per (ship, branch) in it
            val assign = Array(n) { HashMap<String, Branch>() }
            val dev = Array(n) { HashSet<String>() }
            if (clusterMode) {
                for (j in 0 until n) for (id in order) assign[j][id] = chosenOf(id)
                // sim 0 flies the chosen branches; each other sim one deviation per cluster, none repeated in the round
                val used = HashSet<String>()
                val nbr = coupled
                if (nbr != null) {
                    // v3DevCoupling: per sim, greedily by the rotation's priority, deviations of ships no deviator shares
                    // an enemy with (not a partition: A - B and B - C coupled still lets A and C deviate together)
                    for (j in 1 until n) while (true) {
                        val free = order.filter { id -> id !in dev[j] && dev[j].none { it in (nbr[id] ?: emptySet()) } }
                        val (id, b) = deviation(free, used) ?: break
                        assign[j][id] = b; dev[j] += id
                    }
                } else for (j in 1 until n) for (ids in members) {
                    val (id, b) = deviation(ids, used) ?: continue
                    assign[j][id] = b; dev[j] += id
                }
            } else {
                for ((i, id) in order.withIndex()) {
                    val o = options[id]!!.sortedBy { if (done(id, it)) 1 else 0 }
                    for (j in 0 until n) assign[j][id] = o[(i + j) % o.size]
                }
            }
            val tryOf = HashMap<String, Float>()
            for (id in order) for (j in 0 until n) {
                val b = assign[j][id]!!
                tryOf.getOrPut(id + b.code) {
                    val br = all[b]!![id]!!
                    if (checked[b]!!.add(id)) br.validation() else br.next()
                }
            }
            // with v3DevPublished the deviation sims' other ships fly their published retreat times (sim 0 carries the
            // bisection), so a deviation is judged against the plan, not against the others' mid-bisection tries
            val plans = (0 until n).map { j -> planOf(snap, byId, assign[j]) { id, b ->
                if (devPublished && j > 0 && id !in dev[j]) all[b]!![id]!!.published() else tryOf[id + b.code]!! } }
            val results = runAll(plans.map { pl -> { VanillaSim(snap, params, catPolicy = pl.policy()).run() } })
            for (j in 0 until n) {
                val pl = plans[j]; val r = results[j]
                sims++
                val troubles = HashMap<String, Float>()
                for (id in order) {
                    val b = assign[j][id]!!
                    val tr = if (b == Branch.VENT) Judge.ventTrouble(id, r, Tuning.v3TradeRatio, Tuning.v3TradeSlack, margin)
                        else Judge.trouble(id, r, Tuning.v3TradeRatio, Tuning.v3TradeSlack, margin)
                    troubles[id] = tr
                    val t = pl.tries[id]!!
                    val clean = isClean(id, dev[j])
                    // a cluster-mate on a branch it doesn't fly: its retreat bracket and last sim aren't moved by it
                    if (clean) {
                        all[b]!![id]!!.update(t, tr)
                        lastBy[b]!![id] = r; lastByTime[b]!![id] = snap.time
                    }
                    record(b, id, t, r, clean)
                    // every ship flies its flown rule here: its t = 0 target is the plan's
                    r[id]?.targets?.getOrNull(0)?.let { target0[id] = it }
                }
                decideBest()
                onSim(Step(sims, pl.tries, pl.vents, r, troubles, assign[j], HashMap(chosen), rule = pl.rules,
                    rules = HashMap(rules), deviators = dev[j]))
            }
            if (snap.cat.all { id -> options[id]!!.all { done(id, it) } }) break
        }
        return sims
    }

    /** Whether [id]'s branch is validated on this snapshot and settled. */
    internal fun done(id: String, b: Branch) = id in checked[b]!! && all[b]!![id]?.settled() == true

    /**
     * One cluster's deviation for a search sim ([Tuning.v3ClusterSearch]): of its ships [ids] (sorted), the (ship,
     * branch other than its chosen one) not yet in this round ([used]) that is unfinished ([done]), then tried least
     * on this snapshot, then whose ship deviated longest ago, then whose branch did ([lastDev], [lastDevBranch],
     * carried across snapshots, so a short search still reaches every ship and every branch over a few snapshots),
     * then the first (ship order, then hold, drop, vent). Null: none left (the cluster flies its chosen branches in that sim).
     * Records the pick in [used], [devTries], [lastDev] and [lastDevBranch].
     */
    private fun deviation(ids: List<String>, used: MutableSet<String>): Pair<String, Branch>? {
        var pick: Pair<String, Branch>? = null
        var key: LongArray? = null
        for (id in ids) for (b in options[id]!!) {
            val pair = id + b.code
            if (b == chosenOf(id) || pair in used) continue
            val k = longArrayOf(if (done(id, b)) 1L else 0L, (devTries[pair] ?: 0).toLong(), lastDev[id] ?: -1L,
                lastDevBranch[pair] ?: -1L)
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
        if (!clusterMode || dev.isEmpty()) return true
        return dev.none { it != id && reaches(it, id) }
    }

    /** Whether a change of [a]'s plan reaches [b]: they share an enemy ([coupled], v3DevCoupling), else one cluster. */
    private fun reaches(a: String, b: String): Boolean {
        coupled?.let { return b in (it[a] ?: return false) }
        val c = clusterOf[a] ?: return false
        return clusterOf[b] == c
    }

    /** How many ships a deviation of [id] reaches, itself included (the replay's statistics). */
    internal fun reachOf(id: String): Int = coupled?.let { (it[id]?.size ?: 0) + 1 }
        ?: clusterOf[id]?.let { c -> clusterOf.values.count { it == c } } ?: 1

    /** Adds [id]'s result in [r] to its record of branch [b] at try [t]: the clean fields (0-3) or the others (4-7). */
    internal fun record(b: Branch, id: String, t: Float, r: Map<String, VanillaSim.Result>, clean: Boolean) {
        val rec = lost[b]!!.getOrPut(id) { HashMap() }.getOrPut(t) { FloatArray(8) }
        val o = if (clean) 0 else 4
        val dealt = Judge.dealtAtEnd(id, r); val cost = Judge.ownCost(id, r)
        rec[o] += Judge.lostAtEnd(id, r); rec[o + 1] += 1f
        rec[o + 2] += dealt - cost; rec[o + 3] += dealt + if (cost.isFinite()) cost else 0f
    }

    /**
     * The mean of field [k] (0 armor + hull lost, 2 net value, 3 net scale; 1 is the count) in a branch's record at
     * [t]: the exact try, or for "now" the earliest try under [Bracket.NOW]; of its clean results when it has any
     * ([record]), else of the others (a cluster-mate on another branch: one verification candidate or rule move, or
     * with [Tuning.v3ClusterSearch] 0 never, where every result counts as clean as before).
     */
    private fun recAt(rec: Map<Float, FloatArray>?, t: Float, k: Int): Float? {
        rec ?: return null
        fun mean(a: FloatArray) = if (a[1] > 0f) a[k] / a[1] else a[4 + k] / a[5]
        rec[t]?.let { return mean(it) }
        if (t < Bracket.NOW) return rec.entries.filter { it.key < Bracket.NOW }.minByOrNull { it.key }?.value?.let { mean(it) }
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

    /** What the branch choice maximises: the net value ([Tuning.v3NetScore]), else minus the loss. */
    private fun valueOf(id: String, b: Branch, useNet: Boolean): Float? =
        if (useNet) netOf(id, b) else lossOf(id, b)?.let { -it }

    /** The margin a branch other than hold must beat hold's value by, in the value's units. */
    private fun holdMargin(id: String, useNet: Boolean): Float =
        if (useNet) netMargin(at(id, Branch.HOLD, 3) ?: 0f) else switchMargin(lossOf(id, Branch.HOLD) ?: 0f)

    private fun decideBest() {
        best.clear()
        val useNet = Tuning.v3NetScore >= 0.5f
        for ((id, o) in options) {
            var bb: Branch? = null; var bv = -Float.MAX_VALUE
            // ties keep the flown branch, then the earlier one (hold, drop, vent)
            val cur = chosen[id]
            for (b in listOfNotNull(cur) + o.filter { it != cur }) {
                val v = valueOf(id, b, useNet) ?: continue
                if (v > bv) { bv = v; bb = b }
            }
            // dropping the shield or venting must beat holding by a margin, not by the sims' noise (n59: 46 % of greedy
            // vents and many drops rode a saving under 5 % or 30, and real losses were 1.5-2x the prediction;
            // agents/greedy59, drop59); by net value, the same share of hold's dealt + cost
            val hold = valueOf(id, Branch.HOLD, useNet)
            if (bb != null && bb != Branch.HOLD && hold != null && bv < hold + holdMargin(id, useNet)) bb = Branch.HOLD
            bb?.let { best[id] = it }
        }
    }

    /** The branch each ship flies. */
    fun chosen(): Map<String, Branch> = HashMap(chosen)
    fun chosenOf(id: String): Branch = chosen[id] ?: Branch.HOLD

    /**
     * This snapshot's last sim in which [id] flew its flown branch (null: none yet on this snapshot): the frame AI's
     * predicted flux path ([org.starficz.combataitweaks.v3.plan.Orders.fluxPath]) reads it rather than whatever sim ran
     * last (often a counterfactual retreat try or another branch).
     */
    fun flownResult(id: String, snapTime: Float): Map<String, VanillaSim.Result>? {
        val b = chosenOf(id)
        return if (lastByTime[b]!![id] == snapTime) lastBy[b]!![id] else null
    }
    /** The branch the search's numbers favour (null: not known yet). */
    fun bestOf(id: String): Branch? = best[id]
    /** Ships flying the vent-now branch: they vent now. */
    fun greedy(): Set<String> = chosen.filterValues { it == Branch.VENT }.keys.toHashSet()
    /** Ships flying the drop branch. */
    fun drops(): Set<String> = chosen.filterValues { it == Branch.DROP }.keys.toHashSet()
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
    fun published(): Map<String, Float> = brackets.keys.associateWith { flown(it)!!.published() }

    fun unsaveable(id: String): Boolean = flown(id)?.unsaveable == true

    /** The trace's search state: each branch's bracket and loss, the flown branch (*) and the favoured one (+). */
    fun describe(id: String): String {
        val o = options[id] ?: return brackets[id]?.toString() ?: ""
        fun f(x: Float?) = x?.let { "%.0f".format(it) } ?: "?"
        val net = Tuning.v3NetScore >= 0.5f
        return o.joinToString(" | ") { b ->
            "${b.code}${if (chosen[id] == b) "*" else ""}${if (best[id] == b) "+" else ""} ${all[b]!![id]} lost ${f(lossOf(id, b))}" +
                if (net) " net ${f(netOf(id, b))}" else ""
        } + if (Tuning.v3TargetRules >= 0.5f) " | tg ${ruleOf(id).code}" else ""
    }

    /**
     * One sim's CAT plan: retreat tries, vents (each ship's quiet gap, vent-branch ships at t = 0), drop ships, target
     * rules and the previous snapshot's targets (the rules' stickiness).
     */
    private class Plan(val tries: Map<String, Float>, val vents: Map<String, Float>, val drop: Set<String>,
                       val rules: Map<String, TargetRule>, val previous: Map<String, String>,
                       val incoming: Map<String, DropRule.Forecast> = emptyMap()) {
        fun policy(vents: Map<String, Float> = this.vents) = CatPolicy(tries, vents, drop, rules, previous, incoming)
    }

    /**
     * The planner's incoming fire for drop ship [id] as its drop rule reads it in a sim of [snap]
     * ([DropRule.Forecast], [VanillaSimParams.catDropRule]): the raw landing on it in its last drop-branch sim (else
     * its last hold sim), moved over to this snapshot, as the frame AI reads the newest orders. Null: none yet.
     */
    private fun dropForecast(snap: Snapshot, id: String): DropRule.Forecast? {
        for (b in listOf(Branch.DROP, Branch.HOLD)) {
            val raw = lastBy[b]!![id]?.get(id)?.rawAll ?: continue
            return DropRule.Forecast(raw, snap.time - lastByTime[b]!![id]!!)
        }
        return null
    }

    private fun planOf(snap: Snapshot, byId: Map<String, SimShip>, branch: Map<String, Branch>,
                       rule: Map<String, TargetRule> = rules, tryOf: (String, Branch) -> Float): Plan {
        val tries = HashMap<String, Float>()
        val drop = HashSet<String>()
        for (id in snap.cat) {
            val b = branch[id] ?: Branch.HOLD
            tries[id] = tryOf(id, b)
            if (b == Branch.DROP) drop += id
        }
        val vents = HashMap(ventTimes(snap, tries, byId, branch))
        for (id in snap.cat) if (branch[id] == Branch.VENT) vents[id] = 0f
        val incoming = HashMap<String, DropRule.Forecast>()
        if (params.catDropRule) for (id in drop) dropForecast(snap, id)?.let { incoming[id] = it }
        return Plan(tries, vents, drop, HashMap(rule), prevTargets, incoming)
    }

    /**
     * The published plan: each ship on its flown branch at that branch's published retreat time (with [switch]), on
     * its flown target rule (with [ruleSwitch]).
     */
    private fun publishedPlan(snap: Snapshot, byId: Map<String, SimShip>, switch: Map<String, Branch> = emptyMap(),
                              ruleSwitch: Map<String, TargetRule> = emptyMap()): Plan {
        val branch = HashMap<String, Branch>()
        for (id in snap.cat) branch[id] = switch[id] ?: chosenOf(id)
        return planOf(snap, byId, branch, if (ruleSwitch.isEmpty()) rules else rules + ruleSwitch) { id, b ->
            (all[b]!![id] ?: brackets[id])?.published() ?: NEVER
        }
    }

    /**
     * The branch switches' and target rules' check: candidates (best branch differs from the flown one), largest
     * claimed gain first, packed at most one per cluster into up to [Tuning.v3VerifySims] sims of the published plan
     * with them switched; target-rule moves ([ruleMoves], one per cluster per sim, rotated across snapshots) in up to
     * [Tuning.v3RuleSims] more (fewer when the packs take the workers, at least one); all of them and the plan's own
     * sim run at once. A candidate switches when its cluster's CAT ships do better by the horizon's end than in the
     * plan's sim (net value, [Tuning.v3NetScore]; else less armor + hull lost); a rule move is kept by [ruleAccepted]
     * (the best kept move per cluster; none in a cluster whose branch switched, so one change at a time is judged).
     * Returns the sims run (0: nothing to test).
     */
    fun verify(snap: Snapshot, firstSim: Int, onSim: (Step) -> Unit = {}): Int {
        val useNet = Tuning.v3NetScore >= 0.5f
        val cands = snap.cat.filter { id -> best[id]?.let { it != chosenOf(id) } == true }
        val byId = snap.ships.associateBy { it.id }
        val cluster = if (Tuning.v3FightClusters >= 1.5f) fightClusters(snap, byId) else clusters(snap, byId)
        val members = cluster.entries.groupBy({ it.value }, { it.key }).mapValues { (_, ids) -> ids.sorted() }
        fun gain(id: String): Float {
            val from = valueOf(id, chosenOf(id), useNet) ?: return Float.MAX_VALUE
            return (valueOf(id, best[id]!!, useNet) ?: from) - from
        }
        val packs = ArrayList<HashMap<Int, String>>()
        val maxPacks = Tuning.v3VerifySims.toInt().coerceAtLeast(1)
        for (id in cands.sortedByDescending { gain(it) }) {
            val c = cluster[id] ?: continue
            val pack = packs.firstOrNull { c !in it }
                ?: if (packs.size < maxPacks) HashMap<Int, String>().also { packs += it } else null
            pack?.set(c, id)
        }
        // the target-rule moves: as many sims as the workers have left after the packs (at least one), each with one
        // move per cluster, rotated so every move gets tried over a few snapshots
        val ruleSims = if (Tuning.v3TargetRules < 0.5f) 0
            else min(Tuning.v3RuleSims.toInt(), maxOf(1, Tuning.v3Workers.toInt() - 1 - packs.size))
        val moves = ArrayList<HashMap<Int, Map<String, TargetRule>>>()
        if (ruleSims > 0) {
            val byCluster = members.mapValues { (_, ids) -> ruleMoves(ids) }
            for (k in 0 until ruleSims) {
                val m = HashMap<Int, Map<String, TargetRule>>()
                for ((c, list) in byCluster) if (k < list.size) m[c] = list[(ruleCursor + k) % list.size]
                if (m.isNotEmpty()) moves += m
            }
            ruleCursor = (ruleCursor + ruleSims) and 0xffffff
        }
        // the final unsaveable check needs the plan's own sim; with nothing else to test it runs alone
        val marked = if (Tuning.v3FinalUCheck < 0.5f) emptyList()
            else snap.cat.filter { id -> flown(id)?.let { it.unsaveable || it.carried } == true }
        if (cands.isEmpty() && moves.isEmpty() && marked.isEmpty()) return 0
        val base = publishedPlan(snap, byId)
        val tests = packs.map { p -> publishedPlan(snap, byId, p.values.associateWith { best[it]!! }) }
        val ruleTests = moves.map { m ->
            val sw = HashMap<String, TargetRule>()
            for (mv in m.values) sw.putAll(mv)
            publishedPlan(snap, byId, ruleSwitch = sw)
        }
        val results = runAll((listOf(base) + tests + ruleTests).map { pl -> { VanillaSim(snap, params, catPolicy = pl.policy()).run() } })
        val r0 = results[0]
        if (clusterMode) {
            val flown = snap.cat.associateWith { chosenOf(it) }
            recordVerify(base, r0, flown, emptySet(), false)
            for ((k, p) in packs.withIndex())
                recordVerify(tests[k], results[k + 1], flown + p.values.associateWith { best[it]!! }, p.values.toSet(), true)
            for ((k, m) in moves.withIndex())
                recordVerify(ruleTests[k], results[1 + packs.size + k], flown, m.values.flatMapTo(HashSet()) { it.keys }, false)
        }
        finalCheck(marked, base, r0)
        fun clusterLoss(r: Map<String, VanillaSim.Result>, c: Int) = members[c]!!.sumOf { Judge.lostAtEnd(it, r).toDouble() }
        fun clusterNet(r: Map<String, VanillaSim.Result>, c: Int) = members[c]!!.sumOf { Judge.net(it, r).toDouble() }
        fun clusterScale(r: Map<String, VanillaSim.Result>, c: Int) = members[c]!!.sumOf { Judge.netScale(it, r).toDouble() }.toFloat()
        // the branch switches each pack's sim confirms
        val oks = packs.mapIndexed { k, p ->
            val r = results[k + 1]
            val ok = HashSet<String>()
            for ((c, id) in p) {
                // a switch to drop / vent needs the margin on the cluster too; back to hold, any gain
                val toHold = best[id] == Branch.HOLD
                val pass = if (useNet) clusterNet(r, c) > clusterNet(r0, c) + if (toHold) 0f else netMargin(clusterScale(r0, c))
                    else clusterLoss(r0, c).toFloat().let { was -> clusterLoss(r, c) < was - if (toHold) 0f else switchMargin(was) }
                if (pass) ok += id
            }
            ok
        }
        val switchedClusters = oks.flatten().mapNotNullTo(HashSet()) { cluster[it] }
        // the target-rule moves kept: per cluster the largest kept gain over the plan's own sim
        for (id in snap.cat) if (id !in target0) r0[id]?.targets?.getOrNull(0)?.let { target0[id] = it }
        val ruleOk = moves.map { HashSet<String>() }
        val keep = HashMap<Int, Pair<Int, Double>>()
        for ((k, m) in moves.withIndex()) {
            val r = results[1 + packs.size + k]
            for ((c, mv) in m) {
                if (c in switchedClusters) continue
                val was = clusterNet(r0, c); val now = clusterNet(r, c)
                if (!ruleAccepted(was, now, clusterScale(r0, c), mv.values.all { it == TargetRule.CLOSEST })) continue
                if (keep[c]?.let { now - was <= it.second } == true) continue
                keep[c] = k to (now - was)
            }
        }
        for ((c, kg) in keep) {
            val k = kg.first
            val r = results[1 + packs.size + k]
            for ((id, rule) in moves[k][c]!!) {
                if (rule == TargetRule.CLOSEST) rules.remove(id) else rules[id] = rule
                // its t = 0 target under the new rule (the others' don't depend on it)
                r[id]?.targets?.getOrNull(0)?.let { target0[id] = it }
                ruleOk[k] += id
            }
        }
        val before = HashMap(chosen)
        onSim(Step(firstSim, base.tries, base.vents, r0, kind = "base", chosen = before,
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
        return 1 + packs.size + moves.size
    }

    /**
     * One verification sim [r] of [plan] (each ship on [branch], at the plan's try) into the branch records
     * ([Tuning.v3ClusterSearch]; [record]): the plan's own sim is clean for every ship; a switch test is clean except
     * for the other ships of the search's clusters ([clusterOf]) it switches a candidate in (the candidates
     * themselves, [changed] with [changedClean], are clean: everyone else flies the plan); a target-rule test is not
     * clean in the clusters whose rules it moves ([changed], the moved ships fly a rule the plan doesn't). The search's
     * clusters, not verification's packing ones, since cleanliness is about who a change reaches, as in the search. They don't move the retreat brackets (the plan's own sim tests the
     * published tries the search already validated; the final unsaveable check reads it, [finalCheck]) and they come
     * after the branch choice, so they only correct the records read after verification: the trace's search string
     * ([describe]) and the trade / dealt audits ([lossOf], [netOf], [dealtOf]); n66 seed 1's enforcer had five plan
     * sims showing it untouched and none of them in its records.
     */
    private fun recordVerify(plan: Plan, r: Map<String, VanillaSim.Result>, branch: Map<String, Branch>,
                             changed: Set<String>, changedClean: Boolean) {
        for ((id, t) in plan.tries) {
            val b = branch[id] ?: continue
            record(b, id, t, r, (id !in changed || changedClean) && isClean(id, changed))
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
            if (t >= Bracket.NOW) continue
            finalChecked++
            val tr = if (chosenOf(id) == Branch.VENT) Judge.ventTrouble(id, r0, Tuning.v3TradeRatio, Tuning.v3TradeSlack, margin)
                else Judge.trouble(id, r0, Tuning.v3TradeRatio, Tuning.v3TradeSlack, margin)
            if (tr >= 0f) continue
            // clearly: over the whole horizon, not only until its sim vent starts (the judge's "known safe after")
            val o = r0[id]?.outcome ?: continue
            if (o.overloadStart >= 0f) continue
            if (Tuning.v3DeathTrouble >= 0.5f && Judge.deathTime(id, r0) >= 0f) continue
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
        fun all(rule: TargetRule) = ids.filter { ruleOf(it) != rule }.takeIf { it.size >= 2 }?.associateWith { rule }
        all(TargetRule.FOCUS)?.let { out += it }
        for (id in ids) for (rule in TargetRule.entries) if (rule != ruleOf(id)) out += mapOf(id to rule)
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
     * with [Tuning.v3ClusterRange] (3000 su between allies) most of a fleet was one cluster, so one deviation a sim was
     * fleet-wide (n65 / n66: 0.6 clean tries per other branch a snapshot in 7+ ship clusters). O(CAT x ships).
     */
    internal fun fightClusters(snap: Snapshot, byId: Map<String, SimShip>, time: Float = Tuning.v3FightTime,
                               targets: Map<String, String> = prevTargets,
                               guns: Boolean = Tuning.v3FightGuns >= 0.5f): Map<String, Int> {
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
    internal fun fightSets(snap: Snapshot, byId: Map<String, SimShip>, time: Float = Tuning.v3FightTime,
                           targets: Map<String, String> = prevTargets,
                           guns: Boolean = Tuning.v3FightGuns >= 0.5f): Map<String, Set<String>> {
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
     * The coupling graph ([Tuning.v3DevCoupling]): per CAT ship the others sharing an enemy in its fight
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

    /** This snapshot's deviation clusters ([run], [Tuning.v3FightClusters]; tests and the replay's statistics). */
    internal fun clusterMap(): Map<String, Int> = clusterOf

    /** CAT ships within [Tuning.v3ClusterRange] of each other at the snapshot, single linkage: id -> cluster number. */
    internal fun clusters(snap: Snapshot, byId: Map<String, SimShip>): Map<String, Int> {
        val ids = snap.cat.filter { it in byId }.sorted()
        val parent = IntArray(ids.size) { it }
        fun find(x: Int): Int { var y = x; while (parent[y] != y) y = parent[y]; return y }
        val range = Tuning.v3ClusterRange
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
            chosenOf(id) != Branch.VENT && !d.isVenting && d.overloadLeft <= 0f && d.flux >= Judge.NO_FLUX * d.maxFlux &&
                Judge.ventGap(id, last, byId, off) == off
        }
        if (cands.isEmpty()) return null
        val pl = publishedPlan(snap, byId)
        val vents = HashMap(pl.vents)
        for (id in cands) vents[id] = 0f
        val r = VanillaSim(snap, params, catPolicy = pl.policy(vents)).run()
        val ok = cands.filterTo(HashSet()) { Judge.ventSafe(it, r, Tuning.v3VentArmor, 1f) }
        return Triple(Step(sim, pl.tries, vents, r, kind = "vent", chosen = chosen(), cands = cands, ok = ok), cands, ok)
    }

    /** The published plan's own sim on [snap]: what the plan predicts, for scoring it offline. */
    fun planSim(snap: Snapshot): Step {
        val pl = publishedPlan(snap, snap.ships.associateBy { it.id })
        return Step(0, pl.tries, pl.vents, VanillaSim(snap, params, catPolicy = pl.policy()).run())
    }

    /**
     * Each retreating ship's sim vent (docs/v3-design.md §5): the first quiet gap after its retreat try in the last
     * sim of its branch ([branch]; hold when absent or no record), moved over to this snapshot. Vent-branch ships are
     * left out (they vent at t = 0).
     */
    fun ventTimes(snap: Snapshot, tries: Map<String, Float>, byId: Map<String, SimShip>,
                  branch: Map<String, Branch> = emptyMap()): Map<String, Float> {
        val out = HashMap<String, Float>()
        for ((id, r) in tries) {
            if (r >= NEVER) continue
            val b = branch[id] ?: Branch.HOLD
            if (b == Branch.VENT) continue
            val src = if (lastBy[b]!![id] != null) b else Branch.HOLD
            val last = lastBy[src]!![id] ?: continue
            val offset = snap.time - lastByTime[src]!![id]!!
            val gap = Judge.ventGap(id, last, byId, r + offset)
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
