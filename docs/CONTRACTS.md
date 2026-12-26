# LocationInfo 开发契约（所有模块必须遵守）

本文件是并行开发时的唯一契约来源。实现某个功能前，请先读本文件，再读下面列出的相关源码。

## 项目定位

Android 11+（minSdk 30 / compileSdk 37 / targetSdk 36）的 **LSPosed 模块**，使用 **libxposed API 102**
（`io.github.libxposed:api:102.0.0`，运行时由 LSPosed 注入）。同一个 APK 既是「管理器 App」（Compose + MIUIX UI），
也是注入到目标进程的 Hook 代码。功能对标 LocusMimic：模拟定位、基站模拟、Wi-Fi 模拟、蓝牙模拟、NFC 模拟、路径模拟。
**不含账号登录 / 授权 / 付费**。

## 构建

```powershell
# 用仓库自带 wrapper（Gradle 9.9）
./gradlew --no-daemon :app:assembleDebug
adb -s <设备序列号> install -r app\build\outputs\apk\debug\app-debug.apk   # 序列号用 adb devices 查
```

> 离线环境装不上 wrapper 的 distribution 时，用本机 Gradle 9.9 直接跑同一条命令即可。

**版本与依赖**：所有版本号只写在 [`gradle/libs.versions.toml`](../gradle/libs.versions.toml)，build 脚本用
`libs.xxx` 访问器引用；**禁止在 `build.gradle.kts` 里硬编码版本号**。改依赖 = 改版本目录 + 同步
[`LICENSE`](../LICENSE) 的第三方组件清单。

**只有 Lead 会执行构建**。子模块不要运行 gradle（会互相抢占工程锁）。

Release 包（上真机自测用）：

```powershell
./gradlew --no-daemon :app:assembleRelease
# 产物：app\build\outputs\apk\release\app-release.apk（versionName 1.0.0）
adb install -r app\build\outputs\apk\release\app-release.apk
```

- **版本号**：`versionName` / `versionCode` 默认 `1.0.0` / `1`，发布时由 CI 用 `-PversionName` /
  `-PversionCode` 覆盖（tag → 版本名，`run_number` → versionCode）。**不要在脚本里写死 tag 版本**。
- **签名**：四项环境变量（`RELEASE_KEYSTORE_PATH` / `_PASSWORD` / `RELEASE_KEY_ALIAS` / `RELEASE_KEY_PASSWORD`）
  齐全且文件存在时用正式签名，否则回落到 `signingConfig = debug`（V2，证书 `CN=Android Debug`）。
  debug 签名能和自己本机构建的包互相覆盖，但**不能覆盖正式签名包**，反之亦然。
- `lint { checkReleaseBuilds = false }`：AGP lint 的 `PrivateApiDetector` 分析 `HiddenApi.kt` 会内部崩溃，
  需要静态检查时单独跑 `:app:lintDebug`。
- **Release 开 R8**：`isMinifyEnabled = true` + `isShrinkResources = true`，保留规则在
  `app/proguard-rules.pro`（LSPosed 入口 `com.locationinfo.app.xposed.**`、`core.model.**` 及枚举名、
  高德检索 `com.amap.**`）。R8 后 release ≈ **4.6 MB**（debug 仍不混淆、约 74 MB）。
  **改动保留规则后必须真机验证**：LSPosed 日志有 hook 安装记录、目标应用能拿到模拟数据；
  `META-INF/xposed/java_init.list` 里的类名不能被改名。
- `packaging.jniLibs` 仍保留 `**/libAMapSDK_MAP_*.so` 排除（防止将来又把带原生库的 SDK 加回来）。
格式化统一用 Spotless + ktfmt（Google 风格，2 空格）：改完代码跑 `./gradlew spotlessApply`，
`spotlessCheck` 不通过视为未完成。

### 高德 SDK（改依赖前必读）

- **不再依赖 `com.amap.api:3dmap`**：地图是 WebView + Leaflet（`ui/map/MapView.kt`），原生地图
  （原 `AmapMapView.kt`）已删除；3dmap 的 jar 有 18MB（含 32MB 原生库与样式资源），是之前 66MB 安装包的主因。
  要重新引入原生地图，需要同时把 `AmapMapView` 代码、`jniLibs` 排除项去掉，并重新评估包体。
- `com.amap.api:search:9.7.1`（Maven Central）：官方原版检索 SDK（POI / 逆地理编码，纯 Java，
  0 处 `loadLibrary`）。以前为了让 3dmap 和它共存，曾把 `com.amap.apis.utils.core.api.AMapUtilCoreApi` /
  `NetProxy` 两个重复类裁掉；现在没有 3dmap，**直接用官方原版依赖，不要再裁剪**。升级只改
  `gradle/libs.versions.toml` 里的 `amap` 版本号。
- **不再把专有 jar 放进仓库**：以前是 `app/libs/amap-search-9.7.1.jar`，但 GitHub Actions 的 secret 有
  48KB 上限、装不下 778KB 的 jar，而且随仓库分发等于替别人再分发闭源组件。现在走 Maven Central
  （Amap 官方自己发布的同一份 jar），任何 fork 都能直接构建，协议见 [`LICENSE`](../LICENSE)。

## 开源协议

- 本项目按 **`GPL-3.0-or-later`** 发布：[`LICENSE`](../LICENSE)（声明 + 第三方组件清单）、[`COPYING`](../COPYING)（GPL-3.0 正文）。
- `COPYING` 是 FSF 原文，**只在更换协议版本时整体替换，任何情况下不要编辑正文**。
- 新增 / 升级 / 移除依赖时，必须同步 `LICENSE` 里的第三方组件清单，并确认新依赖的协议与 GPL-3.0 兼容
  （Apache-2.0 / MIT / BSD / EPL 可以；专有 SDK 不行）。
- 当前唯一的专有组件是 `app/libs/amap-search-9.7.1.jar`（高德检索 SDK），已在 `LICENSE` 里标注为
  「不受 GPL 覆盖」。**再加专有组件等于让分发出去的 APK 无法合规**，先讨论再动。
- 协议条款只在 `README.md` 的「开源协议」小节讲一次，别在其它文档里复述。

## 代码约定

- 包名 `com.locationinfo.app`，Kotlin，协程 + StateFlow，无 DI 框架。
- UI 只允许使用 **MIUIX** + `androidx.compose.foundation`/`ui`。**禁止 material / material3 组件**。
- 不要新增 gradle 依赖。缺少能力时在结果里说明。
- 注释用中文或英文均可；用户可见文案必须是中文。
- Hook 代码：**任何异常都不能影响目标进程**，所有反射 / hook 必须 try-catch 或使用现有辅助函数。
- 不要修改别人负责的文件；需要改共享文件时在完成汇报里说明。

## 现有基础设施（先读这些文件）

| 文件 | 作用 |
| --- | --- |
| `app/src/main/java/com/locationinfo/app/core/model/Models.kt` | 全部数据模型（可序列化） |
| `app/src/main/java/com/locationinfo/app/core/geo/Geo.kt` | `GeoPoint`、距离/方位/插值、WGS84/GCJ02/BD09 转换 |
| `app/src/main/java/com/locationinfo/app/core/route/RouteEngine.kt` | 路径引擎、跑道生成、摇杆、抖动 |
| `app/src/main/java/com/locationinfo/app/data/AppStore.kt` | **UI 唯一状态源**：`AppStore.config` (StateFlow)、`AppStore.update {}` |
| `app/src/main/java/com/locationinfo/app/data/AppLog.kt` | 运行日志 + 当前 tick 的 StateFlow |
| `app/src/main/java/com/locationinfo/app/data/RemoteBridge.kt` | 与 LSPosed 服务通信，写 remote prefs |
| `app/src/main/java/com/locationinfo/app/data/AppSignature.kt` | 读本机安装包的包名 / 签名 SHA1（高德 Android Key 绑定用） |
| `app/src/main/java/com/locationinfo/app/data/MapGeocoder.kt` | 地点搜索 / 逆地理编码路由：高德 Web Key → REST，只有 AppKey → 高德搜索 SDK，其余 → OSM / Photon |
| `app/src/main/java/com/locationinfo/app/data/CoverageApi.kt` | WiGLE / OpenCelliD 只读查询：仅由管理端显式触发，虚拟点统一 WGS-84；错误不得改写已有模板 |
| `app/src/main/java/com/locationinfo/app/data/CoverageCredentialsStore.kt` | 网络服务凭据的唯一存储，管理端私有；禁止放进 `AppConfig`、远程偏好或模板 |
| `app/src/main/java/com/locationinfo/app/data/AmapSdkGeocoder.kt` | 高德搜索 SDK（`com.amap.api:search`）封装，用 AppKey 做 POI 搜索与逆地理编码 |
| `app/src/main/java/com/locationinfo/app/xposed/HookContext.kt` | Hook 辅助（`hook`、`hookByName`、`hookAll`、`clazz`、日志） |
| `app/src/main/java/com/locationinfo/app/xposed/ModuleState.kt` | **Hook 侧唯一状态源**：`ModuleState.config` / `.tick` / `.fixFor(pkg)` |
| `app/src/main/java/com/locationinfo/app/xposed/util/Reflect.kt` | 反射工具：`construct`、`constructByTypes`、`field`、`callName` … |
| `app/src/main/java/com/locationinfo/app/xposed/util/HiddenApi.kt` | 隐藏 API 豁免 |
| `app/src/main/java/com/locationinfo/app/service/SimulationService.kt` | 前台服务：1 Hz 推进路径、写 tick、Mock Provider |

