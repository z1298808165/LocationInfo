# 代码审查规范

本文件是 LocationInfo 的**审查标准**（人看）与 AI 审查的执行依据。

## 1. 审查什么，不审什么

**审**：Kotlin / Compose / Xposed Hook / Gradle 与资源配置里**本次改动**的代码质量。

**不审**：

- 文档措辞与排版（除非文档与实现不一致，那属于"契约漂移"，必须提）
- 真机操作流程本身（那归「改完没生效」的排查流程，不在本文件范围内）
- 与本次改动无关的历史代码（发现严重问题可以"顺带记录"，但不混进本次结论）
- 代码风格细节（ktfmt/Spotless 已经机器化了，不靠人肉 review 提）

## 2. 审查前必须先确定的三件事

| 项 | 判定方式 |
|---|---|
| 意图 | 用户描述 / 会话上下文 / 新增注释；说不清就先问 |
| 范围 | 用户指定的文件；没有就按最近修改时间列候选（本项目无 `.git`，`git diff` 不可用） |
| 风险面 | 是否动了公共面：`core/model/Models.kt`、`ModuleEntry`、`AppRoot`、`build.gradle.kts`、`META-INF/xposed/*` |

意图不明的审查一定产出误报——本项目把 `catch (Throwable)` 全吞、把 `isTargetProcess()` 恒真、
把 `playing` 与「服务是否在跑」解耦，都是**刻意的**，不是缺陷。

## 3. 级别定义

| 级别 | 含义 | 例子（本项目） |
|---|---|---|
| **Blocker** | 会崩目标进程 / 会丢数据 / 会静默失效 / 破坏契约 | Hook 里未捕获异常穿出；按应用配置被全局开关覆盖；新配置字段无默认值导致旧配置解析失败；UI 用了 material3 |
| **Should** | 不改会积累成问题，本次不炸 | 死代码与 `.bak` 残留；同类路径漏了一条 Hook；1 Hz 路径上每 tick 新建集合；注释描述与实现相反 |
| **Nit** | 可读性与偏好，**最多 3 条** | 命名可更准确；重复字面量可提常量；局部可提取 |

**没有 Blocker / Should 时必须明确写「本次未发现缺陷级问题」并列出实际检查过的角度与证据**，不能用「整体不错」收尾。

## 4. 每条结论的格式（四段，缺一不可）

```
[Should] app/src/main/java/com/locationinfo/app/xposed/hooks/wifi/WifiHooks.kt:88
现象：getConnectionInfo 仍返回真实 SSID
为什么重要：Wi-Fi 模拟开着时，应用读连接信息拿到的是真实网络，与其他通道不一致，且可能暴露真实位置
改法：<具体代码或具体删除动作>
```

- 没有 `文件:行号` 的结论 → 归入「需要更多上下文」，不进正式结论
- 没有「改法」的结论 → 要么补改法，要么删掉
- 性能结论要么给量级（1 Hz × 2 ms），要么标「需实测」

## 5. 角度池与轮换

| # | 角度 | 关注点 |
|---|---|---|
| A | 分层与依赖 | `core` 不依赖 `data`/`ui`/`xposed`；Hook 不用全局开关绕过按应用解析 |
| B | 死代码与残留 | 未注册的 `install()`、没人读的模型字段、`.bak`/`TODO()`、注释掉的旧实现 |
| C | Hook 安全与边界 | 异常不外溢、`proceed()` 兜底、未 attach 不崩、返回 null 不害目标应用 |
| D | 生效链路与状态 | `AppStore.update → persist → publish → ModuleState → Hook` 是否接全；三态 override 是否正确 |
| E | 对称与一致 | 定位 4 条入口、服务/邻区、扫描 vs 连接信息、厂商 SDK 通道 |
| F | 性能 | 1 Hz tick、每帧反射、700 ms 节流是否被绕过、锁内 IO |
| G | UI 一致 | MIUIX only、padding 位置、`topBarScroll`、`GlassDialog`、Backdrop 禁忌 |
| H | 契约与兼容 | 序列化兼容、remote prefs key、ROM 差异、隐藏 API、依赖禁令 |

**轮换**：第一轮 A+B+C，第二轮 D+E，第三轮 F+G+H；之后按已发现的问题回到相关角度。每轮结论里注明本轮用了哪些角度，避免"同一套检查跑三遍"。

## 6. 项目专项检查表

### Hook 侧（每次改 Hook 必过）

- [ ] 异常全部在 Hook 边界内被捕获，日志走 `ctx.warn` / `XLog`
- [ ] 不生效分支统一 `chain.proceed()`，不返回自己构造的空对象
- [ ] 能力判断用 `ModuleState.featureEnabled(SimFeature.X, pkg)`，不读全局 `config.*.enabled`
- [ ] 位置统一走 `ModuleState.fixFor(pkg)`，坐标转换只在这里做
- [ ] 新增 Hook 已在 `HookInstaller` / `ModuleEntry` 注册，且日志能看到 `hooked`
- [ ] 目标类名有多候选（ROM 差异），找不到时降级而不是崩溃

### 配置侧（每次动 `AppConfig` / `AppOverride` 必过）

- [ ] 新字段有默认值，旧 JSON 可解析
- [ ] 修改走 `AppStore.update {}`（内部含 `persist` + `publish`）
- [ ] 注入侧通过 `ModuleState` 读，不直接读 prefs
- [ ] 三态语义一致：`null` = 跟随全局
- [ ] `ConfigKeys` 未改

### UI 侧（每次动 UI 必过）

- [ ] 只用 MIUIX（无 `material3` / `material` import）
- [ ] `padding` 在滚动容器内；可滚动页挂了 `topBarScroll()`
- [ ] 弹窗用 `GlassDialog`；地图/路径页不传 Backdrop
- [ ] 颜色取自 `MiuixTheme.colorScheme`；文案中文；图标 `ic_*`
- [ ] 单文件 < ~400 行

### 工程侧

- [ ] 未新增 Gradle 依赖（需要时必须在结论里给出理由与替代方案）
- [ ] `spotlessCheck` 可过；`assembleDebug` 可过
- [ ] 用户可见行为变化 → 同步 `README.md` 对应小节；契约变化 → 同步 `docs/CONTRACTS.md`

## 7. 放行标准

一次改动可以提交，需要同时满足：

1. 无未解决的 Blocker
2. Should 要么已修，要么写进「剩余边界」并说明理由（收益 vs 风险）
3. 改动涉及的路径**实际验证过**（构建 + 一次真机触发 + 证据），未验证的部分明确列出
4. 契约类改动已同步文档

不发散到"顺便重构"：审查只针对本次范围；发现范围外的问题，记一条「范围外发现」即可。

## 8. 审查记录

多轮审查时把每轮结论落成一份独立记录（`<日期>-<主题>.md`），放在本地内部记录目录、不进仓库。
好处是下一轮能从「剩余边界」接着审，而不是重新读一遍代码。

## 9. 两种必须避免的结论

- **含糊好评**：「整体不错，可以提交。」→ 没信息量。要写清查了哪些角度、证据是什么。
- **无位置投诉**：「这里的异常处理不太好。」→ 必须给 `文件:行号` + 现象 + 后果 + 改法。
