package org.starficz.combataitweaks.plan2

// Pure: no game API. v4's tactical layer (docs/v4-design.md §6.2-6.3): coordinate ascent over CAT ships' intents,
// every comparison under K shared roll salts, one paired acceptance rule.

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.config.V4Tuning
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.Snapshot

/** Every CAT ship's outcome in one draw (one sim under one salt). */
class Draw(val ships: Map<String, ShipDraw>, val terminal: Double = 0.0,
           /** Raw landed on each CAT ship per step, every delivery (the next snapshot's shield forecast). */
           val raw: Map<String, FloatArray> = emptyMap(),
           /** Hull and armor points every ship (both sides) lost over the run (the fleet layer's progress, the calibration). */
           val lost: Map<String, Float> = emptyMap(),
           /** Every ship (both sides) dead by the run's end. */
           val dead: Set<String> = emptySet()) {
    /** The value of [ids] (every CAT ship: the fleet), plus the learned terminal value of the end state ([Options.terminal]). */
    fun value(ids: Collection<String>): Double = ids.sumOf { (ships[it]?.value ?: 0f).toDouble() } + terminal
}

/** Runs intents inside VanillaSim under roll salts, on [pool] when given (the first task on the caller's thread). */
class Rollout(private val pool: ExecutorService?) {
    /** Sims run so far. */
    var sims = 0L
        private set

    /** One draw of [intents] on [opts]' snapshot under [salt] (0: the game's rolls). */
    fun draw(opts: Options, intents: Map<String, Intent>, salt: Int, policyOf: ((Map<String, Intent>) -> CatPolicy)? = null): Draw {
        val pol = policyOf?.invoke(intents) ?: opts.policy(intents)
        val r = VanillaSim(opts.snap, VanillaSimParams(rollSalt = salt, takenScale = opts.takenScale), catPolicy = pol).run()
        val tm = opts.terminal
        val own = opts.snap.ships.firstOrNull { it.id in opts.snap.cat }?.owner ?: 0
        val term = if (tm == null) 0.0 else tm.value(TerminalFeatures.vector(TerminalFeatures.ships(opts.snap, r), own))
        return Draw(opts.ships.keys.associateWith { Score.ship(it, r) }, term,
            opts.ships.keys.mapNotNull { id -> r[id]?.rawAll?.let { id to it } }.toMap(), lost(r),
            r.keys.filterTo(HashSet()) { org.starficz.combataitweaks.plan.Judge.deathTime(it, r) >= 0f })
    }

    /** Hull and armor points each ship with a defence lost by the run's end. */
    private fun lost(r: Map<String, VanillaSim.Result>): Map<String, Float> {
        val out = HashMap<String, Float>()
        for ((id, x) in r) {
            val o = x.outcome ?: continue
            if (o.steps <= 0) continue
            // a non-finite loss (seen on some p6 ships, 2026-11-24) is left out: it would poison the calibration's scale
            val v = o.hullLost[o.steps - 1] + o.armorHpLost[o.steps - 1]
            if (v.isFinite()) out[id] = v
        }
        return out
    }

    /** Every (intents, salt) pair of [jobs] at once ([policyOf]: another way to fly them); draws in order. */
    fun draws(opts: Options, jobs: List<Pair<Map<String, Intent>, Int>>,
              policyOf: ((Map<String, Intent>) -> CatPolicy)? = null): List<Draw> {
        sims += jobs.size
        val tasks = jobs.map { (i, s) -> { draw(opts, i, s, policyOf) } }
        val p = pool
        if (p == null || tasks.size <= 1) return tasks.map { it() }
        val futures = tasks.drop(1).map { t -> p.submit(Callable { t() }) }
        val first = tasks[0]()
        return listOf(first) + futures.map { it.get() }
    }

    /** [intents] under each of [salts]: per draw, the value of [ids] (all CAT ships when null). */
    fun values(opts: Options, intents: Map<String, Intent>, salts: List<Int>, ids: Collection<String>? = null): DoubleArray {
        val d = draws(opts, salts.map { intents to it })
        return DoubleArray(d.size) { d[it].value(ids ?: opts.ships.keys) }
    }
}

/** One candidate's result in a pass. */
class Tried(val cand: Candidate, val cluster: Int, val gain: Double, val verdict: Verdict)

