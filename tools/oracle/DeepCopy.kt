package org.starficz.combataitweaks.oracle

// Offline only (the unit tests and the detached runner; never the mod jar: the game's class loader forbids reflection).
// A generic deep copy of an object graph for forking a running VanillaSim (docs/oracle-design.md §9.1), and a
// structural comparison of two graphs (the fork's proof test).
//
// Rules:
// - shared, not copied: null, strings, boxed primitives, enums, classes, Kotlin `object`s, stateless lambdas, and
//   every object in the caller's shared set (the snapshot's graph: the sim reads it, never writes it);
// - primitive arrays: cloned; object arrays: a new array of the same type, each element copied;
// - lambdas (hidden classes): rebuilt through their constructor from their copied captured values;
// - hashed collections whose keys hash by identity (and are copied): rebuilt through their API in iteration order
//   (their order follows identity hashes, which differ in every JVM run anyway); every other object, java.util's
//   collections included: allocated without a constructor and copied field by field (so a HashMap keeps its table and
//   its iteration order exactly).
// Needs `--add-opens java.base/java.util=ALL-UNNAMED` (java.util's fields); on Java 26+ also
// `--enable-final-field-mutation=ALL-UNNAMED` to silence the final-field warning (Kotlin vals are final fields).

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/** One class's copy plan, built once per class. */
internal class Plan(
    val kind: Int,
    /** Instance fields (generic), or the lambda's captured fields in constructor order (hidden). */
    val fields: Array<Field>,
    /** Per field: 0 reference, 1 boolean, 2 byte, 3 char, 4 short, 5 int, 6 long, 7 float, 8 double. */
    val prim: IntArray,
    val ctor: Constructor<*>? = null,
) {
    companion object {
        const val SHARE = 0
        const val PRIM_ARRAY = 1
        const val OBJ_ARRAY = 2
        const val HIDDEN = 3
        const val GENERIC = 4
        const val HASHED = 5
        const val ATOMIC = 6
    }
}

/** Reflection plumbing shared by [DeepCopy] and [GraphCompare]. */
internal object Reflect {
    private val unsafe: Any by lazy {
        val f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe"); f.isAccessible = true; f.get(null)
    }
    private val allocate by lazy { unsafe.javaClass.getMethod("allocateInstance", Class::class.java) }
    private val plans = ConcurrentHashMap<Class<*>, Plan>()
    private val objects = ConcurrentHashMap<Class<*>, Any>()
    private val NONE = Any()

    fun alloc(c: Class<*>): Any = allocate.invoke(unsafe, c)

    private fun primCode(t: Class<*>): Int = when (t) {
        java.lang.Boolean.TYPE -> 1; java.lang.Byte.TYPE -> 2; Character.TYPE -> 3; java.lang.Short.TYPE -> 4
        Integer.TYPE -> 5; java.lang.Long.TYPE -> 6; java.lang.Float.TYPE -> 7; java.lang.Double.TYPE -> 8
        else -> 0
    }

    private fun immutableClass(c: Class<*>): Boolean = c == String::class.java || c == java.lang.Integer::class.java ||
        c == java.lang.Float::class.java || c == java.lang.Long::class.java || c == java.lang.Double::class.java ||
        c == java.lang.Boolean::class.java || c == java.lang.Short::class.java || c == java.lang.Byte::class.java ||
        c == java.lang.Character::class.java || c == Class::class.java || c.isEnum || (c.superclass?.isEnum == true) ||
        java.lang.reflect.Member::class.java.isAssignableFrom(c) || c == java.math.BigInteger::class.java

    /** The Kotlin `object` (or companion) [c] declares, else null. */
    fun singletonOf(c: Class<*>): Any? {
        val v = objects.getOrPut(c) {
            val f = runCatching { c.getDeclaredField("INSTANCE") }.getOrNull()
            val inst = if (f != null && Modifier.isStatic(f.modifiers) && f.type == c) { f.isAccessible = true; f.get(null) } else null
            val comp = if (inst == null && c.simpleName == "Companion") c.enclosingClass?.let { o ->
                runCatching { o.getDeclaredField("Companion") }.getOrNull()?.takeIf { Modifier.isStatic(it.modifiers) }?.let { it.isAccessible = true; it.get(null) }
            } else null
            inst ?: comp ?: NONE
        }
        return if (v === NONE) null else v
    }

