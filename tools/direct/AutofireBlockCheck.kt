package org.starficz.combataitweaks.direct

// Offline check of the executor's autofire block (frame/DirectFrame.kt AutofireBlock) against the real game classes:
// no game runs. AutofireManagerV2 instances are made without their constructor (it needs a live engine), so the check
// can call the manager's per-frame method with no ship, no groups and no engine:
// 1. with its interval tracker forced to elapse and no block, the method goes past its interval test and fails on the
//    missing ship (it would have gone on to toggle groups);
// 2. after AutofireBlock.block (option A, the timer), the same call from the same forced tracker state returns
//    quietly: it never reaches the group loop, so no group can be toggled;
// 3. AutofireBlock.apply finds the manager inside an AttackAIModule (also made without its constructor) by its value;
// 4. option B's field (the group map) is the class's only Map, and swapped it reads back empty.
// The manager's method is found by shape (the class's only public method taking (float, ?, Vector2f) returning void).
// Usage: tools/direct/autofire-block-check.ps1 (builds the mod's classes and this file against the game jars).

import com.fs.starfarer.combat.ai.attack.AttackAIModule
import com.fs.starfarer.combat.ai.attack.AutofireManagerV2
import com.fs.starfarer.util.IntervalTracker
import org.starficz.combataitweaks.frame.AutofireBlock

private var failed = 0
private fun check(ok: Boolean, name: String, detail: String = "") {
    if (!ok) failed++
    println((if (ok) "ok    " else "FAIL  ") + name + if (!ok && detail.isNotEmpty()) "  -- $detail" else "")
}

private val unsafe: Any by lazy {
    val c = Class.forName("sun.misc.Unsafe")
    val f = c.getDeclaredField("theUnsafe"); f.isAccessible = true; f.get(null)
}

private fun <T> alloc(c: Class<T>): T {
    @Suppress("UNCHECKED_CAST")
    return unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, c) as T
}

private fun managerMethod(): java.lang.reflect.Method = AutofireManagerV2::class.java.declaredMethods.single { m ->
    java.lang.reflect.Modifier.isPublic(m.modifiers) && !java.lang.reflect.Modifier.isStatic(m.modifiers) &&
        m.returnType == Void.TYPE && m.parameterTypes.size == 3 && m.parameterTypes[0] == java.lang.Float.TYPE &&
        m.parameterTypes[2] == org.lwjgl.util.vector.Vector2f::class.java
}

private fun field(c: Class<*>, type: Class<*>): java.lang.reflect.Field =
    c.declaredFields.single { it.type == type }.also { it.isAccessible = true }

/** A manager whose tracker elapses on its next advance (forceIntervalElapsed), every other field empty. */
private fun armed(): AutofireManagerV2 {
    val m = alloc(AutofireManagerV2::class.java)
    val t = IntervalTracker(0.4f, 0.7f); t.forceIntervalElapsed()
    field(AutofireManagerV2::class.java, IntervalTracker::class.java).set(m, t)
    return m
}

/** Calls the manager's method; the exception it ended with (null: returned normally). */
private fun call(m: AutofireManagerV2): Throwable? = try {
    managerMethod().invoke(m, 0.016f, null, null); null
} catch (e: java.lang.reflect.InvocationTargetException) { e.targetException }

fun main() {
    val c = AutofireManagerV2::class.java
    check(c.declaredFields.count { it.type == IntervalTracker::class.java } == 1, "AutofireManagerV2 has exactly one IntervalTracker field (option A applies)")
    check(c.declaredFields.count { it.type == java.util.Map::class.java } == 1, "AutofireManagerV2 has exactly one Map field (option B's fallback)")
    val e1 = call(armed())
    check(e1 is NullPointerException, "unblocked, an elapsed interval runs the method past its interval test (fails on the missing ship)", "$e1")
    val m2 = armed()
    val way = AutofireBlock.block(m2)
    check(way == AutofireBlock.Way.TIMER, "AutofireBlock.block uses option A (the timer)", "$way")
    check(call(m2) == null, "blocked (A): the method returns before the group loop (nothing toggled)")
    check((0 until 1000).all { call(m2) == null }, "blocked (A): 1000 more frames all return before the group loop")
    val atk = alloc(AttackAIModule::class.java)
    val m3 = armed()
    val dField = AttackAIModule::class.java.declaredFields.single { it.type.isInterface && it.type.isAssignableFrom(c) }
    dField.isAccessible = true; dField.set(atk, m3)
    check(AutofireBlock.apply(atk) == AutofireBlock.Way.TIMER && call(m3) == null, "AutofireBlock.apply finds the manager in the attack module and blocks it")
    val m4 = armed()
    val mapField = field(c, java.util.Map::class.java)
    mapField.set(m4, java.util.LinkedHashMap<Any, Any>())
    check((mapField.get(m4) as Map<*, *>).isEmpty(), "option B: the manager's group map reads back empty (its loop has no group to toggle)")
    println(if (failed == 0) "AUTOFIRE BLOCK CHECK: ok" else "AUTOFIRE BLOCK CHECK: $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
