package org.starficz.combataitweaks.sim

/** What a ship does in a fleet forecast ([World.fleet]): close on its nearest hostile, hold still, or back away. */
enum class FleetPlan { CLOSE, HOLD, BACK_OFF }

/**
 * The fleet forecast's paths ([World.fleet]): every ship's timeline, and for each non-fighter root the id of the
 * hostile it is closing on at each step (null when it has none).
 */
class FleetMotion(
    val timelines: Map<String, Timeline>,
    /** Each ship's maneuver target per step (whom it flies at). */
    val targetOf: Map<String, Array<String?>>,
    /**
     * Each ship's nearest hostile per step, whom its guns prefer under fleetFireNearest (off by default: vanilla's
     * guns prefer the maneuver target, see Tuning.fleetFireNearest).
     */
    val fireTargetOf: Map<String, Array<String?>> = targetOf,
)

/** One ship in the fleet forecast: its defence's outcome, and the raw damage each shooter put on it (by ship id). */
class FleetShip(val defense: SimDefense, val outcome: DefenseOutcome, val rawBySource: Map<String, Float>) {
    private val rawTotal = rawBySource.values.sum()

    /** Share of this ship's damage that [shooterId] caused, by raw damage delivered (0 when nobody hit it). */
    fun creditOf(shooterId: String): Float =
        if (rawTotal <= 0f) 0f else (rawBySource[shooterId] ?: 0f) / rawTotal
}

/** The fleet forecast: every ship with captured defences, resolved against all the fire that lands on it. */
class FleetResult(val ships: Map<String, FleetShip>, val motion: FleetMotion)

/**
 * The fleet forecast (the "typical" case; each ship's worst case stays in its own branches): one joint simulation of
 * the whole battle per batch, everyone fighting their nearest enemy.
 *
 * - Movement: [World.fleet], every non-fighter closing on its nearest hostile.
 * - Fire: every shooter on both sides fires by autofire ([Volley]) at the hostile ships with captured defences,
 *   preferring the one it's closing on (its nearest). A shot lands on one ship only, so each enemy's fire counts
 *   once, split over whoever is in front of it, not on every ship at once as each ship's worst case assumes.
 * - Damage: every ship with captured defences is resolved with all the hits on it and the flux its own weapons spend.
 * - Credit: each hit keeps its shooter, so a ship's dealt share is its part (by raw damage) of what each target lost.
 *
 * Approximations (a forecast renewed every batch): a ship's firing is limited by its own flux budget, not by the
 * hits its shield takes ([ShooterFlux], as for side fire); an overloaded ship keeps firing within the run; shots
 * already in flight at the snapshot are left out (they land within a second or two, and a shot has no one target);
 * ships without captured defences (far away, fighters) take no hits.
 *
 * Missiles already in flight are in, on the ship they target (2026-11-16, the flight recorder: DEMs did 44% of CAT's
 * unforecast armor and hull damage, much of it while venting). A DEM lives for seconds after it triggers: a Gazer
 * holds 700-750 off its target, paints it for 1 s, then beams it for 10.5 s; a Dragonfire paints for 3 s, then
 * 8000 at once. Leaving them out made a ship being painted look safe to vent. Missiles with no target are left out
 * (they'd be counted on every ship).
 */
