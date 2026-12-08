# 端到端测试（probe + e2e 脚本）

这套流程用来**无人值守地**验证模块的每一项后端能力是否真的生效，不依赖任何手工点界面。

## 组成

| 组件 | 路径 | 作用 |
|---|---|---|
| 测试应用 | `probe/`（`com.locationinfo.probe`，桌面名 Location Probe） | 用普通应用可用的公开 API 读取定位/基站/Wi-Fi/蓝牙/NFC，输出 `LIProbe` 日志 + `com.locationinfo.probe.RESULT` 广播 |
| 场景脚本 | [`tools/e2e/run_e2e.py`](../tools/e2e/run_e2e.py) | 下发配置 → 跑 probe → 解析 REPORT JSON → 逐项断言 → 输出 PASS/FAIL 与退出码 |
| 配置注入 | root 写 `shared_prefs/locationinfo_config.xml`（先 `force-stop`，写完回读校验） | 绕过广播参数长度、stopped 包、SELinux 三个坑 |

## 用法

```powershell
python tools/e2e/run_e2e.py                      # 全部场景
python tools/e2e/run_e2e.py --scenario 4         # 只跑场景 4
python tools/e2e/run_e2e.py --serial emulator-5556
```

退出码：`0` 全部通过，`1` 有失败（可直接接 CI）。失败时会列出「场景 + 断言 + 实际值」。

## 场景表（模式 × 能力矩阵）

每个场景都跑「该模式下全部能力」，不再按单个能力拆场景：

| # | 场景 | 配置 | 断言 |
|---|---|---|---|
| 1 | 应用Hook·全能力 | APP_HOOK，作用域=probe，Wi-Fi/蓝牙/基站/NFC 全开 | 定位 5 通道 + provider 枚举 + Wi-Fi + 蓝牙 + 基站 + NFC |
| 2 | 系统Hook·应用级 | SYSTEM_HOOK，作用域=probe | 同上 |
| 3 | Mock·全能力 | MOCK_PROVIDER，作用域=probe | 同上 |
| 4 | 系统Hook·系统级 | SYSTEM_HOOK，**作用域为空 + 重启设备** | probe 自身无 hook，值只能来自 system_server → 定位/基站/Wi-Fi/蓝牙/NFC 全量 |
| 5 | 关闭模拟放行真实值 | APP_HOOK，playing=false | 坐标必须回到真实值 |
| 6 | 管理器未运行 | APP_HOOK，`force-stop` 管理器后跑 probe | 定位 + Wi-Fi 仍为模拟值 |
| 7 | 切回应用Hook | APP_HOOK，全能力 | 模式往返后能力不丢 |
| 8 | 仅能力开关（不开定位） | `simulationEnabled=false`，Wi-Fi/蓝牙/基站开关打开 | 定位保持真实值，能力各自生效 |
| 9 | 只开定位不跑路径 | 配置里有路线模板但 `route.playing=false` | 定位停在配置坐标，不沿路线跑 |

## 定位通道覆盖（probe 侧）

`getLastKnownLocation`(gps/network/fused) · `requestSingleUpdate` · `getCurrentLocation` ·
`requestLocationUpdates`(listener 连续回调) · `requestLocationUpdates`(PendingIntent) ·
passive provider · `GnssStatus` 卫星回调 · `NMEA` 监听 · `getAllProviders/isProviderEnabled/getBestProvider`

## 环境隐藏验收（DETECT）

`probe` 里的 `DetectionProbe` 每次启动都会跑一遍**目标应用最常见的反注入 / 反 root / 反模拟位置检查**，
每项输出一行 `DETECT <key>=<value>`：

- `clean` / `absent` / 干净的真实值 = 不会被判定为异常；
- 以 `!` 开头 = 命中（真实应用会认为设备被改过）；
- `ERR:xxx` = 检查本身失败。

复现步骤（在已经装好模块、probe 已在作用域里的设备上）：

```powershell
# 1. 关掉「环境隐藏」，跑一次基线
adb shell am force-stop com.locationinfo.probe
adb shell monkey -p com.locationinfo.probe -c android.intent.category.LAUNCHER 1
adb logcat -s LIProbe:I | Select-String "DETECT"

# 2. 打开「更多 → 检测对抗 → 环境隐藏」，重跑，逐项对比
```

最近一次结果（`emulator-5556`，Android 15 x86_64 + KernelSU + LSPosed，构建指纹 `userdebug / dev-keys`）：