### Hook 安装约定

每个功能模块提供一个入口对象：

```kotlin
package com.locationinfo.app.xposed.hooks.<feature>

object XxxHooks {
    fun install(ctx: HookContext)
}
```

Lead 会在 `ModuleEntry` 里调用它。`ctx.packageName` 是当前进程包名，`ctx.classLoader` 用于查找目标类。

Hook 内部必须自己判断是否生效：

```kotlin
if (!ModuleState.isPlaying() || !ModuleState.isTargetProcess()) return chain.proceed()
```

### UI 约定

每个功能页面提供一个 Composable：

```kotlin
package com.locationinfo.app.ui.screens.<feature>

@Composable
fun XxxScreen(onBack: () -> Unit)
```

状态读取：`val config by AppStore.config.collectAsState()`；修改：`AppStore.update { it.copy(...) }`。
**不要**直接把配置写进 SharedPreferences（仅 [CoverageCredentialsStore](../app/src/main/java/com/locationinfo/app/data/CoverageCredentialsStore.kt) 等仅管理端使用的私密数据有独立存储例外）。

### 顶栏与滚动

`ScreenScaffold` 内部创建官方 `MiuixScrollBehavior` 并放进 `LocalTopBarScrollBehavior`，
页面把 `.topBarScroll()` 挂在自己的滚动容器上（`verticalScroll` / `LazyColumn` 之前），
顶栏就会按官方行为走：大标题 → 上滑收缩成小标题 → 下滑恢复。
新增可滚动页面时别忘了这一行，否则顶栏不会跟着滚动。

### 作用域同步（LSPosed）

模块内勾选应用只写配置；真正决定注入哪些进程的是 **LSPosed 作用域**。`RemoteBridge` 提供：

- `requestScope(list)`：加入作用域，LSPosed 会弹一次系统确认（`OnScopeEventListener` 回调刷新 `RemoteBridge.scope`）
- `removeScope(list)`：直接移出
- 作用域变化后，已启动的目标应用要强制停止再打开才会生效

`AppsScreen` 顶部有作用域状态条（已同步 / 不同步 / 未连接），勾选与取消会自动调用上面两个接口。

### 地图

地图统一走 `MapView`（Leaflet + WebView，OSM / 高德公开瓦片）。原生 `AmapMapView` 暂时停用：
本机实测原生 MapView 渲染为空白；高德 AppKey 只用于「搜索 SDK」与 REST 搜索。
WebView 的地图容器尺寸由 Compose 侧 `LI.setSize(w,h)` 推送，且**必须传 CSS 像素**
（物理像素 / `LocalDensity.density`）：

- 不推尺寸：WebView 首次布局的视口高度是 0，Leaflet 按 0 高度初始化 → 只有底色、没有瓦片和标记
- 推物理像素：页面被当成 3 倍宽的视口再整体缩放去适配 → 画面糊成一团
- 推 CSS 像素：视口 1:1，瓦片清晰；高德瓦片另用 `scale=2` 取 512px 图，高 DPI 屏更清楚

### 生效时机（排查「改了没生效」先看这里）

- 普通应用：配置变更后要**强制停止再打开**（Hook 在进程启动时安装）
- **微信小程序**：小程序会缓存上一次的定位，改完模拟点要**重载小程序**（右上角 … → 重新进入/重载）
  才会重新取位置；小程序渲染在 `xweb_sandboxed_process`（隔离进程，LSPosed 注入不到），
  但 `wx.getLocation` 的本地定位仍走 `appbrand` 进程，Hook 是生效的
- 门店/城市这类**服务端判定**（按出口 IP 或账号地区）不受 GPS 伪造影响

### 目标应用身份：用进程名推导，不要用 `PackageLoadedParam.packageName`

`PackageLoadedParam.packageName` 是「本进程里加载的某个包」，一个进程可能回调多次（微信会注入
`com.miui.contentcatcher` 之类）。用它当目标包名会导致**按应用配置永远查不到**（表现为只有全局配置生效）。

正确做法（见 `ModuleEntry`）：

```kotlin
val targetPackage = processName.substringBefore(':')   // com.tencent.mm:appbrand0 → com.tencent.mm
if (!param.isFirstPackage) return                     // 只对首个包装 Hook，避免重复 Hook
```

`ModuleState.attach(prefs, targetPackage)` 与 `HookContext.packageName` 都用这个值。

### 生效判断只看「持久化总开关」

`AppConfig.simulationEnabled`（默认 true）是唯一的生效开关，Hook 侧：

```kotlin
ModuleState.simulationActive() = config.simulationEnabled        // 不看应用是否在跑
ModuleState.featureEnabled(f, pkg) = simulationActive() && isTargetProcess() && config.featureEnabled(f, pkg)
```

`AppConfig.playing` 只表示「前台服务是否在推进」（路径 / 每秒 tick），**不参与生效判断** —— 服务被系统
杀掉、管理端应用没打开，都不影响目标应用拿到模拟数据（配置由 LSPosed 远程偏好持久化）。

界面语义：地图页「开始模拟」= `simulationEnabled=true` + 启动服务；「停止模拟」= 两者都关。

### `playing` 的语义（别再被服务生命周期重置）

`AppConfig.playing` 表示**用户想模拟**，不是「前台服务正在跑」：

- 只有用户点「开始模拟 / 停止模拟」才改它
- `SimulationService.shutdown()` **不能**把 `playing` 置 false（服务被系统杀掉时会把模拟一起关掉，
  目标应用立刻退回真实定位，表现为「昨天还能用，今天又失效了」）
- 应用启动时若 `playing=true` 会自动把前台服务拉起来（路径推进需要它）
- 即使服务没起来，Hook 侧 `fixFor()` 也会退回 `config.location` 的固定坐标

### 按应用配置（作用应用）

**应用列表的数据来源**：`PackageManager`，不依赖任何外部项目。

- 默认 `queryIntentActivities(MAIN/LAUNCHER)`（即桌面能看到的那批），结果缓存在 `cacheDir/app_inventory.json`；
- 打开「显示系统应用」时再补一次 `getInstalledApplications(FLAG_SYSTEM)`，把没有启动图标的系统包
  （`android`、`com.android.systemui` 等）也列出来；
- 需要 manifest 里的 `QUERY_ALL_PACKAGES`（安装即生效，**没有运行时授权对话框**）；
  如果没有这个权限或系统限制查询，列表会为空，界面会提示去检查。

**「注入全部应用」不可用**：LSPosed 只把模块注入到作用域内的应用，配置层无法全局注入。
`AppScopeConfig.hookAllApps` 是历史字段（保留只为兼容旧配置反序列化），界面已移除该开关，
作用域卡片里有一行说明「注入哪些应用由 LSPosed 作用域决定」。

`AppOverride` 里既有「能力开关」也有「详细配置」，两者都是三态（`null` = 跟随全局）：

| 字段 | 作用 |
| --- | --- |
| `location / cellular / wifi / ble / nfc / camera` | 该应用是否启用这项能力 |
| `latitude / longitude` | 该应用使用的固定位置（Hook 侧 `ModuleState.fixFor(pkg)` 优先用它） |
| `wifiProfileId / cellularProfileId / bleProfileId / nfcProfileId / cameraMediaId` | 该应用使用的模板 / 摄像头素材 |

Hook 侧统一通过 `ModuleState.featureEnabled(SimFeature.X, pkg)` 与
`config.activeWifiProfile(pkg)` 这类**带包名**的解析函数取值；新增 Hook 时不要再直接读全局 `config.xxx.enabled`。
界面入口：作用应用 → 点应用名。

### 定位 Hook 的覆盖点（微信踩过的坑）

`LocationManager` 有 4 条容易被漏掉的路径，缺一条就会出现「某些 App 不生效」：

1. `getLastKnownLocation` ✔
2. `getCurrentLocation` ✔
3. `requestLocationUpdates`（12 个重载）✔
4. **`requestSingleUpdate`（一次性请求）** ✔ —— 微信「发送位置」就走这条；不 Hook 它，
   微信拿到的是系统最后一次真实定位（室内 GPS 无结果 → 退回网络定位），表现为「模拟不生效」。
   `dumpsys location` 里能看到这种请求是 `Request[@+1s0ms HIGH_ACCURACY] … locations = 0`。

排查顺序：先看 `dumpsys location` 里目标包的注册类型，再看本模块日志有没有 `… 命中`（需要 `logLevel=3`）。

## 虚拟摄像头（Camera1 / Camera2 画面替换）

实现说明与排障见 [`CAMERA-SIM.md`](CAMERA-SIM.md)。这里只列**不能违反的契约**。

