package org.starficz.combataitweaks.oracle

// Offline only. The closed-loop battle harness (docs/oracle-design.md §9.2): one VanillaSim, the "world", runs a whole
// battle from a captured battle-start snapshot (up to [Battle.Config.maxTime] game seconds, or until one side has no
// ships); a decision maker sets the CAT side's policy every decision interval from the world's state:
// - "mimic": the CAT side flown by the vanilla mimic (every ship vanilla's: the sim's mirror balance);
// - "v4": plan2's Tactical behind V4Live as in the game (warm carry, its sims, K salts, the rollout stand-in and the
//   terminal model), planning by nested sims from forks of the world ([PlanFork]); its held intents flown in the world
//   as the game's frame AI flies v4's orders (retreat exactly while the intent backs off, the stand-off, the pinned
//   target, the bleed, a fresh vent, a fresh system order), re-published every interval; a decision made on the state
//   at t takes effect at t + latency, and the next search starts then (as the game's search thread runs).

import java.io.PrintWriter
import kotlin.math.max
import kotlin.math.roundToInt
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.config.V4Tuning
import org.starficz.combataitweaks.plan.CatIntents
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.SysOrder
import org.starficz.combataitweaks.plan2.LiveOrders
import org.starficz.combataitweaks.plan2.RolloutModel
import org.starficz.combataitweaks.plan2.Stance
import org.starficz.combataitweaks.plan2.Tactical
import org.starficz.combataitweaks.plan2.TerminalModel
import org.starficz.combataitweaks.plan2.V4Live
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.SimParams
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.sim.motion.Pursuit

internal object Battle {
    /** Beyond this on both axes a ship is the harness's parked placeholder (as the replay's PARKED). */
    const val PARKED = 8500f

    class Config(
        val arm: String,
        /** Seconds between decisions (and the v4 orders' re-publication). */
        val every: Float = 0.5f,
        /** Seconds from a decision's state to its intents taking effect. */
        val latency: Float = 0f,
        /** The battle's length cap in seconds from its start (the tuning harness: 600 s). */
        val maxTime: Float = 600f,
        val salt: Int = 0,
        /** The side the decision maker flies (owner); -1: CAT's ships' side, else 0. */
        val side: Int = -1,
        val rollout: RolloutModel? = null,
        val terminal: TerminalModel? = null,
        val pool: java.util.concurrent.ExecutorService? = null,
    )

    /** One side's end state: ships at the start, lost, hull lost share (of the start's hull), armor lost share. */
    class SideEnd(val ships: Int, val lost: Int, val hull: Float, val armor: Float)

    class Summary(val time: Float, val winner: String, val own: SideEnd, val enemy: SideEnd, val decisions: Int,
                  val backShare: Float, val backBins: List<Pair<Int, Float>>, val cpuS: Double) {
        var wallS = 0.0
        fun line(tag: String) = ("BATTLE %s time=%.0f winner=%s own=%d ships lost=%d ships hull=%.3f armor=%.3f enemy=%d ships lost=%d ships " +
            "hull=%.3f armor=%.3f decisions=%d back=%.3f maincpu=%.0fs wall=%.0fs").format(tag, time, winner, own.ships, own.lost, own.hull, own.armor,
            enemy.ships, enemy.lost, enemy.hull, enemy.armor, decisions, backShare, cpuS, wallS)
    }

