# LocationInfo 架构说明

面向长期维护的分层与数据流说明。改动代码前先读 [CONTRACTS.md](CONTRACTS.md)（硬性约束）与本文（整体结构）。

## 分层

```
app/src/main/java/com/locationinfo/app
├── core/        纯 Kotlin 领域层，无 Android 依赖（除少数构造器）；network/ 放服务数据模型和查询规则
│   ├── geo/     坐标、距离、WGS84/GCJ02/BD09 转换
│   ├── model/   全部可序列化模型（AppConfig / 模板 / Tick …）
│   ├── route/   路径引擎、抖动、跑道
│   ├── cellular / wifi / ble / nfc   合成数据构造
│   ├── camera/  摄像头素材的纯字符串规则（文件名安全校验 / 旋转归一化 / 类型推断）
├── data/        管理端数据层
│   ├── AppStore          UI 唯一状态源（StateFlow）+ 持久化 + 发布
│   ├── RemoteBridge      LSPosed 服务（远程偏好 / 作用域同步）
│   ├── CoverageApi       管理端只读查询（WiGLE / OpenCelliD）与响应验证
│   ├── CoverageCredentialsStore  管理端专有加密凭据，不随模板发布
│   ├── MapGeocoder       搜索路由（高德 REST → 高德 SDK → OSM/Photon）
│   ├── CameraLibrary     摄像头素材导入 / 元数据 / 缩略图（只在管理端进程；publish 时写进 LSPosed 远程文件）
│   ├── AppInventory      已安装应用清单（缓存）
│   ├── AppSignature      包名 / SHA1（高德 Key 绑定）
├── service/     前台服务：1 Hz 推进路径、发布 tick、Mock Provider
├── ui/          Compose + MIUIX 界面（screens / components / map）
├── xposed/      注入侧：ModuleEntry → HookInstaller → hooks/*，ModuleState 为状态源
│                 hooks/stealth 是「环境隐藏」面（栈帧 / 类 / 路径 / shell / /proc / 包列表 / 系统信号）
└── control/     外部广播控制（默认关闭）
```

依赖方向单向：`ui → data → core`，`xposed → core`。**`core` 不允许依赖 `data`/`ui`/`xposed`**。

## 配置与生效链路

```
UI 修改
  └─ AppStore.update{}            （内存 StateFlow + 本地 SharedPreferences）
       ├─ persist()               （本地，进程重启后仍在）
       └─ publish() → RemoteBridge → LSPosed 远程偏好（目标进程可读）
                                        │
目标应用进程被 LSPosed 注入 ──► ModuleEntry.onPackageLoaded
  └─ ModuleState.attach(prefs, targetPackage)     // targetPackage 由进程名推导
       └─ Hook 里读 ModuleState.config / fixFor(pkg) / featureEnabled(feature, pkg)
```

关键点：

- **生效只看配置**：`ModuleState.simulationActive()` = `AppConfig.simulationEnabled`，与"管理端是否在跑 / 前台服务是否在跑"无关。
- **按应用覆盖**：`AppConfig.scope.overrides[pkg]`（`AppOverride`）里的开关与模板优先于全局。
- **目标包名**用 `processName.substringBefore(':')` 推导，不能用 `PackageLoadedParam.packageName`。
- 没有 tick（服务没跑）时，`fixFor()` 回退到 `config.location` 的固定坐标。
- **环境隐藏是内置常开的**：`hooks/stealth` 在 `onPackageReady` 装固定一组 Hook（本机 77 条：栈帧 / 路径 / `/proc` /
  shell / 包列表 / 系统信号），没有配置项、没有开关，也不看 `simulationEnabled`；`Class.forName` 与
  `ClassLoader.loadClass` 永不 Hook（会让加固壳崩）。

## 按虚拟位置查询网络数据

```
Wi-Fi / 基站页的显式按钮 → CoverageApi（管理端 IO 线程，官方只读 GET）
   → 数据预览 / 基站草稿 → 用户确认 → AppStore.update（原有模板同步链路）
CoverageCredentialsStore（独立 AES-GCM + AndroidKeyStore，仅管理端）→ 不进入 AppConfig / RemoteBridge / Hook
```

查询点位取管理端已经发布的虚拟位置（`AppLog.tick` 与配置的虚拟定位）；只有启用路线或开始模拟时才有实时 tick，
不读取设备真实位置。若查询期间离开页面，返回结果不得写入草稿。这里只生成模板，不给目标应用发起任何请求。

## 虚拟摄像头的数据流

```
管理端：选素材 → CameraLibrary 复制进 files/camera/（探尺寸 / 时长 / 视频自带旋转）
        └─ AppConfig.camera{ enabled, mediaId, media[], fakePhoto }

注入进程：CameraSurfaceMap.shouldHijack()  （featureEnabled(CAMERA) && 有素材）
   ├─ 相机交给我们一个「假 Surface」（同尺寸 SurfaceTexture），帧由 CameraGlRenderer.attachDrain 读掉
   ├─ 应用真正的 Surface 由 CameraFeed 画素材：
   │    视频 → MediaPlayer（框架自带）→ GL 外部纹理 → eglSwapBuffers 到应用 Surface
   │    图片 → Bitmap → GL 纹理 → 同上
   └─ 拍照：Camera1 直接回调应用 PictureCallback；Camera2 覆盖真实 JPEG 的 plane buffer 字节
        素材字节来自 LSPosed 远程文件（只有模块与 LSPosed 能读）
```

细节、接管点清单、已知缺口见 [`CAMERA-SIM.md`](CAMERA-SIM.md)。

## UI 结构

- `AppRoot`：外层 Miuix `Scaffold`（只提供弹窗宿主）+ 页面切换 + 玻璃导航栏 + 共享 Backdrop。
- `ScreenScaffold`：玻璃顶栏 + 叠层内容，页面把 `padding` 放进滚动容器内部。
- 页面按功能分目录：`screens/<feature>/<Feature>Screen.kt`；页面内的弹窗、列表项等拆到同目录独立文件
  （例如 `screens/home/MapDialogs.kt`、`screens/apps/AppOverrideDialog.kt`）。
- 公共组件放 `ui/components`（`Ui.kt` 基础控件、`Glass.kt` 玻璃/Backdrop、`AppIcons.kt` 图标）。

## 代码规范

完整规范见 [CODING-STANDARDS.md](CODING-STANDARDS.md)，审查标准见 [CODE-REVIEW.md](CODE-REVIEW.md)。

- 格式化：Spotless + ktfmt（Google 风格，2 空格块缩进）。提交前执行：

  ```powershell
  ./gradlew spotlessApply      # 自动格式化
  ./gradlew spotlessCheck      # CI / 提交前校验
  ```

- 单个文件超过 ~400 行就该拆（当前最大的几个：`MapScreen` / `CellularScreen` / `RouteEditor`）。
- 注释写"为什么"，不写"是什么"；踩过的坑（ROM 差异、SDK 限制）必须留一行注释 + 进 CONTRACTS。
- 用户可见文案一律中文；标识符英文。
- 不要新增 Gradle 依赖前先看 CONTRACTS 的"依赖关系"一节。

## 构建与验证

```powershell
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat -s LocationInfo:V          # 注入侧日志（logLevel=3 时含逐次命中）
adb shell dumpsys location            # 系统侧：目标包最近拿到的定位
```

`probe/` 是端到端验证用最小 App（读定位 / 基站 / Wi-Fi 并打日志），调试 Hook 时优先用它。
