"""APK 结构盘点：条目分布、dex / so / assets、加固特征命中。"""
import json
import os
import re
import sys
import zipfile
from collections import Counter

PACKER_SIGNS = {
    "360 jiagu": [r"libjiagu.*\.so$", r"assets/libjiagu", r"com/stub/StubApp"],
    "tencent legu": [r"libshella.*\.so$", r"libshellx.*\.so$", r"libtup\.so$", r"com/tencent/StubShell"],
    "ali mobisec": [r"libmobisec.*\.so$", r"com/ali/mobisecenhance"],
    "bangcle": [r"libsecexe\.so$", r"libsecmain\.so$", r"libDexHelper\.so$", r"com/secneo/apkwrapper"],
    "ijiami": [r"libexec\.so$", r"libexecmain\.so$", r"com/shell/SuperApplication"],
    "nagain": [r"libchaosvmp\.so$", r"libddog\.so$", r"libfdog\.so$", r"libnagain"],
    "netease yidun": [r"libnesec.*\.so$", r"com/netease/nis/wrapper"],
    "kiwisec": [r"libkwscmm\.so$", r"libkwscr\.so$", r"libkwslinker"],
    "dingxiang": [r"libdingx.*\.so$", r"com/dingxiang"],
    "tencent yusecurity": [r"libyusdk.*\.so$", r"com/tencent/yusdk"],
    "baidu protect": [r"libbaiduprotect.*\.so$"],
    "vmprotect-like vm": [r"libvmprotect", r"libvmp"],
}

KEY_SO = re.compile(
    r"(xposed|lspd|lsposed|riru|zygisk|magisk|frida|detect|guard|safe|protect|anti|sec|shield|hook|root|emu|vmp|jiagu|shell)",
    re.I,
)


def scan(apk):
    with zipfile.ZipFile(apk) as z:
        infos = z.infolist()
    names = [i.filename for i in infos]
    size = sum(i.file_size for i in infos)

    dexes = sorted(
        ((n, i.file_size) for n, i in zip(names, infos) if re.fullmatch(r"classes\d*\.dex", n)),
        key=lambda x: x[0],
    )
    libs = sorted((n, i.file_size) for n, i in zip(names, infos) if n.startswith("lib/"))
    assets = [n for n in names if n.startswith("assets/") and not n.endswith("/")]
    asset_ext = Counter(os.path.splitext(n)[1].lower() or "<none>" for n in assets)

    packers = {}
    for label, pats in PACKER_SIGNS.items():
        hits = []
        for pat in pats:
            rx = re.compile(pat)
            hits += [n for n in names if rx.search(n)]
        hits += [n for n in names if re.search(pats[0], n) and n not in hits]
        if hits:
            packers[label] = sorted(set(hits))[:10]

    interesting_so = [n for n, _ in libs if KEY_SO.search(os.path.basename(n))]
    interesting_assets = [n for n in assets if KEY_SO.search(os.path.basename(n))]

    return {
        "apk": apk,
        "entries": len(names),
        "uncompressed_bytes": size,
        "dex": dexes,
        "libs": [(n, s) for n, s in libs],
        "assets_total": len(assets),
        "assets_ext": asset_ext.most_common(12),
        "packers": packers,
        "interesting_so": interesting_so,
        "interesting_assets": interesting_assets[:40],
        "top_dirs": Counter(n.split("/")[0] for n in names).most_common(12),
    }


if __name__ == "__main__":
    out = []
    for apk in sys.argv[1:]:
        r = scan(apk)
        out.append(r)
        print("=" * 100)
        print(apk)
        print(f"entries={r['entries']}  uncompressed={r['uncompressed_bytes']/1024/1024:.1f} MB")
        print(f"top dirs: {r['top_dirs']}")
        print(f"dex: {r['dex']}")
        print(f"packers: {json.dumps(r['packers'], ensure_ascii=False, indent=2)}")
        print(f"lib count={len(r['libs'])}")
        for n, s in r["libs"]:
            print(f"   {s/1024:10.1f} KB  {n}")
        print(f"assets={r['assets_total']} ext={r['assets_ext']}")
        print(f"interesting so: {r['interesting_so']}")
        print(f"interesting assets: {r['interesting_assets']}")
    with open("build/apk-analysis/inventory.json", "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
