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
