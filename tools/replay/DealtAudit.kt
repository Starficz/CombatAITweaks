package org.starficz.combataitweaks.replay

import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.Search
import java.io.File
import java.io.PrintWriter
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import org.starficz.combataitweaks.sim.*
/** The dealt audit's window (s): the planner's horizon end, where [Judge.dealt] is read. */
const val DEALT_H = 10f

/**
 * The dealt audit (docs/v3-design.md §14 "Damage dealt over-forecast", 2026-11-19): what the planner's net score credits
 * each CAT ship with by +[DEALT_H] s, against the trace, and the enemy losses behind it.
 *
 * - Per CAT ship-snapshot: [Judge.dealt] as the search's records of its flown branch at the published try read it
 *   (the number the planner chooses by; the in-game trade audit agents/trade63 read the same), in the published plan's
 *   own sim (planner units: worst-region armor), and in armor points (the trace's unit); the real one: its share by raw
 *   landed (every delivery) of each enemy's armor points + hull lost, plus the enemy's worth when it died.
 * - Per enemy ship-snapshot: hull lost, armor points lost, deaths and raw landed, sim vs real. Unlike the main table it
 *   keeps the ships that really died in the window (their records end at death, so the +10 s rows drop them, and the
 *   main table's vanilla hull lost compared the sim with survivors only).
 *
 * REPLAY_DEALTDUMP=<file>: one JSON line per row for offline analysis.
 */
class DealtAudit {
    private class Acc {
        var n = 0
        val f = DoubleArray(24)
        fun add(k: Int, v: Float) { f[k] += v.toDouble() }
    }

    // CAT rows: 0 search dealt, 1 plan dealt (planner units), 2 plan dealt (armor points), 3 real dealt,
    // 4 |search - real|, 5 |plan - real|, 6 |planHp - real|, 7 plan kill credit, 8 real kill credit, 9 plan raw on enemies,
    // 10 real raw on enemies, 11 |raw err|, 12 plan no-kill (armor points), 13 real no-kill, 14 |no-kill err|,
    // 15 search rows, 16 search dealt (those rows), 17 plan dealt (those rows)
    private val cat = Acc()
    // enemy rows: 0 sim hull, 1 real hull, 2 |hull err|, 3 sim armor pts, 4 real armor pts, 5 |armor err|,
    // 6 sim deaths, 7 real deaths, 8 both, 9 sim raw (all), 10 real raw (all), 11 |raw err|, 12 sim region armor,
    // 13 survivors n, 14 survivors sim hull, 15 survivors real hull, 16 survivors |hull err|
    private val en = Acc()
    private val dump: PrintWriter? = System.getenv("REPLAY_DEALTDUMP")?.takeIf { it.isNotBlank() }
        ?.let { PrintWriter(java.io.FileWriter(File(it), true)) }

