# 虚拟摄像头（相机画面替换）实现说明

本文记录「把目标应用的相机画面换成我们选择的视频 / 图片」这件事在本项目里是怎么做的、为什么这么做、
哪些结论来自上游项目、以及**目前明确没做的部分**。改动这一块之前请先读完，尤其是「已知缺口」一节。

## 1. 目标与边界

| 项目 | 结论 |
| --- | --- |
| 支持的系统相机 API | Camera1（`android.hardware.Camera`）、Camera2（`android.camera2` 的 `createCaptureSession` 三分支） |
| 替换的画面 | 预览 / 取景（`SurfaceTexture` 与 `SurfaceHolder` 两条路）、拍照得到的 JPEG |
| 素材类型 | 本地视频（`MediaPlayer` 能解的容器：MP4 / MKV / WebM / 3GP …）、图片（静止画面） |
| 不做 | 网络串流（RTSP / RTMP / HLS / DASH）—— 需要 ExoPlayer，与「不新增 Gradle 依赖」冲突；麦克风（录音）替换 —— 见 §6 |
| 生效条件 | `AppConfig.camera.enabled`（可按应用覆盖）+ 至少一个可用素材 + 目标进程被 LSPosed 注入 |

## 2. 为什么是这个设计

相机这条链路的难点不是「解码一帧视频」，而是**应用手里的那个 `Surface` 只能有一个生产者**：

- `TextureView` / `SurfaceView` 的 `Surface` 由应用创建，生产者位置本来留给相机 HAL；
- 我们要么把画面交给 HAL 让它写（那就是真实画面），要么自己当生产者（那 HAL 就不能碰它）。

最终采用的方案（与上游 CamSwap 结论一致）是 **「换 Surface，不代理 CameraDevice」**：

1. 应用交给相机的每个预览 `Surface`，我们交给相机一个**同尺寸的假 `Surface`**（背后是我们自己的
   `SurfaceTexture`，用 GL 读掉，见下）；
2. 应用真正的 `Surface` 由 `CameraGlRenderer` 用 EGL 直接画上素材画面；
3. `ImageReader`（拍照 JPEG / YUV 流）的 `Surface` **不换**，让真实采集流程走完 —— 拍照最后一步只把
   JPEG 字节覆盖掉。

不代理 `CameraDevice` 的原因：`CameraDevice` / `CameraCaptureSession` / `CaptureRequest` 的隐藏成员与
ROM 实现差异极大，真正代理要重写几十个方法，且任何一处签名不匹配都会让目标应用的相机直接崩。
只换 `Surface` 的代价是必须同时改**会话输出列表**与**请求目标**（两者必须一致，否则 HAL 拒绝采集），
这一点在 §3 里逐条列出。

**假 Surface 必须被读掉**：`Surface` 背后是 BufferQueue，没人 `updateTexImage` 时缓冲很快填满，
相机 HAL 会在 `dequeueBuffer` 上阻塞 —— 表现是「预览卡死 / 一帧都不出」。所以
`CameraGlRenderer.attachDrain()` 把自己的 GL 上下文 `attachToGLContext` 到那条假纹理上，
每来一帧就 `updateTexImage()` 丢掉。

## 3. 接管点清单

### Camera1（`app/.../xposed/hooks/camera/Camera1Hooks.kt`）

| 方法 | 处理 |
| --- | --- |
| `setPreviewTexture(SurfaceTexture)` | 记住应用纹理 → `setDefaultBufferSize` 对齐相机预览尺寸 → 用 `new Surface(appTexture)` 起播放链路 → 把交给 HAL 的纹理换成假纹理 |
| `setPreviewDisplay(SurfaceHolder)` | 交给相机一个假 `SurfaceHolder`（`getSurface()` 返回假 Surface）；`SurfaceView` 的 Surface 此时可能还没建好 |
| `startPreview()` | `SurfaceHolder` 那条路在这里才拿到有效 Surface，这时起播放链路 |
| `stopPreview()` / `release()` | 拆播放链路、释放假 Surface |
| `takePicture(...)`（3 / 4 参数） | 用素材当前画面压 JPEG，回调应用的 `PictureCallback`，**不调用原方法**（否则真实相机会把真实场景拍下来） |

### Camera2（`app/.../xposed/hooks/camera/Camera2Hooks.kt`）

