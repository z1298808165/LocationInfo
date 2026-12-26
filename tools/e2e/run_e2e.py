#!/usr/bin/env python3
"""LocationInfo 端到端测试（场景矩阵版）。

每个场景 = 一种运行模式 × 一组能力开关，断言全部来自 probe 的 REPORT JSON。

用法:
  python tools/e2e/run_e2e.py                  # 全部场景（含一次重启）
  python tools/e2e/run_e2e.py --scenario 1     # 单场景
  python tools/e2e/run_e2e.py --serial emulator-5556 --skip-install
"""

from __future__ import annotations

import argparse
import base64
import html
import json
import re
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET

FAKE_LAT = 31.2304
FAKE_LON = 121.4737
APP = "com.locationinfo.app"
PROBE = "com.locationinfo.probe"
RESULT: list[tuple[str, str, bool, str]] = []

PREFS_XML = (
    "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
    '<map><string name="config">{payload}</string></map>'
)
COPY_SH = (
    "#!/system/bin/sh\n"
    "mkdir -p /data/data/{APP}/shared_prefs\n"
    "cp /data/local/tmp/li_e2e_prefs.xml /data/data/{APP}/shared_prefs/locationinfo_config.xml\n"
    "chown {uid}:{gid} /data/data/{APP}/shared_prefs/locationinfo_config.xml\n"
    "chmod 660 /data/data/{APP}/shared_prefs/locationinfo_config.xml\n"
    "restorecon /data/data/{APP}/shared_prefs/locationinfo_config.xml\n"
    "echo copied\n"
)


def adb(serial: str, *args: str, timeout: int = 90) -> str:
    try:
        r = subprocess.run(
            ["adb", "-s", serial, *args], capture_output=True, text=True, timeout=timeout
        )
        return (r.stdout or "") + (r.stderr or "")
    except subprocess.TimeoutExpired:
        return "<timeout>"


def say(msg: str) -> None:
    print(f"[e2e] {msg}", flush=True)


def rec(scenario: str, case: str, ok: bool, detail: str) -> None:
    RESULT.append((scenario, case, bool(ok), detail))


def near(a, b, tol=1e-4) -> bool:
    try:
        return abs(float(a) - float(b)) < tol
    except Exception:
        return False


