# 目标应用检测面分析（酷安 16.7.4 / QQ 9.3.90）

这份记录回答一个问题：**它们到底在查什么，我们的环境隐藏覆盖到哪一层。** 结论按「静态可证」排列，
每条都附上复现用的工具与命中位置（脚本在 [`tools/apk_analysis/`](../tools/apk_analysis/)）。

## 1. 酷安 `com.coolapk.market` 16.7.4（2611261）

### 加固形态：网易易盾 APK 加固（壳 + 打包的 native）

| 证据 | 数据 |
|---|---|
| `classes.dex` 有 98 MB，但头部只声明 **956 个字符串 / 30 个类** | 真 dex 被加密内嵌在 dex 尾部，运行时由壳解密 |
| 壳类 | `com.netease.nis.wrapper.{Entry, MyApplication, MyJni, NEDialog, Utils, a…p}`、`plugin.InstrumentationProxy` |
| `libnesec.so` 931 KB（另有 x86 变体） | **非标准 ELF**：`.text` 只有 0x10 字节，真实代码在 `.gnu.fragment`(≈800 KB)，另有自造段 `.gnu.draft` / `.gnu.stub` / `.eh_intent`；`.dynstr` 里的导出名是乱码、`DT_NEEDED` 为空 → 符号与字符串加密 |
| `libsecsdk.so` 341 KB | 正常 ELF，但无任何检测关键字 → 签名/加密组件，不是检测 |

`libnesec.so` 虽然字符串加密，**导入表仍然可读**，这决定了它的能力边界：

```
popen pclose fgets / fopen read fstat stat readlink uname lseek / dl_iterate_phdr dladdr dlopen dlsym
mprotect mmap sigaction sigprocmask sysconf getenv / memcmp strstr strtok sprintf snprintf sscanf
```

即：**能起 shell（`popen`）、能读任意文件（`fopen`/`stat`）、能枚举已加载 so（`dl_iterate_phdr`）、能自校验（`mprotect`+信号）**。
没有 `ptrace`、没有 `__system_property_get` 导入（可能通过 `dlsym` 取）。这足以实现：
`/proc/self/maps`、`/proc/mounts`、su 路径、`getprop` 的 native 版检测。

### 对我们意味着什么

- 酷安侧**没有 Java 层可分析的检测逻辑**（真 dex 加密），Java 层 Hook 也拦不到它的 native 检查。
- 唯一有效的对策是「别让它看到证据」：LSPosed「隐藏」+ Shamiko（Zygisk DenyList），
  这样 `liblspd.so` 不在 maps、`/data/adb` 挂载不可见、模块路径不出现，`dl_iterate_phdr` 拿不到东西。
- 若要继续静态分析，必须先脱壳（内存 dump：`/proc/<pid>/maps` 里找 `dex\n035` 段并落盘，
  或 frida-dexdump）。本次未做——脱壳是独立工作量，且对「隐藏环境」这个目标没有额外收益。

## 2. QQ `com.tencent.mobileqq` 9.3.90（42 个 dex，未加壳）

未加固：42 个 dex 全明文，`dexdump -d` 可直接反汇编。检测分三层。

### 2.1 模拟位置（Java，已精确定位）

| dex | 类#方法 | 行为 |
|---|---|---|
| classes2 | `com.tencent.turingfd.sdk.xq.Herbaceous#onLocationChanged` | `invoke-virtual Location.isFromMockProvider()Z` |
| classes19 | `com.tencent.tfd.sdk.wxa.Solar#onLocationChanged`、`com.tencent.turingcam.o4LU5#onLocationChanged` | 同上 |
| classes19 | `com.tencent.tfd.sdk.wxa.Damson#a`、`Quarenden#b`、`com.tencent.turingcam.T0QUa#b`、`cPR64#a`；classes8 `com.tencent.turingfd.sdk.xq.y0#a` | `const-string/jumbo "mock_location"`（`Settings.Secure`） |
| classes11 | `c.t.m.g.b#a`、`c.t.m.g.f2#a`（腾讯地图 SDK） | `isFromMockProvider()` |
| classes11 | `c.t.m.g.h3#isMockGps()I` | 地图 SDK 自己的「模拟 GPS」判定 |
| classes39 | `androidx.core.location.LocationCompat`（`setMock` 反射 `setIsFromMockProvider`） | 兼容层，底层调用会被我们的 Hook 接管 |

