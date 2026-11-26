package org.starficz.combataitweaks.oracle

// Offline only. A planning fork (docs/oracle-design.md §9.2): a fork of a running sim (the battle loop's "world") that
// a planner's draw runs as if it were a new sim of a snapshot taken now: its CAT ships fly a new policy (relative to
// now) from a fresh steering, its rolls under the draw's salt, and its results start now (every per-step array from
// the fork's step, cumulative ones less their value then, times from now, each ship's defence as it is now). Plus the
// light snapshot of the world now that the planner's options, clusters and terminal features read ([exportSnapshot]).

import java.lang.reflect.Field
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.damage.DefenseOutcome
import org.starficz.combataitweaks.sim.model.ArmorInfo
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.DamageInputs
import org.starficz.combataitweaks.sim.model.SimDefense
import org.starficz.combataitweaks.sim.model.SimShip
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.sim.model.SystemInfo
import org.starficz.combataitweaks.sim.model.Timeline

/** Private fields by name (the defence's internals the re-rooting resets: offline only). */
internal object Fields {
    private val cache = java.util.concurrent.ConcurrentHashMap<Pair<Class<*>, String>, Field>()
    fun of(c: Class<*>, name: String): Field = cache.getOrPut(c to name) {
        var k: Class<*>? = c
        while (k != null) {
            runCatching { k.getDeclaredField(name) }.getOrNull()?.let { it.isAccessible = true; return@getOrPut it }
            k = k.superclass
        }
        error("no field $name in ${c.name}")
    }
    fun get(o: Any, name: String): Any? = of(o.javaClass, name).get(o)
    fun set(o: Any, name: String, v: Any?) = of(o.javaClass, name).set(o, v)
    fun float(o: Any, name: String): Float = of(o.javaClass, name).getFloat(o)
    fun setFloat(o: Any, name: String, v: Float) = of(o.javaClass, name).setFloat(o, v)
    fun setBool(o: Any, name: String, v: Boolean) = of(o.javaClass, name).setBoolean(o, v)

    /** A shallow copy of [o] with [over] (field name -> value) set. */
    fun <T : Any> with(o: T, over: Map<String, Any?>): T {
        @Suppress("UNCHECKED_CAST") val c = Reflect.alloc(o.javaClass) as T
        var k: Class<*>? = o.javaClass
        while (k != null && k != Any::class.java) {
            for (f in k.declaredFields) if (!java.lang.reflect.Modifier.isStatic(f.modifiers)) { f.isAccessible = true; f.set(c, f.get(o)) }
            k = k.superclass
        }
        for ((n, v) in over) set(c, n, v)
        return c
    }
}

/** One ship's accounting when its planning fork began (what its rebased results subtract). */
internal class Base(val hullLost: Float, val armorHp: Float, val rawAll: Float, val raw: Float, val vents: Int, val sys: Int,
                   val stateTime: Float, val potential: Float, val shieldTaken: Float, val shieldBy: Map<String, Float>,
                   val rawBy: Map<String, Float>, val rawByDel: Map<String, FloatArray>, val def: SimDefense?)

