"""看某个 .so 的可读字符串（可过滤）。用法：python so_strings.py <apk> <entry> [filter-regex]"""
import re
import sys
import zipfile

DEFAULT_FILTER = r"(?i)(xposed|lspd|magisk|kernelsu|frida|magisk|root|su\b|hook|emulator|qemu|mock|detect|ptrace|/proc|debug|tracerpid|shadowhook|inline)"

apk, entry = sys.argv[1], sys.argv[2]
flt = sys.argv[3] if len(sys.argv) > 3 else DEFAULT_FILTER
rx = re.compile(flt)

with zipfile.ZipFile(apk) as z:
    data = z.read(entry)

runs = [m.group().decode("ascii", "replace") for m in re.finditer(rb"[ -~]{5,}", data)]
hits = [r for r in runs if rx.search(r)]

print(f"### {entry}: {len(data)/1024:.1f} KB, runs={len(runs)}, unique={len(set(runs))}, hits={len(hits)}")
seen = set()
for r in hits:
    if r in seen:
        continue
    seen.add(r)
    print("   ", r[:160])
