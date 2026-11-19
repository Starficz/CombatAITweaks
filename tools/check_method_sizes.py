"""Guard: no method of CAT's pure code (sim, config, plan) over LIMIT bytes of bytecode. HotSpot doesn't JIT-compile
methods over 8,000 bytes (HugeMethodLimit; DontCompileHugeMethods is on in the game), and VanillaSim.run ran
interpreted until n67's split made the sim 3.3x faster (docs/v3.5-refactor-plan.md section 3). LIMIT leaves headroom.

    python tools/check_method_sizes.py <classes dir>     exit 0: all under; 1: the methods over (listed)

Run by test/run-unit-tests.ps1 on its build. Reads the class files directly (no javap).
"""
import os
import struct
import sys

LIMIT = 6000
PREFIX = os.path.join("org", "starficz", "combataitweaks")


def methods(path):
    d = open(path, "rb").read()
    p = 8
    n = struct.unpack_from(">H", d, p)[0]; p += 2
    utf = {}
    i = 1
    while i < n:
        tag = d[p]; p += 1
        if tag == 1:
            ln = struct.unpack_from(">H", d, p)[0]
            utf[i] = d[p + 2:p + 2 + ln].decode("utf-8", "replace"); p += 2 + ln
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
            p += 4
        elif tag in (5, 6):
            p += 8; i += 1
        elif tag in (7, 8, 16, 19, 20):
            p += 2
        elif tag == 15:
            p += 3
        else:
            raise ValueError(f"{path}: constant tag {tag}")
        i += 1
    p += 6
    ni = struct.unpack_from(">H", d, p)[0]; p += 2 + 2 * ni

    def members():
        nonlocal p
        cnt = struct.unpack_from(">H", d, p)[0]; p += 2
        for _ in range(cnt):
            _, name, _desc, na = struct.unpack_from(">HHHH", d, p); p += 8
            code = None
            for _ in range(na):
                an, al = struct.unpack_from(">HI", d, p)
                if utf.get(an) == "Code":
                    code = struct.unpack_from(">I", d, p + 6 + 4)[0]
                p += 6 + al
            yield utf.get(name, "?"), code

    list(members())  # fields
    return [(nm, c) for nm, c in members() if c is not None]


root = sys.argv[1]
over, biggest = [], (0, "")
for dp, _, fs in os.walk(os.path.join(root, PREFIX)):
    for f in fs:
        if not f.endswith(".class"):
            continue
        for name, size in methods(os.path.join(dp, f)):
            where = os.path.relpath(os.path.join(dp, f), root).replace(os.sep, ".")[:-6] + "." + name
            if size > biggest[0]:
                biggest = (size, where)
            if size > LIMIT:
                over.append((size, where))
if over:
    print(f"METHOD SIZES: over {LIMIT} bytes of bytecode (split them; the JIT skips methods over 8,000):")
    for s, w in sorted(over, reverse=True):
        print(f"  {s:6d}  {w}")
    sys.exit(1)
print(f"METHOD SIZES: ok (largest {biggest[0]} bytes: {biggest[1]})")