object FleetSim {
    /**
     * @param firing the owners whose ships fire (null: everyone); the escape forecast only needs the enemies' fire.
     * @param resolve the ships resolved (null: every ship with defences); the escape forecast only needs its own ship.
     * Every ship with defences stays a target either way, so each enemy still fires at its nearest.
     */
    fun run(
        motion: FleetMotion, inputs: DamageInputs, detail: Boolean = false,
        firing: Set<Int>? = null, resolve: Set<String>? = null,
        /** The commit plan's timelines: each ship's vent silences its guns and drops its shield ([Schedule]). */
        schedules: Map<String, Schedule> = emptyMap(),
    ): FleetResult {
        val timelines = motion.timelines
        val sinks = LinkedHashMap<String, FireControl>()
        for ((id, def) in inputs.defenses) {
            val tl = timelines[id] ?: continue
            sinks[id] = FireControl(def, def.owner, tl)
        }
        val hostileOf = HashMap<Int, List<FireControl>>()
        fun hostile(owner: Int) = hostileOf.getOrPut(owner) { sinks.values.filter { it.target.owner != owner } }

        // everyone's fire, each shooter preferring the hostile it closes on
        val spent = HashMap<String, FloatArray>()
        for (shooter in inputs.shooters) {
            if (shooter.weapons.isEmpty() || (firing != null && shooter.owner !in firing)) continue
            val tl = timelines[shooter.shipId] ?: continue
            val targets = hostile(shooter.owner)
            if (targets.isEmpty()) continue
            val index = HashMap<String, Int>(targets.size * 2)
            targets.forEachIndexed { k, s -> index[s.target.shipId] = k }
            val def = inputs.defenses[shooter.shipId]
            val systems = Tuning.fleetSystems >= 0.5f
            val volley = Volley(shooter, tl, targets, -1,
                def?.let { FireDiscipline(it.hullClass, it.dissipation, it.upkeep) }
                    ?: FireDiscipline(HullClass.OTHER, shooter.dissipation, 0f), autoUseSystem = systems)
            val flux = FloatArray(tl.steps)
            spent[shooter.shipId] = flux
            val sch = schedules[shooter.shipId]
            val gate = ShooterFlux(shooter, spent = flux, ventFrom = sch?.ventAt ?: NEVER, ventUntil = sch?.ventEnd ?: NEVER)
            val targetIds = (if (Tuning.fleetFireNearest >= 0.5f) motion.fireTargetOf else motion.targetOf)[shooter.shipId]
            for (i in 0 until tl.steps) {
                gate.tick(i)
                val tid = targetIds?.get(i)
                volley.shipTarget = if (tid == null) -1 else index[tid] ?: -1
                volley.step(i, gate)
            }
            // its damage system (fleetSystems): each use on the ship it closes on, when that one is in its range and
            // arc; not while it vents (a scheduled vent)
            val threat = shooter.systemThreat
            if (systems && threat != null && targetIds != null) {
                var next = kotlin.math.max(threat.readyIn, shooter.silenceTime)
                var uses = threat.uses
                val ventFrom = sch?.ventAt ?: NEVER
                val ventUntil = sch?.ventEnd ?: NEVER
                for (i in 0 until tl.steps) {
                    if (uses <= 0) break
                    val time = (i + 1) * DT
                    if (time < next || (time >= ventFrom && time < ventUntil)) continue
                    val k = targetIds[i]?.let { index[it] } ?: continue
                    if (!targets[k].systemHit(shooter, tl, i)) continue
                    uses--
                    next = time + threat.cycle
                }
            }
        }

        // missiles in flight at the snapshot, by the ship they target (hostile ones only: MissileSim checks the owner)
        val inFlight = HashMap<String, MutableList<InFlightMissile>>()
        if (Tuning.fleetInFlight >= 0.5f) for (m in inputs.missiles) {
            val t = m.targetId ?: continue
            if (t in sinks) inFlight.getOrPut(t) { ArrayList() } += m
        }

        // every ship with defences, against all the fire that landed on it
        val ships = LinkedHashMap<String, FleetShip>(sinks.size * 2)
        for ((id, sink) in sinks) {
            if (resolve != null && id !in resolve) continue
            val def = sink.target
            val all = ArrayList<Hit>(sink.hits)
            val incoming = inFlight[id]
            if (sink.launched.isNotEmpty() || incoming != null) {
                // its PD is silent while it vents: venting now (the rest of that vent), or at its scheduled vent
                val sch = schedules[id]
                val pdOff = when {
                    Tuning.fleetInFlight < 0.5f -> null  // the old forecast, for A/B (fleetInFlight=0)
                    def.isVenting -> 0f to def.flux / def.ventRate.coerceAtLeast(1f)
                    sch != null && sch.ventAt < NEVER -> sch.ventAt to sch.ventEnd
                    else -> null
                }
                val m = MissileSim(def, def.owner, sink.targetTimeline, pd = inputs.pointDefense[id], pdOff = pdOff)
                m.run(if (incoming == null) sink.launched else incoming + sink.launched)
                all += m.hits
            }
            all.sortBy { it.time }
            val raw = HashMap<String, Float>()
            for (h in all) raw[h.sourceId] = (raw[h.sourceId] ?: 0f) + h.damage
            val omni = if (def.shield == ShieldKind.OMNI) sink.omniFacing(def.shieldArc)
                       else noFacing(sink.targetTimeline.steps)
            val outcome = DefenseResolver(def, inputs.rules, sink.targetTimeline, omni, moduleTimelines(def, timelines))
                .resolve(all, ShieldPlan.NORMAL, ownFiringFlux = spent[id], detail = detail,
                    ventAt = schedules[id]?.ventAt ?: NEVER)
            ships[id] = FleetShip(def, outcome, raw)
        }
        return FleetResult(ships, motion)
    }

    private fun moduleTimelines(defense: SimDefense, timelines: Map<String, Timeline>): Map<String, Timeline> {
        if (defense.modules.isEmpty()) return emptyMap()
        val result = HashMap<String, Timeline>()
        for (module in defense.modules) timelines[module.shipId]?.let { result[module.shipId] = it }
        return result
    }
}

/**
 * One candidate change to the fleet plan ([FleetPlanner]): new choices for some of one side's ships. [label] says what
 * kind of move it is, for the trace: `flip` (one ship), `group` (a ship and its nearby friends together), `all`.
 */
class PlanMove(val owner: Int, val changes: Map<String, FleetPlan>, val label: String)

/**
 * The fleet plan search (2026-11-16): which CAT ships advance and which hold, chosen for the fleet as a whole rather
 * than ship by ship. Every combination is 2^N forecasts, so it is a local search spread over batches instead: each
 * batch forecasts the current plan and a set of candidate moves ([moves]), and takes the one that helps the fleet most
 * (by more than a margin). Each accepted move raises the same fleet score, so the plan settles where no candidate
 * helps (a local optimum), within a few batches.
 *
 * Single flips alone can get stuck: with everyone holding, one ship advancing alone takes all the fire and loses, while
 * everyone advancing together would win. So the candidates also move groups together: each ship with its friends
 * nearby, and each side's whole line, both ways. A ship tanking for a friend is judged by what the pair gains, and a
 * flank by its own fight (a move there barely changes the score elsewhere).
 */