/** A tactical decision on one snapshot. */
class Decision(
    val intents: Map<String, Intent>,
    /** The intents the search started from (the carried incumbent, normalized). */
    val start: Map<String, Intent>,
    /** The start's and the published intents' fleet values (every CAT ship), per planning salt. */
    val startDraws: DoubleArray,
    val draws: DoubleArray,
    val sims: Int,
    val passes: Int,
    val tried: List<Tried>,
    val options: Options,
    /** The published intents' draws under the planning salts (the fleet layer's feedback, §5.7). */
    val finalDraws: List<Draw> = emptyList(),
) {
    /** The planning salts' forecast of the published intents' fleet value over the start's (means of the draws). */
    fun forecastGain(): Double = Score.mean(draws) - Score.mean(startDraws)
    fun forecastValue(): Double = Score.mean(draws)
}

/** The incumbent of a search in progress: intents, fleet draws, trouble counts per ship. */
private class Incumbent(val intents: HashMap<String, Intent>, var draws: DoubleArray, val trouble: HashMap<String, Int>) {
    /** CAT deaths per draw. */
    var deaths = IntArray(0)
    /** The first draw's raw per CAT ship (the published intents' forecast for the next snapshot). */
    var raw: Map<String, FloatArray> = emptyMap()
    var last: List<Draw> = emptyList()
    fun take(d: List<Draw>, from: Int, k: Int, ids: Collection<String>) {
        raw = d[from].raw
        last = d.subList(from, from + k)
        draws = DoubleArray(k) { d[from + it].value(ids) }
        deaths = IntArray(k) { d[from + it].ships.values.count { s -> s.died } }
        for (id in ids) trouble[id] = (0 until k).count { d[from + it].ships[id]?.trouble == true }
    }
}

/**
 * The tactical layer's search (§6.2). Per snapshot: start from the incumbent intents (carried from the last
 * decision, made valid), run them under the K planning salts, then coordinate-ascent passes: each candidate changes
 * one ship's intent, every candidate of a pass under every salt at once. A candidate is judged on the whole fleet's
 * value, paired draw by draw ([Score.accept]): a change reaches ships of other engagement clusters through the enemies'
 * fire it frees or draws (replayed on p6 seed 2 at 57.3 s: a ship backing off moved a death onto a ship of another
 * cluster), and ships it doesn't touch give the same value in both. Per engagement cluster the best accepted candidate
 * is applied; when more than one cluster changed, the combined incumbent is simmed again (kept only when it scores at
 * least as well as the best single change). Until [sims] are spent or no candidate is left.
 *
 * Candidate order (§6.2): ships in trouble in the incumbent's draws first, then near-misses from earlier passes and
 * snapshots (positive mean gain, not accepted), then the alternatives tried longest ago; round-robin over ships.
 *
 * Not thread-safe: one owner. [carry] false: every snapshot starts from the default intents (cold, as the v3 replay).
 */
