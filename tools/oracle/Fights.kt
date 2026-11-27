package org.starficz.combataitweaks.oracle

// Offline only, pure. Fights (docs/oracle-design.md §5.4; brief B scope 1): v4's cluster rule (controlled ships sharing
// an enemy within the longer gun reach + [SearchConfig.clusterTime] s of closing at both top speeds, single linkage),
// plus a link from each ship to its assigned target (the target is in the ship's fight). Recomputed at each decision,
// fixed within one tree, searched independently.

/** One fight: its controlled ships and its enemies (agent indices, ascending). */
internal class Fight(val ships: IntArray, val enemies: IntArray)

internal object Fights {
    /**
     * The fights of [v]'s controlled ships, with [links] (per controlled ship agent, its assigned enemies' agent
     * indices: the union over the assignments given; OPEN QUESTION Q-F1 which assignments link at the root).
     */
    fun of(v: SearchView, time: Float, links: Map<Int, Collection<Int>> = emptyMap()): List<Fight> {
        val ships = v.controlled
        val parent = IntArray(ships.size) { it }
        fun find(x: Int): Int { var y = x; while (parent[y] != y) { parent[y] = parent[parent[y]]; y = parent[y] }; return y }
        val inFight = ships.map { a -> fightEnemies(v, a, time, links[a.agent]) }
        val first = HashMap<Int, Int>()
        for ((i, es) in inFight.withIndex()) for (e in es) {
            val k = first[e]
            if (k == null) first[e] = i else { val ra = find(i); val rb = find(k); if (ra != rb) parent[maxOf(ra, rb)] = minOf(ra, rb) }
        }
        val groups = java.util.TreeMap<Int, MutableList<Int>>()
        for (i in ships.indices) groups.getOrPut(find(i)) { ArrayList() } += i
        return groups.values.map { m ->
            Fight(m.map { ships[it].agent }.sorted().toIntArray(), m.flatMap { inFight[it] }.toSortedSet().toIntArray())
        }
    }

    /** [a]'s fight enemies: the live enemies near it by the cluster rule, plus its linked (assigned) targets alive. */
    fun fightEnemies(v: SearchView, a: ShipView, time: Float, links: Collection<Int>?): Set<Int> {
        val out = java.util.TreeSet<Int>()
        for (e in v.enemies(a)) if (SearchView.near(a, e, time)) out += e.agent
        if (links != null) for (t in links) if (v.has(t) && v.ship(t).alive && v.ship(t).owner != a.owner) out += t
        return out
    }
}