    private fun jdk(c: Class<*>): Boolean {
        val n = c.name
        return n.startsWith("java.") || n.startsWith("javax.") || n.startsWith("jdk.") || n.startsWith("sun.")
    }

    fun plan(c: Class<*>): Plan = plans.getOrPut(c) { build(c) }

    private fun build(c: Class<*>): Plan {
        if (c.isArray) return Plan(if (c.componentType.isPrimitive) Plan.PRIM_ARRAY else Plan.OBJ_ARRAY, emptyArray(), IntArray(0))
        if (immutableClass(c)) return Plan(Plan.SHARE, emptyArray(), IntArray(0))
        if (c == java.util.concurrent.atomic.AtomicInteger::class.java || c == java.util.concurrent.atomic.AtomicLong::class.java ||
            c == java.util.concurrent.atomic.AtomicBoolean::class.java || c == java.util.concurrent.atomic.AtomicReference::class.java)
            return Plan(Plan.ATOMIC, emptyArray(), IntArray(0))
        if (c.isHidden) {
            val fs = c.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
                .sortedBy { it.name.substringAfter('$').toIntOrNull() ?: Int.MAX_VALUE }
            if (fs.isEmpty()) return Plan(Plan.SHARE, emptyArray(), IntArray(0))
            val ct = c.declaredConstructors.singleOrNull() ?: error("DeepCopy: hidden class $c has ${c.declaredConstructors.size} constructors")
            require(ct.parameterCount == fs.size && fs.indices.all { ct.parameterTypes[it] == fs[it].type }) {
                "DeepCopy: hidden class $c: constructor ${ct.parameterTypes.toList()} vs fields ${fs.map { it.type }}" }
            ct.isAccessible = true
            fs.forEach { it.isAccessible = true }
            return Plan(Plan.HIDDEN, fs.toTypedArray(), IntArray(fs.size) { primCode(fs[it].type) }, ct)
        }
        if (singletonOf(c) != null) return Plan(Plan.SHARE, emptyArray(), IntArray(0))
        if (jdk(c)) {
            val ok = c.name.startsWith("java.util.") && !c.name.startsWith("java.util.concurrent") ||
                c == Object::class.java
            if (!ok) error("DeepCopy: no copy rule for ${c.name}")
        }
        val fs = ArrayList<Field>()
        var k: Class<*>? = c
        while (k != null && k != Object::class.java) {
            for (f in k.declaredFields) if (!Modifier.isStatic(f.modifiers)) {
                try { f.isAccessible = true } catch (e: RuntimeException) {
                    error("DeepCopy: can't open ${k.name}.${f.name} (run with --add-opens java.base/java.util=ALL-UNNAMED): $e")
                }
                fs += f
            }
            k = k.superclass
        }
        val hashed = java.util.HashMap::class.java.isAssignableFrom(c) || c == IdentityHashMap::class.java ||
            c == java.util.WeakHashMap::class.java || c == java.util.Hashtable::class.java
        return Plan(if (hashed) Plan.HASHED else Plan.GENERIC, fs.toTypedArray(), IntArray(fs.size) { primCode(fs[it].type) })
    }

    /** Hash codes of [k] survive a copy: it's shared, or its class hashes by value. */
    fun hashStable(k: Any?, shared: (Any) -> Boolean): Boolean {
        if (k == null || shared(k)) return true
        val c = k.javaClass
        if (plan(c).kind == Plan.SHARE) return true
        return c.getMethod("hashCode").declaringClass != Object::class.java
    }
}

/**
 * A deep copy of graphs, sharing [shared] (by identity) and everything immutable. One instance per fork: copies of
 * the same object through several roots ([copy] called more than once) are the same copy.
 */