/** A planning fork in progress: [run] from step [i0] on. */
internal class PlanRun(val run: VanillaSim.Run, val i0: Int, private val bases: Map<String, Base>) {
    /** Runs [h] steps (to the sim's end at most) and returns results from the fork's step, as a sim of a snapshot then. */
    fun results(h: Int): Map<String, VanillaSim.Result> {
        val end = minOf(run.sim.steps, i0 + h)
        run.stepTo(end)
        val n = end - i0
        val t0 = i0 * DT
        val abs = run.results()
        val out = HashMap<String, VanillaSim.Result>(abs.size * 2)
        for ((id, r) in abs) {
            val b = bases[id]
            val tl = slice(r.timeline, n)
            if (b == null) { out[id] = VanillaSim.Result(r.owner, tl, null, r.maxFlux, emptyList()); continue }
            val o = r.outcome?.let { rebase(it, b, n, t0) }
            fun cum(a: FloatArray?, base: Float) = a?.let { FloatArray(n) { k -> it[i0 + k] - base } }
            fun per(a: FloatArray?) = a?.let { it.copyOfRange(i0, i0 + n) }
            val rawBy = r.rawBy.mapValues { (k, v) -> v - (b.rawBy[k] ?: 0f) }.filterValues { it != 0f }
            val rawByDel = r.rawByDel.mapValues { (k, v) -> val z = b.rawByDel[k]; if (z == null) v.clone() else FloatArray(v.size) { v[it] - z[it] } }
            out[id] = VanillaSim.Result(r.owner, tl, o, r.maxFlux, r.vents.drop(b.vents).map { it - t0 },
                cum(r.raw, b.raw), per(r.fired), per(r.landed), rawBy, r.targets?.copyOfRange(i0, i0 + n), b.def,
                cum(r.rawAll, b.rawAll), per(r.dealtAll), r.sysStarts.drop(b.sys).map { it - t0 }, rawByDel, 0f)
        }
        // the flux each shooter's hits put on enemy shields since the fork (VanillaSim.shieldFluxBy over the rebased outcomes)
        val owners = abs.mapValues { it.value.owner }
        val fluxBy = HashMap<String, Float>()
        for ((id, r) in out) {
            val o = r.outcome ?: continue
            for ((src, acc) in o.shieldBy) { if (owners[src] == r.owner) continue; fluxBy[src] = (fluxBy[src] ?: 0f) + acc[0] }
        }
        return out.mapValues { (id, r) -> if ((fluxBy[id] ?: 0f) == 0f) r else VanillaSim.Result(r.owner, r.timeline, r.outcome, r.maxFlux, r.vents,
            r.raw, r.fired, r.landed, r.rawBy, r.targets, r.defense, r.rawAll, r.dealtAll, r.sysStarts, r.rawByDel, fluxBy[id]!!) }
    }

    private fun slice(t: Timeline, n: Int): Timeline {
        val s = Timeline(n)
        System.arraycopy(t.x, i0, s.x, 0, n); System.arraycopy(t.y, i0, s.y, 0, n); System.arraycopy(t.facing, i0, s.facing, 0, n)
        return s
    }

    private fun rebase(o: DefenseOutcome, b: Base, n: Int, t0: Float): DefenseOutcome {
        val d = DefenseOutcome(n, detail = false)
        for (k in 0 until n) {
            val i = i0 + k
            d.flux[k] = o.flux[i]; d.hardFlux[k] = o.hardFlux[i]
            d.hullLost[k] = o.hullLost[i] - b.hullLost
            d.armorLost[k] = o.armorLost[i]
            d.armorHpLost[k] = o.armorHpLost[i] - b.armorHp
        }
        d.potentialFluxEnd = o.potentialFluxEnd - b.potential
        d.shieldFluxEnd = o.shieldFluxEnd - b.shieldTaken
        for ((src, acc) in o.shieldBy) { val v = acc[0] - (b.shieldBy[src] ?: 0f); if (v != 0f) d.shieldBy[src] = floatArrayOf(v) }
        if (o.overloadStart >= 0f) { d.overloadStart = o.overloadStart - b.stateTime; d.overloadDuration = o.overloadDuration }
        d.rawShieldUp = o.rawShieldUp; d.rawArcMiss = o.rawArcMiss; d.rawArcMissUnfold = o.rawArcMissUnfold
        if (o.ventStart >= 0f) d.ventStart = o.ventStart - t0
        if (o.ventEnd >= 0f) d.ventEnd = o.ventEnd - t0
        if (o.initVentEnd >= 0f) d.initVentEnd = o.initVentEnd - t0
        if (o.firstHullDamage >= 0f) d.firstHullDamage = o.firstHullDamage - t0
        for (k in 0 until o.shieldHitTimes.size) d.shieldHitTimes += o.shieldHitTimes[k] - t0
        return d
    }
}

internal object PlanFork {
    /**
     * A planning fork of [world] at its next step: a deep copy whose CAT ships fly [policy] (times from now, as a sim of
     * a snapshot taken now reads them) from a fresh steering, its rolls under [salt], its accounting re-rooted at now.
     */
    fun start(world: VanillaSim.Run, policy: CatPolicy, salt: Int, prep: ((VanillaSim.Run) -> Unit)? = null): PlanRun {
        val r = SimFork.fork(world, salt)
        val sim = r.sim
        val i0 = r.next
        val t0 = i0 * DT
        val bases = HashMap<String, Base>()
        for (a in sim.agents) bases[a.id] = reroot(a, i0)
        // the forecast's own error (the battle harness's noise and the planner's model: ForecastError.kt); none by default
        prep?.invoke(r)
        r.newSteering(policy.shifted(t0))
        // the vent-now intents: as a sim of a snapshot vents them, at its first step's landing under the game's gate
        // (the defence's own ventNow, armed again)
        for (a in sim.agents) if (a.cat) a.stepper?.let { st ->
            Fields.setBool(st, "ventNow", policy.ventsNow(a.id)); Fields.setBool(st, "triggeredVentNow", false)
        }
        return PlanRun(r, i0, bases)
    }

