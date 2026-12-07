"""用 frida 做运行时分析：spawn 目标、加载脚本、收集事件。

用法：
  python frida_run.py trace <pkg> [duration]
  python frida_run.py dexscan <pkg> [duration]
  python frida_run.py both <pkg> [duration]
"""
import sys
import time

import frida

HERE = "tools/apk_analysis"


def load(name):
    with open(f"{HERE}/{name}", "r", encoding="utf-8") as f:
        return f.read()


def main():
    mode = sys.argv[1]
    pkg = sys.argv[2]
    duration = float(sys.argv[3]) if len(sys.argv) > 3 else 20.0

    device = frida.get_usb_device(timeout=10)
    print(f"device: {device}")

    attach_only = mode.endswith("-attach")
    if attach_only:
        mode = mode[: -len("-attach")]
        target = None
        for _ in range(30):
            for p in device.enumerate_processes():
                if p.name == pkg or p.name.startswith(pkg.split(".")[-1]):
                    target = p
                    break
            if target:
                break
            time.sleep(0.5)
        if target is None:
            raise SystemExit(f"process {pkg} not found")
        pid = target.pid
        print(f"attached to {target.name} pid={pid}")
        session = device.attach(pid)
    else:
        pid = device.spawn([pkg])
        print(f"spawned {pkg} pid={pid}")
        session = device.attach(pid)

    events = []

    def on_message(message, data):
        if message["type"] == "send":
            payload = message["payload"]
            events.append(payload)
            if payload.get("kind") in ("dex", "dex-done", "dex-error", "ready"):
                print(f"[{payload.get('kind')}] {payload.get('text')}", flush=True)
        elif message["type"] == "error":
            print(f"[script-error] {message.get('stack')}", flush=True)

    scripts = []
    if mode in ("trace", "both"):
        s = session.create_script(load("frida_trace.js"))
        s.on("message", on_message)
        s.load()
        scripts.append(s)
    if mode == "trace2":
        s = session.create_script(load("frida_trace2.js"))
        s.on("message", on_message)
        s.load()
        scripts.append(s)
    if mode in ("dexscan", "both"):
        s = session.create_script(load("frida_dexscan.js"))
        s.on("message", on_message)
        s.load()
        scripts.append(s)
    if mode == "java":
        s = session.create_script(load("frida_java_recon.js"))
        s.on("message", on_message)
        s.load()
        scripts.append(s)

    device.resume(pid)
    print(f"resumed, collecting {duration}s ...", flush=True)
    time.sleep(duration)

    # 汇总 trace 结果
    if mode in ("trace", "trace2", "both", "java"):
        interesting = [e for e in events if e.get("kind") not in ("dex", "dex-done", "ready")]
        print(f"\n===== {len(interesting)} 条命中（路径/命令/属性） =====")
        seen = set()
        for e in interesting:
            key = (e.get("kind"), e.get("text"))
            if key in seen:
                continue
            seen.add(key)
            print(f"[{e.get('kind')}] {e.get('text')}")
            if e.get("bt"):
                print(f"        {e.get('bt')}")
    try:
        for s in scripts:
            s.unload()
        session.detach()
    except Exception:
        pass


if __name__ == "__main__":
    main()