class DeepCopy(private val shared: Set<Any> = java.util.Collections.newSetFromMap(IdentityHashMap())) {
    private val seen = IdentityHashMap<Any, Any>()
    private val todo = ArrayDeque<Any>()
    /** Objects copied (allocated), for the cost report. */
    val copied: Int get() = seen.size

    private fun isShared(o: Any): Boolean = o in shared

    @Suppress("UNCHECKED_CAST")
    fun <T> copy(root: T): T {
        val r = map(root)
        while (todo.isNotEmpty()) fill(todo.removeLast())
        return r as T
    }

    private fun map(o: Any?): Any? {
        if (o == null) return null
        seen[o]?.let { return it }
        if (isShared(o)) return o
        val c = o.javaClass
        // empty arrays can't change: shared (ArrayList tells its default empty array by identity)
        if (c.isArray && java.lang.reflect.Array.getLength(o) == 0) return o
        val p = Reflect.plan(c)
        return when (p.kind) {
            Plan.SHARE -> o
            Plan.PRIM_ARRAY -> cloneArray(o).also { seen[o] = it }
            Plan.OBJ_ARRAY -> java.lang.reflect.Array.newInstance(c.componentType, java.lang.reflect.Array.getLength(o)).also { seen[o] = it; todo.addLast(o) }
            Plan.HIDDEN -> {
                val args = Array(p.fields.size) { map(p.fields[it].get(o)) }
                seen[o]?.let { return it }
                p.ctor!!.newInstance(*args).also { seen[o] = it }
            }
            Plan.ATOMIC -> when (o) {
                is java.util.concurrent.atomic.AtomicInteger -> java.util.concurrent.atomic.AtomicInteger(o.get())
                is java.util.concurrent.atomic.AtomicLong -> java.util.concurrent.atomic.AtomicLong(o.get())
                is java.util.concurrent.atomic.AtomicBoolean -> java.util.concurrent.atomic.AtomicBoolean(o.get())
                else -> java.util.concurrent.atomic.AtomicReference(map((o as java.util.concurrent.atomic.AtomicReference<*>).get()))
            }.also { seen[o] = it }
            Plan.HASHED -> {
                if (structural(o)) Reflect.alloc(c).also { seen[o] = it; todo.addLast(o) }
                else rebuildEmpty(o).also { seen[o] = it; todo.addLast(o) }
            }
            else -> Reflect.alloc(c).also { seen[o] = it; todo.addLast(o) }
        }
    }

    /** A hashed collection copied field by field: its keys keep their hash codes. */
    private fun structural(o: Any): Boolean = when (o) {
        is IdentityHashMap<*, *> -> o.keys.all { it == null || isShared(it) || Reflect.plan(it.javaClass).kind == Plan.SHARE }
        is Map<*, *> -> o.keys.all { Reflect.hashStable(it, ::isShared) }
        else -> false
    }

    private fun rebuildEmpty(o: Any): Any = when (o) {
        is java.util.LinkedHashMap<*, *> -> {
            val f = java.util.LinkedHashMap::class.java.getDeclaredField("accessOrder").also { it.isAccessible = true }
            require(!f.getBoolean(o)) { "DeepCopy: access-ordered LinkedHashMap" }
            java.util.LinkedHashMap<Any?, Any?>(capacity(o), 0.75f)
        }
        is java.util.HashMap<*, *> -> { require(o.javaClass == java.util.HashMap::class.java) { "DeepCopy: ${o.javaClass}" }; java.util.HashMap<Any?, Any?>(capacity(o)) }
        is IdentityHashMap<*, *> -> IdentityHashMap<Any?, Any?>(o.size)
        else -> error("DeepCopy: can't rebuild ${o.javaClass.name}")
    }

    private fun capacity(m: Map<*, *>): Int {
        val f = java.util.HashMap::class.java.getDeclaredField("table").also { it.isAccessible = true }
        val t = f.get(m) as Array<*>?
        return t?.size ?: 16
    }