| 方法 | 处理 |
| --- | --- |
| `CameraDeviceImpl.createCaptureSession*`（**全部重载**） | 按方法名 hook：`List<Surface>` / `List<OutputConfiguration>` / `SessionConfiguration`，以及 `Handler` 与 `Executor` 两种回调形态 |
| 隐藏的 `createCaptureSession(SessionConfiguration)`（单参数） | 回调藏在 `SessionConfiguration.mStateCallback` 里；替换该字段实现「可回退」接管 |
| `CaptureRequest.Builder.addTarget(Surface)` | **只**把「会话里已接管的那一个输出面」改成假 Surface |
| `ImageReader.newInstance` / `ImageReader.Builder.build`（API 33+） | 登记 Surface → 格式 / 尺寸，用于区分「预览面」与「读者面」 |
| `ImageReader.acquireNextImage` / `acquireLatestImage` | 结果若是 JPEG，就用素材画面覆盖它的 plane buffer |
| `CameraDeviceImpl.close` | 释放本次相机的渲染链路 |

**每个会话最多接管 3 个输出面**：真机 MIUI 相机一次会话有 8 个输出（预览 / 快速预览 / JPEG×2 / YUV 调优流…），
全量替换会给每个输出面都起一条渲染链路（8 个 GL 线程、视频时 8 个 MediaPlayer），既慢又更容易被 HAL 拒绝。

**带录像输出的会话整体放行**：`MediaRecorder.getSurface()` / `MediaCodec.createInputSurface()` 返回的 Surface
会被记下来，会话里只要出现它们就**不接管**（真机 MTK 平台实测：这类会话无论换预览面、还是连录像面一起换，
HAL 都会 `onConfigureFailed`，应用直接报“相机打开失败”）。

**预览替换是实验性开关**（`CameraConfig.previewReplace`，默认**关**）：默认不动相机会话，因此任何机型都不会
因为会话被改而报错；拍照替换（JPEG 平面覆盖）与录像替换（换成品文件）不需要动会话，始终生效。

**接管会话第一次 configure 可能被拒 —— 原样再试一次就过**：真机 MTK（Redmi 13C / HyperOS / Android 16）
实测，带假 `SurfaceTexture` 的 `endConfigure` 第一次返回 `Function not implemented (-38)`，**隔 300ms 用同样
参数再来一次就能成功**（模拟器也能复现同样的「第一次失败、第二次成功」）。所以阶梯是：
接管会话 →（失败）`HIJACK_RETRY_DELAY_MS` 后原样重试接管 →（失败）回退真实相机 →
（失败）把失败交回应用并把「这台机器接管不了」记到进程级（之后不再尝试，避免每次开相机都失败一次）。

**请求目标在 `build()` 时对齐**（`CaptureRequest.Builder.build()`）：`addTarget` 发生在「创建会话」之前，
那时假 Surface 还没建出来（它是 `createCaptureSession` 里才建的），早期实现在 `addTarget` 里决定目标，导致
「会话换成假面、请求还是真面」→ 应用 `setRepeatingRequest` 抛 `target not part of session`。
现在 `addTarget` 只记录「Builder → 原 Surface」，到 `build()` 时再按会话的真实状态对齐：
接管成功 → 换成假面；已回退 → 换回真面（两个方向都只用公开的 `addTarget` / `removeTarget`，
不依赖隐藏的 `CaptureRequest.Builder(CaptureRequest)` —— 那个构造器在 Android 16 上拿不到）。

**录像改用「换成品文件」**（`RecordedMediaHooks`）：不改会话（预览与录制都是真实画面），
而是在 `MediaRecorder.stop()` / `MediaMuxer.stop()/release()` 之后，把成品文件覆盖成素材视频。
真机实测：录制 1.51 MB → 覆盖后 28 KB，与素材 **sha256 完全一致**。
限制：只处理「文件路径」形态（`setOutputFile(String/File)`、`MediaMuxer(String, …)`），
`FileDescriptor` / MediaStore URI 形态无法定位文件，保持原样；录制过程中屏幕上仍是真实画面。

## 4. 数据流

```
管理端（本 App 进程）                          注入进程（目标应用）
┌───────────────────────────┐               ┌──────────────────────────────────────┐
│ 选素材 → 复制进 files/camera │               │ 读 ModuleState.config.camera         │
│ CameraLibrary (元数据探测)   │               │  CameraSurfaceMap.shouldHijack()      │
│ publish() → 写 LSPosed 远程文件│               └───────────┬──────────────────────────┘
└──────────┬────────────────┘                              │
           │  远程文件 cam_<file>（唯一通道）                 │  CameraFeed.openSource()
           └──────────────────────────────────────────────▶│
                                                            ▼
                                                    CameraFeed（MediaPlayer / 位图）
                                                           │  写进 renderer 的输入纹理
                                                           ▼
                                                    CameraGlRenderer（EGL + GLES20）
                                                           │  eglSwapBuffers
                                                           ▼
                                                    应用自己的 Surface（TextureView / SurfaceView）
```