    /** [a]'s accounting re-rooted at step [i0]: its first-event records cleared, its armor's base now; returns its base. */
    private fun reroot(a: VanillaSim.Agent, i0: Int): Base {
        val p = i0 - 1
        val st = a.stepper
        val rawBy = a.rawByAcc.mapValues { it.value[0] }
        val rawByDel = a.rawByDel?.mapValues { it.value.clone() } ?: emptyMap()
        if (st == null) return Base(0f, 0f, if (p >= 0) a.rawAll[p] else 0f, 0f, a.vents.size, a.sysStarts.size, 0f, 0f, 0f,
            emptyMap(), rawBy, rawByDel, null)
        val out = st.out
        val state = Fields.get(st, "state")!!
        val base = Base(if (p >= 0) out.hullLost[p] else 0f, if (p >= 0) out.armorHpLost[p] else 0f,
            if (p >= 0) a.rawAll[p] else 0f, if (p >= 0) a.raw?.get(p) ?: 0f else 0f, a.vents.size, a.sysStarts.size,
            Fields.float(state, "time"), Fields.float(state, "potentialFlux"), Fields.float(state, "shieldFluxTaken"),
            out.shieldBy.mapValues { it.value[0] }, rawBy, rawByDel, defenseNow(a))
        // first events from now: overload, scheduled vent, a vent under way at the fork, hull damage
        out.overloadStart = -1f; out.overloadDuration = 0f; Fields.setFloat(state, "overloadedAt", -1f)
        out.ventStart = -1f; out.ventEnd = -1f
        Fields.setBool(st, "startedVentNow", false); Fields.setBool(st, "startedScheduledVent", false)
        out.initVentEnd = -1f; Fields.setBool(st, "inInitVent", st.venting)
        out.firstHullDamage = -1f; out.shieldHitTimes.clear()
        out.rawShieldUp = 0f; out.rawArcMiss = 0f; out.rawArcMissUnfold = 0f
        // armor: the worst-region drop measured from the cells now (as a sim of a snapshot taken now measures it)
        st.armorGrid?.let { g ->
            Fields.set(g, "info", base.def!!.armor)
            Fields.setFloat(state, "armorLostMax", 0f)
        }
        return base
    }

    /** [a]'s defence as a snapshot taken now would capture it (hull, flux, armor cells, vent, overload, shield). */
    fun defenseNow(a: VanillaSim.Agent): SimDefense? {
        val d = a.def ?: return null
        val st = a.stepper ?: return d
        val armor = st.armorGrid?.let { g -> Fields.with(g.info, mapOf("cells" to g.cells.clone())) }
        return Fields.with(d, mapOf("hull" to st.hull, "flux" to st.flux, "hardFlux" to st.hardFlux, "isVenting" to st.venting,
            "overloadLeft" to st.overloadLeft, "armor" to (armor ?: d.armor), "shieldOn" to st.shieldUp,
            "shieldActiveArc" to st.activeArc))
    }

    /**
     * The world now as a light snapshot (what v4's options, clusters, terminal features and orders read: live ships'
     * positions, velocities, facing, mobility system state and defences now; dead ships gone). Not a sim input: the
     * planner's sims are [start]'s forks.
     */
    fun exportSnapshot(world: VanillaSim.Run, snap0: Snapshot): Snapshot {
        val sim = world.sim
        val t = world.next * DT
        val byId = snap0.ships.associateBy { it.id }
        val defs = HashMap<String, SimDefense>()
        val ships = ArrayList<SimShip>()
        for (a in sim.agents) {
            if (!sim.alive(a)) continue
            defenseNow(a)?.let { defs[a.id] = it }
            val s = byId[a.id] ?: continue
            val over = HashMap<String, Any?>()
            over["x"] = a.body.x; over["y"] = a.body.y; over["vx"] = a.body.vx; over["vy"] = a.body.vy
            over["facing"] = a.body.facing; over["angularVelocity"] = a.body.angularVelocity
            val run = a.mob
            val sys = s.system
            if (run != null && sys != null) {
                val ready = run.ready()
                over["system"] = Fields.with(sys, mapOf("state" to (if (run.on) 1 else if (ready) 0 else 4), "readyIn" to (if (ready) 0f else 1f),
                    "charges" to Fields.get(run, "charges")))
            }
            ships += Fields.with(s, over)
        }
        val inp = snap0.inputs
        val inputs = DamageInputs(inp.shooters, emptyList(), emptyList(), defs, inp.rules, snap0.fullInputs().pointDefense, emptyList())
        val cat = snap0.cat.filterTo(LinkedHashSet()) { id -> sim.agents.any { it.id == id && sim.alive(it) } }
        return Snapshot(snap0.time + t, ships, snap0.params, snap0.targetingRadius, snap0.ownTargetRadius, inputs, cat,
            emptyMap(), emptyMap(), snap0.settings, snap0.vanilla, snap0.mapHalfW, snap0.mapHalfH, emptyList(), snap0.avoid0,
            snap0.avoid1, snap0.aitSettings, emptyList())
    }
}