    private fun cloneArray(o: Any): Any = when (o) {
        is FloatArray -> o.clone(); is IntArray -> o.clone(); is BooleanArray -> o.clone(); is DoubleArray -> o.clone()
        is LongArray -> o.clone(); is ByteArray -> o.clone(); is ShortArray -> o.clone(); is CharArray -> o.clone()
        else -> error("DeepCopy: array ${o.javaClass}")
    }

    @Suppress("UNCHECKED_CAST")
    private fun fill(o: Any) {
        val dst = seen[o]!!
        val c = o.javaClass
        val p = Reflect.plan(c)
        if (p.kind == Plan.OBJ_ARRAY) {
            val src = o as Array<Any?>; val d = dst as Array<Any?>
            for (i in src.indices) d[i] = map(src[i])
            return
        }
        if (p.kind == Plan.HASHED && !structural(o)) {
            val d = dst as MutableMap<Any?, Any?>
            for ((k, v) in o as Map<*, *>) d[map(k)] = map(v)
            return
        }
        val fs = p.fields; val pr = p.prim
        for (i in fs.indices) {
            val f = fs[i]
            when (pr[i]) {
                0 -> f.set(dst, map(f.get(o)))
                1 -> f.setBoolean(dst, f.getBoolean(o))
                2 -> f.setByte(dst, f.getByte(o))
                3 -> f.setChar(dst, f.getChar(o))
                4 -> f.setShort(dst, f.getShort(o))
                5 -> f.setInt(dst, f.getInt(o))
                6 -> f.setLong(dst, f.getLong(o))
                7 -> f.setFloat(dst, f.getFloat(o))
                else -> f.setDouble(dst, f.getDouble(o))
            }
        }
    }

    companion object {
        /** Every object reachable from [roots] (the shared set of a fork: the snapshot's graph). */
        fun reachable(vararg roots: Any?): MutableSet<Any> {
            val out = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            val stack = ArrayDeque<Any>()
            for (r in roots) if (r != null) stack.addLast(r)
            while (stack.isNotEmpty()) {
                val o = stack.removeLast()
                if (!out.add(o)) continue
                val c = o.javaClass
                if (c.isArray) {
                    if (!c.componentType.isPrimitive) for (e in o as Array<*>) if (e != null) stack.addLast(e)
                    continue
                }
                val p = runCatching { Reflect.plan(c) }.getOrNull() ?: continue
                when (p.kind) {
                    Plan.SHARE, Plan.PRIM_ARRAY, Plan.ATOMIC -> {}
                    else -> for (f in p.fields) if (!f.type.isPrimitive) f.get(o)?.let { stack.addLast(it) }
                }
                // a concurrent map (a snapshot cache): its values through the API
                if (o is ConcurrentHashMap<*, *>) for ((k, v) in o) { if (k != null) stack.addLast(k); if (v != null) stack.addLast(v) }
            }
            return out
        }
    }
}

/**
 * Structural equality of two graphs (the fork's proof): same classes, primitive fields and arrays bit for bit, the
 * same sharing (an object of one graph always meets the same object of the other), shared objects the same object.
 * Hashed collections keyed by identity are compared by size and, key by key, through the correspondence already met.
 * Returns the first difference's path, or null when equal.
 */
class GraphCompare(private val maxDiffs: Int = 20) {
    private companion object { val VIEWS = setOf("keySet", "values", "entrySet", "navigableKeySet", "descendingMap") }
    private val corr = IdentityHashMap<Any, Any>()
    val diffs = ArrayList<String>()