# --------------------------------------------------------------------- 配置
def build_patch(wifi: bool, ble: bool, nfc: bool, cell: bool, playing: bool, mode: str, scope: list[str], route_playing: bool = False, sim_enabled: bool = None) -> dict:
    return {
        "mode": mode,
        "simulationEnabled": playing if sim_enabled is None else sim_enabled,
        "playing": playing,
        "gnssSimulation": True,
        "satelliteCount": 18,
        "location": {
            "latitude": FAKE_LAT, "longitude": FAKE_LON, "altitude": 12.0, "accuracy": 3.0,
            "speed": 0.0, "bearing": 0.0, "coordinateSystem": "WGS84", "provider": "gps",
            "randomOffset": False, "randomOffsetMeters": 0.0, "altitudeRandom": False,
        },
        "wifi": {"enabled": wifi, "profileId": "w1", "keepRealScanResults": False, "simulateConnection": True},
        "wifiProfiles": [
            {
                "id": "w1", "name": "probe-wifi", "connectedSsid": "LI_FAKE", "wifiEnabled": True,
                "aps": [
                    {"ssid": "LI_FAKE", "bssid": "02:11:22:33:44:55", "level": -35, "frequency": 2412,
                     "connected": True, "hidden": False, "capabilities": "[WPA2-PSK-CCMP]",
                     "ipAddress": "192.168.1.100", "linkSpeed": 433}
                ],
            }
        ],
        "ble": {"enabled": ble, "profileId": "b1", "keepRealScanResults": False},
        "bleProfiles": [
            {
                "id": "b1", "name": "probe-ble", "advertiseName": "LI_BLE",
                "advertiseServiceUuid": "0000FFF0-0000-1000-8000-00805F9B34FB", "advertising": False,
                "devices": [
                    {"name": "LI_BLE", "address": "02:AA:BB:CC:DD:EE", "rssi": -40, "deviceType": 2,
                     "deviceClass": 260, "bonded": True, "connectable": True, "manufacturerId": 76,
                     "manufacturerData": "", "txPower": 0,
                     "serviceUuids": ["0000FFF0-0000-1000-8000-00805F9B34FB"]}
                ],
            }
        ],
        "nfc": {"enabled": nfc, "profileId": "n1", "autoReplay": True},
        "nfcProfiles": [
            {
                "id": "n1", "name": "probe-nfc", "repeatIntervalMs": 1000,
                "tag": {
                    "idHex": "04A1B2C3D4E5F6",
                    "techList": ["android.nfc.tech.Ndef", "android.nfc.tech.NfcA"],
                    "writable": True, "maxSize": 1024,
                    "records": [{"tnf": 1, "type": "T", "payload": "LI_FAKE", "payloadIsHex": False}],
                },
            }
        ],
        "cellular": {"enabled": cell, "activeProfileId": "c1", "followLocation": False,
                     "signalJitter": False, "useDatabase": False, "databaseId": "", "databasePath": ""},
        "cellularProfiles": [
            {
                "id": "c1", "name": "probe-cell", "operatorName": "LI_FAKE", "simOperator": "46000",
                "networkType": "LTE", "source": "manual",
                "serving": {"mcc": 460, "mnc": 0, "area": 1000, "cellId": 12345, "pci": 7, "dbm": -85,
                            "type": "LTE", "registered": True, "arfcn": 1850, "band": 3},
                "neighbors": [],
            }
        ],
        "scope": {"packages": scope, "overrides": {}, "hookAllApps": False, "excludeSystemApps": True},
        "externalControl": True,
        "onboarded": True,
    }


def read_current_config(serial: str) -> dict:
    raw = adb(serial, "shell", "su", "0", "cat", f"/data/data/{APP}/shared_prefs/locationinfo_config.xml")
    import re

    m = re.search(r'<string name="config">(.*?)</string>', raw, re.S)
    return json.loads(html.unescape(m.group(1))) if m else {}


def deep_update(base: dict, patch: dict) -> dict:
    for k, v in patch.items():
        if isinstance(v, dict) and isinstance(base.get(k), dict):
            deep_update(base[k], v)
        else:
            base[k] = v
    return base


def write_device_file(serial: str, text: str, remote: str, suffix: str) -> None:
    # 必须按字节写：Windows 文本模式会把 sh 脚本换成 CRLF，设备上直接执行失败
    with tempfile.NamedTemporaryFile("wb", suffix=suffix, delete=False) as f:
        f.write(text.encode("utf-8"))
        path = f.name
    adb(serial, "push", path, remote)


def apply_config(serial: str, patch: dict) -> tuple[bool, str]:
    base = read_current_config(serial)
    merged = deep_update(dict(base) if base else {}, patch)
    payload = html.escape(json.dumps(merged, ensure_ascii=False, separators=(",", ":")), quote=True)
    dest = f"/data/data/{APP}/shared_prefs/locationinfo_config.xml"

    adb(serial, "shell", "am", "force-stop", APP)
    time.sleep(0.6)
    write_device_file(serial, PREFS_XML.format(payload=payload), "/data/local/tmp/li_e2e_prefs.xml", ".xml")
    uid = adb(serial, "shell", "su", "0", "stat", "-c", "%u", f"/data/data/{APP}").strip().splitlines()[-1]
    gid = adb(serial, "shell", "su", "0", "stat", "-c", "%g", f"/data/data/{APP}").strip().splitlines()[-1]
    sh = COPY_SH.replace("{APP}", APP).replace("{uid}", uid).replace("{gid}", gid)
    write_device_file(serial, sh, "/data/local/tmp/li_e2e_prefs.sh", ".sh")
    adb(serial, "shell", "su", "0", "sh", "/data/local/tmp/li_e2e_prefs.sh")
    time.sleep(0.4)

    back = adb(serial, "shell", "su", "0", "cat", dest)
    if str(FAKE_LAT) not in back:
        return False, "回读校验失败：写入内容未落盘"

    adb(serial, "shell", "am", "start", "-n", f"{APP}/.ui.MainActivity")
    deadline = time.time() + 10
    while time.time() < deadline:
        if "配置已加载" in adb(serial, "logcat", "-d", "-s", "LocationInfoApp"):
            time.sleep(1.2)
            return True, "写入 + App 已加载"
        time.sleep(0.8)
    return False, "App 未在 10s 内完成配置加载"