### 数据与通道

- 素材导入后**必须复制**进模块私有目录 `files/camera/`（`CameraLibrary`），不许只记用户选的 `content://`：
  SAF 授权可以被用户撤销，撤销后播放中途就会失败。
- 注入进程读不到模块私有目录（不同 UID）。素材跨进程**只走 LSPosed 远程文件**
  （`XposedService.openRemoteFile` 写入 / `XposedInterface.openRemoteFile` 读取；目录只有本模块与 LSPosed
  能读，与被注入的应用是谁无关）。**禁止**为了传素材新增导出组件（早期用过 `CameraMediaProvider`，已经移除：
  任何应用都能通过 authority 探到模块）。
  **文件名校验只有一处**：`core/camera/CameraRules.isSafeFileName`（有单测），两端都调它，不许各写一套。
  为什么不走导出组件：真机与模拟器都出现过 `No content provider`（系统相机、部分应用解析不到导出组件），
  表现为预览全黑；远程文件既不依赖目标应用的 provider 解析，也不留探测面。
- `CameraConfig.mediaId` 只是个 id；真正要读文件的是 `CameraMedia.fileName`。

### Hook 约定

- 生效判断：`ModuleState.featureEnabled(SimFeature.CAMERA)` + 至少一个可用素材
  （`CameraSurfaceMap.shouldHijack()`）。**摄像头不受「开始模拟」总开关约束**，和 Wi-Fi / 蓝牙一致。
  注意两档判断别混用：**改相机会话**（预览替换）走 `shouldHijack()`（含实验性开关 `previewReplace`）；
  **不改会话**的路径（拍照换 JPEG、录像换成品文件）只走 `isEnabled()` —— 用 `shouldHijack()` 会让
  「预览也替换」关着（默认）时拍照/录像替换一起失效。
- 装 Hook 的入口是 `hooks/camera/CameraHooks.install(ctx)`，在 `HookInstaller.install` 里以
  `HookSurface.CAMERA` 挂上；每条 Hook 体内**先判生效、不生效立刻 `chain.proceed()`**。
- **失败必须放行真实相机**（fail-open）：`eglCreateWindowSurface` 失败、会话改写失败、素材打不开时，
  一律走 `chain.proceed()` 用应用原来的 Surface —— 宁可没替换，也不要给目标应用一片黑。
- **假 Surface 必须被消费**：交给相机的假 `SurfaceTexture` 要 `CameraGlRenderer.attachDrain()` 读掉，
  否则相机 HAL 会堵在 `dequeueBuffer`，预览直接卡死（真机复现过）。
- **输出窗口表面必须跟随应用 Surface 的几何**：`SurfaceView` 的 `setFixedSize` / 布局变化发生在相机起来
  之后，早先建的 EGL 窗口表面会被 `BLASTBufferQueue` **拒绝**（日志
  `rejecting buffer:active_size=... requested_size=... buffer{size=...}`），`eglSwapBuffers` 却返回成功 ——
  表现就是「日志说渲染了、界面全黑」。所以 `CameraGlRenderer.ensureWindowSurface()` 每帧比对几何并重建，
  只在通过时才算画成功（模拟器上 `1080x1800 -> 1280x720` 重建后画面才出来）。
- **会话输出与请求目标必须同时改写**：只改 `addTarget` 不改 `createCaptureSession` 的输出，HAL 会拒绝
  （真机 MIUI 相机表现为 `onConfigureFailed` → `onCameraException` → 「相机打不开」）；反过来只改会话不改
  请求会拿到黑画面。
- **必须 hook 全部 `createCaptureSession*` 重载**：包括 `Executor` 版本，以及回调藏在
  `SessionConfiguration.mStateCallback` 里的隐藏单参数版本（MIUI 相机走的就是它）。只 hook
  `(List, StateCallback, Handler)` 会出现「addTarget 换了、会话没换」的致命组合。
- **每个会话最多接管 3 个输出面**（`CameraSurfaceMap.hijackCandidates`）：应用可能一次开 8 个输出，
  全量替换等于 8 条渲染链路 + 8 个 MediaPlayer，既慢又更容易被 HAL 拒绝。
- **相机相关线程名必须中性**（`CameraThread` / `CameraBackground` / `CameraPhoto`）：目标应用能通过
  `/proc/self/task/*/comm` 与 `Thread.getAllStackTraces()` 看到；不要出现 `CameraGL-*` / `CamPlayer-*`
  这类自报家门的名字。
- **预览替换是实验性开关**（`camera.previewReplace`，默认关）：默认不动相机会话 —— 拍照换 JPEG、录像换成品
  文件都不需要改会话；打开后才替换预览 Surface。**接管会话的第一次 `endConfigure` 可能被 HAL 拒**
  （真机 MTK 与 AVD 实测都是「第一次失败、第二次成功」），所以失败时先原样重试一次（`HIJACK_RETRY_DELAY_MS`），
  不要直接回退 —— 那是上一版「MTK 上预览替换不可用」的真正原因。
- **带录像输出的会话整体放行**：会话里出现 `MediaRecorder.getSurface()` / `MediaCodec.createInputSurface()`
  的 Surface 时不要接管 —— 真机 MTK 平台实测，这类会话换任何一路都会被 HAL 拒绝，应用会报「相机打开失败」。
- **录像靠「换成品文件」而不是换画面**（`RecordedMediaHooks`）：记录 `setOutputFile` / `MediaMuxer` 的路径，
  在 `stop()/release()` 之后用素材覆盖。只支持文件路径形态；`FileDescriptor` / MediaStore URI 不支持。
  **必须只覆盖「确认在录视频」的成品**（`MediaRecorder.getSurface()` 调过、`MediaMuxer` 加过 `video/*` 轨道）——
  录屏 / 语音 / 音频导出也走这两个类，不设闸会把用户文件写坏。临时文件用**中性名** `<成品名>.tmp`，
  不许出现模块缩写（隐身面）。
- **`OutputConfiguration` 的 Surface 字段要探测 `mSurface` 与 `mSurfaces` 两种**：Android 15 只有后者，
  只找前者会静默跳过改写。
- **`ImageReader` 的 Surface 一律保留真实**：拍照要靠真实采集流程，只在
  `acquireNextImage` / `acquireLatestImage` 之后覆盖 JPEG 的 plane buffer。
- **回退是阶梯，不是一步**：`onConfigureFailed` →（阶段 0）**原样重试接管** →（阶段 1）失败才
  `markBypassed`（只置标记、**不拆**假 Surface，拆了重试会报 `Surface was abandoned`）+ 把 Builder 里的假目标
  改回真实 Surface + 撤销改写 → 延后 `RETRY_FALLBACK_DELAY_MS` 用原始参数重调原方法 → 还失败才
  `bypassCurrentDevice` 清理、把失败交回应用，并把「这台机器接管不了」记到**进程级**（`hijackUnsupported`，
  之后不再尝试；否则应用每次开相机都失败一次）。
- **请求目标在 `build()` 时对齐，而且只用公开 API**：`addTarget` 早于会话创建（那一刻假面还不存在），所以
  它只记录「Builder → 原 Surface」；等 `CaptureRequest.Builder.build()`（会话已配好）再按真实状态对齐：
  接管成功 → 换成假面，已回退 → 换回真面。隐藏构造器 `CaptureRequest.Builder(CaptureRequest)` 在真机
  Android 16 上**拿不到**，不许当主路径；不对齐的话应用会在 `setRepeatingRequest` 抛
  `target not part of session`，表现就是「相机打不开」。
- 假预览面固定 `1280×720`（`CameraSurfaceMap.PREVIEW_WIDTH/HEIGHT`）：应用 Surface 的尺寸读不到，
  改写失败时整体放弃，不做「半套替换」。

### 已知缺口（改这一块前先看）

YUV_420_888 取帧不替换、麦克风不替换、Camera1 的 NV21 预览回调不触发、高速/可重处理会话不处理。
完整清单与原因见 [`CAMERA-SIM.md`](CAMERA-SIM.md) §6。

## UI 组件库（必须复用）
`app/src/main/java/com/locationinfo/app/ui/components/Ui.kt`：