| 检查项 | 关闭环境隐藏 | 打开环境隐藏 |
|---|---|---|
| `stack`（栈帧里的框架 / 模块帧） | clean | clean |
| `forName`（`Class.forName` 探测 XposedBridge / XC_MethodHook / libxposed） | **!FOUND(3)** | !FOUND(3) ⚠️ 见下 |
| `resource`（`XposedBridge.jar` 等资源） | absent | absent |
| `suPaths`（`/system/xbin/su`、`/data/adb/*`） | absent | absent |
| `shellWhichSu` | clean | clean |
| `shellGetpropTags` | **!dev-keys** | clean(release-keys) |
| `shellGetpropDebuggable` | **!空输出** | clean(0) |
| `shellPmList` | **!FOUND(含本模块)** | clean(lines=0) |
| `shellPmListGrep` | **!FOUND(magisk + 本模块)** | clean(lines=0) |
| `pmGetPackageInfo`（本模块是否可见） | **!visible** | !visible ⚠️ 见下 |
| `pmInstalledPackages` | **!listed** | absent |
| `pmGetPackageUid` / `pmGetPackageGids` | （旧版未测） | absent（2026-12-08 补测） |
| `pmAppEnabled`（`getApplicationEnabledSetting`） | （旧版未测） | absent（框架对未知包抛 `IllegalArgumentException`，与真的没装一致） |
| `pmResolveActivity` / `pmLaunchIntent` | （旧版未测） | absent（返回 null，不留异常消息） |
| `pmComponentEnabled`（不计分） | （旧版未测） | `state=0` —— **已知缺口**：框架对未知组件返回 DEFAULT，不抛异常 |
| `taskNames`（不计分） | （旧版未测） | clean：只有应用自己的线程 + 中性名注入线程 |
| `fdPaths`（不计分） | （旧版未测） | clean：`/proc/self/fd` 里没有 lspd / magisk 路径 |
| `maps`（`/proc/self/maps` 里的 so / dex） | **!FOUND** | clean |
| `mounts` / `shellMounts`（挂载表里的 magisk / 本模块） | clean¹ | clean¹ |
| `procStatus`（TracerPid） | clean | clean |
| `mockSetting` / `appOpsMock` | clean | clean |
| `debugger` | clean | clean |
| `buildTags` / `buildType` | **!dev-keys / !userdebug** | clean(release-keys) / clean(user) |
| `device`（型号 / 硬件） | sdk_gphone64_x86_64 / ranchu | 23013RK75C / mt6895 |
| **verdict** | **dirty(10)**（旧口径，含 5 项不计分项） | **clean** / `counted=19` |

> 2026-12-07 起环境隐藏**内置常开、无开关**（本机 77 条 Hook：栈帧 / 路径 / `/proc` / shell / 包列表 / 系统信号，
> 永不 Hook `Class.forName`）。真机按这套策略跑 `probe`：**`verdict=clean` / `counted=19`** ——
> `pmGetPackageInfo` / `pmGetPackageUid` 都是 `absent`（2026-12-08 起单包查询改成「换成一个不存在的包名，
> 让 framework 自己抛 `NameNotFoundException`」，因此在吞 hooker 异常的分支上也有效）。`DETECT forName` 为 `absent`：
> 这类进程里本来就没有 legacy bridge，不 Hook 也不影响判定。
>
> 计数口径：`resource` / `suPaths` / `shellWhichSu` / `shellGetpropTags` / `shellGetpropDebuggable` 这 5 项
> 在**未注入**的普通设备上也恒为 clean（release 设备本来就是 release-keys、无 su、无 XposedBridge.jar），
> 不具备区分度，只打印、不计入 verdict（`counted=19` 即参与计分的项数）。

ℹ️ 历史上的 `pmGetPackageInfo=!visible` 是因为**该 LSPosed 分支会吞掉 hooker 抛出的异常**
（日志里是 `ProtectiveHooker: Exception in hooker`），异常到不了调用方。2026-12-08 已改成「把包名换成
一个不存在的名字再交给 framework」，让**框架自己**抛 `NameNotFoundException`，因此不再受该限制影响；
`getPackageUid` / `getPackageGids` 同批处理（只藏 `getPackageInfo` 会留下「查包名没有、查 uid 有」的矛盾）。

¹ 本机（KernelSU + Android 15 模拟器）的挂载表里**本来就没有** magisk / lspd 条目，所以这两项在设备上看不出前后差异；
清洗规则本身由 `ProcFilterTest` 的 5 条断言锁定（`magisk`/`/data/adb`/本模块目录必须删、普通挂载必须留）。

同时验证过：环境隐藏打开时定位通道不受影响（`lastKnown` / `gnss` / `update` / `stream` 仍是模拟值），
且从界面开关切换后**无需重启目标应用**——下一进程读到 `active=false/true` 立即改变行为。