    fun add(model: String, s: Snapshot, r: Map<String, VanillaSim.Result>, real: Reality, search: Search?, folder: String,
            resim: List<Map<String, VanillaSim.Result>> = emptyList()) {
        val t0 = s.time; val t1 = s.time + DEALT_H
        val byId = s.ships.associateBy { it.id }
        // enemies of the CAT side alive at the snapshot, really and in the sim
        val catOwner = s.cat.firstNotNullOfOrNull { byId[it]?.owner } ?: return
        class E(val id: String, val res: VanillaSim.Result, val k: Int, val simHull: Float, val simDead: Boolean, val simArmHp: Float,
                val simArmReg: Float, val realHull: Float, val realArm: Float, val realDead: Boolean, val worth: Float,
                val realRawBy: Map<String?, Float>, val realRaw: Float, val realDel: Map<String?, FloatArray>)
        val enemies = ArrayList<E>()
        for ((id, x) in r) {
            val sh = byId[id] ?: continue
            if (sh.owner == catOwner || sh.owner !in 0..1 || sh.isFighter || sh.isModule) continue
            val o = x.outcome ?: continue
            val d = x.defense ?: continue
            val r0 = real.at(id, t0) ?: continue
            if (r0.fighter || (abs(r0.x) > PARKED && abs(r0.y) > PARKED)) continue
            // the window must lie inside the trace (the battle went on to t1)
            val k = min(o.steps, (DEALT_H / DT).roundToInt()) - 1
            val simHull = min(o.hullLost[k], d.hull)
            val (rh, ra) = real.lost(id, t0, t1)
            val hp0 = if (r0.hp > 0f) r0.hp else d.hull
            val rawBy = HashMap<String?, Float>()
            var raw = 0f
            val del = HashMap<String?, FloatArray>()
            for (h in real.hitAll[id] ?: emptyList()) if (h.t > t0 && h.t <= t1) {
                rawBy[h.src] = (rawBy[h.src] ?: 0f) + h.raw; raw += h.raw
                del.getOrPut(h.src) { FloatArray(3) }[when (h.del) { "M" -> 1; "B" -> 2; else -> 0 }] += h.raw
            }
            // died: its records end inside the window with its hull under half (the trace often misses the killing
            // blow's damage record, n63: 9 of 22 enemy deaths in seed 1 show no hull damage after their last record;
            // ships leaving at full hull retreated), or the recorded hull damage reaches its hull
            val lastRec = real.ships[id]?.lastOrNull()
            val gone = lastRec != null && lastRec.t > t0 && lastRec.t <= t1 - 0.3f && lastRec.hp < 0.5f * d.maxHull
            val realDead = gone || rh >= hp0 - 1f
            enemies += E(id, x, k, simHull, o.hullLost[k] >= d.hull - 1f, o.armorHpLost[k], o.armorLost[k],
                if (realDead) hp0 else min(rh, hp0), ra, realDead, d.worth, rawBy, raw, del)
        }
        if (enemies.isEmpty()) return
        val lastT = real.ships.values.maxOf { l -> l.lastOrNull()?.t ?: 0f }
        if (lastT < t1) return
        for (e in enemies) {
            en.n++
            en.add(0, e.simHull); en.add(1, e.realHull); en.add(2, abs(e.simHull - e.realHull))
            en.add(3, e.simArmHp); en.add(4, e.realArm); en.add(5, abs(e.simArmHp - e.realArm))
            if (e.simDead) en.add(6, 1f); if (e.realDead) en.add(7, 1f); if (e.simDead && e.realDead) en.add(8, 1f)
            val sr = e.res.rawAll?.get(e.k) ?: 0f
            en.add(9, sr); en.add(10, e.realRaw); en.add(11, abs(sr - e.realRaw)); en.add(12, e.simArmReg)
            if (!e.realDead) { en.add(13, 1f); en.add(14, e.simHull); en.add(15, e.realHull); en.add(16, abs(e.simHull - e.realHull)) }
            dump?.println(("{\"m\":\"%s\",\"f\":\"%s\",\"s\":%.2f,\"kind\":\"e\",\"id\":\"%s\",\"cls\":\"%s\",\"sh\":%.0f,\"rh\":%.0f,\"sa\":%.0f,\"sar\":%.0f," +
                "\"ra\":%.0f,\"sd\":%d,\"rd\":%d,\"w\":%.0f,\"sraw\":%.0f,\"rraw\":%.0f,\"hull0\":%.0f,\"sby\":{%s},\"rby\":{%s}}").format(model, folder, t0, e.id,
                byId[e.id]?.hullClass?.name ?: "?", e.simHull, e.realHull, e.simArmHp, e.simArmReg, e.realArm, if (e.simDead) 1 else 0,
                if (e.realDead) 1 else 0, e.worth, sr, e.realRaw, e.res.defense?.hull ?: 0f,
                e.res.rawBy.entries.filter { it.value > 0f }.joinToString(",") { "\"${it.key}\":%.0f".format(it.value) },
                e.realRawBy.entries.filter { it.value > 0f }.joinToString(",") { "\"${it.key ?: "-"}\":%.0f".format(it.value) }))
        }
        for (id in s.cat) {
            val me = r[id] ?: continue
            val r0 = real.at(id, t0) ?: continue
            if (r0.fighter) continue
            val o = me.outcome ?: continue
            val k = min(o.steps, (DEALT_H / DT).roundToInt()) - 1
            val plan = Judge.dealt(id, r, o.steps)[k]
            var planHp = 0f; var planKill = 0f; var planRaw = 0f
            var realD = 0f; var realKill = 0f; var realRaw = 0f
            val parts = StringBuilder()
            val sDel = FloatArray(3); val rDel = FloatArray(3)
            for (e in enemies) {
                val tot = e.res.rawBy.values.sum(); val mine = e.res.rawBy[id] ?: 0f
                var c = 0f
                if (tot > 0f && mine > 0f) {
                    c = mine / tot
                    planHp += c * (e.simArmHp + e.simHull + if (e.simDead) e.worth else 0f)
                    if (e.simDead) planKill += c * e.worth
                    planRaw += mine
                }
                e.res.rawByDel[id]?.let { for (q in 0..2) sDel[q] += it[q] }
                e.realDel[id]?.let { for (q in 0..2) rDel[q] += it[q] }
                val rmine = e.realRawBy[id] ?: 0f
                var rc = 0f
                if (e.realRaw > 0f && rmine > 0f) {
                    rc = rmine / e.realRaw
                    realD += rc * (e.realArm + e.realHull + if (e.realDead) e.worth else 0f)
                    if (e.realDead) realKill += rc * e.worth
                    realRaw += rmine
                }
                if (c > 0f || rc > 0f) {
                    if (parts.isNotEmpty()) parts.append(',')
                    parts.append("[\"%s\",%.3f,%.3f]".format(e.id, c, rc))
                }
            }
            val sd = search?.let { it.dealtOf(id, it.chosenOf(id)) }
            // the same plan re-simmed under other roll salts: its mean dealt (planner units), and the net value
            val rs = if (resim.isEmpty()) null else resim.map { rr -> rr[id]?.outcome?.let { ro -> Judge.dealt(id, rr, ro.steps)[k] } ?: 0f }.average()
            val rsNet = if (resim.isEmpty()) null else resim.map { rr -> Judge.net(id, rr).toDouble() }.filter { it.isFinite() }.average()
            val net = Judge.net(id, r)
            cat.n++
            cat.add(1, plan); cat.add(2, planHp); cat.add(3, realD)
            cat.add(5, abs(plan - realD)); cat.add(6, abs(planHp - realD))
            cat.add(7, planKill); cat.add(8, realKill); cat.add(9, planRaw); cat.add(10, realRaw); cat.add(11, abs(planRaw - realRaw))
            cat.add(12, planHp - planKill); cat.add(13, realD - realKill); cat.add(14, abs(planHp - planKill - (realD - realKill)))
            if (sd != null) { cat.add(15, 1f); cat.add(16, sd); cat.add(17, plan); cat.add(0, sd); cat.add(4, abs(sd - realD)) }
            dump?.println(("{\"m\":\"%s\",\"f\":\"%s\",\"s\":%.2f,\"kind\":\"c\",\"id\":\"%s\",\"cls\":\"%s\",\"rule\":\"%s\",\"br\":\"%s\",\"sd\":%s," +
                "\"sdel\":[%.0f,%.0f,%.0f],\"rdel\":[%.0f,%.0f,%.0f],\"rs\":%s,\"net\":%.0f,\"rsnet\":%s,\"pd\":%.0f,\"pdh\":%.0f,\"pk\":%.0f,\"praw\":%.0f,\"rd\":%.0f,\"rk\":%.0f,\"rraw\":%.0f,\"tg\":\"%s\",\"parts\":[%s]}").format(model, folder, t0, id,
                byId[id]?.hullClass?.name ?: "?", search?.ruleOf(id)?.code ?: "?", search?.chosenOf(id)?.code ?: "?",
                sd?.let { "%.0f".format(it) } ?: "null", sDel[0], sDel[1], sDel[2], rDel[0], rDel[1], rDel[2], rs?.let { "%.0f".format(it) } ?: "null",
                if (net.isFinite()) net else -1e9f, rsNet?.takeIf { it.isFinite() }?.let { "%.0f".format(it) } ?: "null", plan, planHp, planKill, planRaw, realD, realKill, realRaw,
                search?.targetOf(id) ?: "", parts))
        }
        dump?.flush()
    }