def run_probe(serial: str) -> dict | None:
    adb(serial, "logcat", "-c")
    adb(serial, "shell", "am", "force-stop", PROBE)
    adb(serial, "shell", "am", "start", "-n", f"{PROBE}/.ProbeActivity")
    # 冷启动 + LSPosed 注入 + probe 内部 3.2s 延迟报告：轮询 25s 直到拿到 REPORT
    line = None
    deadline = time.time() + 45
    while time.time() < deadline:
        time.sleep(2)
        log = adb(serial, "logcat", "-d", "-s", "LIProbe")
        for ln in log.splitlines():
            if "REPORT " in ln:
                line = ln
        if line:
            break
    if not line:
        return None
    try:
        return json.loads(line[line.find("{"):])
    except Exception:
        return None


def stage_emulator_config(serial: str, base: dict | None = None) -> tuple[bool, str]:
    """Stage only on the dedicated, explicitly selected coverage emulator without root."""
    if not re.fullmatch(r"emulator-\d+", serial):
        return False, "验收场景只允许测试模拟器序列号，未操作其他设备"
    devices = adb(serial, "devices")
    if f"{serial}\tdevice\n" not in devices.replace("\r\n", "\n") + "\n":
        return False, "指定模拟器未在线，未操作其他设备"
    if adb(serial, "shell", "getprop", "ro.build.type").strip() != "userdebug":
        return False, "指定模拟器不是调试镜像，未修改配置"
    # 用完整配置覆盖所有能力开关，绝不能将预检当作修改用户模拟配置。
    patch = build_patch(False, False, False, False, False, "APP_HOOK", [], sim_enabled=False)
    if base:
        patch = deep_update(dict(base), patch)
    payload = json.dumps(patch, ensure_ascii=False, separators=(",", ":"))
    if len(payload.encode("utf-8")) > 16384:
        return False, "单次原生控制广播的配置过大，未修改配置"
    result = adb(
        serial, "shell", "am", "broadcast", "-a", "com.locationinfo.app.action.APPLY_CONFIG",
        "-n", f"{APP}/.control.ExternalControlReceiver",
        "--es", "jsonB64", base64.b64encode(payload.encode()).decode(), timeout=12,
    )
    if "Broadcast completed: result=0" not in result:
        return False, "测试模拟器未接受离线配置（不改变用户数据）"
    return True, "仅测试模拟器的外部控制接收器已接受配置"


def reboot_and_wait(serial: str) -> None:
    say("重启设备（system_server 需要重新注入）")
    adb(serial, "reboot")
    time.sleep(45)
    deadline = time.time() + 180
    while time.time() < deadline:
        if adb(serial, "shell", "getprop", "sys.boot_completed").strip() == "1":
            time.sleep(15)
            return
        time.sleep(3)
    say("重启后未在预期时间内完成开机")


