# 更新日志

本文件记录面向用户的变更。格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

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