> **玻璃框架（2026-12 起）**：`ScreenScaffold` 的顶栏是 **GlassTopAppBar 叠加在内容之上**，
> 不再用 `Scaffold` 把内容挤到顶栏下面。因此 `content` 拿到的 `PaddingValues`
> **必须写在滚动容器内部**，否则内容不会从玻璃顶栏 / 导航栏下面穿过：
>
> ```kotlin
> ScreenScaffold(title = "设置", onBack = onBack) { padding ->
>     Column(
>         Modifier.fillMaxSize()
>             .verticalScroll(rememberScrollState())          // 先滚动
>             .padding(top = padding.calculateTopPadding())    // 再让出顶栏
>             .padding(bottom = 32.dp + padding.calculateBottomPadding()) // 再让出悬浮导航栏
>     ) { ... }
> }
> ```
>
> LazyColumn 页面用 `contentPadding = PaddingValues(top = ..., bottom = ...)`（见 `AppsScreen` / `LogScreen`）。
> 底部悬浮玻璃导航栏高度由 `LocalBottomBarInset` 提供；悬浮面板（地图页控制卡、路径页面板）
> 用它整体上移，避免被导航栏压住。
>
> `ui/components/Glass.kt` 提供 `LocalGlassBackdrop`（`LayerBackdrop?`，玻璃组件的采样源）与
> `LocalBottomBarInset`。`AppRoot` 只在非地图页提供 Backdrop：地图 / 路径页主体是原生
> WebView / 高德 SDK 视图，Compose 的 GraphicsLayer 录不到这些像素，采样会得到黑块。
> **Backdrop 的录制层里不能包含它的消费者**（玻璃栏本身），否则 `RenderThread` 会采样环递归崩溃。
>
> 底部导航栏是「居中悬浮胶囊」：`Modifier.widthIn(max = 340.dp)`（4 个入口各约 85dp）、
> 高度 `BottomBarHeight = 68.dp`、材质 `GlassStyles.BionicMediumNormal`
> （HyperOS 4 的柔光 / 仿生玻璃着色）、外侧 24dp 边距。**底部占位不再写死常量**：官方
> `GlassNavigationBar` 会按系统导航条自己加底部外边距（≤16dp→20dp / ≥28dp→系统值 / 其余→12+系统值），
> 所以 `AppRoot` 用 `BottomBarHeight + 该外边距` 推 `LocalBottomBarInset`（三键导航 116dp、手势 92dp）。
> 改高度时同步 `BottomBarHeight` 与 `GlassNavigationBar(height = …)`。

- `ScreenScaffold(title, subtitle, onBack, actions, floatingActionButton, extraBottom, overlay, content)`
- `SectionCard { ... }`、`SectionTitle(text)`
- `SettingRow(title, summary, onClick, enabled, trailing)`
- `SwitchRow(title, checked, onCheckedChange, summary, enabled)`
- `DividerRow()`、`PrimaryButton(text, onClick, modifier, enabled)`、`SecondaryButton(...)`
- `LabeledField(label, value, onValueChange, keyboardType, ...)`
- `InfoRow(label, value, valueColor)`、`StatusPill(text, color)`、`Dot(color)`、`EmptyHint(text)`
- `SegmentedOptions(options, selectedIndex, onSelect)`、`AppIcon(@DrawableRes icon, ...)`

### Preference 迁移（2026-12 起，Wi-Fi 页已完成）

设置类页面统一改用 **官方 `miuix-preference` 组件**，容器 / 分割线 / 只读行 / 脚注从
`ui/components/Preference.kt` 取，不要再手写 `SwitchRow` / `SettingRow` 拼装：

| 需求 | 用 |
| --- | --- |
| 分组（`SmallTitle` + 玻璃卡片） | `PreferenceGroup(title) { ... }` |
| 开关行 | 官方 `SwitchPreference(title, summary, checked, onCheckedChange)`（**点整行即切换**，不是只点开关） |
| 可点击 / 进二级页 | 官方 `ArrowPreference(title, summary, startAction, endActions, onClick)` |
| 多选一（模板 / 档位） | 官方 `OverlayDropdownPreference(items, selectedIndex, title, onSelectedIndexChange)` |
| 行间分割线 | 官方 `HorizontalDivider(Modifier.padding(start = PreferenceRowInset))`（左侧缩进 `PreferenceRowInset`，与行文字对齐） |
| 只读键值行 | `InfoPreference(title, value, valueColor)` |
| 分组脚注 | `PreferenceHint(text)` |
| 纯说明行（标题 + 摘要、不可点） | 官方 `BasicComponent(title, summary)` |

约定：

- **行内边距用组件默认值（16dp）**，不要再传 `Metrics.rowPaddingH`（20dp），否则行文字与分割线错位。
- 行与行之间放官方 `HorizontalDivider`（缩进 `PreferenceRowInset`）；卡片外边距仍用 `Metrics.pageMargin`。
- 弹窗里的长文本（更新说明、日志片段）必须**限高 + 内部滚动**（`heightIn(max) + verticalScroll`），并做纯文本降级：
  markdown 走 `core/util/PlainText`，不允许把 `**` / `##` 原样丢给用户；超过阈值给「可上下滑动查看完整说明」提示。
- 设置项**只留名称**，不写解释性 summary（2026-12 起）：`SwitchPreference` / `ArrowPreference` /
  `OverlayDropdownPreference` 都不传 `summary`；只有承载数据的行（热点 BSSID、模板名 + 运行状态）保留副行。
- 分组标题（`SectionTitle` → `SmallTitle`）左对齐行文字（`pageMargin` 12 + `PreferenceRowInset` 16 = **28dp**），
  上下用官方默认 8dp；不要再叠加额外的 start / bottom 偏移（之前 +6/+8 会让标题偏右、离卡片太远）。
- 编辑类面板要么放在被点行附近并 `bringIntoViewRequester` 自动滚入视野，要么改用 `AppDialog`
  （见 `ui/components/AppDialog.kt`），不能出现「点了没反应」的屏外面板。
- 迁移进度：**全部完成**。`Ui.kt` 里的旧封装（`SwitchRow` / `SettingRow` / `InfoRow` / `SegmentedOptions`）
  已全部删除，项目里不再有"自绘设置行 / 分段选择器"：
  - 设置型页面与按应用弹窗：`SwitchPreference` / `ArrowPreference` / `OverlayDropdownPreference` / `InfoPreference`；
  - 地图 / 路径操作面板：多选一用 `OverlayDropdownPreference`（瓦片源、坐标系、运行模式、模拟模式），
    切页用官方 `TabRow`（控制 / 路点 / 收藏），滑杆与拖拽仍是 `androidx.compose.foundation` 自绘。
  新增运行时不要再自己拼 Row + Switch，直接从 `ui/components/Preference.kt` 取。

### 顶栏玻璃（`GlassTopAppBar`）的五个必守项

这些都是「顶栏背景看起来坏了 / 内容不跟着动」的真实原因，改 `ScreenScaffold` 前先读：

1. **页面底色必须是 `MiuixTheme.colorScheme.surface`**（不是 `background`）：顶栏的背景带
   `bandBrush` 与渐进模糊的 scrim 都按 `surface` 取色。Miuix 暗色 palette 里 `surface = Color.Black`、
   `background = #242424`，**暗色下纯黑是官方默认**（官方 `Scaffold` 的 `containerColor` 就是 surface，
   示例页也是 `background(surface)`），不要为了"不那么黑"改回 `background`——改了背景带 / scrim 就会
   与页面不一致，顶部会压出一条更暗的渐变带。
2. **Backdrop 采样层按官方写法建**：`rememberLayerBackdrop { drawRect(surface); drawContent() }`
   （`AppRoot` 里的 `pageBackdrop`）。采样区里没有不透明背景时，渐进模糊会采到透明像素，
   顶栏那块直接变黑；只靠把 `.background()` 挪进 `layerBackdrop` 也不够稳。
3. **滚动连接按官方 `pageScrollModifiers` 的顺序挂**：先 `scrollEndHaptic()`（可关），
   再 `overScrollVertical(onOffsetChanged = …)`（回调要 `remember`），最后
   `nestedScroll(behavior.nestedScrollConnection)`，并 `.fillMaxHeight()`（见 `Modifier.topBarScroll()`），
   否则回弹 / 越界时顶栏状态对不上。
   **页面滚动容器必须同时传 `overscrollEffect = null`**：`MiuixTheme` 已注入
   `MiuixOverscrollFactory`，再叠一层 `overScrollVertical` 就是两份弹簧（拖拽阻尼×2、回弹距离异常）。
4. **顶栏用显式重载传 `isContentScrolled`**，语义取官方默认：
   `contentOffset < -1 || overscrollOffset < -1`（首页等价于 `listState.canScrollBackward`）。
   它同时驱动玻璃按钮上浮与「背景带 / 渐进模糊」是否显示，不要依赖库内部推导，
   也不要用 `collapsedFraction` 抢先触发（那会让按钮在顶栏刚开始动时就浮起）。
5. **内容让位高度要跟随收缩**：`ScreenScaffold` 传出去的 `PaddingValues.calculateTopPadding()`
   按 `scrollBehavior.state.collapsedFraction` 在「展开高度 → 收起高度」之间插值；
   收起高度用**收到底那一刻的实测值**，不要写常量 52dp——官方布局是
   `contentTop = max(collapsedHeight, subtitleY + subtitleH + 8dp)`，带副标题或大字号时是 56~77dp。
   写死成展开高度会出现「标题缩上去了、下面内容没跟着上移」的空档。
6. **底部让位** = `max(navigationBars.bottom, LocalBottomBarInset) + extraBottom`：
   二级页没有悬浮底栏，只给 24dp 会让最后一项被系统导航条压住。
   页面需要额外留白时用 `ScreenScaffold(extraBottom = …)`，**不要**在组合期自己调
   `padding.calculateTopPadding()`（那会让顶栏每收一帧就重组整页）。
