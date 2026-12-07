"""在 dex / so 里按关键字搜「反注入 / 反 root / 反模拟位置」证据。

dex 走真正的字符串池解析（string_ids + MUTF-8），so 走原始字节扫描（ASCII + 上下文）。
"""
import json
import re
import struct
import sys
import zipfile

CATEGORIES = {
    "xposed": [r"xposed", r"lsposed", r"lspd", r"edxposed", r"riru", r"zygisk", r"shamiko"],
    "hook-fw": [r"frida", r"substrate", r"pine", r"sandhook", r"yahfa", r"epic", r"dobby", r"shadowhook", r"inline.?hook", r"gadget"],
    "root": [r"magisk", r"kernelsu", r"ksud", r"supersu", r"superuser", r"busybox", r"/system/xbin", r"/system/bin/su", r"which su", r"rooted", r"isroot", r"rootbeer"],
    "mock-location": [r"mock_location", r"isfrommockprovider", r"ismock", r"setmock", r"allow_mock", r"mock.?provider", r"模拟位置", r"虚拟定位"],
    "props": [r"test-keys", r"ro\.debuggable", r"ro\.secure", r"ro\.build\.tags", r"ro\.kernel\.qemu"],
    "proc": [r"tracerpid", r"ptrace", r"/proc/self/maps", r"/proc/self/status", r"/proc/self/cmdline", r"/proc/net"],
    "emulator": [r"emulator", r"goldfish", r"ranchu", r"qemu", r"genymotion", r"virtualbox", r"bluestacks", r"nox"],
    "integrity": [r"safetynet", r"integrity", r"attest", r"jailbreak", r"jailbroken"],
    "cn-words": [r"检测", r"调试器", r"破解", r"外挂", r"多开", r"分身", r"注入"],
    "netease-sdk": [r"com/netease/nis", r"com\.netease\.nis", r"nis\.basesdk", r"yidun"],
    "tencent-sdk": [r"com/tencent/qsec", r"mmandk", r"xnet", r"bugly", r"soter"],
}

COMPILED = {k: [re.compile(p, re.I) for p in v] for k, v in CATEGORIES.items()}


def dex_strings(data):
    """解析 dex 字符串池，返回 MUTF-8 解码后的字符串迭代器。"""
    if len(data) < 0x70 or not data.startswith(b"dex\n"):
        return
    string_ids_size, string_ids_off = struct.unpack_from("<II", data, 0x38)
    if string_ids_off == 0 or string_ids_size == 0:
        return
    if string_ids_off + 4 * string_ids_size > len(data):
        return
    for i in range(string_ids_size):
        off = struct.unpack_from("<I", data, string_ids_off + 4 * i)[0]
        if off >= len(data):
            continue
        p = off
        # ULEB128 utf16 size
        while p < len(data) and data[p] & 0x80:
            p += 1
        p += 1
        end = data.find(b"\x00", p)
        if end < 0:
            continue
        raw = data[p:end]
        try:
            yield raw.replace(b"\xc0\x80", b"\x00").decode("utf-8", "replace")
        except Exception:
            continue


def printable_runs(data, min_len=5):
    rx = re.compile(rb"[ -~]{%d,}" % min_len)
    for m in rx.finditer(data):
        yield m.start(), m.group().decode("ascii", "replace")


def scan_apk(apk):
    result = {"apk": apk, "dex": {}, "so": {}}
    with zipfile.ZipFile(apk) as z:
        for info in z.infolist():
            name = info.filename
            low = name.lower()
            if not (re.fullmatch(r"classes\d*\.dex", name) or low.endswith(".so")):
                continue
            data = z.read(name)
            hits = {k: [] for k in CATEGORIES}
            if name.endswith(".dex"):
                for s in dex_strings(data):
                    for cat, rxs in COMPILED.items():
                        for rx in rxs:
                            if rx.search(s):
                                if len(hits[cat]) < 80:
                                    hits[cat].append(s)
                                break
            else:
                for off, text in printable_runs(data):
                    for cat, rxs in COMPILED.items():
                        for rx in rxs:
                            if rx.search(text):
                                if len(hits[cat]) < 40:
                                    hits[cat].append(text[:120])
                                break
            keep = {k: v for k, v in hits.items() if v}
            if keep:
                key = name
                (result["dex"] if name.endswith(".dex") else result["so"])[key] = keep
    return result


if __name__ == "__main__":
    out = []
    for apk in sys.argv[1:]:
        r = scan_apk(apk)
        out.append(r)
        print("=" * 100)
        print(apk)
        for kind in ("dex", "so"):
            for name, cats in r[kind].items():
                print(f"\n-- {name}")
                for cat, samples in cats.items():
                    print(f"   [{cat}] {len(samples)} hits")
                    for s in samples[:6]:
                        print(f"      {s[:150]}")
    with open("build/apk-analysis/strings.json", "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=1)