# --------------------------------------------------------------------- 场景
def scenarios() -> list[dict]:
    all_on = dict(wifi=True, ble=True, nfc=True, cell=True)
    return [
        {"id": 1, "name": "应用Hook·全能力", "mode": "APP_HOOK", "scope": [PROBE], **all_on},
        {"id": 2, "name": "系统Hook·应用级", "mode": "SYSTEM_HOOK", "scope": [PROBE], **all_on},
        {"id": 3, "name": "Mock·全能力", "mode": "MOCK_PROVIDER", "scope": [PROBE], **all_on},
        {"id": 4, "name": "系统Hook·系统级", "mode": "SYSTEM_HOOK", "scope": [], "reboot": True, **all_on},
        {"id": 5, "name": "关闭模拟放行真实值", "mode": "APP_HOOK", "scope": [PROBE],
         "wifi": False, "ble": False, "nfc": False, "cell": False, "off": True},
        {"id": 6, "name": "管理器未运行", "mode": "APP_HOOK", "scope": [PROBE], "noapp": True,
         "wifi": True, "ble": False, "nfc": False, "cell": False},
        {"id": 7, "name": "切回应用Hook", "mode": "APP_HOOK", "scope": [PROBE], **all_on},
        {"id": 8, "name": "仅能力开关(不开定位)", "mode": "APP_HOOK", "scope": [PROBE],
         "wifi": True, "ble": True, "nfc": False, "cell": True, "features_only": True},
        {"id": 9, "name": "只开定位不跑路径", "mode": "APP_HOOK", "scope": [PROBE],
         "wifi": False, "ble": False, "nfc": False, "cell": False, "route_idle": True},
    ]