7. **键盘**：edge-to-edge 下 `adjustResize` 不生效，`ScreenScaffold` 的内容容器已挂
   `Modifier.imePadding()`；新增全屏容器时记得同步，否则底部输入框会被键盘盖住。
8. **横向安全区（横屏刘海 / 侧边导航条）**：安全区取 `systemBars ∪ displayCutout`，
   `GlassTopAppBar` 必须 `defaultWindowInsetsPadding = false`，由
   `contentModifier = windowInsetsPadding(横向) + windowInsetsPadding(顶部)` 只给前景加 ——
   否则背景带也会被内缩，横屏两侧会露出页面底；页面内容容器吃同一份横向 inset，
   否则卡片会被刘海裁掉（实测刘海 62px 时标题/卡片/分组标题各偏移 62px）。

### 下拉选择

设置行里的下拉统一用 **`GlassDropdownPreference`**（`miuix-glass`），并传
`backdrop = LocalGlassBackdrop.current`：它的弹层是 `GlassDropdownPopup`，材质/描边与顶栏/弹窗同一套
（HyperOS 4 观感）。`OverlayDropdownPreference`（纯色 Overlay 弹层）只在没有 backdrop 且需要不透明面板时用。
`backdrop` 为 null 时玻璃会自动退化为不透明，不需要调用点分支。

### 界面缩放（`AppearanceConfig.uiScale`）

- **唯一生效点**是 `AppRoot` 最外层的
  `CompositionLocalProvider(LocalPlatformDensity provides base, LocalDensity provides scaled)`，必须包在
  `Scaffold`（弹窗 / 下拉宿主）**外面**：放进 `Scaffold` 的 content 里，页面会放大、弹窗不会，
  也就是「界面缩放没套到那个节点」。
- 同时提供 `LocalPlatformDensity`（系统原始密度）。**任何 px ↔ CSS px 换算都不能用 `LocalDensity`**：
  WebView 里的 CSS px 只和系统密度有关（见 `ui/map/MapView.kt`，`uiScale=1.05` 时用错会让地图视口小 5%）。
- 值域统一 0.8~1.2（`AppearanceScreen` 滑杆与 `AppRoot` 夹取一致）；`NaN` 兜底成 1.0。
- 缩放变化会让 `LocalDensity` 换实例，`ScreenScaffold` 里按 density 缓存的尺寸会自动失效，不要另行缓存。

### 顶栏右上角「更多」菜单（必须用官方玻璃下拉）

右上角图标菜单**只有一套正确写法**：官方 `GlassIconButton` + `GlassIconDropdownMenu`，封装在
`ui/components/TopBarMenu.kt`，新页面直接复用：

```kotlin
val menu = rememberTopBarMenuState()
ScreenScaffold(
    title = "…",
    onBack = onBack,
    actions = { TopBarMenuButton(menu, R.drawable.ic_more, "更多选项") },
    // 菜单本体进 overlay：它与按钮必须是同一个根 BoxScope
    overlay = { TopBarMenu(menu, R.drawable.ic_more, entries) },
) { padding -> … }
```

- 按钮必须是 `GlassIconButton`（和返回键同一套）：圆形玻璃底、模糊、材质由 `GlassTopAppBar`
  的 header context 驱动，`Modifier.glassPopupAnchor(anchor, cornerRadius = ButtonSize / 2, floating = true)`
  上报位置；图标 24dp 并挂 `glassPopupAnchorContent(anchor)` 供展开动画复用。
- 菜单本体放在 `ScreenScaffold` 的 **`overlay`** 槽（叠在顶栏之上、与内容同一个根 `Box`），
  `backdrop = LocalGlassBackdrop.current`；**不要**用 `if (expanded)` 包起来——官方的展开/收起
  动效依赖它一直在树上。
- 不要再用 `OverlayIconDropdownMenu` / 自己画 `Box` + `background(surface)` 的圆形按钮：
  那不是玻璃按钮，顶栏收缩时不会跟着浮起圆形底（实测「收缩后 pill 对比度 0」），弹层也不是
  官方的「从按钮展开成面板」样式（旧实现是整块 `OverlayDropdownPopup`）。
- 菜单项用官方 `DropdownItem(text, selected, onClick)`，点整行生效；点击、点外部关闭、返回键
  关闭都已验证可用（旧注释里「GlassPopupItem 点击不触发」的问题在官方菜单里不存在）。

状态栏 / 导航栏图标反色也在 `AppRoot` 统一做（`isAppearanceLightStatusBars`）：普通页面跟随
`surface` 明暗，地图 / 路径页按瓦片（卫星图用浅色图标）。只靠 `enableEdgeToEdge()` 不行，
它读的是系统夜间模式，和「主题与外观」里的选择无关。


### 闪屏与主题（踩过的坑）

- 闪屏主题 `Theme.LocationInfo.Splash` **不要**继承库的 `Theme.SplashScreen`：它会重置窗口的
  edge-to-edge 状态，导致 `GlassTopAppBar` 拿不到状态栏 inset，标题被顶到状态栏下面（顶栏"坏了"）。
  正确做法：父主题用 `android:Theme.Material.Light.NoActionBar`，
  应用级 attr 放 `values/themes.xml`（API<31 由 splashscreen 库渲染），
  平台 attr（`android:windowSplashScreen*`）放 `values-v31/themes.xml`。
- `enableEdgeToEdge()` 放在 `super.onCreate()` 之后调用，避免被主题切换覆盖。

### 无 Scaffold 页面（地图 / 路径）的 inset

这两页没有 `ScreenScaffold`，安全区自己处理，口径必须与 Scaffold 页一致
（`systemBars ∪ displayCutout`）：

- 顶部浮层 / 信息条：`Modifier.safeAreaTopBar()`（`ui/components/Glass.kt`，横向 + 顶部）。
  不要再用 `statusBarsPadding()`——它不覆盖横屏刘海与 `captionBar`。
- 底部悬浮卡：`Modifier.safeAreaHorizontal()` + 已有的 `LocalBottomBarInset` 让位。
- 路径页的面板在 `screenHeightDp < 600`（横屏）时默认收起：展开面板会把顶部返回 / 定位按钮盖住。

### 无 Backdrop 页面的悬浮面板（地图 / 路径）

地图 / 路径页主体是原生视图，Compose 录不到像素，`LocalGlassBackdrop` 为 `null`。这些页面上的
悬浮控制卡 / 信息条 / 圆按钮**不要手写 `surface.copy(alpha = …)`**：

- 面板：`Modifier.floatingSurface(cornerRadius)`（`ui/components/Glass.kt`）——内部是官方
  `glassPanel(backdrop = null, …)` 的回退路径：`GlassShadows.Regular` 阴影 + `GlassEdgeStrokes` 描边 +
  `colorScheme.background @97%` 底色。
- 圆按钮：直接 `GlassIconButton(onClick, size = 38.dp)`，和顶栏按钮同一套材质。
- 之前用的 `FloatingSurfaceAlpha = 0.94` 常量已删除（自造 alpha 会和设置页卡片 / 玻璃弹窗的"厚度"对不上）。

### 日志与列表

- `AppLog.lines` 的元素是 `AppLog.Line(id, text)`；日志页必须 `items(..., key = { it.id })`。
  新增日志插到列表头部时靠 id 复用旧行，不要退回到「纯字符串列表 + index」。
- 页面里的 LazyColumn / LazyRow 只要能增删项，就要给稳定 `key`（项目 id、包名、日志 id 之类）。

### 弹窗内的下拉（当前限制）

`OverlayDropdownPreference` 在 **`GlassDialog` 内部不会弹出**（0.9.5-rc04 实测：候选项不进 UI 树、
也不创建 popup 窗口；`renderInRootScaffold = false` 同样无效），页面级使用正常。
所以弹窗内的二级选择继续用 `AppOverrideDialog.SubPicker` 那种「就地展开」写法。

**0.9.5-rc05 复核（2026-12）**：限制仍在，继续保持就地展开。依据是库侧相关代码一行没动 ——
`miuix-preference-android` 整模块 0 处改动（`classes.jar` 同大小、公开 API 逐条一致）；`miuix-ui-android` 里
承载弹层的 `basic/ListPopup.kt`、`overlay/OverlayDialog.kt`、`overlay/OverlayListPopup.kt` 与 rc04 逐字节相同。
下次看到这几个文件有变更时再真机验证一次。

另外**别想着「换成 `GlassDropdownPreference` 就能在弹窗里用」**：两条路是同一个宿主 ——
`OverlayDropdownPreference` 和 `GlassDropdownPreference` 都走 `utils/MiuixPopupUtils.kt` 的 `PopupLayout`
（默认 `renderInRootScaffold = true`，把 popup 状态挂到根 `Scaffold` 的 popup 列表）。所以换组件不是解法，
得等库把「弹窗内再开 popup」这条处理掉。

### 图标与字号

- **图标颜色**：行首 / 装饰图标一律 `MiuixTheme.colorScheme.onBackground`（`PrefSymbol` 默认值即是），
  只有表达「状态」时才用 `primary`（例如应用页的已开启能力小标），破坏性动作（清空 / 删除）用 `error`。
  不要再把 primary 当装饰色刷满整页。