`com.tencent.turingfd` / `com.tencent.tfd` / `com.tencent.turingcam` = **腾讯图灵盾（TuringFD）风控/设备指纹 SDK**，
`c.t.m.g` = **腾讯地图定位 SDK**。另外 QQ 会读 `Location.getElapsedRealtimeNanos()` 做时间戳一致性判断。

> 我们的 `ModuleState.fixFor()` 已经把 `elapsedRealtimeNanos` 设成 `SystemClock.elapsedRealtimeNanos()`，
> 且 `FrameworkLocationHooks` 统一改写 `isMock`/`isFromMockProvider`/`getExtras` —— 这三条信号对 QQ 已经失效。

### 2.2 root / hook（Java + native）

| 位置 | 证据 |
|---|---|
| classes.dex 字符串 | `isXposedInstalled:`、`de.robv.android.xposed.installer`（引用点被混淆，反汇编里没直接出现 const-string） |
| classes2 / 19 / 8 | `test-keys`、`ro.debuggable`、`ro.secure`、`ro.kernel.qemu`；`/proc/self/{cmdline,maps,status}`、`TracerPid` |
| **`libfekit.so`（7.5 MB，明文）** | `ro.build.tags`、`ro.debuggable`、`/proc/self/cmdline`、`/proc/self/maps`、`/proc/self/smaps`、`/proc/self/mountinfo`、**`cat /proc/mounts \| grep magisk`**、`.magisk`、`com.topjohnwu.magisk`、`me.weishu.kernelsu`、`frida`、`lsposed`、`busybox` |
| `libcuckoo.so` | 引用 JVMTI `CLASS_FILE_LOAD_HOOK` → 具备 JVMTI 级 Java 观测能力 |
| `libbugly_shadowhook.so` | inline hook 框架（Bugly 崩溃采集用，说明团队掌握该能力） |

`libfekit.so` 是 QQ 的设备指纹底座（Java 侧 `com.tencent.mobileqq.fe.FEKit` / `dt.app.Dtc` 调它上报 OAID、Soter、时区等），
**它同时是一套完整的原生 root/注入扫描器**：props、mounts、maps/smaps、包名关键字全在里面。

### 2.3 对我们的意义

Java 层信号（`Location` 三类 + `Settings.Secure` + 包列表）我们已经全部接管；
**native 那一半（libfekit / libnesec）只能靠 Shamiko + LSPosed 隐藏**，这不是模块能修的。

## 3. 检测点 × 我们的覆盖（本轮后的状态）

| 检测点 | 覆盖情况 |
|---|---|
| `Location.isMock()` / `isFromMockProvider()` / `getExtras()` | ✅ `FrameworkLocationHooks`（一直返回 false） |
| `Settings.Secure.getString/getInt("mock_location")` | ✅ 本轮新增 `HiddenSignals` |
| `AppOpsManager.checkOp*("android:mock_location")` → `MODE_ERRORED` | ✅ 本轮新增 |
| `Class.forName("de.robv…")` / `XposedBridge.jar` 资源 | ⚠️ 有 Hook；**部分 LSPosed 分支吞 hooker 异常**，这类环境无效（见 CONTRACTS） |
| 包列表 / `getPackageInfo` / `getPackageUid` / `resolveActivity` / 启动入口（xposed installer、magisk、本模块） | ✅ `PackageHider`：列表类接口摘除；**单包查询不再自己抛异常**，而是换成一个不存在的包名让 framework 抛 `NameNotFoundException`（自己抛会被吞 hooker 异常的 LSPosed 分支吃掉）。`getPackageUid` / `getPackageGids` 同批覆盖（只藏 `getPackageInfo` 会留下「查包名没有、查 uid 有」的矛盾）；`resolveActivity` / `resolveService` / `getLaunchIntentForPackage` 直接返回 null —— 这些接口「解析不到」本来就返回 null，连异常消息都不会留（2026-12-08 复测真机 `verdict=clean`） |
| `getprop test-keys / ro.debuggable`、`SystemProperties`、`Build.TAGS` | ✅ Java 层；❌ native `__system_property_get` |
| `/proc/self/maps`（liblspd / 模块 dex）、`/proc/self/status` TracerPid | ✅ Java `FileInputStream`；❌ native `fopen` |
| `/proc/self/{mounts,mountinfo}`、`cat /proc/mounts \| grep magisk` | ✅ 本轮新增（`ProcFilter` + `ShellGuard`） |
| `/proc/self/cmdline` | ❌ 未接管（Java 少用，native 读） |
| native `dl_iterate_phdr` / maps 扫描 / JVMTI | ❌ 只能 Shamiko + LSPosed 隐藏 |