## 最近一次结果

**9 个场景 / 101 条断言，全部通过**（emulator-5556，Android 15 + LSPosed，含一次重启验证 system_server 注入）。

## 关键实现细节（踩过的坑）

1. **必须按字节推文件**：Windows 文本模式会把脚本换成 CRLF，设备上的 `sh` 直接执行失败（表现为"配置写不进去"）。
2. **先杀再写**：App 活着会在写入瞬间回写 prefs，把测试配置冲掉。
3. **写后回读校验**：`su cat` 里必须能找到测试坐标，否则直接判失败，不要继续跑后续断言。
4. **probe 的报告要延后出**：BLE 扫描是异步的，REPORT 延后 3.2s 才能带齐证据。
5. **`--ef` 不能配 `getDoubleExtra`**：会拿到 NaN，必须用 `--ed`。
6. **加作用域不需要人工**：LSPosed 侧已授权后，脚本只做应用侧配置。

## 最近一次结果

11 个场景 / 53 条断言，**全部通过**（模拟器 emulator-5556，Android 15 + LSPosed）。

未覆盖（需真机/硬件）：

- 真实 NFC 标签交互（模拟器无 NFC 硬件）；
- 真实三方 App（微信/钉钉/小程序）——通道已由 probe 覆盖，具体 App 需手动加入作用域。

## 全场景回归（2026-12-07，真机 Redmi duchamp / Android 16 / KernelSU / LSPosed）

一次性把「定位 + GNSS + Wi-Fi + BLE + NFC + 基站」全打开后跑的矩阵（配置见 `build/apk-analysis/all-scenarios.xml` 的生成脚本，
不进仓库）。全部通过；`pid` 全程未变，说明是同一进程内生效而不是重启生效。

| 场景 | 期望 | 实测 |
|---|---|---|
| 模块注入 | `hooks installed (methods=107)` + `stealth hooks installed (methods=65)` | 均有，`config applied: loc=31.2304,121.4737 wifi=true ble=true nfc=true cell=true` |
| `getLastKnownLocation`（gps/network/fused） | 配置坐标，`mock=false` | `{"gps":{"lat":31.2304,"lon":121.4737,"acc":5,"alt":45,"mock":false}}` |
| `requestLocationUpdates` 持续回调 | 1 Hz 投递配置坐标 | `update {"lat":31.2304,"lon":121.4737,"acc":5}` |
| passive provider | 同上 | `passive {"lat":31.2304,"lon":121.4737}` |
| `getCurrentLocation` | 同上 | `currentLocation {"lat":31.2304,"lon":121.4737}` |
| GNSS 卫星 | 配置颗数 | `gnss {"satellites":18}` |
| Wi-Fi 扫描 | 只有模板里的 AP | `scanCount:2 ["MyHome\|02:00:00:00:00:01\|-50","Office-5G\|02:00:00:00:00:02\|..."]` |
| BLE 已配对 | 模板里的 bonded 设备 | `bonded:["Mi Band 8\|C8:0F:10:00:00:01"]` |
| BLE 扫描 | 每 1.5 s 两台设备、RSSI 抖动 | `bleHit Mi Band 8\|C8:0F:10:00:00:01\|-53` / `bleHit AirTag-X\|D0:00:00:00:00:02\|-73`（下一轮 -56 / -70） |
| NFC Reader Mode | 每 1.2 s 投递模板 Tag | `nfcTag tag=TAG: Tech [android.nfc.tech.Ndef, android.nfc.tech.NfcA]` |
| 基站 | 服务小区 + 邻区、`mcc=460`、信号强度来自模板 | `cells 2 [CellInfoLte{mRegistered=YES ... mMcc=460 ... rsrp=-80}, CellInfoLte{mRegistered=NO ...}]` |
| 配置热更新 | 不重启目标进程即可换坐标 | 改配置后同一 `pid` 的 `passive` 从 `31.2304` 变 `39.9087`，日志 `config applied: loc=39.9087,116.3975` |
| 隐身（同一进程） | `verdict=clean / counted=19` | 20 项全 clean；`pmGetPackageInfo` / `pmGetPackageUid` 均 `absent`（2026-12-08 修：单包查询改成换名让 framework 抛） |
| 酷安（易盾加固） | 连续 3 次启动存活 | 3/3 存活（`pid` 22729 / 23062 / 23280） |
| QQ | 主进程 + `:MSF` 正常 | 均存活 |

已知非缺陷现象：probe 的 NFC 回调来自 binder 线程，旧版 `line()` 直接 append 会打一条
`nfcTag ERR CalledFromWrongThreadException`；已改成主线程投递，这条不再出现。