- **字号**：只允许 `MiuixTheme.textStyles.*`（`main/body1/body2/button/footnote1/footnote2/subtitle/title1-4`），
  不要再写裸 `fontSize = 12.sp`。对应关系：10/11→`footnote2`、12/13→`footnote1`、14→`body2`、15→`subtitle`、
  16→`body1`、17→`main`。行高需要时单独给（官方只有 `paragraph` 带 lineHeight）。
- **导航图标**：`GlassNavigationItem` 用 `MiuixIcons.Symbol.*` + `toImageVector()`（变量符号），
  不要再手写 `ImageVector` 路径（`ui/components/AppIcons.kt` 已删除）。

### 提示（Snackbar，不要用 Toast）

页面里的操作反馈统一走官方 `Snackbar`（跟随主题/深色/字体，可带「撤销」动作）：

```kotlin
val messenger = rememberMessenger()
messenger.show("已导入 ${towers.size} 个基站（$fileName）", actionLabel = "撤销") { undo() }
```

- 宿主在 `AppRoot` 的根 `Scaffold(snackbarHost = …)`，页面通过 `ui/components/Feedback.kt` 的
  `rememberMessenger()` 取用；不要在业务代码里 `Toast.makeText`（不跟主题、不能撤销、压在玻璃底栏上）。
- 提示会自动抬到悬浮底栏上方（`AppRoot` 回传底栏高度做 padding），不用页面自己避让。
- 非 Composable 的辅助函数（如复制到剪贴板）收一个 `onDone: () -> Unit` 回调，由调用点决定提示文案。

### 分组卡片与栅格

`SectionCard` 用官方 `Card`（`surfaceContainer`、圆角 16dp、`insideMargin` 0），栅格对齐官方
12 / 16 / 28：卡片外边距 `Metrics.pageMargin = 12dp`、行内 16dp、分组标题与脚注缩进 28dp。
不要再用 `GlassCard` 做设置分组——`GlassCard` 本身不采样背景，在不透明页面上只是一层淡色蒙层，
和玻璃顶栏/底栏/弹窗不是一套材质（它只适合放在玻璃表面内部）。

### 输入框

统一用官方 state 版 `TextField`：`LabeledField`（整行）/ `InlineTextField`（行内紧凑）/ `SearchField`（带清除按钮），
内部是 `rememberTextFieldState` + `TextFieldLineLimits`，**不要再用已废弃的
`TextField(value: String / TextFieldValue, …)`**。调用方仍然只写 `value` + `onValueChange`，
过滤/格式化照旧在 `onValueChange` 里做（组件会把格式化后的值写回输入框）。

- **整页级的表单必须包在 `FormGroup { … }` 里**：它给 `Metrics.pageMargin`（12dp）外边距，
  字段宽度与卡片一致；直接放在页面 Column 里会占满屏宽（比卡片宽一圈），且字段之间没有间距。
- 字段之间的间距由 `LabeledField` 自带 10dp 底部留白提供，不要再手写 `Spacer`。
- 底色统一 `surfaceContainerHigh`；标签色 `onSurfaceVariantSummary`，聚焦边框 `primary`。
  0.9.5-rc05 的取值（Android 15 模拟器实测，1080×2400）：浅色下页面 `surface` `#F7F7F7`、卡片
  `surfaceContainer` `#FFFFFF`、输入框 `#F0F0F0`；深色下页面 `#000000`、卡片 `#242424`、输入框 `#292929`。
  输入框只比页面差一档（浅色略深、深色略亮），既不抢卡片的层级也不会糊在页面里；官方默认
  `secondaryContainer` 深色是 `#434343`，比页面跳一大块，所以不用它。
- 搜索框用 `SearchField`（右侧 × 会同时清空状态与回调 `onValueChange("")`）。
- 不要再给输入框叠加 `padding(horizontal = 16.dp)`——官方 `TextFieldDefaults.InsideMargin` 已含。

### 卡片与字段的边界（硬规则）

- **输入框不进卡片**：`PreferenceGroup` / `SectionCard` 里只放设置行（`SwitchPreference` /
  `ArrowPreference` / `InfoPreference` / `GlassDropdownPreference` / `BasicComponent`）；
  `LabeledField` / `InlineTextField` / `IntField` / `NumberField` / `SearchField` 一律放在
  页面级的 `FormGroup { … }`（= `Metrics.pageMargin` 外边距 + 字段间 10dp）。
- **按钮不进卡片**：`PrimaryButton` / `SecondaryButton` 放页面级，外边距用 `Metrics.pageMargin`；
  卡片里的「操作」用行组件（`ArrowPreference` / `BasicComponent`），不要塞按钮。
- 滑动条（`SliderPreference`）是设置行，可以留在卡片里；节点用
  `showKeyPoints + keyPoints + magnetThreshold`，不要用 `steps` 冒充。

### 页面内的「二级页」（编辑器 / 详情）

基站 / Wi-Fi / 蓝牙的编辑器不是独立导航页，而是页面内部状态（`editingId` / `edit.editing`）。
这类页面**必须自己注册一层 `BackHandler`**：

```kotlin
BackHandler(enabled = editingId != null) { editingId = null }   // 先收起编辑器
```

否则系统返回会穿透到 `AppRoot` 的 `BackHandler`，在返回栈为空时按设计回到地图页——
用户看到的就是「从编辑器返回直接跳首页」。顶部返回键（`ScreenScaffold(onBack=…)`）与系统返回要共用同一个关闭逻辑。

### 页面层级与骨架（统一）

| 层级 | 形态 |
|---|---|
| 一级 | 底部 tab（地图 / 路径 / 基站 / 更多） |
| 二级 | 从「更多 / 设置」进入的页面（Wi-Fi、蓝牙、NFC、作用应用、地图服务、运行日志、主题与外观、设置） |
| 三级 | 页面内编辑页（模板 / 设备 / 接入点 / 记录）——`ScreenScaffold` + 自己的 `BackHandler`，标题写「新建 X / 编辑 X」 |
| 弹窗 | 破坏性确认、小表单（邻区、记录、按应用配置、收藏删除） |

功能页（Wi-Fi / 蓝牙 / NFC / 基站 / 运行日志）内部固定顺序：

1. **总开关**：只放开关；
2. **当前环境**：只放 `InfoPreference` 状态行；
3. **列表**：`模板列表 / 设备列表 / 接入点列表`，**「新增」行是这张卡的最后一行**（列表 → 添加）；
4. **快捷操作**：扫描 / 导入 / 一键生成等批量动作；
5. **高级参数**：广播参数、基站数据库、跟随与抖动、签名信息等；
6. 底部 `PreferenceHint`。

新增页面时照这个骨架摆，不要另发明分组顺序。

### 新增 = 草稿，保存才落库

「新建模板 / 新增设备 / 新增接入点 / 追加记录」这类入口**不允许**在点击时直接 `AppStore.update` 追加：

1. 先构造一个草稿（id 可以是临时 `AppStore.newId()`），放进页面本地 state，打开编辑页/弹窗；
2. 编辑过程只改草稿；顶部返回 / 取消 = 丢弃草稿；
3. 只有点「保存 / 添加」时才一次性写进配置（保存函数里按 id 判断 `exists` → 追加或替换）。

例外（可以立即写入的）：显式的批量动作（一键生成默认环境、CSV 导入、收藏当前点）和首次进入的自动补默认模板。

### 预测性返回（predictive back）

- **manifest 必须有** `android:enableOnBackInvokedCallback="true"`，否则系统不给返回手势预览；
- `AppRoot` 用 `PredictiveBackHandler`（`androidx.activity.compose`）收进度：
  `backProgress > 0` 时页面 `scale 1 → 0.94`、右移 5%、淡出 15%，完成即 `goBack()`，取消即回位；
- 关掉配置开关时退回 `BackHandler`；
- 页面内的二级页仍然各自注册 `BackHandler`（它比 AppRoot 后注册、优先级更高），所以二级页里
  预测性返回只体现在 AppRoot 的进度上，二级页关闭仍走各自的 handler——改这一块时两处都要顾到。

### 导航与预测性返回（NavDisplay）

- 顶层导航用 **`miuix-nav` 的 `NavDisplay`**：`backStack` 是官方的 `navBackStackOf(...)`
  （`SnapshotStateList<NavKey>`，`Dest` 枚举实现 `NavKey`）。
- **不要**自己用 `PredictiveBackHandler` + `graphicsLayer` 拼预测性返回：那只能让当前页缩一下，
  看不到下一层——官方观感（下层露出、上层跟手滑走、取消回弹）由 `NavDisplay` + `NavTransitions.MiuixDefault`
  提供，转场/圆角裁剪/转场挡输入也都归它管。
- 返回语义写在 `onBack` 里：栈里还有上级 → 弹栈；tab 根页（非地图）→ 回地图
  （NavDisplay 在栈只有 1 项时不接管返回，这一层用 `BackHandler` 补）；地图根页 → `activity.finish()`。
