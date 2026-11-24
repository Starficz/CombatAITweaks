package livecheck;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.ShipAIPlugin;
import com.fs.starfarer.api.combat.ShipAPI;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * TEST ONLY: reads vanilla ship-AI internals for the battle trace, so the sim's ports of vanilla rules can be checked
 * against the game's own values (the user, 2026-11-18: obfuscated names are fine for testing, as long as the code
 * sits on a separate path and is never switched on in a release mod). This class is in the smoke check mod, which only
 * the test harness loads; the local dev mod (cat_devtools, .devtools/catdev) offers the empty hook ({@code org.starficz.catdev.TraceRecorder.extraShipFields}); CAT itself has none.
 *
 * <p>Read by reflection through method handles (the game blocks {@code java.lang.reflect} references in mod code), by
 * member names seen on <b>Starsector 0.98.5a-RC7, Windows</b>. Obfuscated names change between builds and platforms:
 * after a game update a missing member turns the probe off (one log line) and the trace simply lacks the field.
 *
 * <p>Fields written (trace key {@code va}, per ship record):
 * <ul>
 *   <li>{@code tt}: the threat evaluator's threat total ({@code BasicShipAI.threatEvalAI}, obfuscated class
 *       {@code O0OOO...} on RC7; its no-arg float method {@code ô00000()} = sum / norm). docs/vanilla-ai/systems.md
 *       header: highThreat = tt &gt; 0.5 k (the displacer's defensive hop, DO_NOT_VENT), someThreat = tt &gt; 0.1 k.</li>
 *   <li>{@code k}: that evaluator's {@code 2 + bravery} (float field named {@code float} on RC7; 7 by default).</li>
 * </ul>
 */
final class VanillaProbes {
    private VanillaProbes() {}

    /** BasicShipAI's evaluator field: a readable name (inferred-stable), its type obfuscated. */
    private static final String THREAT_FIELD = "threatEvalAI";
    /** RC7 Windows: the evaluator's threat total, {@code public float ô00000()}. */
    private static final String THREAT_TOTAL = "ô00000";
    /** RC7 Windows: the evaluator's {@code 2 + bravery}, {@code float} field named "float". */
    private static final String THREAT_K = "float";

    private static boolean off = false;
    private static MethodHandle getDeclaredField, fieldSetAccessible, fieldGet;
    private static MethodHandle getDeclaredMethod, methodSetAccessible, methodInvoke;
    /** Per AI class: the evaluator field (a java.lang.reflect.Field, held as Object), or a miss marker. */
    private static final Map<Class<?>, Object> threatFieldOf = new HashMap<>();
    private static final Map<Class<?>, Object[]> evaluatorMembers = new HashMap<>();
    private static final Object MISS = new Object();

    private static void init() throws Throwable {
        if (getDeclaredField != null) return;
        MethodHandles.Lookup l = MethodHandles.lookup();
        Class<?> field = Class.forName("java.lang.reflect.Field", false, Class.class.getClassLoader());
        Class<?> method = Class.forName("java.lang.reflect.Method", false, Class.class.getClassLoader());
        getDeclaredField = l.findVirtual(Class.class, "getDeclaredField", MethodType.methodType(field, String.class));
        fieldSetAccessible = l.findVirtual(field, "setAccessible", MethodType.methodType(void.class, boolean.class));
        fieldGet = l.findVirtual(field, "get", MethodType.methodType(Object.class, Object.class));
        getDeclaredMethod = l.findVirtual(Class.class, "getDeclaredMethod", MethodType.methodType(method, String.class, Class[].class));
        methodSetAccessible = l.findVirtual(method, "setAccessible", MethodType.methodType(void.class, boolean.class));
        methodInvoke = l.findVirtual(method, "invoke", MethodType.methodType(Object.class, Object.class, Object[].class));
    }

    /** The declared field [name] on [c] or a superclass, accessible; null when absent. */
    private static Object field(Class<?> c, String name) throws Throwable {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Object f = getDeclaredField.invoke(k, name);
                fieldSetAccessible.invoke(f, true);
                return f;
            } catch (NoSuchFieldException e) {
                // next superclass
            }
        }
        return null;
    }

    private static Object method(Class<?> c, String name) throws Throwable {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Object m = getDeclaredMethod.invoke(k, name, new Class<?>[0]);
                methodSetAccessible.invoke(m, true);
                return m;
            } catch (NoSuchMethodException e) {
                // next superclass
            }
        }
        return null;
    }

    /** The {@code va} JSON object for [ship], or null (no vanilla AI, or the probe is off). */
    static String probe(ShipAPI ship) {
        if (off || ship == null || ship.isFighter()) return null;
        ShipAIPlugin ai = ship.getShipAI();
        if (ai == null) return null;
        try {
            init();
            Object tf = threatFieldOf.get(ai.getClass());
            if (tf == null) {
                tf = field(ai.getClass(), THREAT_FIELD);
                threatFieldOf.put(ai.getClass(), tf == null ? MISS : tf);
                if (tf == null) return null;   // not a BasicShipAI (another mod's AI): nothing to read
            }
            if (tf == MISS) return null;
            Object ev = fieldGet.invoke(tf, ai);
            if (ev == null) return null;
            Object[] m = evaluatorMembers.get(ev.getClass());
            if (m == null) {
                Object total = method(ev.getClass(), THREAT_TOTAL);
                Object k = field(ev.getClass(), THREAT_K);
                if (total == null || k == null) throw new IllegalStateException("threat evaluator members not found on "
                    + ev.getClass().getName() + " (names are from 0.98.5a-RC7 Windows; game updated?)");
                m = new Object[]{total, k};
                evaluatorMembers.put(ev.getClass(), m);
            }
            float tt = (Float) methodInvoke.invoke(m[0], ev, new Object[0]);
            float k = (Float) fieldGet.invoke(m[1], ev);
            return String.format(Locale.ROOT, "{\"tt\":%.2f,\"k\":%.1f}", tt, k);
        } catch (Throwable e) {
            off = true;
            Global.getLogger(VanillaProbes.class).warn("CAT check: vanilla AI probe off: " + e);
            return null;
        }
    }
}