    /** The battle from [snap0] under [cfg]; per-decision lines to [log] ("d time ship code back"). */
    fun run(snap0: Snapshot, cfg: Config, log: PrintWriter?): Summary {
        val cpu0 = java.lang.management.ManagementFactory.getThreadMXBean().currentThreadCpuTime
        val wall0 = System.nanoTime()
        val steps = max(1, (cfg.maxTime / DT).roundToInt())
        val v4 = cfg.arm == "v4"
        require(v4 || cfg.arm == "mimic") { "battle arm ${cfg.arm}: mimic or v4" }
        val side = if (cfg.side >= 0) cfg.side else snap0.ships.firstOrNull { it.id in snap0.cat }?.owner ?: 0
        // the world: the whole battle's steps; the mimic arm's ships all vanilla's
        // the tuning harness's parked placeholder ships (one per side at the map's corner, never in the fight) left out
        val worldSnap = worldSnapshot(snap0, steps, if (v4) snap0.cat else emptySet(), dropParked = true)
        val world = SimFork.start(worldSnap, VanillaSimParams(rollSalt = cfg.salt), CatPolicy())
        val sim = world.sim
        SimFork.shared(worldSnap)
        val horizon = snap0.params.steps
        val ownIdx = sim.agents.filter { it.owner == side }.map { it.index }
        val every = max(1, (cfg.every / DT).roundToInt())
        val lat = (cfg.latency / DT).roundToInt()
        val tac = if (v4) Tactical(cfg.pool, model = cfg.rollout, terminal = cfg.terminal) else null
        val live = tac?.let { V4Live(it) }
        tac?.prepare = { opts -> opts.simRun = { pol, salt -> PlanFork.start(world, pol, salt).results(horizon) } }
        var nextSearch = 0
        var pendingAt = -1
        var decStep = 0
        var decisions = 0
        var backN = 0; var shipN = 0
        val bins = java.util.TreeMap<Int, IntArray>()
        var endStep = steps
        // each CAT ship's published back-off flag (the v4 arm's; sampled every interval: a time share)
        val backNow = HashMap<String, Boolean>()
        while (world.next < steps) {
            val i = world.next
            if (i % 20 == 0 && over(sim) != null) { endStep = i; break }
            if (v4) {
                if (pendingAt in 0..i) {
                    // the decision's intents take effect: published as the game publishes them, flown by the world
                    pendingAt = -1
                    nextSearch = decStep + max(every, lat)
                    val lo = live!!.orders(PlanFork.exportSnapshot(world, snap0), org.starficz.combataitweaks.plan.CatShield.INCOMING_BIN, 16)
                    if (lo != null) {
                        apply(world, lo, i)
                        backNow.clear()
                        for ((id, o) in lo.ships) {
                            backNow[id] = o.back
                            log?.println("d %.2f %s %s %d %.2f".format(i * DT, id.take(8), o.intent.code(), if (o.back) 1 else 0,
                                decStep * DT))
                        }
                    }
                }
                if (pendingAt < 0 && i >= nextSearch) {
                    // the search on the state now; its intents take effect after the latency
                    live!!.decide(PlanFork.exportSnapshot(world, snap0))
                    decisions++
                    decStep = i
                    pendingAt = i + lat
                    if (lat == 0) continue
                }
            }
            if (i % every == 0) for (k in ownIdx) {
                val a = sim.agents[k]
                if (!sim.alive(a)) continue
                // the v4 arm: the published back-off; the mimic: vanilla's own (BACKING_OFF)
                val back = if (v4) backNow[a.id] ?: continue else a.backingOff
                shipN++; if (back) backN++
                bins.getOrPut(((i * DT) / 30f).toInt() * 30) { IntArray(2) }.let { it[0]++; if (back) it[1]++ }
                if (!v4) log?.println("d %.2f %s mimic %d".format(i * DT, a.id.take(8), if (back) 1 else 0))
            }
            world.stepTo(i + 1)
        }
        if (world.next >= steps) endStep = steps
        val loser = over(sim)
        val winner = when (loser) { null -> "none"; side -> "enemy"; else -> "player" }
        val res = world.results()
        val cpu = (java.lang.management.ManagementFactory.getThreadMXBean().currentThreadCpuTime - cpu0) / 1e9
        return Summary(endStep * DT, winner, sideEnd(sim, res, side, endStep - 1), sideEnd(sim, res, 1 - side, endStep - 1), decisions,
            if (shipN > 0) backN.toFloat() / shipN else 0f, bins.map { (t, c) -> t to c[1].toFloat() / max(1, c[0]) }, cpu)
            .also { it.wallS = (System.nanoTime() - wall0) / 1e9 }
    }

