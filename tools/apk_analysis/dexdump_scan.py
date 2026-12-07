"""用官方 dexdump 反汇编 dex，按关键字定位「哪个类/方法」在做检测。

为什么不用自己写的指令扫描：dex 的 const-string 需要顺指令流解码，线性按 u2 扫会把
其他指令的字节当成 opcode（实测 90% 命中是垃圾）。dexdump 是 AOSP 的正解。

用法：python dexdump_scan.py <apk> <keyword-regex> [dex-filter-regex]
"""
import os
import re
import subprocess
import sys
import zipfile
from collections import defaultdict

DEXDUMP = r"C:\Users\12988\AppData\Local\Android\Sdk\build-tools\37.0.0\dexdump.exe"
WORK = r"build\apk-analysis\dex"


def scan_dex(path, rx):
    proc = subprocess.Popen(
        [DEXDUMP, "-d", path], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, errors="replace"
    )
    cur_class = ""
    cur_method = ""
    hits = []
    for line in proc.stdout:
        s = line.rstrip()
        if s.startswith("  Class descriptor  :"):
            cur_class = s.split(":", 1)[1].strip()
            cur_method = ""
            continue
        if s.strip().startswith("name          :"):
            cur_method = s.split(":", 1)[1].strip().strip("'")
            continue
        if rx.search(s):
            hits.append((cur_class, cur_method, s.strip()))
    proc.wait()
    return hits


def main(apk, pattern, dex_filter=None):
    rx = re.compile(pattern, re.I)
    dex_rx = re.compile(dex_filter) if dex_filter else None
    os.makedirs(WORK, exist_ok=True)
    order = ("classes.dex", "classes2.dex")
    with zipfile.ZipFile(apk) as z:
        names = [n for n in z.namelist() if re.fullmatch(r"classes\d*\.dex", n)]
        names.sort(key=lambda n: (0, int(n[7:-4])) if n != "classes.dex" else (-1, 0))
        for name in names:
            if dex_rx and not dex_rx.search(name):
                continue
            target = os.path.join(WORK, name)
            if not os.path.exists(target):
                with open(target, "wb") as f:
                    f.write(z.read(name))
            hits = scan_dex(target, rx)
            if not hits:
                continue
            by_class = defaultdict(list)
            for cls, meth, line in hits:
                by_class[(cls, meth)].append(line)
            print(f"\n===== {name}: {len(by_class)} 个方法命中 =====")
            for (cls, meth), lines in list(by_class.items())[:40]:
                print(f"  {cls}#{meth}")
                for line in lines[:4]:
                    print(f"      {line[:170]}")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else None)