## 5. 运行时分析（模拟器 + 真机两轮）

### 5.1 模拟器（x86_64，跑不动这两个 App）

环境：`emulator-5556`（Android 15，**x86_64**，带 `libndk_translation` ARM 翻译，KernelSU root）。
工具：frida-server 16.7.19（x86_64）+ 本机 `frida` 16.7.19；脚本见
[`frida_trace2.js`](../tools/apk_analysis/frida_trace2.js)、[`frida_dexscan.js`](../tools/apk_analysis/frida_dexscan.js)、
[`frida_java_recon.js`](../tools/apk_analysis/frida_java_recon.js)、[`frida_run.py`](../tools/apk_analysis/frida_run.py)。

| 尝试 | 结果 |
|---|---|
| 酷安 装+启 | 3 秒内 `SIGABRT`：ART `Runtime aborting` ← `libndk_translation berberis::GuestSignalAction`，崩溃前 `ClassNotFoundException: androidx.core.app.CoreComponentFactory` |
| QQ 装+启 | 立即 `SIGSEGV`（线程 `NtStartup_pool_`） |
| libc 级追踪 | 脚本加载成功但 0 命中：翻译层用 `svc` 直发系统调用，绕过 host libc |
| 脱壳 | 只有 92 字节 `Anonymous-DexFile@xxx.vdex` 占位，内存里没有整块 dex |

### 5.2 真机（arm64）——本轮结论

设备：Redmi `2311DRK48C`（duchamp），**Android 16 / HyperOS 3**，KernelSU，LSPosed（`com.filescope.lsposed` 管理器 +
`org.lsposed.daemon`），已装 64 个模块；酷安 16.6.1、QQ 9.3.90。

| 尝试 | 结果 |
|---|---|
| `frida-server`（root 守护，改名 `fsrv64`） | **启动约 20 秒内 system_server 必崩**（SIGSEGV，`#00 pc 0x2784 <anonymous>`，即注入/hook 的匿名代码页；dropbox 有 `system_server_native_crash` 记录），重启后复现两次 → 该机不能用 frida-server 常驻 |
| `frida-inject`（一次性注入） | **可用且不影响 system_server**；注入酷安后脚本成功加载并报出 `libnesec.so`，但**酷安进程随即终止**（`Process terminated`）→ 易盾对 frida 有主动检测（maps/线程名/memfd 任一） |
| 我们的模块注入酷安（release 1.0.1，无隐身面） | 正常：`hooks installed for com.coolapk.market (methods=107)`，App 继续运行 |
| 我们的模块注入 QQ（同上） | 正常：主进程 + `:MSF` 各 `methods=108`，QQ 继续运行 |
| 我们的模块（dev 构建，含 63 条隐身 Hook）注入酷安 | **不稳定**：多次启动都以 `androidx.startup` 初始化失败告终（`Caused by: java.lang.ClassNotFoundException: androidx.work.WorkManagerInitializer`）；把 ClassGuard 整个摘掉时成功过一次，但随后同配置又崩 → 未完全隔离诱因，最可能是易盾壳对「进程内有 Hook」的反应（它在启动期做类加载 + 自校验），而不是某一个过滤分支 |
| **轻量模式注入酷安**（只装模拟位置标记 6 条，总 120 条） | **连续 3 次启动全部存活**，`StealthHooks: 轻量模式声明完成 active=true` |
| **轻量模式注入 QQ**（总 121 条） | 主进程 + `:MSF` 均正常 |
| 真机 probe DETECT（隐身全开） | `verdict=dirty(2)`：只有 `forName`、`pmGetPackageInfo` 两项未藏住（该 LSPosed 分支吞 hooker 异常）；`getprop`/`pm list`/`/proc` 自身可见的 su/magisk 项、TracerPid、mock 标记全部 clean |
| **真机 probe DETECT（2026-12-08 复核）** | **`verdict=clean counted=15`**：`pmGetPackageInfo` / `pmGetPackageUid` 都已 `absent`（单包查询改成「换名让 framework 抛」），21 项全部 clean；`Class.forName` 那 4 条早已永久移除，因此 `forName` 走的是「与普通应用一致」的 `absent` |