    fun print(name: String) {
        dump?.close()
        if (cat.n == 0 && en.n == 0) return
        val c = cat.f; val n = maxOf(1, cat.n).toDouble()
        println("dealt audit $name (+%.0f s), per CAT ship-snapshot n %d: dealt search %.0f (n %.0f; plan on those %.0f) | plan %.0f | plan in armor points %.0f | real %.0f | mean abs search %.0f plan %.0f planPts %.0f"
            .format(DEALT_H, cat.n, c[16] / maxOf(1.0, c[15]), c[15], c[17] / maxOf(1.0, c[15]), c[1] / n, c[2] / n, c[3] / n,
                c[4] / maxOf(1.0, c[15]), c[5] / n, c[6] / n))
        println("  kill credit plan %.0f real %.0f | without kills plan %.0f real %.0f abs %.0f | raw landed on enemies (all deliveries) plan %.0f real %.0f abs %.0f"
            .format(c[7] / n, c[8] / n, c[12] / n, c[13] / n, c[14] / n, c[9] / n, c[10] / n, c[11] / n))
        val e = en.f; val m = maxOf(1, en.n).toDouble()
        println("  enemy ship-snapshots n %d (real deaths kept): hull lost sim %.0f real %.0f abs %.0f | armor points sim %.0f real %.0f abs %.0f (sim worst region %.0f) | deaths sim %.0f real %.0f both %.0f | raw sim %.0f real %.0f abs %.0f"
            .format(en.n, e[0] / m, e[1] / m, e[2] / m, e[3] / m, e[4] / m, e[5] / m, e[12] / m, e[6], e[7], e[8], e[9] / m, e[10] / m, e[11] / m))
        val sn = maxOf(1.0, e[13])
        println("  enemy survivors only (as the main table) n %.0f: hull lost sim %.0f real %.0f abs %.0f".format(e[13], e[14] / sn, e[15] / sn, e[16] / sn))
    }
}
