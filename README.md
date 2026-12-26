<!-- 顶部为居中排版 HTML 块：结构性标签与徽章属于机器元素，不是自然语言文本。 -->
<div align="center">
  <img src="assets/logo-rounded.png" width="128" alt="LocationInfo 标志"/>
  <h1>LocationInfo</h1>
  <p><b>面向 Android 的定位 / 基站 / Wi-Fi / 蓝牙 / NFC 环境模拟模块 —— 让目标应用看到你想让它看到的环境。</b></p>
  <p>
    <a href="https://github.com/z1298808165/LocationInfo/releases/latest"><img src="https://img.shields.io/github/v/release/z1298808165/LocationInfo?style=flat-square" alt="Release"/></a>
    <a href="#下载与安装"><img src="https://img.shields.io/badge/Android-11%20--%2016-blue?style=flat-square" alt="Android 11-16"/></a>
    <a href="#下载与安装"><img src="https://img.shields.io/badge/Root-Magisk%20%7C%20KernelSU-red?style=flat-square" alt="Root"/></a>
    <a href="#下载与安装"><img src="https://img.shields.io/badge/LSPosed-libxposed%20API%20102-orange?style=flat-square" alt="libxposed API 102"/></a>
    <a href="#技术栈"><img src="https://img.shields.io/badge/UI-Jetpack%20Compose%20%2B%20MIUIX-9cf?style=flat-square" alt="Compose + MIUIX"/></a>
    <a href="#usage-scope"><img src="https://img.shields.io/badge/%E4%BD%BF%E7%94%A8%E8%8C%83%E5%9B%B4-%E6%8E%88%E6%9D%83%E6%B5%8B%E8%AF%95-lightgrey?style=flat-square" alt="授权测试"/></a>
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0--or--later-green?style=flat-square" alt="GPL-3.0-or-later"/></a>
  </p>
</div>

---

LocationInfo 是一个 LSPosed 模块（libxposed API 102）：管理端用 Compose + MIUIX 写配置，注入端在目标进程里接管定位、基站、Wi-Fi、蓝牙、NFC 五条数据通道，按「全局配置 + 按应用覆盖」投递模拟数据。地图、路径、模板库、收藏夹、运行日志都在管理端里完成，目标应用不需要做任何改动。

> **仅用于已获得授权的应用测试、开发调试与安全研究。** 请勿用于伪造打卡、绕过平台规则或其他违法用途。

## ✨ 功能特性

