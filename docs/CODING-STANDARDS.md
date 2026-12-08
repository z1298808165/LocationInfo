# 编码规范

面向 LocationInfo 的日常开发。**硬性约束以 [CONTRACTS.md](CONTRACTS.md) 为准**，本文补充「怎么写才像这个项目」的具体规范；
两者冲突时以 CONTRACTS 为准并提 issue 修本文。

## 1. 工具链与格式

| 项 | 值 |
|---|---|
| 语言 | Kotlin（`jvmTarget 17`，`-Xjvm-default=all`） |
| 构建 | Gradle 9.9.x（wrapper）+ AGP 9.5 |
| SDK | `compileSdk 37`（minor 2）/ `minSdk 30` / `targetSdk 36` |
| 格式 | Spotless + ktfmt（Google 风格，2 空格块缩进） |
| 提交前 | `./gradlew spotlessApply`，`spotlessCheck` 不通过视为未完成 |

不要手写与 ktfmt 对抗的换行；写完先格式化再 review。

## 2. 分层与依赖

```
ui → data → core          xposed → core
core 不得依赖 data / ui / xposed
```

- `core/`：纯逻辑 + `@Serializable` 模型。出现 `Context`、`XposedInterface`、`AppStore` 就是越界。
- `data/`：管理端数据层（`AppStore` 唯一状态源、`RemoteBridge`、日志、地图搜索路由）。
- `service/`：前台服务，1 Hz 推进与发布 tick。
- `ui/`：Compose + MIUIX。
- `xposed/`：注入侧，`ModuleState` 是唯一状态源。

新增包前先问：它属于哪一层？跨层调用要么下沉到 `core`，要么通过接口反转。

## 3. 命名

| 对象 | 规则 | 例 |
|---|---|---|
| 包 / 目录 | 小写，按功能 | `core/cellular`、`ui/screens/home` |
| 类 | 大驼峰，名词 | `RouteEngine`、`CellFactory` |
| Composable | 大驼峰 + `Screen` / `Dialog` / `Row` 后缀 | `CellularScreen`、`MapDialogs` |
| Hook 入口 | `<Feature>Hooks` + `object` + `install(ctx)` | `WifiHooks` |
| 函数 | 动词开头，小驼峰 | `fixFor(pkg)`、`featureEnabled(feature, pkg)` |
| 带包名的解析函数 | `<字段>For(pkg)` / `<能力>Enabled(feature, pkg)` | `coordinateSystemFor(pkg)` |
| 常量 | `UPPER_SNAKE`，放 `private const val` | `REFRESH_INTERVAL_MS` |
| 资源 | `ic_<name>.xml` / `splash_<name>.xml` | `ic_cell.xml` |
| 日志 tag | 简短、稳定 | `"State"`、`"Hook"` |

用户可见文案：**中文**；标识符与注释：中文或英文均可，同一文件内保持一致。

## 4. 文件与函数规模

- 单文件 > ~400 行就该拆（当前偏大的：`RouteEditor` 846、`NfcHooks` 682、`FrameworkLocationHooks` 628、`MapScreen` 613）
- 单个 Composable > ~120 行就该拆子组件
- 函数参数 > 7 个 → 打包成 data class
- 一个函数只做一件事：判定 / 记录 / 落盘 不要混在同一个函数里

## 5. Compose 规范

- 状态：页面从 `AppStore.config.collectAsState()` 读，写 `AppStore.update {}`；不要直接在 Composable 里读 SharedPreferences
- 副作用：`LaunchedEffect` 的 key 必须是**真正变化的值**；不要在 composition 里发请求 / 写存储
- `remember` 的 key 缺失会导致缓存不刷新（常见于把 `config` 对象当 key 又原地修改）
- 列表用 `LazyColumn` + 稳定 `key`；长列表不要用 `Column.verticalScroll`
- 组件复用：`ScreenScaffold` / `SectionCard` / `SettingRow` / `SwitchRow` / `GlassDialog` 等见 [CONTRACTS.md](CONTRACTS.md) 的「UI 组件库」
- **禁止** `androidx.compose.material` / `material3`
- 玻璃页面的 padding 必须写在滚动容器内部（原因见 `docs/CONTRACTS.md` 的玻璃框架小节）

## 6. 协程与线程

- 管理端用 `viewModelScope` / `CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)`；IO 走 `Dispatchers.IO`
- 前台服务里不要 `runBlocking`；1 Hz tick 用单协程 + `delay`，不要起多个定时器
- `Flow` 收集用 `collectAsState()` / `collectLatest`；在 `DisposableEffect` 里记得取消
- 注入侧不要在 Hook 回调里起长生命周期协程（目标进程生命周期不可控）；需要异步时用应用自己的线程并保证异常不逃逸