    fun diff(a: Any?, b: Any?): List<String> {
        val stack = ArrayDeque<Triple<Any?, Any?, String>>()
        stack.addLast(Triple(a, b, "root"))
        while (stack.isNotEmpty() && diffs.size < maxDiffs) {
            val (x, y, path) = stack.removeLast()
            if (x === y) continue
            if (x == null || y == null) { diffs += "$path: ${x?.javaClass?.simpleName} vs ${y?.javaClass?.simpleName}"; continue }
            if (x.javaClass != y.javaClass) { diffs += "$path: class ${x.javaClass.name} vs ${y.javaClass.name}"; continue }
            corr[x]?.let { if (it !== y) diffs += "$path: sharing differs"; continue }
            corr[x] = y
            val c = x.javaClass
            if (c.isArray) {
                when (x) {
                    is FloatArray -> { val yy = y as FloatArray; if (x.size != yy.size) diffs += "$path: size" else
                        for (i in x.indices) if (java.lang.Float.floatToRawIntBits(x[i]) != java.lang.Float.floatToRawIntBits(yy[i])) { diffs += "$path[$i]: ${x[i]} vs ${yy[i]}"; break } }
                    is DoubleArray -> { val yy = y as DoubleArray; if (x.size != yy.size) diffs += "$path: size" else
                        for (i in x.indices) if (java.lang.Double.doubleToRawLongBits(x[i]) != java.lang.Double.doubleToRawLongBits(yy[i])) { diffs += "$path[$i]: ${x[i]} vs ${yy[i]}"; break } }
                    is IntArray -> if (!x.contentEquals(y as IntArray)) diffs += "$path: ints differ"
                    is BooleanArray -> if (!x.contentEquals(y as BooleanArray)) diffs += "$path: booleans differ"
                    is LongArray -> if (!x.contentEquals(y as LongArray)) diffs += "$path: longs differ"
                    is ByteArray -> if (!x.contentEquals(y as ByteArray)) diffs += "$path: bytes differ"
                    is ShortArray -> if (!x.contentEquals(y as ShortArray)) diffs += "$path: shorts differ"
                    is CharArray -> if (!x.contentEquals(y as CharArray)) diffs += "$path: chars differ"
                    else -> { val xa = x as Array<*>; val ya = y as Array<*>
                        if (xa.size != ya.size) diffs += "$path: size ${xa.size} vs ${ya.size}"
                        else for (i in xa.indices.reversed()) stack.addLast(Triple(xa[i], ya[i], "$path[$i]")) }
                }
                continue
            }
            val p = Reflect.plan(c)
            when (p.kind) {
                Plan.SHARE -> if (x != y) diffs += "$path: $x vs $y"
                Plan.ATOMIC -> if (x.toString() != y.toString()) diffs += "$path: $x vs $y"
                else -> {
                    if (x is IdentityHashMap<*, *> || (p.kind == Plan.HASHED && x is Map<*, *> && x.keys.any { !Reflect.hashStable(it) { false } && corr[it] == null && it !is String })) {
                        val xm = x as Map<*, *>; val ym = y as Map<*, *>
                        if (xm.size != ym.size) { diffs += "$path: map size ${xm.size} vs ${ym.size}"; continue }
                        for ((k, v) in xm) {
                            val kb = corr[k ?: continue] ?: if (k is String || Reflect.plan(k.javaClass).kind == Plan.SHARE) k else continue
                            if (!ym.containsKey(kb)) { diffs += "$path: key $k missing"; continue }
                            stack.addLast(Triple(v, ym[kb], "$path{$k}"))
                        }
                        continue
                    }
                    for (i in p.fields.indices.reversed()) {
                        val f = p.fields[i]
                        // java.util's cached views (made on first use, by this comparison too): not state
                        if (f.declaringClass.name.startsWith("java.util.") && f.name in VIEWS) continue
                        val pc = p.prim[i]
                        if (pc == 0) stack.addLast(Triple(f.get(x), f.get(y), "$path.${f.name}"))
                        else {
                            val same = when (pc) {
                                7 -> java.lang.Float.floatToRawIntBits(f.getFloat(x)) == java.lang.Float.floatToRawIntBits(f.getFloat(y))
                                8 -> java.lang.Double.doubleToRawLongBits(f.getDouble(x)) == java.lang.Double.doubleToRawLongBits(f.getDouble(y))
                                else -> f.get(x) == f.get(y)
                            }
                            if (!same) diffs += "$path.${f.name}: ${f.get(x)} vs ${f.get(y)}"
                        }
                    }
                }
            }
        }
        return diffs
    }
}