@Suppress("unused") private val keepImports = listOf(ArmorInfo::class, SystemInfo::class)

/**
 * The fields of two runs' results a planner reads, compared by value (the planning fork's check against a sim of the
 * snapshot): paths, defence outcome arrays and first events, vents, system uses, raw and dealt, shooters' raw and
 * shield flux, targets, each ship's defence at the start. Differences as "id field", at most [max].
 */
internal fun valueDiff(a: Map<String, VanillaSim.Result>, b: Map<String, VanillaSim.Result>, max: Int = 10): List<String> {
    val out = ArrayList<String>()
    fun f(id: String, n: String, same: Boolean) { if (!same && out.size < max) out += "$id $n" }
    fun eq(x: FloatArray?, y: FloatArray?) = (x == null && y == null) || (x != null && y != null && x.contentEquals(y))
    for (id in (a.keys + b.keys).sorted()) {
        val x = a[id]; val y = b[id]
        if (x == null || y == null) { f(id, "missing", false); continue }
        f(id, "x", eq(x.timeline.x, y.timeline.x)); f(id, "y", eq(x.timeline.y, y.timeline.y)); f(id, "facing", eq(x.timeline.facing, y.timeline.facing))
        f(id, "vents", x.vents == y.vents); f(id, "sysStarts", x.sysStarts == y.sysStarts)
        f(id, "rawAll", eq(x.rawAll, y.rawAll)); f(id, "dealtAll", eq(x.dealtAll, y.dealtAll))
        f(id, "rawBy", x.rawBy.filterValues { it != 0f } == y.rawBy.filterValues { it != 0f })
        f(id, "targets", (x.targets?.toList() ?: emptyList<String?>()) == (y.targets?.toList() ?: emptyList<String?>()))
        f(id, "shieldFluxDealt", x.shieldFluxDealt == y.shieldFluxDealt)
        val o = x.outcome; val p = y.outcome
        if ((o == null) != (p == null)) { f(id, "outcome", false); continue }
        if (o != null && p != null) {
            f(id, "flux", eq(o.flux, p.flux)); f(id, "hardFlux", eq(o.hardFlux, p.hardFlux)); f(id, "hullLost", eq(o.hullLost, p.hullLost))
            f(id, "armorLost", eq(o.armorLost, p.armorLost)); f(id, "armorHpLost", eq(o.armorHpLost, p.armorHpLost))
            f(id, "overload", o.overloadStart == p.overloadStart && o.overloadDuration == p.overloadDuration)
            f(id, "vent", o.ventStart == p.ventStart && o.ventEnd == p.ventEnd && o.initVentEnd == p.initVentEnd)
            f(id, "firstHull", o.firstHullDamage == p.firstHullDamage)
            f(id, "fluxEnds", o.potentialFluxEnd == p.potentialFluxEnd && o.shieldFluxEnd == p.shieldFluxEnd)
            f(id, "shieldBy", o.shieldBy.mapValues { it.value[0] }.filterValues { it != 0f } == p.shieldBy.mapValues { it.value[0] }.filterValues { it != 0f })
        }
        val d = x.defense; val e = y.defense
        if (d != null && e != null) f(id, "defense", d.hull == e.hull && d.flux == e.flux && d.hardFlux == e.hardFlux &&
            d.overloadLeft == e.overloadLeft && d.isVenting == e.isVenting && eq(d.armor?.cells, e.armor?.cells))
    }
    return out
}
