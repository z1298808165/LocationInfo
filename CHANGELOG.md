# 更新日志

本文件记录面向用户的变更。格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## [1.1.0] - 2026-12-07

### 新增

- **环境隐藏（反检测，内置常开）**：注入进程里自动接管，**没有任何开关**（无总开关 / 分组 / 按应用）：
  栈帧清洗（Xposed / LSPosed / 本模块帧）、文件路径探测（su / Magisk / Xposed / Frida / 本模块目录）、
  `/proc`（maps / smaps / mounts / mountinfo 删行 + status 的 TracerPid）、Shell 命令（su / getprop /
  `pm list packages` / 挂载表）、包列表与运行进程、`mock_location` 与 AppOps 模拟位置标记、调试器、构建指纹。
  固定安装约 65 条 Hook（精确值以日志 `stealth hooks installed (methods=…)` 为准），**永不 Hook `Class.forName` /
  `ClassLoader.loadClass`**，安装时机在 `onPackageReady`（加固壳的启动期自校验跑完之后）。
- `probe` 新增 `DETECT` 自测：每次启动跑一遍反注入 / 反 root / 反模拟位置检查（含 BLE 扫描与 NFC
  reader-mode 真实读取），用「注入前后 verdict 对比」验收环境隐藏（见 `docs/E2E-TESTING.md`）。
- 目标应用检测面分析记录：[`docs/DETECTION-ANALYSIS.md`](docs/DETECTION-ANALYSIS.md)（酷安 = 网易易盾加固、
  QQ = 图灵盾 / 地图 SDK + native `libfekit.so` 扫描），附可复现的静态分析脚本 `tools/apk_analysis/`；
  运行时分析脚本（frida：libc 追踪 / 内存 dex 扫描 / Java 桥侦察）也已入库。

### 修复（真机上踩出来的问题）

- **Hook 体内禁止调用 Kotlin stdlib 的字符串 / 集合扩展**：首次调用触发 `kotlin.text.StringsKt` 类加载，
  与 Hook 的类加载路径互卡（真机表现为启动 ANR）。新增 `hooks/stealth/Matches.kt`（`charAt` 逐字符比较 +
  `java.nio` 做 UTF-8 编码），并给每个子模块加 `warm()` 预热。
- **类探测不能 Hook `Class.forName`**：加固壳（易盾等）的类加载走它，挂上 trampoline 会让酷安启动即
  `ClassNotFoundException` 崩溃（真机二分：+4 条即崩，去掉后连续 4 次启动正常）。
- **类探测黑名单不能包含本模块自己的包**：否则 LSPosed 懒加载模块合成 lambda 类时被自己拦掉，
  后续 Surface 的 Hook 装不上。
- **`/proc` 清洗先取路径再查表**：避免给目标应用的所有文件读取加全局锁；`ShellGuard` 的
  「起子进程读输出」在主线程直接放行，并有界等待退出码（300 ms）。
- **过滤路径改成「先扫后建」**：包列表 / 目录列举（`getInstalledPackages`、`queryIntent*`、`File.list(File|)`）在没命中隐藏项时
  不再分配新列表 —— 启动器每帧调 `queryIntentActivities` 时这是纯浪费。
- **删掉导出的只读 `ConfigProvider`**：注入侧早已改用 abstract unix socket（`SnapshotClient`），
  这个 provider 无人调用却会把模拟坐标暴露给任意应用。
- 真机验证（Redmi duchamp / Android 16 / KernelSU / LSPosed）：注入后酷安连续 3 次启动存活、QQ 正常、
  `probe` 的 `DETECT` 从 `dirty(10)` 降到 **`dirty(1)`**（仅剩该 LSPosed 分支吞 hooker 异常的
  `pmGetPackageInfo`）；`frida-server` 常驻会让该机 system_server 崩溃（改用 `frida-inject`），
  酷安在 frida 附体后主动退出（易盾反 frida）。
## [1.0.0] - 2026-12-06

首个公开版本。

### 新增

- **定位模拟**：地图选点 / 地点搜索 / 经纬度输入，精度、海拔、速度、方位、随机偏移可调；
  覆盖 `LocationManager` 五条主路径、GNSS 卫星状态，以及高德 / 百度 / 腾讯 / 华为 / GMS 厂商 SDK。
- **路径模拟**：多路点规划、自动推进、摇杆控制、跟随真实定位、循环、停留、自然速度变化与平滑启停，
  另有跑道生成与路线收藏。
- **基站模拟**：模板管理、真实小区扫描、地图匹配、CSV 基站库导入、按路径动态匹配；
  服务小区 + 邻区（GSM / WCDMA / LTE / NR）。
- **Wi-Fi 模拟**：虚拟热点模板、一键把本机真实 Wi-Fi 扫成模板、多模板切换、扫描结果注入、
  连接信息（SSID / BSSID / RSSI / IP）模拟。
- **蓝牙模拟**：已配对设备列表、BLE 扫描结果注入（含真实广播字节构造）。
- **NFC 模拟**：Reader Mode 标签注入、NDEF 记录（文本 / URI / 原始），`Tag` / `Ndef` 读取兜底。
- **按应用独立配置**：每个应用单独开关五项能力，并各自指定定位点、模板与坐标系。
- **三种运行模式**：应用 Hook（默认）、系统 Hook（实验性）、Mock Provider（免 Root）。
- **玻璃界面**：玻璃顶栏 + 居中悬浮玻璃导航栏，滚动内容实时模糊（Miuix `Backdrop`），
  低版本自动退化为不透明表面。
- **配套能力**：作用域一键同步 LSPosed、收藏夹、地图图层、运行日志、外部广播控制、前台服务与通知控制。
- **检查更新**：关于页一键检查新版本；GitHub Releases 为主源，`update.json` 的 jsDelivr / raw 镜像为备源，
  请求带时间戳参数绕过 CDN 缓存。

### 工程

- 版本目录 [`gradle/libs.versions.toml`](gradle/libs.versions.toml) 统一管理依赖与 SDK 版本。
- `:app` 的 `core` 层补充 JVM 单元测试（地理计算、坐标转换往返精度）。
- CI 分层：PR / 主干推送只跑 `spotlessCheck`；**推送 `v*` tag 才构建 release 包**并自动发布到 Releases 页面。
- 发布参数由 tag 注入：`versionName` 取 tag 去掉 `v`、`versionCode` 取 Actions `run_number`。
- 支持从 secret 注入正式签名（`RELEASE_KEYSTORE_BASE64` 等），未配置时回落到 debug 签名。

[1.0.0]: https://github.com/z1298808165/LocationInfo/releases/tag/v1.0.0
[1.1.0]: https://github.com/z1298808165/LocationInfo/releases/tag/v1.1.0
