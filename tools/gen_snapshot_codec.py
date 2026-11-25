"""Generates tools/codec/SnapshotCodec.kt: JSON encode/decode for the sim's input classes (src/.../sim),
read from their Kotlin constructors (every parameter a public val). Rerun after changing any of those classes:

    python tools/gen_snapshot_codec.py
"""
import glob
import os
import re

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "src", "org", "starficz", "combataitweaks", "sim")
# not shipped (tools/codec: the dev mod's trace recorder, the replay and the unit tests compile it)
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "codec", "SnapshotCodec.kt")

CLASSES = ["SimShip", "SystemInfo", "AttackPlan", "BackOffTraits", "SimParams", "DamageInputs", "SimShooter", "SimWeapon", "WeaponBoost",
           "ShooterSystem", "MissileInfo", "MirvInfo", "SubmunitionInfo", "DemInfo", "SystemThreat", "IdleWeapon", "InFlightShot",
           "InFlightMissile", "InFlightFlare", "ArmorInfo", "Bonus", "DefenseSystem", "ShipFit", "SimDefense", "DamageRules", "PointDefense", "PdWeapon",
           "VanillaInfo", "WeaponInfo", "PhaseInfo", "BayInfo", "Obstacle", "TravelDriveInfo", "BurnAiState", "ObjectiveInfo", "StrafeState",
           "StatHistoryState", "CollisionAvoidState"]
# Older snapshots that lack a field: a computed fallback (comment lines, Kotlin expression over `o`) instead of the
# constructor's literal default.
FALLBACKS = {
    ("SimWeapon", "lessVsShields"): (
        ["older snapshots (n63 and before): the IR Autolance, the one vanilla beam with the hint (a fragmentation",
         "burst beam with regenerating ammo)"],
        'o.s("mode") == "BURST_BEAM" && o.s("kind") == "FRAGMENTATION" && o.f("ammoPerSecond") > 0f'),
}

ENUMS = ["DamageKind", "Delivery", "FireMode", "WeaponPhase", "DemState", "ShieldKind", "HullClass", "WeaponClass",
         "WeaponSize", "WeaponKind"]


def split_top(body):
    out, depth, cur = [], 0, ""
    for c in body:
        if c in "(<":
            depth += 1
        if c in ")>":
            depth -= 1
        if c == "," and depth == 0:
            out.append(cur)
            cur = ""
        else:
            cur += c
    if cur.strip():
        out.append(cur)
    return out


def constructors():
    src = {f: open(f, encoding="utf-8").read() for f in glob.glob(os.path.join(ROOT, "**", "*.kt"), recursive=True)}
    found = {}
    for f, s in src.items():
        for m in re.finditer(r"^(?:data )?class (\w+)\s*\(", s, re.M):
            name = m.group(1)
            if name not in CLASSES:
                continue
            i, depth = m.end(), 1
            while depth:
                depth += (s[i] == "(") - (s[i] == ")")
                i += 1
            body = re.sub(r"/\*.*?\*/", "", s[m.end():i - 1], flags=re.S)
            body = re.sub(r"//[^\n]*", "", body)
            params = []
            for p in split_top(body):
                p = " ".join(p.split())
                mm = re.match(r"(?:@\S+ )?(private |internal )?(val|var) (\w+): ([^=]+?)(?: = (.*))?$", p)
                if not mm or mm.group(1):
                    raise SystemExit(f"{name}: not a public val parameter: {p}")
                default = (mm.group(5) or "").strip()
                # a literal default is used when an older snapshot lacks the key (fields added later)
                if not re.match(r"^(true|false|null|\"\"|-?[\d.]+f?|emptyList\(\)|emptyMap\(\)|IntArray\(0\)|FloatArray\(0\)|[A-Z]\w*\.[A-Z_][\w]*|[A-Z][A-Z0-9_]+)$", default):
                    default = None
                params.append((mm.group(3), mm.group(4).strip(), default))
            found[name] = params
    missing = set(CLASSES) - set(found)
    if missing:
        raise SystemExit(f"classes not found: {missing}")
    return found