## 7. Xposed / Hook 专项（本项目最高风险区）

```kotlin
// 标准形态
val ctx: HookContext = ...
ctx.hookByName("android.location.LocationManager", "getLastKnownLocation", "location.lastKnown") { chain ->
    if (!ModuleState.featureEnabled(SimFeature.LOCATION, ctx.packageName)) return@hookByName chain.proceed()
    runCatching { buildFakeLocation(ctx) }.getOrElse { chain.proceed() }
}
```

硬性要求：

1. **异常绝不外溢**：任何 Hook 体都必须能兜住 `Throwable`；失败只能 `warn` + `proceed()`
2. **不生效就走原路**：`chain.proceed()`，不要返回自己构造的空对象
3. **能力判断带包名**：`ModuleState.featureEnabled(feature, pkg)`；不要 `config.xxx.enabled`
4. **位置只从 `fixFor(pkg)` 取**：坐标系转换、抖动、按应用定位点都在里面
5. **反射集中**：类/方法查找放安装阶段并缓存，不在回调里 `findClass`
6. **注册不漏**：新增 `XxxHooks` 必须在 `HookInstaller` 或 `ModuleEntry` 调用 `install(ctx)`，并确认日志能看到 `hooked <Class>#<method>`
7. **多候选**：厂商类名/方法名给多条候选，全失败时降级透传并 `warn`
8. **系统进程**：只在「系统 Hook」模式碰 `system_server` / 电话进程，普通模式必须跳过

## 8. 日志

- 统一用 `XLog`（注入侧）/ `AppLog`（管理端），不要裸 `Log.d`
- 级别：0 ERROR / 1 WARN / 2 INFO / 3 DEBUG（逐次命中）/ 4 VERBOSE
- 每次命中都应可诊断：`XLog.d(tag, "命中 …")`，但**不要每秒刷同一条**（用一次性标记，参考 `overrideLoggedFor`）
- 日志内容要带上下文（包名、方法名、关键值），不要 `log("error")`

## 9. 异常与错误处理

- 注入侧：`catch (t: Throwable)` 是正确的（保住目标进程），但必须 `warn` 带栈
- 管理端：用户可见的失败要有提示（`AppLog` + 界面），不要静默
- 反序列化：`runCatching { … }.getOrElse { 旧值 }`，不要因为一个新字段让整份配置丢失
- **「失败就算了」用 `quietly { … }`**（`core/util/Quiet.kt`），不要把 `runCatching { … }` 当语句写：
  后者会报 `Unused return value of 'runCatching'`，而释放 / 清理 / 尽力而为的调用本来就不需要返回值。
  需要留痕时传 `onFailure`：`quietly(onFailure = { XLog.w(TAG, "…", it) }) { … }`；需要分支处理时仍用
  `runCatching` 的返回值。全仓库现在 0 条该类警告，新增代码请保持（`app/build.gradle.kts` 已开
  `allWarningsAsErrors`，警告会直接变构建失败）。
- 不允许 `TODO()`、`!!`（除非紧邻判空且能证明）、空 `catch {}` 无日志

## 10. 注释与文档

- 注释写**为什么**，不写"是什么"；踩过的坑（ROM 差异、SDK 限制、SELinux 限制）必须留一行 + 同步 `CONTRACTS.md`
- 语义类改动（生效条件、优先级、默认值）必须更新文档；否则下一个人会按旧语义改坏
- KDoc 只给公共 API 与不直观的私有函数

## 11. 依赖与资源

- **不要新增 Gradle 依赖**；确实需要时说明理由、体积影响与替代方案，并同步 `CONTRACTS.md` 的依赖小节
- 高德两个坑不要碰：`3dmap` 不能降级到 9.7.0；`amap-search` 只能用裁剪过的本地 jar
- 新增 drawable 用 vector XML，不加大图；新增字符串集中在 `strings.xml`（用户可见文案）
- 不把 `build/`、`*.apk`、`.bak` 提交进仓库

## 12. 提交前自检

- [ ] `./gradlew spotlessApply && ./gradlew :app:assembleDebug` 通过
- [ ] 改动涉及的能力在真机上实际触发过一次（有 logcat / probe 证据）
- [ ] 没有新增依赖、没有 material3、没有 `TODO()`
- [ ] 没有 `.bak` / 调试输出 / 注释掉的旧实现
- [ ] 契约类改动同步了 `docs/CONTRACTS.md` 或 `docs/ARCHITECTURE.md`
- [ ] 按 [CODE-REVIEW.md](CODE-REVIEW.md) 过了一轮自审，结论可复述