- **📍 定位模拟** —— 地图选点 / 地点搜索 / 经纬度输入；精度、海拔、速度、方位、随机偏移可调；三个坐标系（WGS-84 / GCJ-02 / BD-09）支持按应用覆盖。覆盖 `LocationManager` 五条主路径（`getLastKnownLocation` / `getCurrentLocation` / `requestSingleUpdate` / `requestLocationUpdates` / `registerLocationListener`）、GNSS 卫星状态，以及高德 / 百度 / 腾讯 / 华为 / GMS 厂商 SDK。
- **🛣 路径模拟** —— 多路点规划、自动推进、摇杆控制、跟随真实定位、循环、停留、自然速度变化与平滑启停，另有跑道生成与路线收藏。
- **📡 基站模拟** —— 模板管理、真实小区扫描、地图匹配、CSV 基站库导入、按路径动态匹配、从 OpenCelliD 按虚拟位置查询；服务小区 + 邻区（GSM / WCDMA / LTE / NR）一起造。
- **📶 Wi-Fi 模拟** —— 虚拟热点模板、**一键把本机真实 Wi-Fi（含当前连接）扫成模板**、从 WiGLE 按虚拟位置查询热点、多模板切换、扫描结果注入、连接信息（SSID / BSSID / RSSI / IP）模拟。
- **🔵 蓝牙模拟** —— 已配对设备列表、BLE 扫描结果注入（含真实广播字节构造）。
- **🏷 NFC 模拟** —— Reader Mode 标签注入、NDEF 记录（文本 / URI / 原始），`Tag` / `Ndef` 读取兜底。
- **📷 虚拟摄像头** —— 把目标应用的相机画面替换成你导入的视频或图片：拍照与录像成品都会换成素材，取景替换是实验性开关（默认关闭，按机型单独打开）；旋转 / 镜像在渲染时应用，改素材不需要重启目标应用。
- **🕶 环境隐藏（反检测，内置常开）** —— 不需要任何开关，注入进程里自动接管：清洗调用栈里的 Xposed / LSPosed / 本模块帧、`File.exists` 路径探测（su / Magisk / Xposed / Frida / 本模块目录）、`Runtime.exec` 里的 `su` / `getprop` / `pm list` / 挂载表、`/proc/self/{maps,smaps,mounts,mountinfo}` 与 `TracerPid`、包列表与运行进程、`mock_location` 与 AppOps 模拟位置标记、调试器与构建指纹（`test-keys` / 模拟器型号）。刻意**不 Hook `Class.forName`**（加固壳的类加载走它，挂上 Hook 会让酷安这类应用启动即崩），Hook 也延后到应用就绪后才安装。原生层扫描（易盾 / 360 加固）仍需 LSPosed「隐藏」+ Shamiko 配合。
- **🎛 按应用独立配置** —— 每个应用单独开关五项能力，并各自指定定位点、基站模板、Wi-Fi 场景、蓝牙场景、NFC 标签与坐标系；不设置就跟随全局。
- **🚀 不依赖管理端常驻** —— 配置写在 LSPosed 远程偏好里，目标应用启动时自己读取并生效；管理端被杀掉、甚至从没打开过都不影响。
- **🧊 玻璃界面** —— 玻璃顶栏 + 居中悬浮玻璃导航栏，滚动内容实时模糊（Miuix `Backdrop`），导航栏材质为 HyperOS 4 柔光玻璃（`GlassStyles.BionicMediumNormal`）。模糊需要 Android 13+（AGSL），低版本自动退化为不透明玻璃表面。
- **🔍 界面缩放** —— 80%~120% 全局密度缩放，页面、弹窗、下拉菜单一起生效；WebView 地图按系统密度换算，缩放后视口仍是 1:1。
- **💬 应用内提示条** —— 操作反馈统一走 Miuix Snackbar（跟随主题 / 深色 / 字体，可带「撤销」），不再用系统 Toast。
- **🗺 自绘地图** —— Leaflet + WebView，OSM / 高德 / 高德卫星瓦片；地点搜索按「高德 REST → 高德 SDK → OSM/Photon」自动回退。
- **🧰 配套** —— 作用域一键同步 LSPosed、收藏夹、地图图层、运行日志、外部广播控制（默认关闭）、前台服务与通知控制。
- **🔄 检查更新** —— 关于页一键检查新版本：GitHub Releases 为主源，`update.json` 的 jsDelivr / raw 镜像为备源；请求带时间戳参数绕过 CDN 缓存，发版后立刻就能查到。

## 🧭 两种生效方式

| | **全局模拟** | **按应用模拟** |
| --- | --- | --- |
| 配置位置 | 「设置 / 各功能页」的全局参数 | 「作用应用 → 某个应用 → 单独配置」 |
| 生效范围 | LSPosed 作用域内的全部应用 | 只对该应用生效，优先级高于全局 |
| 典型用法 | 统一改成一个城市做整体测试 | 微信看罍街、钉钉看公司、抖音看另一个城市 |
| 关闭方式 | 「停止模拟」总开关，或关掉单项能力 | 把该应用的开关改回「跟随全局」 |

> 生效判断只看配置里的持久化总开关 `simulationEnabled` + 该应用的按应用配置，与「管理端是否在跑 / 前台服务是否在跑」无关。

## 📥 下载与安装

**支持的版本：Android 11 ~ 16**

**环境要求：已解锁 Bootloader 并获取 Root，且安装了可用的 LSPosed（libxposed API 102）。** 本模块不支持无 Root 环境。

| 组件 | 要求 |
| --- | --- |
| Root | Magisk / KernelSU（本项目在 KernelSU + HyperOS / Android 16 上验证） |
| 注入框架 | LSPosed（libxposed API 102） |
| 系统版本 | Android 11+（`minSdk 30`，`compileSdk 37`、`targetSdk 36`） |