object FleetPlanner {
    /** A ship's armor and hull lost over the run, in the cost unit (hull x [Tuning.hullWeight] + armor). */
    fun lost(s: FleetShip): Float {
        val o = s.outcome
        val end = o.steps - 1
        if (end < 0) return 0f
        return o.hullLost[end] * Tuning.hullWeight + o.armorLost[end]
    }

    /**
     * A ship's progress toward being killed over the run, as a share of its effective HP: the damage its shield took
     * (the flux, back in damage) plus its armor and hull lost, over its shield HP left at the snapshot
     * ([SimDefense.shieldHp]) plus its armor and hull ([SimDefense.worth]). Pressing a ship that's nearly out of flux
     * counts within the run; the same hits on a fresh shield are a small share.
     */
    fun killShare(s: FleetShip): Float {
        val d = s.defense
        val shieldDamage = s.outcome.shieldFluxEnd / (d.fluxPerDamage * d.shieldDamageTakenMult).coerceAtLeast(0.01f)
        return (shieldDamage + lost(s)) / (d.shieldHp + d.worth).coerceAtLeast(1f)
    }

    /**
     * [owner]'s score in [r] (ships with defences only). With [Tuning.fleetPlanScore] 1: each ship's [killShare]
     * weighted by its fleet points, the enemies' minus [ownWeight] x its own. With 0: armor and hull lost ([lost]),
     * the enemies' minus [ownWeight] x its own.
     */
    fun score(r: FleetResult, owner: Int, ownWeight: Float): Float {
        val ehp = Tuning.fleetPlanScore >= 0.5f
        var s = 0f
        for (ship in r.ships.values) {
            val l = if (ehp) ship.defense.value * killShare(ship) else lost(ship)
            if (ship.defense.owner == owner) s -= ownWeight * l else s += l
        }
        return s
    }

    /** [plan] flipped: advancing becomes holding and the other way round. */
    fun flip(plan: FleetPlan): FleetPlan = if (plan == FleetPlan.CLOSE) FleetPlan.HOLD else FleetPlan.CLOSE

    /**
     * The candidate moves from [plan] (each [flippable] ship's choice now): every flippable ship flipped alone; every
     * flippable ship's group (its side's flippable ships within [groupRange] of it) set to its flipped choice
     * together; and each side's flippable ships all advancing, and all holding. Moves that change nothing, or the same
     * as an earlier one, are left out.
     */
    fun moves(plan: Map<String, FleetPlan>, flippable: List<String>, ownerOf: (String) -> Int?,
              posOf: (String) -> Pair<Float, Float>?, groupRange: Float): List<PlanMove> {
        val out = ArrayList<PlanMove>()
        val seen = HashSet<Map<String, FleetPlan>>()
        fun add(owner: Int, changes: Map<String, FleetPlan>, label: String) {
            if (changes.isNotEmpty() && seen.add(changes)) out += PlanMove(owner, changes, label)
        }
        val byOwner = flippable.groupBy { ownerOf(it) }
        for (id in flippable) {
            val owner = ownerOf(id) ?: continue
            val to = flip(plan[id] ?: continue)
            add(owner, mapOf(id to to), "flip")
        }
        val r2 = groupRange * groupRange
        for (id in flippable) {
            val owner = ownerOf(id) ?: continue
            val to = flip(plan[id] ?: continue)
            val (x, y) = posOf(id) ?: continue
            val changes = HashMap<String, FleetPlan>()
            for (other in byOwner[owner].orEmpty()) {
                if (plan[other] == to) continue
                val (ox, oy) = posOf(other) ?: continue
                if ((ox - x) * (ox - x) + (oy - y) * (oy - y) <= r2) changes[other] = to
            }
            if (changes.size > 1) add(owner, changes, "group")
        }
        for ((owner, ids) in byOwner) {
            if (owner == null) continue
            for (to in listOf(FleetPlan.CLOSE, FleetPlan.HOLD)) {
                add(owner, ids.filter { plan[it] != to }.associateWith { to }, "all")
            }
        }
        return out
    }

    /**
     * The move to take: among [tried] (each move with its forecast), the one that raises its side's score over [base]
     * the most, when by more than [margin]; null when none does.
     */
    fun bestMove(base: FleetResult, tried: List<Pair<PlanMove, FleetResult>>, ownWeight: Float,
                 margin: Float): Pair<PlanMove, Float>? {
        val baseScore = HashMap<Int, Float>()
        var best: Pair<PlanMove, Float>? = null
        for ((move, r) in tried) {
            val gain = score(r, move.owner, ownWeight) - baseScore.getOrPut(move.owner) { score(base, move.owner, ownWeight) }
            if (gain > margin && (best == null || gain > best.second)) best = move to gain
        }
        return best
    }
}