**结论**

1. 易盾/图灵盾这类**加固壳 + 风控 SDK 对「进程内存在 Hook」极其敏感**：frida 一附体酷安就退出；
   全量隐身面（63 条 Hook，含 `Class.forName`）装进酷安后它启动期就崩；去掉 `Class.forName` 那 4 条后
   （57 条）连续 4 次启动都稳。结论很明确：这类 App 要的是「**别碰它的类加载**」+「少挂框架方法」，
   root / hook 的隐藏交给 Shamiko 类内核方案（该机已装 ReSuSFS + HMA，正好是这套）。
2. **hidden 的收益点集中在 Java 层可替换的信号**（`Location` 三类、`Settings.Secure`、AppOps、包列表、getprop、`/proc`）；
   这些在真机 probe 上已经全部生效（`pmGetPackageInfo` 曾是唯一漏项 —— 因该 LSPosed 分支吞 hooker 异常的
   做法无效；2026-12-08 改成「换成不存在的包名让 framework 自己抛」后真机 `verdict=clean`）。native 侧
   （libnesec / libfekit 直接读 props / maps / mounts）必须靠内核级隐藏。
   **残留信号（已知，2026-12-08 记录）**：`NameNotFoundException` 的 message 会带 `android.overlay.rro.<hex>`
   这个假包名，检测方若把 message 里的包名与它查询的名字对比能看出不一致。只有「catch 之后还解析 message」的
   检测才会命中；换成「自己抛」会在吞异常的分支上直接失效（更糟），所以保留当前做法。
3. `Class.forName` / `ClassLoader.loadClass` 两条 Hook **装上就可能让加固壳出问题**：它们已被**永久移除**
   （不是开关）。`/proc/maps` 与挂载表的删行清洗经复测可常开，因此留在固定策略里。
   同理，**同一框架方法只挂一个 Hook**：`MediaRecorder.getSurface()` 由录像模块独占（顺手记编码器输出面），
   `CaptureRequest.Builder(CaptureRequest)` 拿不到时直接不装请求目标兜底（省掉 `setRepeatingRequest` /
   `capture` 两个最常被调用的拦截点）——「少挂框架方法」比事后藏更容易。

## 6. 参考实现：`yylsping/coolapk-purifier` 怎么不被易盾检测

这份模块（酷安净化）能在**已加固的酷安**里长期可用，读源码可以看到它靠的是「**构造上不留下检测面**」：

| 做法 | 证据（源码位置） |
|---|---|
| 入口在 `onPackageReady`（Application 已创建）而不是 `onPackageLoaded`，只对主进程装一次 | `CoolapkModule.onPackageReady`：`Application.getProcessName()` 比对 + `AtomicBoolean` |
| **一条框架类 Hook 都没有**：全部目标都是酷安自己的（混淆）类 | 源码里搜 `android/`、`java/`、`dalvik/` 类描述符：0 命中；hook 目标来自 `TargetSpec` + 版本化 manifest |
| 目标方法靠 DexKit 在运行时扫 dex 解析（不写死混淆名，也不在代码里留可疑字符串） | `DexKitNativeLoader` / `DexKitSession` / `RuntimeDexObserver` |
| `ClassLoader.loadClass` 只**临时** Hook，命中第一次业务类加载就 `close + unhook` | `RuntimeDexObserver` 的 lifecycle 注释与 `HookHandle` 列表 |
| **从不向宿主 `PackageManager` 查自己**（模块包名/路径一律用框架给的 `getModuleApplicationInfo()`） | `DexKitNativeLoader` 的 `BUG-A` 注释 + `Location.fromFramework()` |
| APK 不声明 Activity/Service/Provider/Receiver、无后台、无网络；配置写在酷安私有目录；`staticScope=true` | `docs/ARCHITECTURE_INVARIANTS.md` 第 1/3 条、`META-INF/xposed/module.prop` |

**对我们的直接启示**（已落地，见 CONTRACTS 第 8/9/10 条）：

1. 我们原来的 STEALTH 面在 `onPackageLoaded`（壳还没跑完自校验）就挂 63 条 Hook → 酷安启动即崩。
   改成**在 `onPackageReady` 才装**，壳那一轮扫描看到的是干净进程。
