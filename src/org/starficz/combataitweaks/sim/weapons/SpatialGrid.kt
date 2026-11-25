package org.starficz.combataitweaks.sim.weapons

import kotlin.math.floor

/**
 * Flat, zero-allocation uniform spatial hash grid rebuilt once per sim step for blocker ships and fighters.
 * Stamp-based bucket headers avoid O(buckets) clears; stored cell coordinates prevent false hash-collision hits
 * and guarantee every item in queried cells is visited at most once.
 */
internal class SpatialGrid(cellSize: Float, initialCapacity: Int = 32, buckets: Int = 256) {
    val invCell = 1f / cellSize
    val mask = buckets - 1
    val head = IntArray(buckets)
    val stamp = IntArray(buckets)
    var curStamp = 1

    private var cap = initialCapacity.coerceAtLeast(8)
    var count = 0
        private set
    var maxR = 0f
        private set

    var id = IntArray(cap)
    var x = FloatArray(cap)
    var y = FloatArray(cap)
    var r = FloatArray(cap)
    var cx = IntArray(cap)
    var cy = IntArray(cap)
    var next = IntArray(cap)

    fun clear() {
        curStamp++
        if (curStamp == 0) {
            java.util.Arrays.fill(stamp, 0)
            curStamp = 1
        }
        count = 0
        maxR = 0f
    }

    fun add(itemId: Int, px: Float, py: Float, radius: Float) {
        val s = count
        if (s == cap) {
            cap *= 2
            id = id.copyOf(cap)
            x = x.copyOf(cap)
            y = y.copyOf(cap)
            r = r.copyOf(cap)
            cx = cx.copyOf(cap)
            cy = cy.copyOf(cap)
            next = next.copyOf(cap)
        }
        val cellX = floor(px * invCell).toInt()
        val cellY = floor(py * invCell).toInt()
        val b = ((cellX * 73856093) xor (cellY * 19349663)) and mask
        id[s] = itemId
        x[s] = px
        y[s] = py
        r[s] = radius
        cx[s] = cellX
        cy[s] = cellY
        if (stamp[b] != curStamp) {
            stamp[b] = curStamp
            next[s] = -1
        } else {
            next[s] = head[b]
        }
        head[b] = s
        count = s + 1
        if (radius > maxR) maxR = radius
    }

    /** Calls [action] with each slot index whose point lies in cells within [pad] + [maxR] of `[minX..maxX, minY..maxY]`. */
    inline fun forEachNear(minX: Float, minY: Float, maxX: Float, maxY: Float, pad: Float, action: (slot: Int) -> Unit) {
        if (count == 0) return
        val margin = pad + maxR
        val cx0 = floor((minX - margin) * invCell).toInt()
        val cy0 = floor((minY - margin) * invCell).toInt()
        val cx1 = floor((maxX + margin) * invCell).toInt()
        val cy1 = floor((maxY + margin) * invCell).toInt()
        val cells = (cx1 - cx0 + 1).toLong() * (cy1 - cy0 + 1).toLong()
        if (cells >= count) {
            var s = 0
            while (s < count) { action(s); s++ }
            return
        }
        var gx = cx0
        while (gx <= cx1) {
            var gy = cy0
            while (gy <= cy1) {
                val b = ((gx * 73856093) xor (gy * 19349663)) and mask
                if (stamp[b] == curStamp) {
                    var s = head[b]
                    while (s >= 0) {
                        if (cx[s] == gx && cy[s] == gy) action(s)
                        s = next[s]
                    }
                }
                gy++
            }
            gx++
        }
    }
}

/**
 * Per-side flat L1 index over active [PdFire] defenders: packs non-silent defenders once per step into contiguous
 * primitive arrays (no hashing or per-defender silence callbacks on missiles) and lazily attaches [PdFire.Track]s only
 * when a missile enters a defender's bubble.
 */
internal class PdFleet(list: List<PdFire>) {
    private val defenders: Array<PdFire> = list.toTypedArray()
    private val reach = FloatArray(defenders.size) { defenders[it].maxReach }
    private val isStepwise = BooleanArray(defenders.size) { defenders[it].isStepwise }
    private val hasFighterPd = isStepwise.any { !it }
    private val activeDef = IntArray(defenders.size)
    private val activeX = FloatArray(defenders.size)
    private val activeY = FloatArray(defenders.size)
    private val activeR = FloatArray(defenders.size)
    private var activeN = 0
    private var resolvedStep = -1

    fun beforeStep(i: Int) {
        if (resolvedStep == i) return
        resolvedStep = i
        for (j in defenders.indices) defenders[j].resolveBeforeStep(i)
    }

    fun prepare(i: Int) {
        var n = 0
        for (j in defenders.indices) {
            val d = defenders[j]
            if (d.isSilentAt(i)) continue
            activeDef[n] = j
            activeX[n] = d.timelineX(i)
            activeY[n] = d.timelineY(i)
            activeR[n] = reach[j]
            n++
        }
        activeN = n
    }

    fun engage(
        existing: ArrayList<PdFire.Track>?,
        i: Int, x: Float, y: Float, vx: Float, vy: Float, ax: Float, ay: Float,
        hp: Float, radius: Float, flare: Boolean = false,
    ): ArrayList<PdFire.Track>? {
        beforeStep(i)
        var list = existing
        val n = activeN
        var s = 0
        while (s < n) {
            val gx = activeX[s]; val gy = activeY[s]
            val dx = x - gx; val dy = y - gy
            val r = activeR[s] + radius
            if (dx * dx + dy * dy <= r * r && (!flare || (isStepwise[activeDef[s]] && !defenders[activeDef[s]].ignoresFlares))) {
                val j = activeDef[s]
                var tr: PdFire.Track? = null
                if (list != null) {
                    for (q in 0 until list.size) {
                        val c = list[q]
                        if (c.defIndex == j) { tr = c; break }
                    }
                }
                if (tr == null) {
                    tr = defenders[j].track(hp, radius)
                    if (tr != null) {
                        tr.defIndex = j; tr.flare = flare
                        if (list == null) list = ArrayList(2)
                        list.add(tr)
                    }
                }
                if (tr != null) {
                    tr.lastStep = i
                    if (isStepwise[j]) defenders[j].registerChecked(tr, i, x, y, vx, vy, ax, ay, gx, gy)
                    else tr.engage(i, x, y, vx, vy, ax, ay)
                }
            }
            s++
        }
        if (hasFighterPd && list != null) {
            for (q in 0 until list.size) {
                val tr = list[q]
                if (!isStepwise[tr.defIndex] && tr.lastStep != i) tr.clearIfNear()
            }
        }
        return list
    }
}