class Tactical(
    private val pool: ExecutorService? = null,
    private val sims: Int = V4Tuning.v4Sims.toInt(),
    private val k: Int = V4Tuning.v4K.toInt(),
    /** The planning salts are saltBase until saltBase + k. */
    private val saltBase: Int = 1,
    private val passCands: Int = V4Tuning.v4PassCands.toInt(),
    private val carry: Boolean = true,
    /** The rollout continuation's stand-in ([Options.model]); null: M0's contingency alone. */
    val model: RolloutModel? = null,
    /** The learned terminal value ([Options.terminal]); null: none. */
    val terminal: TerminalModel? = null,
) {
    val rollout = Rollout(pool)
    /** The in-rollout re-decision's switch model ([Options.switchModel]); null: none. */
    var switchModel: SwitchModel? = null
    /** Fills the fleet layer's goal targets, the controller and the calibration's scale into each snapshot's options. */
    var prepare: ((Options) -> Unit)? = null
    private val incumbent = HashMap<String, Intent>()
    private val lastTried = HashMap<String, Long>()
    private val nearMiss = HashMap<String, Double>()
    private var clock = 0L

    val salts: List<Int> get() = (saltBase until saltBase + k).toList()

    /** Forgets every carried intent, near-miss and rotation (a new battle). */
    fun reset() { incumbent.clear(); lastTried.clear(); nearMiss.clear(); stanceAt.clear(); lastRaw = emptyMap(); lastRawTime = -1f }

    /** The published intents' first draw's raw per CAT ship, and its snapshot time (-1: none). */
    private var lastRaw: Map<String, FloatArray> = emptyMap()
    private var lastRawTime = -1f

    /** Per ship: the game time its published stance last changed (the stand-in's "since"). */
    private val stanceAt = HashMap<String, Float>()

    /** The search on [snap]; [seed]: start from these intents instead of the carried ones (the replay's reference search). */
    fun run(snap: Snapshot, seed: Map<String, Intent>? = null): Decision {
        val opts = Options.build(snap)
        opts.model = model
        opts.terminal = terminal
        opts.switchModel = switchModel
        // the shield forecast and re-plan vents (v4Forecast): the last decision's first draw, moved to this snapshot
        if (V4Tuning.v4Forecast != 0f && lastRawTime >= 0f && snap.time >= lastRawTime)
            opts.incoming = lastRaw.mapValues { (_, r) -> org.starficz.combataitweaks.plan.CatShield.Forecast(r, snap.time - lastRawTime) }
        opts.since = opts.ships.keys.associateWith { id -> stanceAt[id]?.let { snap.time - it } ?: 0f }
        prepare?.invoke(opts)
        if (!carry) { incumbent.clear(); nearMiss.clear() }
        if (seed != null) { incumbent.clear(); incumbent.putAll(seed) }
        incumbent.keys.retainAll(opts.ships.keys)
        lastTried.keys.retainAll { it.substringBefore('|') in opts.ships.keys }
        nearMiss.keys.retainAll { it.substringBefore('|') in opts.ships.keys }
        val inc = Incumbent(HashMap(), DoubleArray(0), HashMap())
        for (id in opts.ships.keys) inc.intents[id] = opts.normalize(id, incumbent[id])
        val start = HashMap(inc.intents)
        val all = opts.ships.keys
        inc.take(rollout.draws(opts, salts.map { start to it }), 0, k, all)
        var used = k
        val startDraws = inc.draws
        val tried = ArrayList<Tried>()
        val done = HashSet<String>()
        var passes = 0
        while (true) {
            // a pass that changes several clusters re-sims the combined incumbent: keep its K sims in reserve
            val n = minOf(passCands, (sims - used - k) / k)
            if (n <= 0) break
            val cands = order(opts, inc.intents, inc.trouble, done).take(n)
            if (cands.isEmpty()) break
            passes++
            clock++
            used += pass(opts, inc, cands, tried, done, sims - used - k)
        }
        for ((id, i) in inc.intents) if (incumbent[id]?.stance != i.stance || id !in stanceAt) stanceAt[id] = snap.time
        stanceAt.keys.retainAll(opts.ships.keys)
        lastRaw = inc.raw; lastRawTime = snap.time
        incumbent.clear(); incumbent.putAll(inc.intents)
        return Decision(HashMap(inc.intents), start, startDraws, inc.draws, used, passes, tried, opts, inc.last)
    }

    /** One coordinate-ascent pass over [cands] (all under every salt at once); returns the sims it ran. */
    private fun pass(opts: Options, inc: Incumbent, cands: List<Candidate>, tried: MutableList<Tried>, done: MutableSet<String>,
                     spare: Int): Int {
        val all = opts.ships.keys
        val res = rollout.draws(opts, cands.flatMap { c -> salts.map { s -> (inc.intents + (c.id to c.intent)) to s } })
        var ran = res.size
        val cds = Array(cands.size) { j -> DoubleArray(k) { res[j * k + it].value(all) } }
        val incDraws = Array(cands.size) { inc.draws }
        ran += adapt(opts, inc, cands, res, cds, incDraws, spare - ran)
        val best = HashMap<Int, Pair<Int, Double>>()
        for ((j, c) in cands.withIndex()) {
            done += c.key
            lastTried[c.key] = clock
            val cl = opts.cluster[c.id] ?: continue
            val cd = cds[j]
            val v = Score.accept(incDraws[j], cd)
            val gain = Score.mean(Score.gains(incDraws[j], cd))
            tried += Tried(c, cl, gain, v)
            if (v.accepted) {
                nearMiss.remove(c.key)
                val sg = Score.score(cd) - Score.score(incDraws[j])
                if (best[cl]?.let { sg > it.second } != false) best[cl] = j to sg
            } else if (gain > 0.0) nearMiss[c.key] = gain else nearMiss.remove(c.key)
        }
        if (best.isEmpty()) return ran
        val top = best.values.maxBy { it.second }.first
        val before = HashMap(inc.intents)
        for ((_, b) in best) cands[b.first].let { inc.intents[it.id] = it.intent }
        if (best.size == 1) inc.take(res, top * k, k, all)
        else {
            val re = rollout.draws(opts, salts.map { HashMap(inc.intents) to it })
            ran += re.size
            val combined = DoubleArray(k) { re[it].value(all) }
            val single = DoubleArray(k) { res[top * k + it].value(all) }
            if (Score.score(combined) >= Score.score(single)) inc.take(re, 0, k, all)
            else {
                inc.intents.clear(); inc.intents.putAll(before)
                cands[top].let { inc.intents[it.id] = it.intent }
                inc.take(res, top * k, k, all)
            }
        }
        // a changed incumbent: the changed clusters' other alternatives are new candidates again
        val changed = inc.intents.keys.filter { inc.intents[it] != before[it] }.mapNotNullTo(HashSet()) { opts.cluster[it] }
        done.removeAll { key -> opts.cluster[key.substringBefore('|')] in changed }
        return ran
    }

    /**
     * Adaptive K (§6.3): candidates close to passing (a positive mean gain the rule rejected) or whose draws show a
     * death the incumbent's don't (or the reverse) get [V4Tuning.v4AdaptK] more salts, the incumbent too (once a pass),
     * at most [V4Tuning.v4AdaptMax] of them a pass and within [spare] sims; their [cds] and [incDraws] grow to the extra
     * draws. Returns the sims it ran.
     */
    private fun adapt(opts: Options, inc: Incumbent, cands: List<Candidate>, res: List<Draw>, cds: Array<DoubleArray>,
                      incDraws: Array<DoubleArray>, spare: Int): Int {
        val extra = V4Tuning.v4AdaptK.toInt()
        if (extra <= 0) return 0
        val all = opts.ships.keys
        fun deaths(d: Draw) = d.ships.values.count { it.died }
        val incDeaths = inc.deaths
        val close = cands.indices.filter { j ->
            val v = Score.accept(inc.draws, cds[j])
            val gain = Score.mean(Score.gains(inc.draws, cds[j]))
            (!v.accepted && gain > 0.0) || (0 until k).any { deaths(res[j * k + it]) != incDeaths.getOrElse(it) { 0 } }
        }.sortedByDescending { Score.mean(Score.gains(inc.draws, cds[it])) }
        val n = minOf(close.size, V4Tuning.v4AdaptMax.toInt(), (spare - extra) / extra)
        if (n <= 0) return 0
        val more = (saltBase + k until saltBase + k + extra).toList()
        val pick = close.take(n)
        val jobs = more.map { inc.intents.toMap() to it } + pick.flatMap { j -> more.map { s -> (inc.intents + (cands[j].id to cands[j].intent)) to s } }
        val d = rollout.draws(opts, jobs)
        val incX = inc.draws + DoubleArray(extra) { d[it].value(all) }
        for ((q, j) in pick.withIndex()) {
            cds[j] = cds[j] + DoubleArray(extra) { d[extra + q * extra + it].value(all) }
            incDraws[j] = incX
        }
        adapted += n
        return d.size
    }

    /** Candidates that got adaptive extra salts, over this search's life. */
    var adapted = 0
        private set

    /**
     * This pass's candidates in order ([Tactical]'s doc): trouble ships first (most draws in trouble), then
     * near-misses (largest gain), then the rest, by when they were last tried (never first), round-robin over ships.
     */
    internal fun order(opts: Options, inc: Map<String, Intent>, trouble: Map<String, Int>, done: Set<String>): List<Candidate> {
        val all = ArrayList<Triple<Candidate, Int, Double>>()
        for (id in opts.ships.keys.sorted()) {
            val alts = opts.alternatives(id, inc[id]!!).filter { it.key !in done }
                .sortedWith(compareBy<Candidate>({ -(nearMiss[it.key] ?: 0.0) }, { lastTried[it.key] ?: -1L }, { it.part.ordinal }))
            for ((rank, c) in alts.withIndex()) {
                val group = when {
                    (trouble[id] ?: 0) > 0 -> 0
                    nearMiss.containsKey(c.key) -> 1
                    else -> 2
                }
                val key = when (group) {
                    0 -> rank - 0.001 * (trouble[id] ?: 0)
                    1 -> -(nearMiss[c.key] ?: 0.0)
                    else -> rank + 1e-9 * (lastTried[c.key] ?: -1L)
                }
                all += Triple(c, group, key)
            }
        }
        return all.sortedWith(compareBy({ it.second }, { it.third })).map { it.first }
    }
}