- 关掉「页面切换动画」→ `NavTransitions.None`。
- **转场圆角必须跟随屏幕**：`NavDisplayEffects(enableCornerClip = true,
  cornerClipRadius = rememberNavSystemCornerRadius(), cornerClipMode = NavCornerClipMode.All)`；
  设备读不到圆角时退回 24dp（不要用默认 0，那样上层页面在滑动时是直角矩形）。
- 构建：`miuix-nav` 的 inline 字节码是 **JVM 21**，`app/build.gradle.kts` 的
  `compileOptions` 与 `kotlin { compilerOptions { jvmTarget } }` 必须都是 21，否则编译期报
  `Cannot inline bytecode built with JVM target 21 into ... 17`。

### 删除入口（统一放编辑页右上角）

列表行不放删除图标：

- 整行点击 = **选中/设为当前模板**（列表的"选择"语义）；
- 行尾 `ic_edit` 按钮 = 进编辑页；
- 删除 = 编辑页顶栏右上角（错误色玻璃按钮 + `ConfirmDialog` 二次确认）；
- 弹窗内的小项（邻区、NDEF 记录）删除放在各自的编辑弹窗里，同样带确认。

### 键盘（IME）与浮层

- 页面级：用 `ScreenScaffold`（内部已 `imePadding()` + 内容 inset），不要再自己叠。
- **浮层/面板**（地图底部控制卡、路径页底部面板这类不是 ScreenScaffold 的容器）：
  自己加 `Modifier.imePadding()`，否则键盘会直接盖住里面的输入框。
- **弹窗**：`AppDialog` 的内容 Column 已带 `imePadding()`；自己写裸 `GlassDialog` 时记得补。

### 破坏性操作

删除模板 / 清空记录 / 恢复默认 / 删除收藏等**必须**先弹 `ConfirmDialog`（`ui/components/Ui.kt`，
官方 GlassDialog + Destructive 按钮），不要在点击时直接执行。列表里的删除（邻区、路点、收藏路线）
同样适用：在所属 composable 里存一个 `pendingXxx` 状态，确认后再真正改配置。

### 启动闪屏

- `themes.xml` / `themes-v31.xml` 的 `windowSplashScreenAnimationDuration`（880ms）只是**动画时长**；
  系统默认在首帧就撤掉闪屏，启动越快动画越短。`MainActivity` 必须先
  `installSplashScreen().setKeepOnScreenCondition { elapsed < SPLASH_MIN_MS（900ms） }`，
  改动画时长时同步改这个常量。

### 弹窗约定

弹窗统一用 **`GlassDialog`**（`top.yukonga.miuix.kmp.glass`）+ `GlassDialogButton`（页面里直接用
`AppDialog` 封装，见 `ui/components/AppDialog.kt`），不要再用 `WindowDialog`：

- `GlassDialog` 在**应用窗口内**渲染（由 `AppRoot` 外层那个 Miuix `Scaffold` 的 popup host 承载，
  与 content 同级），这样才能采样页面 Backdrop；`WindowDialog` 是独立窗口，采不到页面像素。
- **材质用官方默认**：`material = GlassDialogDefaults.material()`、`stroke = GlassDialogDefaults.stroke()`，
  不要自己把颜色层压成 `surface@0.96`（那会把模糊/折射盖掉，变成"普通不透明卡片"）。
  `containerColor` 只是「backdrop 为 null 或 RuntimeShader 不可用」时的回退底色，不要拿它当主色。
- **退场动画**：官方要求 `show` 变 false 后组件仍留在树上。`AppDialog` 已经把 `onDismiss` 延后到
  `onDismissFinished` 再回调，所以调用点保持 `if (show) AppDialog(...)` 也能播完退场，不要自己再提前移除。
- 尺寸用官方 `DialogDefaults.MaxWidth`（420dp）/ `DialogDefaults.insideMargin`（24dp）；
  平板 / 横屏宽版由调用点判断后单独传 `maxWidth`。
- **内容区高度按屏幕算，不要写死**：`AppOverrideDialog` 以前写死 `heightIn(max = 460.dp)`，结果最后一项
  （摄像头）展开后的「摄像头素材」行正好被裁在可视区外 —— 用户看到的就是「打开了开关，却只有跟随全局」。
  现在用 `screenHeightDp * 0.62` 并夹在 `360..560dp`。
- **点了开关后展开的二级项必须 `bringIntoView()`**：`BringIntoViewRequester` + `LaunchedEffect`，
  开关打开 / 候选列表展开时都滚一次；否则「弹窗内就地展开」在滚动区底部等于不存在。
- 动作按钮用 `GlassDialogButton`：次要动作 `Normal`、主操作 `Primary`、清空/删除类 `Destructive`；
  高度用默认 50dp，文字统一 `MiuixTheme.textStyles.button`，不要传 `minHeight` / 裸 `sp`。

图标：`app/src/main/res/drawable/ic_*.xml`（back/close/add/check/chevron_right/settings/play/stop/pause/
location/search/delete/edit/map/route/cell/wifi/bluetooth/nfc/apps/log/home/star/import/scan/info/arrow_up）。

MIUIX 组件签名速查：`D:\DEV\_tools\miuix\signatures.txt`
MIUIX 完整源码：`D:\DEV\_tools\miuix\src_miuix-ui-android\`
主题色：`MiuixTheme.colorScheme.primary / onPrimary / surface / onSurface / onBackground /
onBackgroundVariant / onSurfaceVariantSummary / secondaryContainerVariant / error / onError`。

## 地图（MapView）

`app/src/main/java/com/locationinfo/app/ui/map/MapView.kt`：

```kotlin
MapView(
    modifier = Modifier.fillMaxSize(),
    camera = MapCamera(GeoPoint(lat, lon), zoom = 16),
    tileSource = "osm" | "amap" | "amapSat",
    markers = listOf(MapMarker(id, point, color, label, draggable)),
    path = listOf<GeoPoint>(),
    waypoints = listOf<GeoPoint>(),
    activeWaypoint = -1,
    accuracyMeters = 5f,
    joystickVisible = false,
    onMapClick = { point -> },
    onMapLongClick = { point -> },
    onMarkerClick = { id -> },
    onMarkerDrag = { id, point -> },
    onJoystick = { bearing, speed -> },
)
```

坐标一律使用 **WGS-84**（`GeoPoint`）。地图瓦片为高德时页面内部会自动做 GCJ-02 偏移。

## 数据模型要点

- `AppConfig`：模式、位置参数、路径、基站/Wi-Fi/蓝牙/NFC 配置与模板列表、作用域、收藏、日志级别。
- `LocationParams`：用户设置的经纬度/精度/海拔/速度/随机偏移。
- `LocationFix` / `SimTick`：服务每秒发布给 Hook 的当前位置。
- `CellularProfile/CellTower`、`WifiProfile/WifiAp`、`BleProfile/BleDevice`、`NfcProfile/NfcTagSpec` 都是可序列化模板。
- `AppOverride` 支持按包覆盖坐标系 / 策略。

## 检查更新（UpdateChecker）

- 主源：`https://api.github.com/repos/z1298808165/LocationInfo/releases/latest`；
  备源：仓库根目录的 `update.json`，分别经 jsDelivr CDN 与 `raw.githubusercontent.com` 读取。
- **必须带缓存穿透参数**：URL 拼 `?t=<epochMillis>`，并带 `Cache-Control: no-cache` / `Pragma: no-cache`。
  原因：GitHub API 响应约缓存 60 秒、jsDelivr 对 `@main` 文件约 12 小时、raw 约 5 分钟 ——
  不带参数就会出现「发了新版但检查不到」的假象。
- `update.json` 由 `.github/workflows/release.yml` 在发版后自动生成并提交回 `main`，
  **字段固定**：`versionName` / `versionCode` / `downloadUrl` / `releaseUrl` / `changelog` / `publishedAt`；
  改字段要同时改 `UpdateChecker.kt` 与 workflow。
- 版本比较：先按版本名逐段数值比较（`1.2.10` > `1.2.9`，预发布后缀视为更旧），
  `update.json` 带 `versionCode` 时再兜底比一次。单测见 `app/src/test/.../UpdateCheckerTest.kt`。
- 检查结果只存在关于页的页面状态里，**不进 `AppStore`** —— 它不是配置，重启后应重新检查。

## 质量要求

> 编码规范见 [CODING-STANDARDS.md](CODING-STANDARDS.md)；提交前的审查标准与放行条件见
> [CODE-REVIEW.md](CODE-REVIEW.md)。

1. `./gradlew spotlessCheck` 与 `./gradlew :app:testDebugUnitTest` 通过（CI 跑的就是这两条）。
2. 编译通过（Lead 会统一构建并把错误回传给你）。
3. 无 `TODO()`、无未实现分支；功能要么做完要么明确降级并说明。
4. 关键逻辑要有中文注释说明「为什么这么做」。
5. 每个 Hook 都要在 LSPosed 日志里可诊断（`ctx.log/warn`）。
6. `core/` 层的纯逻辑改动要补 JVM 单测（参考 `app/src/test/.../core/geo/GeoTest.kt`）。