1. 从 [Releases](https://github.com/z1298808165/LocationInfo/releases/latest) 下载 `LocationInfo-vX.Y.Z.apk` 并安装，然后在 LSPosed 里启用 **LocationInfo** 模块。
2. 作用域勾选需要测试的应用（也可以在应用内「作用应用」页勾选，会自动同步到 LSPosed，新增时系统弹一次确认）。
3. 打开 LocationInfo，地图选点或搜索地点，按需调整参数与坐标系。
4. 点「开始模拟」，然后**强制停止再打开**目标应用。
5. 停止后建议同样强制停止目标应用，让它恢复真实数据。

> 每个版本包由 CI 在推送 `v*` tag 时构建并发布，`versionName` 与 tag 一致；想自己构建见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 🚀 快速上手

```text
更多 → 作用应用      勾选目标应用（含微信 / 钉钉等）
作用应用 → 右上角 ⋯  切换「显示系统应用」「注入全部应用」（与返回键同款玻璃按钮 + 玻璃下拉）
地图页               点地图选点，或搜索地点；「我的位置」回到真实位置
地图页 → 开始模拟    开始投递模拟数据
作用应用 → 某应用    单独配置：五项能力各自开关 + 定位点 / 模板 / 坐标系
```

改完配置后：**普通应用要强制停止再打开**；**小程序要「重载 / 重新进入」一次**（小程序会缓存上一次定位）。

## 📖 详细文档

### 运行模式

| 模式 | 说明 |
| --- | --- |
| 应用 Hook | 默认，仅向 LSPosed 作用域内应用提供模拟数据，最安全 |
| 系统 Hook | Hook `system_server` 与电话进程，全局生效；**实验性**，部分 ROM 会导致系统服务重启 |
| Mock Provider | 免 Root；需在开发者选项把本应用设为模拟位置信息应用，系统会标记「模拟位置」 |

### 地图服务与自带凭证

地图凭证由用户自己提供（不内置公共 Key），入口：`更多 → 地图服务` 或 `设置 → 地图服务`。

| 项 | 说明 |
| --- | --- |
| 地图瓦片 | `OpenStreetMap`（WGS-84，免费）/ `高德地图` / `高德卫星`（GCJ-02，页面内部自动纠偏） |
| 搜索 / 逆地理编码 | `OpenStreetMap`（Nominatim，免费无需 Key）/ `高德 Web 服务` / `百度地图` / `Google Maps` |
| 高德 Web 服务 Key | 高德开放平台创建 **Web 服务** 类型 Key |
| 高德 JS API 安全密钥 | `securityJsCode`，可选，仅加载 JS API 时使用 |
| 百度 AK | 百度地图开放平台 **浏览器端 AK**，需开启「地点检索 / 逆地理编码」 |
| Google API Key | 需启用 **Geocoding API**（按量计费） |

高德「Android 平台」Key 需要绑定**包名 + 签名 SHA1**：地图服务页底部会自动读出当前安装包的包名与 SHA1（大写冒号格式，与 `apksigner verify --print-certs` 一致），**点一下即可复制**，也有「一键复制包名 + SHA1」按钮。debug 包与正式签名包的 SHA1 不同，换签名后要在控制台新增一条 Key。

### 地点搜索通道

`地图服务 → 地点搜索` 的取值决定搜索走哪条链路，按顺序回退：

| 配置 | 实际通道 |
| --- | --- |
| 搜索 = 高德 + 填了 **Web 服务 Key** | 高德 REST `place/text`、`geocode/regeo`（结果最全） |
| 搜索 = 高德 + 只填了 **应用 Key（AppKey）** | 高德搜索 SDK，同一个 AppKey 直接可用 |
| 搜索 = OSM / 未配 Key | Nominatim → 不可达或空结果时自动改走 Photon（`photon.komoot.io`） |

> 应用 Key 不能调用 `restapi.amap.com`（会返回 `USERKEY_PLAT_NOMATCH`），只填 AppKey 时由 SDK 承担搜索；国内网络通常访问不了 Nominatim，Photon 兜底是为了避免「点了搜索没反应」。搜索失败的原始错误会写进「运行日志」。

### 外部广播控制（默认关闭）

在 `设置 → 调试与自动化` 中开启后可用：

```bash
adb shell am broadcast -a com.locationinfo.app.action.START -n com.locationinfo.app/.control.ControlReceiver
adb shell am broadcast -a com.locationinfo.app.action.SET_LOCATION \
  -n com.locationinfo.app/.control.ControlReceiver --ed latitude 31.2304 --ed longitude 121.4737 --ef accuracy 5.0
adb shell am broadcast -a com.locationinfo.app.action.STOP -n com.locationinfo.app/.control.ControlReceiver
```

### 按虚拟位置查询基站与 Wi-Fi

> 这两个联网查询功能未经充分测试，可能存在问题，随缘更新。首次使用建议先试查少量范围，避免误用其他位置或消耗过多查询额度。

在「设置 → 网络数据服务」填写 **WiGLE API Name + API Token**（[WiGLE 官方 API](https://api.wigle.net/)）和/或 **OpenCelliD API Key**（[OpenCelliD 官方接口](https://wiki.opencellid.org/docs/api/overview)），阅读并确认相应服务的数据使用条款后保存。保存位于页面顶部；每个凭据输入框右侧可单独清空，仍需保存更改。凭据仅在本机管理端加密保存，不会随模拟模板同步给目标进程。两家服务分别提供 Wi-Fi 与基站查询。

- Wi-Fi 页点击「从 WiGLE 查询附近网络」，基站页点击「从 OpenCelliD 查询附近网络」。只按当前虚拟位置（含正在运行的路线）约 300 米范围查询，不会把真实 GPS 位置发给服务商。
- 每次查询最多获取 24 条记录。Wi-Fi 先预览，确认后保存为独立模板；基站先进入草稿，检查并保存后才会写入模板。查询失败或放弃草稿不会改现有模板，不会启用模拟或自动查询。
- 返回的是历史观测或估算坐标，不是现场扫描结果。Wi-Fi 的 RSSI 未提供实测时为估计值，基站信号按观测强度或默认值生成；未知的 Wi-Fi 加密能力可能在编辑后回落到 WPA2 默认格式。网络标识和制式无法模拟的条目会跳过；无结果、额度耗尽、凭据错误等不会自动重试或回退到其他位置。
- OpenCelliD 每日有免费请求额度，单次区域查询会消耗请求额度，查询结果与 CSV 导入均需保留相应署名。WiGLE 限额随账号历史变化，受 [WiGLE EULA](https://wigle.net/eula.html) 约束，商业用途须事先取得授权；不得把服务商数据作为可共享的公共接口分发。

基站数据来源：[OpenCelliD](https://opencellid.org) · [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/)；Wi-Fi 数据来源：[WiGLE](https://wigle.net)。位置单位经 WGS-84 转换后查询。没有预封装数据或开放代理；转换为模拟模板时会删去部分信号和加密能力，坐标经坐标系转换并限制为 24 条，请保留数据来源和本修改说明。

### 技术栈

- Kotlin 2.5 / AGP 9.5 / Gradle 9.9（wrapper 固定版本），`compileSdk 37`、`minSdk 30`、`targetSdk 36`
- 版本目录 [`gradle/libs.versions.toml`](gradle/libs.versions.toml)：依赖与 SDK 版本的唯一来源，两个模块共用
- libxposed **API 102**：`META-INF/xposed/module.prop` + `java_init.list`，入口 `com.locationinfo.app.xposed.ModuleEntry`
- 配置通道：管理端写入 LSPosed remote preferences（`locationinfo` 组），注入端 `XposedModule.getRemotePreferences` 读取；`config` 键存整体配置，`tick` 键每秒更新当前位置
- UI：MIUIX（`miuix-ui-android` / `miuix-glass-android` / `miuix-nav-android`）+ 自绘地图（Leaflet / WebView）
- 质量门禁：Spotless + ktfmt（Google 风格，2 空格块缩进）、core 层 JVM 单元测试、GitHub Actions 格式与测试检查

### 目录结构

```
app/src/main/java/com/locationinfo/app
├── core/          纯 Kotlin 领域层：地理计算、路径引擎、模型、基站/Wi-Fi/蓝牙/NFC 构造、素材命名规则
├── data/          AppStore（UI 状态）、RemoteBridge（LSPosed 通道）、日志、地理编码、摄像头素材库
├── service/       前台模拟服务、Mock Provider 控制
├── ui/            Compose + MIUIX：地图、路径、基站、Wi-Fi、蓝牙、NFC、摄像头、作用应用、设置、日志
├── xposed/        ModuleEntry、HookContext、ModuleState、各功能 Hook（含 hooks/camera 的画面替换）
└── control/       外部广播控制（默认禁用）

app/src/test/      core 层 JVM 单元测试（地理计算、坐标转换、素材命名）
probe/             端到端验证用最小 App（读取定位/基站/Wi-Fi，并提供相机预览验证页）
docs/              开发契约、架构说明、编码规范、审查标准、端到端测试（索引见 docs/README.md）
assets/            文档配图（logo.png 为方形原图，logo-rounded.png 为文档用圆角矩形版）
tools/             工程脚本：branding（品牌图生成）、e2e（端到端验证）
gradle/            wrapper + libs.versions.toml（版本目录）
.github/           CI 工作流与 PR 模板
```

### 开发与协作

| 文件 | 内容 |
| --- | --- |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 环境准备、常用命令、提交前自检、可提/不可提的改动 |
| [docs/README.md](docs/README.md) | 文档索引与推荐阅读顺序 |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 分层与配置生效链路 |
| [docs/CONTRACTS.md](docs/CONTRACTS.md) | 硬性契约：依赖方向、UI 组件、Hook 写法、踩坑记录 |
| [docs/CODING-STANDARDS.md](docs/CODING-STANDARDS.md) | 编码规范：命名、分层、Compose、协程、Hook、日志、注释 |
| [docs/CODE-REVIEW.md](docs/CODE-REVIEW.md) | 审查标准：分级、四段格式、角度池、专项检查表、放行条件 |
| [CHANGELOG.md](CHANGELOG.md) | 版本变更记录 |

```powershell
# 需要 JDK 21、Android SDK（platform 37.2、build-tools 36）
./gradlew spotlessApply                 # 自动格式化（提交前必跑）
./gradlew :app:assembleDebug            # 模块 APK → app/build/outputs/apk/debug/app-debug.apk
./gradlew :probe:assembleDebug          # 测试探针 APK（可选）
```

## 🧪 端到端验证

`probe` 是一个最小验证 App，用来确认 Hook 是否真的生效：

```bash
adb install -r probe/build/outputs/apk/debug/probe-debug.apk
# 在 LSPosed 作用域中勾选 com.locationinfo.probe，启动模拟后打开它
adb logcat -s Probe
```

它会打印 `getLastKnownLocation`、`requestLocationUpdates`、`getAllCellInfo`、Wi-Fi 扫描结果；配合 `adb shell dumpsys location` 一起看最直观。

## ⚠️ 已知限制

- **运行中改配置需重启目标 App**：LSPosed remote preferences 的变更推送在部分 ROM（本机 HyperOS / Android 16 已复现）不会送达已启动进程；项目另外实现了 abstract unix socket 快照通道，但 Android 16 的 SELinux 默认禁止跨 UID `connectto`，仅在策略放宽或同 UID 场景可用。改作用域 / 开关 / 模板后请强制停止并重开目标应用。
- **系统 Hook 模式属实验性**：只有「运行模式 = 系统 Hook」时才向 `system_server` 安装 Hook；本机 ROM 实测系统级 Hook 会导致 `system_server` 重启，因此默认不把「系统框架」放进作用域，请谨慎手动添加。
- **系统 Hook 与厂商 SDK 的类名随 ROM 版本变化**，采用多候选 + 反射降级，未覆盖时以真实值透传。
- **NFC 无法覆盖系统级 NDEF 分发**（需要系统权限），已实现 Reader Mode 注入与 `Tag` / `Ndef` 读取兜底。
- **蓝牙「真实对外广播」**仅在支持 BLE 外设能力的设备上有效。
- **虚拟摄像头默认只替换拍照与录像成品**：拍照 JPEG、以及「以文件形式保存」的录像会被换成素材画面；取景画面要打开「预览也替换」（实验性，默认关：首次打开相机会被相机驱动拒绝一次，内部自动重试后即可用）。直接读 `YUV_420_888` 帧的应用（部分视频通话、扫码 SDK）仍是真实画面，麦克风（录音）替换也不在本版本内。详见 [`docs/CAMERA-SIM.md`](docs/CAMERA-SIM.md)。
- **隐藏 API 豁免**依赖 LSPosed 注入环境；个别 ROM 需要开启模块的「隐藏 API 豁免」相关选项。
- **地图瓦片**来自 OSM / 高德公开瓦片服务，需要网络。

## 🙏 致谢

- [LSPosed](https://github.com/LSPosed/LSPosed)：注入框架与 libxposed API
- [libxposed](https://github.com/libxposed/api)：模块 API 规范
- [Miuix](https://github.com/compose-miuix-ui/miuix)：界面组件库（玻璃材质 / 顶栏 / 导航栏 / 弹窗）
- [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines)、[kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization)：协程与序列化
- [Leaflet](https://leafletjs.com/) / [OpenStreetMap](https://www.openstreetmap.org/) / [高德开放平台](https://lbs.amap.com/)：地图渲染与瓦片、地点检索
- [Photon](https://photon.komoot.io/)：OSM 搜索兜底通道
- 功能对标 [LocusMimic](https://github.com/ModerRAS/LocusMimic)（MIT）并参考其行为文档
- [Android-CamSwap-OpenSource](https://github.com/zensu357/Android-CamSwap-OpenSource)（GPL-3.0）：虚拟摄像头的接管点、时序与相机 Surface 的踩坑结论参考了它，本仓库按自身约束重写（详见 [`docs/CAMERA-SIM.md`](docs/CAMERA-SIM.md)）

<a id="usage-scope"></a>

## 📄 开源协议

本项目以 **`GPL-3.0-or-later`**（GNU General Public License v3.0 或更高版本）发布：

| 文件 | 内容 |
| --- | --- |
| [LICENSE](LICENSE) | 协议声明 + 第三方组件清单（`SPDX-License-Identifier: GPL-3.0-or-later`） |
| [COPYING](COPYING) | GPL-3.0 正文，逐字未改 |

你可以自由使用、复制、研究、修改与分发本项目；**分发修改版或二进制构建时必须按 `GPL-3.0-or-later` 提供对应源码并保留同等协议义务**。第三方组件仍各自遵循其上游协议，详见 [LICENSE](LICENSE)。

> **专有组件例外**：`app/libs/amap-search-9.7.1.jar`（高德地图检索 SDK）是第三方专有组件，**不受上述 GPL 授权覆盖**，仍按高德开放平台条款使用。想让分发的 APK 完全落在 GPL 范围内，去掉这个 jar 并改用「地图服务 → 高德 Web 服务 Key」的 REST 通道即可（见[地点搜索通道](#地点搜索通道)）。

> **上游归属**：虚拟摄像头功能的接管点与踩坑结论参考了 [Android-CamSwap-OpenSource](https://github.com/zensu357/Android-CamSwap-OpenSource)（GPL-3.0，与本项目 `GPL-3.0-or-later` 兼容）。本仓库的代码是按自身约束重写的，归属声明同时写在 [LICENSE](LICENSE) 与 [`docs/CAMERA-SIM.md`](docs/CAMERA-SIM.md)。二次分发时请保留这处归属。

项目名称、图标与维护者身份不随本协议授予商标权；公开 fork 与二次分发请明确标注「修改版 / 非官方」。

仅在合法、已授权的测试环境中使用。