2. 我们原来是「全部 Hook 都装上、运行期按开关放行」→ 足迹永远是 63 条。改成**安装期按开关裁剪**：
   关掉的项一条 Hook 都不装（0 条 / 6 条 / 29 条 / 57 条 实测可调）。
3. 真机二分定位到**唯一致命项是 `Class.forName`**：
   | 配置 | 隐身 Hook 数 | 酷安 |
   |---|---|---|
   | 关 | 0 | 存活 |
   | 仅 mock（轻量模式） | 6 | 存活 |
   | trace + packages + mock | 29 | 存活 |
   | **+ `Class.forName` / `getResource`** | 33 | **崩**（`androidx.startup` → CNFE） |
   | + paths / shell / proc / debugger+env | 33~38 各自 | 存活 |
   | 以上全开（含 classes） | 61 | 崩 |

   即「`Class.forName` 上只要有 trampoline，壳的解密类就加载不出来」——与逻辑无关，纯装上去就有代价。
   所以 `hideClasses` 默认改为**关**，UI 标注「加固应用请勿开」。
   最终默认配置（57 条：trace / paths / shell / proc / packages / mock / debugger / env，不含 classes）
   在酷安上**连续 4 次启动全部存活**，QQ 同样正常。

### 最终形态（2026-12-07，已落地）

按上面结论，环境隐藏改成了**内置常开、无开关**：固定一组 Hook（当时 57 条；2026-12 补了包查询/启动入口几个
入口后本机为 77 条，见 §5 的复核行）（栈帧 / 路径 / `/proc`（含 maps 与挂载表）/
shell / 包列表 / mock 标记 / 调试器 / 构建指纹），**永不 Hook `Class.forName` 与 `ClassLoader.loadClass`**，
安装在 `onPackageReady`。真机结果：

| 目标 | 结果 |
|---|---|
| 酷安（易盾加固） | 连续 3 次启动全部存活，`stealth hooks installed (methods=57)` |
| QQ | 主进程 + `:MSF` 正常 |
| `probe` 的 `DETECT` | **`verdict=clean counted=15`**（2026-12-08 复核）：此前唯一的漏项 `pmGetPackageInfo` 已修 —— 单包查询（`getPackageInfo` / `getApplicationInfo` / `getPackageUid` / `getPackageGids`）不再自己抛异常，而是换成一个不存在的包名交给 framework |

## 7. 建议的下一步（按性价比）

1. **给 QQ / 酷安开 Shamiko + LSPosed「隐藏」+ DenyList**：这是唯一能同时解决 native 与 Java 的手段
   （liblspd 不在 maps、`/data/adb` 挂载消失、模块路径不可见）。本模块在此之前的所有 Java Hook 都是「第二道防线」。
2. 本模块保持现有覆盖即可；QQ 的图灵盾/地图 SDK 判定已被 `Location` + `Settings` + AppOps 三处覆盖。
3. 若要继续深挖酷安：先脱壳（内存 dump dex），再做同样的「字符串 → 类」定位；工具已在仓库里。
4. 观察窗口：`probe` 的 `DETECT` 已加 `mounts` / `shellMounts` 两项；本机（KernelSU 模拟器）挂载表里
   本来就没有 magisk 条目，所以设备上看不出差别，规则本身由
   [`ProcFilterTest`](../app/src/test/java/com/locationinfo/app/xposed/hooks/stealth/ProcFilterTest.kt) 锁定。

## 5. 复现

```powershell
# 结构 / 加固识别
python tools/apk_analysis/inventory.py <apk>
# dex 字符串池 + so 字符串（按检测关键字分类）
python tools/apk_analysis/strings_scan.py <apk>
# 某个 so 的可读字符串（过滤）
python tools/apk_analysis/so_strings.py <apk> lib/arm64-v8a/libfekit.so
# ELF 导入表 / dex 类清单
python tools/apk_analysis/elf_dex.py elf <apk> lib/arm64-v8a/libnesec.so
python tools/apk_analysis/elf_dex.py dex <apk> classes.dex
# 「哪个类/方法在做检测」—— 官方 dexdump 反汇编后按关键字定位
python tools/apk_analysis/dexdump_scan.py <apk> "(?i)isFromMockProvider|mock_location" "^classes(2|8|11|19)\.dex$"
```