    /** [snap0] with [steps] steps and [cat] as CAT's ships (the world's snapshot). */
    fun worldSnapshot(snap0: Snapshot, steps: Int, cat: Set<String>, dropParked: Boolean = false) = Snapshot(snap0.time,
        if (!dropParked) snap0.ships else snap0.ships.filter { s -> !(kotlin.math.abs(s.x) > PARKED && kotlin.math.abs(s.y) > PARKED) },
        SimParams(steps),
        snap0.targetingRadius, snap0.ownTargetRadius, snap0.inputs, cat, snap0.extraDefenses, snap0.extraPointDefense,
        snap0.settings, snap0.vanilla, snap0.mapHalfW, snap0.mapHalfH, snap0.obstacles, snap0.avoid0, snap0.avoid1,
        snap0.aitSettings, snap0.objectives)

    /** The side with no live ship left (fighters and modules aside), else null. */
    fun over(sim: VanillaSim): Int? {
        for (o in 0..1) if (sim.agents.none { it.owner == o && sim.alive(it) }) return o
        return null
    }

    private fun sideEnd(sim: VanillaSim, r: Map<String, VanillaSim.Result>, owner: Int, last: Int): SideEnd {
        val ships = sim.agents.filter { it.owner == owner }
        var hull0 = 0f; var hullL = 0f; var arm0 = 0f; var armL = 0f
        for (a in ships) {
            val d = a.def ?: continue
            val o = r[a.id]?.outcome ?: continue
            val e = last
            hull0 += d.hull; hullL += o.hullLost[e].coerceIn(0f, d.hull)
            d.armor?.let { arm -> val s = arm.cells.sum(); arm0 += s; armL += o.armorHpLost[e].coerceIn(0f, s) }
        }
        return SideEnd(ships.size, ships.count { !sim.alive(it) }, if (hull0 > 0f) hullL / hull0 else 0f, if (arm0 > 0f) armL / arm0 else 0f)
    }

    /** v4's orders on the world now, as the game's frame AI flies them ([LiveOrders]; [i]: the step they apply from). */
    private fun apply(world: VanillaSim.Run, lo: LiveOrders, i: Int) {
        val sim = world.sim
        val t = i * DT
        val byId = sim.agents.associateBy { it.id }
        val retreat = HashMap<String, Float>(); val sys = HashMap<String, SysOrder>()
        val pin = HashMap<String, String>(); val stand = HashMap<String, Float>()
        for ((id, o) in lo.ships) {
            val a = byId[id] ?: continue
            if (o.back) retreat[id] = (world.sim.catPolicy.retreatAt(id).takeIf { it < Float.MAX_VALUE } ?: t)
            pin[id] = o.target
            byId[o.target]?.let { tg -> stand[id] = max(0f, o.range - Pursuit.approachDistance(a.ship, tg.ship.collisionRadius)) }
            // a system order once per decision (the game's issuedAt: the decision's first publication)
            sys[id] = SysOrder(o.sys.action, o.sys.issuedAt)
        }
        val hooks = object : CatIntents {
            override fun pinned(id: String) = pin[id]
            override fun standoff(id: String) = stand[id] ?: 0f
            override fun hullFloor(id: String) = Float.NaN
        }
        world.repolicy(CatPolicy(retreatAt = retreat, sysOrders = sys, intents = hooks))
        val steer = world.steer
        for ((id, o) in lo.ships) {
            val a = byId[id] ?: continue
            steer.holdStance(a, when (o.intent.stance) { Stance.BACK -> 2; Stance.HOLD -> 1; Stance.PRESS -> 0 })
            steer.bleedUntil(a, t + o.bleed)
            if (o.vent) a.stepper?.let { st -> if (!a.down() && st.flux >= Tuning.noFlux * st.maxFlux) st.vent() }
        }
    }

    @Suppress("unused") private val keep = V4Tuning.v4Every
}