要点：

- **素材必须复制到模块私有目录**：SAF 的读权限可以被用户在系统设置里撤销，撤销后播放中途就会失败。
- **跨进程只用 LSPosed 远程文件**（`openRemoteFile`，目录
  `/data/adb/lspd/modules/<user>/<module>/files/`，只有模块和 LSPosed 能读，SELinux 保护）。 管理端在每次
  `publish()` 时按需把素材写过去。**不要**再引入导出的 `ContentProvider`：它是对外可见的组件，任何应用都能
  通过 `resolveContentProvider("<applicationId>.camera")` 探到模块；早期版本用过，已移除（真机上它还会
  出现 `No content provider`，系统相机根本解析不到）。
- **输出窗口表面的几何必须跟着应用 Surface 走**：`SurfaceView` 的尺寸变化发生在相机起来之后，
  旧的 EGL 窗口表面会被 `BLASTBufferQueue` 拒绝（`rejecting buffer:active_size=1280x720,
  requested_size=1280x720 buffer{size=1080x1800}`），而 `eglSwapBuffers` 仍然返回成功 ——
  这就是「渲染日志正常、界面全黑」的真正原因，见 `CameraGlRenderer.ensureWindowSurface()`。
- **`OutputConfiguration` 的 Surface 字段要两种都探测**：Android 15 实测只有 `mSurfaces`（List，共享输出），
  没有 `mSurface`。只找 `mSurface` 会让会话改写「静默跳过」→ addTarget 换了假 Surface、会话输出没换 →
  HAL 拒绝配置 → 应用报「相机打开失败」。见 `Camera2Hooks.surfaceField / surfacesField`。
- **接管失败必须能回退**：会话回调被包了一层，`onConfigureFailed` 时先 `markBypassed`（只置标记、不拆假
  Surface）→ **把已经写进应用 `CaptureRequest.Builder` 的假目标改回真实 Surface** → 撤销会话改写 → 延后
  `RETRY_FALLBACK_DELAY_MS` 用原始参数重调原方法；重试也失败才 `bypassCurrentDevice` 清理并把失败交回应用。
  宁可这次没替换，也不能让应用用不了相机。
- **请求目标还原必须走公开 API**（真机 Android 16 实测）：`addTarget` 在「创建会话」之前就把目标换成了假
  Surface，会话被 HAL 拒绝后这些目标必须改回去，否则应用在 `onConfigured` 里 `setRepeatingRequest` 会抛
  `IllegalArgumentException: target not part of session`（相机照样打不开）。原来靠隐藏的
  `CaptureRequest.Builder(CaptureRequest)` 复制一份再改，**这台机器上拿不到该构造器**
  （日志 `拿不到 CaptureRequest.Builder(CaptureRequest) 构造器`），于是改成记录「Builder → (假 Surface,
  原 Surface)」并在失败时用公开的 `removeTarget` / `addTarget` 原地改回去；隐藏构造器那条只留作
  「应用提前 build 过请求」的兜底。
- 渲染走 `GL_TEXTURE_EXTERNAL_OES` + `samplerExternalOES`，旋转 / 镜像在顶点矩阵里做，
  **不改原始文件**，改角度也不需要重开播放器。

## 5. 与上游项目的关系（协议合规）