def enc(t, v):
    nullable = t.endswith("?")
    base = t[:-1] if nullable else t
    if nullable:
        return f"{v}.let {{ n -> if (n == null) w.nul() else {{ {enc(base, 'n')} }} }}"
    if base == "Float":
        return f"w.num({v})"
    if base == "Int":
        return f"w.int({v})"
    if base == "Boolean":
        return f"w.bool({v})"
    if base == "String":
        return f"w.str({v})"
    if base in ENUMS:
        return f"w.str({v}.name)"
    if base == "FloatArray":
        return f"w.floats({v})"
    if base == "IntArray":
        return f"w.ints({v})"
    m = re.match(r"List<(\w+)>$", base)
    if m:
        return f"run {{ w.beginArr(); for (e in {v}) {{ {enc(m.group(1), 'e')} }}; w.endArr() }}"
    m = re.match(r"Map<String, (\w+)>$", base)
    if m:
        return f"run {{ w.beginObj(); for ((k, e) in {v}) {{ w.key(k); {enc(m.group(1), 'e')} }}; w.endObj() }}"
    if base in CLASSES:
        return f"enc{base}(w, {v})"
    raise SystemExit(f"unsupported type {t}")


def dec(t, o, k):
    nullable = t.endswith("?")
    base = t[:-1] if nullable else t
    if nullable:
        return f"(if ({o}.isNull(\"{k}\")) null else {dec(base, o, k)})"
    if base == "Float":
        return f"{o}.f(\"{k}\")"
    if base == "Int":
        return f"{o}.i(\"{k}\")"
    if base == "Boolean":
        return f"{o}.b(\"{k}\")"
    if base == "String":
        return f"{o}.s(\"{k}\")"
    if base in ENUMS:
        return f"{base}.valueOf({o}.s(\"{k}\"))"
    if base == "FloatArray":
        return f"{o}.floats(\"{k}\")"
    if base == "IntArray":
        return f"{o}.ints(\"{k}\")"
    if base == "List<String>":
        return f"{o}.arr(\"{k}\").map {{ it as String }}"
    m = re.match(r"List<(\w+)>$", base)
    if m:
        return f"{o}.objs(\"{k}\").map {{ dec{m.group(1)}(it) }}"
    m = re.match(r"Map<String, (\w+)>$", base)
    if m:
        return (f"{o}.obj(\"{k}\").map.mapValues {{ (_, e) -> "
                f"dec{m.group(1)}(JObj(@Suppress(\"UNCHECKED_CAST\") (e as Map<String, Any?>))) }}")
    if base in CLASSES:
        return f"dec{base}({o}.obj(\"{k}\"))"
    raise SystemExit(f"unsupported type {t}")


def main():
    found = constructors()
    lines = [
        "package org.starficz.combataitweaks.sim.model",
        "",
        "import org.starficz.combataitweaks.sim.systems.*",
        "import org.starficz.combataitweaks.sim.weapons.*",
        "",
        "// GENERATED by tools/gen_snapshot_codec.py from the constructors of the sim's input classes. Do not edit;",
        "// rerun the generator after changing any of those classes. Pure: no game API.",
        "",
        "/** JSON encode/decode for the sim's input classes (snapshots, [Snapshot]). */",
        "object SnapshotCodec {",
    ]
    for name in CLASSES:
        params = found[name]
        lines.append(f"    fun enc{name}(w: JsonW, x: {name}) {{")
        lines.append("        w.beginObj()")
        for p, t, _ in params:
            lines.append(f"        w.key(\"{p}\"); {enc(t, 'x.' + p)}")
        lines.append("        w.endObj()")
        lines.append("    }")
        lines.append("")
        lines.append(f"    fun dec{name}(o: JObj): {name} = {name}(")
        for p, t, d in params:
            expr = dec(t, 'o', p)
            custom = FALLBACKS.get((name, p))
            if custom is not None:
                comment, fallback = custom
                lines.extend(f"        // {c}" for c in comment)
                lines.append(f"        {p} = if (o.has(\"{p}\")) {expr} else")
                lines.append(f"            {fallback},")
                continue
            if d is not None:
                expr = f"if (o.has(\"{p}\")) {expr} else {d}"
            lines.append(f"        {p} = {expr},")
        lines.append("    )")
        lines.append("")
    lines.append("}")
    open(OUT, "w", encoding="utf-8", newline="\n").write("\n".join(lines) + "\n")
    print(f"wrote {OUT}: {len(CLASSES)} classes")


main()