def run_scenario(serial: str, s: dict) -> None:
    name = f"{s['id']}.{s['name']}"
    playing = not s.get("off", False)
    patch = build_patch(s["wifi"], s["ble"], s["nfc"], s["cell"], playing, s["mode"], s["scope"])
    if s.get("features_only"):
        patch["simulationEnabled"] = False
        patch["playing"] = False
    if s.get("route_idle"):
        patch["routePlan"] = {
            "id": "p9", "name": "e2e-route", "speedMps": 1.4, "loop": False, "loopCount": 0,
            "naturalSpeed": True, "smoothing": True, "mode": "AUTO", "startIndex": 0,
            "points": [{"latitude": 40.0, "longitude": 116.0}, {"latitude": 40.05, "longitude": 116.05}],
        }
        patch["route"] = {"planId": "p9", "playing": False, "paused": False, "mode": "AUTO"}

    if s.get("reboot"):
        reboot_and_wait(serial)

    ok, detail = apply_config(serial, patch)
    rec(name, "配置写入", ok, detail)
    if s.get("noapp"):
        adb(serial, "shell", "am", "force-stop", APP)
        time.sleep(1.5)
        pid = adb(serial, "shell", "pidof", APP).strip()
        rec(name, "管理器已退出", not pid, f"pid={pid or 'none'}")

    rep = run_probe(serial)
    if rep is None:
        rec(name, "probe 报告", False, "未收到 REPORT")
        return

    loc = rep.get("lastKnown") or {}
    gps = loc.get("gps") or {}

    # 系统级场景：probe 不在作用域里，值只能来自 system_server
    if s.get("reboot"):
        rec(name, "系统级定位（无应用 hook）", near(gps.get("lat"), FAKE_LAT), f"lat={gps.get('lat')}")

    if s.get("features_only"):
        rec(name, "定位应保持真实", not near(gps.get("lat"), FAKE_LAT), f"lat={gps.get('lat')}")
    if s.get("route_idle"):
        rec(name, "只开定位应停在配置点", near(gps.get("lat"), FAKE_LAT), f"lat={gps.get('lat')}")
    if s.get("off") or s.get("features_only"):
        rec(name, "关闭后放行真实值", not near(gps.get("lat"), FAKE_LAT), f"lat={gps.get('lat')}")
    elif not s.get("features_only"):
        rec(name, "定位 lastKnown", near(gps.get("lat"), FAKE_LAT) and near(gps.get("lon"), FAKE_LON), f"lat={gps.get('lat')}")
        rec(name, "mock 标记已抹除", gps.get("mock") is False, f"mock={gps.get('mock')}")
        cur = rep.get("currentLocation") or {}
        rec(name, "getCurrentLocation", near(cur.get("lat"), FAKE_LAT), f"lat={cur.get('lat')}")
        stream = rep.get("stream") or []
        rec(name, "requestLocationUpdates", any(near(x.get("lat"), FAKE_LAT) for x in stream), f"{len(stream)} 帧")
        rec(name, "GnssStatus", rep.get("gnssRegistered") is True, f"sat={(rep.get('gnss') or {}).get('satellites')}")
        prov = rep.get("providers") or {}
        rec(name, "provider 可用性", prov.get("gpsEnabled") is True, f"gps={prov.get('gpsEnabled')} best={prov.get('best')}")

    if s["wifi"]:
        w = rep.get("wifi") or {}
        rec(name, "Wi-Fi SSID", w.get("ssid") == '"LI_FAKE"', f"ssid={w.get('ssid')}")
        rec(name, "Wi-Fi BSSID", w.get("bssid") == "02:11:22:33:44:55", f"bssid={w.get('bssid')}")
        rec(name, "Wi-Fi 扫描", any("LI_FAKE" in x for x in (w.get("scan") or [])), f"{len(w.get('scan') or [])} 条")
    if s["ble"]:
        bt = rep.get("bluetooth") or {}
        rec(name, "蓝牙已配对", any("LI_BLE" in x for x in (bt.get("bonded") or [])), f"{bt.get('bonded')}")
        rec(name, "BLE 扫描", any("LI_BLE" in x for x in (rep.get("bleScan") or [])), f"{rep.get('bleScan')}")
    if s["cell"]:
        cells = rep.get("cells") or []
        rec(name, "基站", any("12345" in x for x in cells), f"{len(cells)} 条")
    if s["nfc"]:
        nfc = rep.get("nfc") or {}
        rec(name, "NFC", (nfc.get("enabled") is True) if nfc.get("adapter") else True, f"adapter={nfc.get('adapter')}")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="emulator-5556")
    ap.add_argument("--scenario", type=int, default=0)
    ap.add_argument("--skip-install", action="store_true")
    ap.add_argument(
        "--coverage-preview", action="store_true",
        help="隔离测试模拟器的离线配置预检；不涵盖凭据、更新构建或真实服务查询",
    )
    args = ap.parse_args()

    if args.coverage_preview:
        if args.scenario or not args.skip_install:
            ap.error("预检必须指定 --skip-install 且不混用原有场景")
        status, detail = stage_emulator_config(args.serial)
        if status:
            say(f"离线配置预检成功，不涵盖凭据与真实查询；{detail}")
            return 0
        say(detail)
        return 1

    if args.scenario and not any(s["id"] == args.scenario for s in scenarios()):
        ap.error("未知场景编号")

    if not args.skip_install:
        say("安装 app / probe")
        adb(args.serial, "install", "-r", "app/build/outputs/apk/release/app-release.apk", timeout=180)
        adb(args.serial, "install", "-r", "probe/build/outputs/apk/debug/probe-debug.apk", timeout=180)
    for perm in ("ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "READ_PHONE_STATE",
                 "BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "ACCESS_WIFI_STATE"):
        adb(args.serial, "shell", "pm", "grant", PROBE, f"android.permission.{perm}")

    for s in scenarios():
        if args.scenario and args.scenario != s["id"]:
            continue
        say(f"场景 {s['id']}：{s['name']}")
        run_scenario(args.serial, s)

    print()
    for sc, case, ok, detail in RESULT:
        print(f"{'PASS' if ok else 'FAIL'}  [{sc}] {case}  {detail}", flush=True)
    bad = [r for r in RESULT if not r[2]]
    say(f"结果：{len(RESULT) - len(bad)}/{len(RESULT)} 通过")
    return 1 if bad else 0


if __name__ == "__main__":
    raise SystemExit(main())