接管点、时序、以及下列踩坑结论来自 [Android-CamSwap-OpenSource](https://github.com/zensu357/Android-CamSwap-OpenSource)
（**GPL-3.0**，与本项目 `GPL-3.0-or-later` 兼容）：

- 「换 Surface 而不是代理 `CameraDevice`」的整体策略，以及必须同时改写会话输出与请求目标；
- 假 `SurfaceTexture` 必须有消费者，否则 HAL 会在 `dequeueBuffer` 阻塞；
- Camera2 拍照替换用「保留真实 JPEG 输出、最后覆盖 plane buffer 字节」而不是自己造 `Image`；
- Camera1 `takePicture` 直接回调应用、不执行原方法；
- 素材跨进程要由注入进程读原始字节（上游走导出 `ContentProvider` 的 PFD；本项目改走 LSPosed 远程
  文件，见 §4）。

本仓库的实现是**重写**的：上游依赖 ExoPlayer / Coil / Material3 / NDK(Dobby)，与本项目
[`CONTRACTS.md`](CONTRACTS.md) 的「不新增依赖 / UI 只用 MIUIX」冲突，因此播放链路换成框架自带的
`MediaPlayer` + `EGL14/GLES20`，UI 用 MIUIX 重画，配置模型并入 `AppConfig`（上游是独立的
`cs_config.json`）。归属声明写在 [`LICENSE`](../LICENSE) 与 `README.md` 的「开源协议」小节。

## 6. 已知缺口（重要）

1. **YUV_420_888 取帧不替换**：`ImageReader` 的 YUV 输出保留真实相机。微信 / WhatsApp / LINE 的视频
   通话、部分扫码 SDK 走这条链路，它们看到的仍是真实画面。补它需要「内部 ImageReader + MediaCodec
   解 YUV + 伪造 `Image`」的整套链路（上游为此写了一万多行兼容逻辑），属于下一轮。
2. **麦克风不替换**：Java 层 `AudioRecord.read` 能接管，但 AAudio / OpenSLES 走原生，要 NDK + 内联 Hook，
   本项目不做原生（见 `CONTRACTS.md` 的依赖红线）。
3. **Camera1 的 NV21 预览回调不触发**：帧被 HAL 写进了假纹理，`setPreviewCallback*` 不会回调。
   依赖它的老视频通话 SDK 会「画面不动」。
4. **假预览面固定 1280×720**：应用请求的预览尺寸读不到（`Surface` 不暴露尺寸），个别机型若不支持该尺寸，
   会话创建会失败 —— 失败时代码整体放行真实相机（`rewriteSurfaceList` 返回 null），不会崩。
5. **不处理高速会话 / 可重处理会话 / 共享输出**：`SessionConfiguration` 的 `mInputConfiguration`、
   共享 Surface 列表没有改写，这类管线按真实相机处理。
6. **视频音轨默认静音**：避免和正在录音的目标应用互相干扰；`camera.muteAudio` 目前固定静音，
   没有接「把素材声音播出来」的开关。
7. **Camera2 拍照在 AVD 上验不了**：Android 15 的 `sdk_gphone64_x86_64` 里，相机 HAL 给
   `ImageReader(JPEG)` 的 BLOB 缓冲区几何不对，一旦 `Image.getPlanes()` 就触发
   `Abort message: 'RGBA override BLOB format buffer should have height == width'` 直接 SIGABRT。
   **关掉本模块也一样崩**（已做对照），属于模拟器问题；Camera2 拍照替换只能在真机上验证。
   验证工具：`probe` 的 `CameraProbeActivity`（见 §8）。
8. **AOSP 自带相机（`com.android.camera2`）在 AVD 上仍是黑屏**：它的预览自己建了两块 Surface
   （实测 EGL 尺寸 `1856×1392` 与 `1024×768`）、并在会话里用了我们没改写的管线；素材能读到、目标也重定向了，
   但画面没进屏。这类「应用自建非标准管线」只能逐个应用验证（上游文档也把它们列为「需单独设备验证」）。
   普通应用 / 我们自己的 probe（TextureView 与 SurfaceView 两种预览）都正常。
9. **录像只支持「文件路径」形态**：`MediaRecorder.setOutputFile(String/File)` 与 `MediaMuxer(String, …)`
   能在 `stop()` 后覆盖成品；`FileDescriptor`、`OutputStream`、直接写 MediaStore URI 的应用（部分相机
   直接落库）定位不到具体文件，录像保持真实内容。录制过程中屏幕上也是真实画面。
10. **「第一次 `endConfigure` 必失败」是 MTK / AVD 的共性，不是我们的 bug**：同样参数第二次就成功
   （`Function not implemented (-38)` → 重试 → ok）。所以任何「会话改写」相关的失败，先原样重试一次再考虑
   回退；别把「第一次失败」当成「这台机器不支持」。

## 6.5 预览替换仍然失败时的备选方案（按性价比排序）

「原样重试一次」已经让 MTK + AVD 都能接管预览；万一某台机器真的一直拒绝，按下面的顺序再试，**不要再走回
「换 SurfaceTexture」这一条**：

1. **换假面的类型**：用 `ImageReader.newInstance(w, h, ImageFormat.PRIVATE, 3).surface` 当假目标。HAL 对
   「PRIVATE 输出 + GPU 消费」的组合比自定义 `SurfaceTexture` 更常见；我们本来就在 `ImageReader` 上挂了
   JPEG 覆盖的逻辑，登记/放行链路是现成的。
2. **去掉预览输出，自己渲染**：会话里只保留 JPEG / YUV / 录像输出（预览那一路直接不传给 HAL），预览面由
   `CameraFeed` 全权渲染；`addTarget` 里把预览目标丢掉即可（不需要隐藏 API）。代价：只开预览、不拍照的应用
   会得到「0 输出」的非法会话，需要额外塞一路 `ImageReader(PRIVATE)` 占位；且应用若真的期望预览帧回调
   （`setRepeatingRequest` 的 target 列表被改），行为会变。
3. **视图层叠加**（只在「应用自己用 View 显示预览、不取帧」时有效）：把素材画到应用预览 View 之上的
   `TextureView` / `SurfaceControl` 子层。绕过 HAL，但改不了 `Camera2` 交给应用的数据，「显示假、数据真」，
   只能作为兜底，且需要改应用的 View 树（风险高）。
4. **代理 `CameraDevice` / `CameraCaptureSession`**：上游明确劝退（要重写几十个方法、每个 ROM 都要适配），
   本项目不采用。

## 8. 验证记录与工具

`probe` 里有一个专用页面 `CameraProbeActivity`（tag `ProbeCam`），不需要点屏幕就能跑：

```powershell
adb shell am start -n com.locationinfo.probe/.CameraProbeActivity                 # Camera2 只预览（TextureView）
adb shell am start -n com.locationinfo.probe/.CameraProbeActivity --es view surface # Camera2 只预览（SurfaceView）
adb shell am start -n com.locationinfo.probe/.CameraProbeActivity --es api 1 --es photo 1  # Camera1 + 拍照 3 次
adb shell am start -n com.locationinfo.probe/.CameraProbeActivity --es photo 1     # Camera2 额外抓 JPEG（AVD 上会崩，见 §6.7）
adb shell am start -n com.locationinfo.probe/.CameraProbeActivity --es record 1    # Camera2 会话带一路录像输出，5 秒后停并落盘
adb shell am start -n com.locationinfo.probe/.CameraProbeActivity --es config 1    # 走 SessionConfiguration/OutputConfiguration 那条改写路径
adb shell am start -n com.locationinfo.probe/.CameraProbeActivity --es dual 1     # 会话里放两路预览输出（验证共享缓存分支）
```

`--es record 1` 的用途是验证「带编码器输出的会话整体放行」：预期的日志是`会话里有录像输出，本次不接管相机`，随后 `recorder stopped bytes=…`；再对照 `files/clips/clip1.mp4`
的 sha256 是否等于素材，就能确认录像成品被换掉了。

它会把拍到的 JPEG 存到 `files/shots/shotN.jpg`（`adb shell run-as com.locationinfo.probe cat … >` 取出），
并在日志里打 `bytes / head / mean=平均色` —— 素材换成纯色图时，`mean=255,0,254` 就说明替换成功。

**真机测试的两个坑（2026-12-08 踩过）**

1. 重装 probe 后 HyperOS 会**重置 CAMERA 运行时权限**（`pm grant` 过、重装后又变 false），表现为
   `openCamera2 failed: cannot open camera "0" without camera permission`。装完要：
   `su 0 pm grant com.locationinfo.probe android.permission.CAMERA` +
   `su 0 cmd appops set --uid com.locationinfo.probe CAMERA allow`。
2. 换素材时若远程目录里已经有同名文件（哪怕是 0 字节的残留），管理器 `publish()` 会**跳过已存在的文件**，
   于是 probe 读到空素材（录出来的 clip 也是 0 字节）。先
   `su 0 rm /data/adb/lspd/modules/0/com.locationinfo.app/files/cam_<file>` 再让管理器重新发布。
3. 锁屏或通知栏在前台时 Android 16 会拒绝后台进程开相机
   （`cannot open camera "0" from background`）—— 测之前先 `input keyevent KEYCODE_WAKEUP` +
   `wm dismiss-keyguard`，确认 `dumpsys window | grep mCurrentFocus` 是 probe。

**2026-12-07 实测（AVD `sdk_gphone64_x86_64` / Android 15 / LSPosed 2.2.2 / KernelSU）**

| 项 | 结果 | 证据 |
| --- | --- | --- |
| Hook 安装 | ✅ 16 条（Camera1 8 + Camera2 8） | `Engine] camera: 16 条声明 -> 16 个方法` |
| 素材跨进程（远程文件） | ✅ | 管理端写出 `cam_img1.jpg` 等到 `/data/adb/lspd/modules/0/com.locationinfo.app/files/` |
| Camera1 预览（TextureView） | ✅ 预览区纯品红 | 截图取样 `(255, 0, 254)`；`Camera1 预览已接管（TextureView，1280×720）` |
| Camera1 拍照 | ✅ 3 次连拍全是素材 | 每次 `6162 字节 / head FF D8 FF E0 / mean=255,0,254` |
| Camera2 预览（TextureView） | ✅ 预览区纯品红 | `camera2 session configured outputs=1` + 截图 `(255, 0, 254)` |
| Camera2 预览（SurfaceView） | ✅ 预览区品红 | `重建窗口表面：geometry 1080x1800 -> 1280x720` 后截图 `(232,0,231)` |
| 视频素材 | ✅ 画面在动 | `已渲染 1/120/240 帧`；两张截图预览区差异 21.8% 像素 |
| Camera2 拍照 | ⚠️ AVD 无法验证 | 见 §6.7（关掉模块同样崩） |
| AOSP 自带相机 App | ⚠️ 仍黑屏 | 见 §6.8 |

真机（Redmi K2311 / HyperOS，MIUI 相机）上已确认：模块注入成功、15 条 Hook 装上、Camera2 会话输出
改写与请求目标重定向生效且相机未崩、素材 PFD 打开成功、GL 目标表面 `1440×1080` 且连续渲染 720+ 帧；
**画面肉眼确认与 Camera2 拍照未完成**（设备重启后 adb 掉线）。

**2026-12-08 真机复测（Redmi K2311 / HyperOS / Android 15 / LSPosed）**

| 项 | 结果 | 证据 |
| --- | --- | --- |
| 开关关闭时相机可用 | ✅ | `enableCameraControls: enable = true`，`CamSurface` 无接管日志 |
| 开关打开 + MIUI 相机 | ✅ 可用且已被替换 | `会话输出已改写：接管 1 个预览面（共 8 个输出）`；截图预览区 59% 为素材品红（中间区域精确 `255,0,254`）；无 `onConfigureFailed` |
| 图片导入 | ✅ | 选 `magenta.jpg` → 新素材 `…-magenta.jpg` 落进 `files/camera/` 并出现在列表 |
| 视频导入 | ✅ | 选 `vid_test.mp4` → 列表显示「视频 · 640×480」 |

真机上踩过并修掉的问题（都记在 §4 / §6 里）：会话走 Executor/隐藏单参数重载导致「只换 addTarget 不换会话」→
相机报打开失败；`OutputConfiguration` 在 Android 15 只有 `mSurfaces`；8 输出会话全量替换拖垮相机；
素材目录被 root 建成不可写 → 导入报「格式不支持」。

**2026-12-08 录像成品替换闭环（模拟器 Android 15 / API 35，`emulator-5556`）**

用 `--es record 1` 跑一遍（会话里带 `MediaRecorder` 的 Surface），素材选「动态录屏」`video2.mp4`
（115768 字节，sha256 `d175c2a1…2e6e2c`）：

| 项 | 结果 | 证据 |
| --- | --- | --- |
| 带编码器输出的会话放行 | ✅ | `camera2 session configured outputs=2` → `recorder started`，无 `onConfigureFailed` |
| 录像成品被素材覆盖 | ✅ | `[CamRecord] 录像成品已替换为素材：动态录屏（380504 -> 115768 字节）` |
| 成品与素材逐字节一致 | ✅ | `sha256sum files/clips/clip1.mp4` = `d175c2a11d7055937b84f80500620bea663cddfa649d131dd0713fdcca2e6e2c`（与素材相同） |
| 临时文件不残留 | ✅ | 替换后 `files/clips/` 只剩 `clip1.mp4`（`.li-tmp` 已删） |

同一次跑动还确认了 Hook 数量与其它能力不受影响：`camera: 29`、`location: 33`、`stealth: 63`、`wifi: 19`、
`ble: 12`、`cellular: 26`、`nfc: 17` 条声明全部装上。

**2026-12-08 真机复测 #2（Redmi 2311DRK48C / HyperOS / Android 16 / KernelSU + LSPosed）**

| 项 | 结果 | 证据 |
| --- | --- | --- |
| 拍照替换（「预览也替换」关，即默认） | ✅ | `[Cam2] 拍照结果已替换为素材画面：6162 字节`；probe 侧 JPEG `mean=255,0,254`（素材是纯品红，不是真实场景） |
| 录像成品替换 | ✅ | `[CamRecord] 录像成品已替换为素材：动态录屏（1295902 -> 115768 字节）`；`sha256sum files/clips/clip1.mp4` 与素材 `video2.mp4` 完全相同（`d175c2a1…2e6e2c`）；目录里无 `.li-tmp` 残留 |
| 带编码器输出的会话不被改写 | ✅ | `camera2 session configured outputs=2` → `recorder started` → `recorder stopped bytes=115768` |
| 预览替换（实验开关打开） | ⚠️ 平台拒绝，已按设计回退 | `CAMERA_ERROR (3): endConfigure:916: Error configuring streams: Function not implemented (-38)` → `会话配置失败，本次不再接管相机（onConfigureFailed），回退真实相机` → `这台机器接管不了预览…本进程内不再尝试` |

**MTK + HyperOS 上「预览替换」不可用的两个真机问题（本轮修掉）**

1. **回退重试传错了输出列表**：`interceptCreateSession` 里 `originalArgs[listIndex] = rewritten` 把「回退用的参数」
   也写成了**改写后的假 Surface**，于是「回退真实相机」重试出来的会话里还是假 Surface —— 应用随后
   `setRepeatingRequest` 抛 `IllegalArgumentException: target not part of session`，相机照样打不开。
   现在回退参数始终是应用原本的列表（`retryArgs`）。
2. **请求目标还原依赖隐藏构造器**：`CaptureRequest.Builder(CaptureRequest)` 在这台机器上拿不到（日志
   `拿不到 CaptureRequest.Builder(CaptureRequest) 构造器`），而 `addTarget` 早已把应用 Builder 里的目标换成
   假 Surface。改成记录「Builder → (假 Surface, 原 Surface)」，失败时用公开的 `removeTarget` / `addTarget`
   原地改回（隐藏构造器那条只留作 `build()` 过早的兜底）。

另外两条行为收敛：回退成功后立刻 `releaseHijack()` 停掉素材渲染（否则会和真实预览抢同一个 Surface、画面
来回闪）；一旦「回退也失败」，本进程内记 `hijackUnsupported`，**不再尝试**改写会话 —— 这台 MTK 机器上失败
之后连「用原始 Surface 立即重试」都会被 HAL 拒绝（`-38`），只能关掉相机重开，所以必须避免每次开相机都失败一次。

**2026-12-08 真机复测 #3：预览替换从「不可用」变成「可用」**

上一轮同一台机器上预览替换被判「平台拒绝」，本轮定位到根因不是「HAL 不接受假面」，而是
**第一次 `endConfigure` 必失败、第二次才成功**，以及**请求目标没跟会话对齐**。修掉这两点后：

| 项 | 结果 | 证据 |
| --- | --- | --- |
| Camera2 预览替换（预览开关开） | ✅ 预览区整块是素材 | `接管会话首次配置失败，300ms 后原样重试一次` → `session configured outputs=1` → `repeating request set`；截图 12 条色带里前 9 条均值均为 `(255, 0, 254)` |
| Camera1 预览替换 | ✅ | `Camera1 预览已接管（TextureView，1920×1080）`；截图同样是 `(255, 0, 254)` |
| Camera1 拍照替换 | ✅ | 3 连拍 `mean=255,0,254`、`已用素材画面替换拍照结果：13002 字节` |
| 预览开关关（默认路径） | ✅ 不受影响 | `session configured outputs=2`（无改写日志）+ 3 张照片 `mean=255,0,254` |
| 模拟器回归（AVD / Android 15） | ✅ | 同样是「首次失败 → 300ms 重试成功」，截图色带 `(255, 0, 254)` |

**代价**：这类机型上打开相机后要多等约 300ms（一次重试），用户几乎无感；`previewReplace` 仍默认关，
因为「重试即可成功」目前只在 MTK + 模拟器上验证过，别的平台可能真的是 HAL 不接受。

## 8.5 隐身面：这个功能会不会暴露模块

相机功能是**在目标进程里**跑的一堆 Hook + 线程，必须满足本仓库的隐身要求：

| 面 | 处理 |
| --- | --- |
| 导出组件 | **没有**。素材只经 LSPosed 远程文件传递，不导出 `ContentProvider`（早期版本导出的那个已删除） |
| 线程名 | 中性命名为 `CameraThread` / `CameraBackground` / `CameraPhoto`：目标应用能通过 `/proc/self/task/*/comm` 与 `Thread.getAllStackTraces()` 直接看到线程名，带 `CameraGL-xxx`、`CamPlayer-xxx` 这类前缀等于自报家门 |
| 栈帧 | 复用既有 `StackCleaner`（`Throwable` / `Thread.getStackTrace` 里的模块帧已被清洗） |
| 落盘痕迹 | 素材不落到目标应用目录；录像替换用的临时文件是**中性名** `<成品名>.tmp`（不许带模块缩写，如 `.li-tmp`），用完即删 |
| Hook 数量 | 只挂**必要**的框架方法：同一个方法不挂两个 Hook（`MediaRecorder.getSurface()` 由 `RecordedMediaHooks` 独占，顺手记「编码器输出面」）；`CaptureRequest.Builder(CaptureRequest)` 隐藏构造器拿不到时**直接不装**请求目标兜底 Hook（少 2 个最常被调用的方法拦截）。相机侧 32 → 29 条 |
| 替换范围 | 只覆盖「确认在录视频」的成品：`MediaRecorder` 调过 `getSurface()`、或 `MediaMuxer` 加过 `video/*` 轨道。录屏 / 语音 / 音频导出也会经过这两个类，不设闸会把用户文件写坏 |
| 日志 | 仍然只写 logcat（tag `LocationInfo`），不落目标应用可读的文件 |
| 残留信号 | **未覆盖**：`/proc/self/task` 目录本身、`/proc/self/cmdline`、native 侧扫描（见 `CONTRACTS.md` 的已知限制） |
| 打开的文件 | **已修（2026-12-08）**：视频素材优先走内存数据源（`MediaDataSource` + `MediaPlayer.setDataSource(MediaDataSource)`），读完立刻关掉远程 fd —— 播放期间 `/proc/self/fd` 里**没有**指向 `/data/adb/lspd/…` 的句柄；素材 > 12 MB 时流式复制进目标应用的 `cacheDir`（中性文件名、播完即删）；两条都失败才退回直接持有远程 fd 并记日志 |

**还是能看出一点东西**：`/proc/self/task` 里会出现两个非应用自建的线程（名字已中性化）。这属于「能看出有额外
线程」的范畴，和既有「能看出被 hook」是同一类问题，靠 LSPosed 隐藏 + Shamiko 兜底。

**2026-12-08 真机验证（文件句柄面）**：`--es preview` 播放 1.44 MB 真实 MP4 素材，播放中 `su 0 ls -l
/proc/<probe>/fd` 里**没有任何** `lspd` 路径（唯一命中 "locationinfo" 的是 probe 自己的 `base.apk`），
同时 `cacheDir` 为空 → 走的是内存数据源那条路。**2026-12-08 23:23 复测（端口 5038 上的 adb）**同上：
1.53 MB 素材播放期间无 lspd fd、`cacheDir` 为空；同时 `DETECT verdict=clean counted=19`。
**2026-12-08 23:35 共享缓存分支实测**（`--es dual 1`，会话两路预览）：`预览已替换为素材` ×2 → `[CamFeed] [c2] 复用已缓存的素材字节：1397 KB` → 两路都 `视频素材开始播放`；`session configured outputs=2`；播放期间无 lspd fd、`cacheDir` 为空。

**2026-12-08 复核**（真机 `2311DRK48C` / Android 16 / 本机 LSPosed 分支）：probe 的 20 项检测
**`verdict=clean counted=19`** —— `stack=clean`、`forName=absent`、`maps/mounts/procStatus=clean`、
`getInstalledPackages=absent`、`mockSetting/appOpsMock=clean`… 。此前唯一的脏项
`getPackageInfo("com.locationinfo.app")` 已修：`PackageHider` 不再自己抛 `NameNotFoundException`（会被吞
hooker 异常的 LSPosed 分支吃掉），改成换成一个不存在的包名让 **framework** 抛，异常来源在系统内部。

## 9. 素材导入失败怎么查

导入失败会直接把原因显示在提示条上（不再是笼统的「格式不支持」），同时写入 logcat（tag `LocationInfo`）：

```powershell
adb logcat -s LocationInfo:V | Select-String "import:|CamLib"
```

| 提示 | 含义 / 处理 |
| --- | --- |
| 素材目录不可写（权限异常） | `files/camera/` 被别的工具（root、备份还原）建成了别人所有；卸载重装模块即可 |
| 没有读取这个文件的权限（云相册…） | 图片在云端，先下载到本地再导入 |
| 系统里找不到这个文件 | provider 已失效，重新选一次 |
| 读取文件失败：… | 其它 IO 异常，日志里有完整堆栈 |

## 7. 排障

```powershell
# 目标应用里有没有装上 / 有没有接管
adb logcat -s LocationInfo:V | Select-String "Cam1|Cam2|CamFeed|CamSurface|CamGL"
```

日志关键字：

| 关键字 | 含义 |
| --- | --- |
| `预览已替换为素材` | 接管成功，应用 Surface 上已经是素材画面 |
| `GL 初始化失败` | `eglCreateWindowSurface` 失败（Surface 无效 / 应用在没 Surface 时就开始画） |
| `会话输出已改写为虚拟 Surface` | Camera2 的会话输出替换生效 |
| `MediaPlayer 错误` | 素材容器不被支持（换一个 MP4/H.264 素材试） |
| `拍照结果已替换为素材画面` | 拍照替换生效 |
| `保留真实照片` | JPEG 容量不够 / 素材解码失败，这次拍照是真实画面 |

排查顺序：先确认「应用走的是 Camera1 还是 Camera2」（日志里 `Cam1` / `Cam2` 前缀）→ 再确认素材能否
被 `MediaPlayer` 解开（拿同一个文件用系统播放器放一遍）→ 最后看是不是走了 YUV 链路（§6.1）。