## 能力解耦（2026-12-06）
- **定位模拟与路径模拟是两个独立功能**：`config.playing` 只管定位，`config.route.playing` 只管路径。
  `SimulationService.tick()` 只有在 `route.playing`（或摇杆激活）时才推进 `RouteEngine`；
  只开定位时 `LocationFix` 固定为 `config.location`，不会因为存在路线模板就自己跑起来。
- **各能力开关互不牵连**：`ModuleState.featureEnabled()` 只有 `SimFeature.LOCATION` 受「开始模拟」总开关
  （`config.simulationEnabled`）约束；Wi-Fi / 蓝牙 / 基站 / NFC / 摄像头只看各自的 `enabled`，
  不应该出现「打开 Wi-Fi 开关却什么都不发生」。

## 环境隐藏（反检测，内置常开 / 无开关）

环境隐藏在注入进程里**始终生效**：没有总开关、没有分组开关、也不按应用区分 —— 用户不需要判断
"这个应用要不要开"。对应实现见 `app/src/main/java/com/locationinfo/app/xposed/hooks/stealth/StealthHooks.kt`。

固定策略（每个注入进程都装这几组；本机实测 77 条 Hook，精确值以日志 `stealth hooks installed (methods=…)` 为准 —— 少数重载取决于 ROM）：

| 子模块 | 接管 |
| --- | --- |
| `StackCleaner` | `Throwable/Thread.getStackTrace` 里的 Xposed / LSPosed / 本模块栈帧 |
| `PathGuard` | `File.exists/isFile/isDirectory/canRead/length/listFiles` 对 su / Magisk / Xposed / Frida / 本模块目录的探测 |
| `ProcFilter` | `/proc/self/{maps,smaps,mounts,mountinfo}` 删行清洗 + `/proc/self/status` 的 TracerPid |
| `ShellGuard` | `Runtime.exec` / `ProcessBuilder` 里的 su、getprop、`pm list packages`、挂载表查询 |
| `PackageHider` | 包列表 / 应用信息 / uid·gids / 启用状态 / `resolveActivity`·启动入口 / 运行进程里的本模块与 root、Xposed 管理端 |
| `HiddenSignals` | `mock_location`、AppOps、`Debug.isDebuggerConnected`、`SystemProperties.get` |
| `EnvFingerprint` | `Build.TAGS/TYPE` 与模拟器型号（一次性静态改写） |

**逐面覆盖（对称性检查用）**

| 检测面 | 已接管 |
|---|---|
| 栈 | `Throwable.getStackTrace`、`Thread.getStackTrace` |
| 文件存在性 / 目录列举 | `File.exists/isFile/isDirectory/canRead/canExecute/length`、`listFiles()`、`list()`（含 `FilenameFilter` 重载） |
| `/proc` 伪文件 | `maps` / `smaps` / `status` / `mounts` / `mountinfo`（按**后缀**匹配，所以 `/proc/self/task/<tid>/…` 同样生效） |
| Shell | `Runtime.exec`、`ProcessBuilder.start`（`su` / `getprop` / `pm list packages` / 挂载表查询） |
| 包可见性 | `getPackageInfo`、`getApplicationInfo`、`getPackageUid`、`getPackageGids`、`getApplicationEnabledSetting`、`resolveActivity`/`resolveService`、`getLaunchIntentForPackage`/`getLeanbackLaunchIntentForPackage`、`getInstalledPackages`、`getInstalledApplications`、`queryIntentActivities`、`queryIntentServices`、`queryBroadcastReceivers`、`queryIntentContentProviders`、`getRunningAppProcesses`、`getRunningServices` |
| 系统信号 | `Settings.Secure` 的 `getString/getStringForUser/getInt`、`Settings.Global.getInt`、AppOps 的 `checkOp/checkOpNoThrow/unsafeCheckOpNoThrow`、`Debug.isDebuggerConnected/waitingForDebugger`、`SystemProperties.get`、`Build.TAGS/TYPE` |

**已知缺口（已评估，本轮不补）**
- **打开路径类**：`FileReader` / `RandomAccessFile` / `FileChannel` / NIO `Files.*` / `android.system.Os.stat` 不接管 —— 我们只拦「存在性与目录列举」，不拦「直接 open 再读内容」（`/proc` 那几个伪文件例外）。
  检测器若要绕，直接 `Os.stat("/data/adb/magisk")` 就能过；补它需要构造 `StructStat`，收益低、风险高（返回类型不对会崩目标进程）。
- `/proc/self/cmdline`、`/proc/self/environ`、`/proc/self/fd/*` 未清洗：`environ` 是 NUL 分隔，按行清洗的模型不适用，需要单独实现。
- `PackageManager.getInstalledModules`（Android 10+，能直接看到 LSPosed 模块）未拦。
- `Settings.Secure.getLong`、`Settings.Global.getString` 未拦（现有检测都走 `getInt` / `getString`）。
- `getComponentEnabledSetting(ComponentName)` 未拦：它没有包名字符串可换（框架对未知组件返回
  `COMPONENT_ENABLED_STATE_DEFAULT`，不抛 `NameNotFoundException`），伪造「已安装但禁用」反而更像装了东西；
  真要拦得改 `ComponentName` 再依赖框架行为，收益低于风险，本轮不补。
- **native 侧完全不在能力范围**：`libnesec` / `libfekit` 直接 syscall 读 props / maps / mounts，只能靠内核级方案（Zygisk + Shamiko / SUSFS）。
- **线程名必须中性**（2026-12 起对所有注入侧线程生效，不只相机）：目标应用能通过 `/proc/self/task/*/comm`
  与 `Thread.getAllStackTraces()` 看到线程名，出现 `LocationInfo-*`、`CamSwap-*` 这类前缀等于自报家门。
  用 `CameraThread` / `CameraBackground` / `CameraPhoto` / `NfcThread` 这种普通名字；同理，注入侧落盘的文件名
  也不许带模块缩写（临时文件就是 `<成品名>.tmp`）。

新增检测项时按下面这些硬约束写，**每一条都是真机上踩出来的**：

1. **绝不 Hook `Class.forName` / `ClassLoader.loadClass`**。加固壳（网易易盾 / 360 / 乐固）的类加载就是走
   `Class.forName`，只要这条方法上有 trampoline，壳的解密类就加载不出来：酷安实测启动即
   `androidx.startup` → `ClassNotFoundException: androidx.work.WorkManagerInitializer`。
   真机二分：关掉这一组（-4 条）后同配置连续 4 次启动正常；打开即崩。**"只拦黑名单、其余放行"救不了，
   装上本身就有代价。**
2. **在 `onPackageReady` 才安装**（不是 `onPackageLoaded`）：加固壳在 `Application.attachBaseContext`
   阶段做启动期自校验，那一轮扫描必须看到干净进程。参考 `yylsping/coolapk-purifier` 的时序。
3. **不要"装了再放行"**：装上去的每一条 Hook 都是检测面。新增组时先确认它真的需要常驻。
4. **Hook 体内禁止调用 Kotlin stdlib 的字符串 / 集合函数**（`startsWith` 除外——它解析到 `java.lang.String` 成员）。
   `contains(ignoreCase=)`、`lowercase`、`split`、`getOrNull`、`lineSequence`、`readBytes`、`regionMatches`（Kotlin 版本）
   都会在**第一次调用**时触发 `kotlin.text.StringsKt` 的类加载，与 Hook 的类加载路径互相卡死
   （真机表现为启动 ANR）。统一走 `hooks/stealth/Matches.kt`（`charAt` 逐字符比较 + `java.util` 集合）。
5. **每个子模块必须提供 `warm()`，`StealthHooks.plan()` 里先预热再声明**：把运行期会用到的类
   （`ArrayList` / `StringBuilder` / `HashMap` / `Cursor` / 假 `Process` …）在"还没有任何 Hook"时初始化掉。
6. **热路径先判路径再查表**：`ProcFilter` 必须先从 `FileInputStream.path` 拿路径（纯反射、无锁），
   命中 `/proc` 伪文件才进同步表；反过来等于给目标应用所有文件读取加一把全局锁。
7. **高频 Hook 只做纯比较**：`File.exists` / `getStackTrace` 这类每次调用最多几个 volatile 读 + 字符循环，
   不分配字符串、不 lowercase。
8. **平台差异（已知限制）**：部分 LSPosed 分支（带 `ProtectiveHooker` 的实现）会**吞掉 hooker 抛出的异常**
   并回退到原方法。这类环境下 `PackageManager.getPackageInfo(本模块)` 仍然能拿到结果
   （`probe` 的 `DETECT pmGetPackageInfo` 可见）—— 不是本模块能修的，要靠 HMA / 内核级隐藏。
9. **生效与「开始模拟」无关**：环境隐藏始终生效，关掉定位模拟也不会让模块暴露；
   它也不看 `simulationEnabled`。

目标应用的实际检测面（酷安 / QQ 的加固形态、图灵盾与 `libfekit.so` 的原生扫描、逐条覆盖状态）见
[`DETECTION-ANALYSIS.md`](DETECTION-ANALYSIS.md)。新增检测项前先看那张表，避免重复实现已被 native 层绕过的检查。
