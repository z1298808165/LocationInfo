package com.locationinfo.app.xposed.hooks.stealth

import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.engine.HookPlan
import com.locationinfo.app.xposed.engine.HookSurface
import com.locationinfo.app.xposed.util.XLog

/**
 * 环境隐藏：**内置、常开、无开关**。
 *
 * 设计目标（由真机证据决定，见 `docs/DETECTION-ANALYSIS.md`）：
 * 1. **不区分是否加固**：同一套固定策略在所有注入进程里生效，用户不需要判断「这个 App 要不要开」；
 * 2. **足迹最小**：只装真正需要的 Hook，且绝不装「装了就会让加固壳崩」的那几条；
 * 3. **时序靠后**：在 `onPackageReady`（应用已创建、壳的启动期自校验跑完）才安装；
 * 4. 不提供任何开关 —— 每个 Hook 体都能自己判断该不该接管，没有「先装上再放行」的中间态。
 *
 * 固定策略： | 子模块 | 接管 | | --- | --- | | [StackCleaner] | `Throwable/Thread.getStackTrace` 里的 Xposed /
 * LSPosed / 本模块帧 | | [PathGuard] | `File.exists` 等对 su / Magisk / Xposed / Frida / 本模块目录的探测 | |
 * [ProcFilter] | `/proc/self/{maps,smaps,mounts,mountinfo,status}` 内容 | | [ShellGuard] |
 * `Runtime.exec` / `ProcessBuilder` 里的 su、getprop、pm list、mounts | | [PackageHider] | 包列表 / 应用信息 /
 * 运行进程里的本模块与 root、Xposed 管理端 | | [HiddenSignals] | `mock_location`、AppOps、调试器、`SystemProperties` |
 * | [EnvFingerprint] | `Build` 指纹（test-keys / 模拟器型号）一次性改写 |
 *
 * **明确不装的两条**（真机二分结论）：`Class.forName` 与 `ClassLoader.loadClass`。 加固壳（网易易盾等）的类加载就走
 * `Class.forName`，只要这条方法上有 trampoline， 壳的解密类就加载不出来 —— 酷安实测启动即 `ClassNotFoundException` 崩溃；
 * 去掉它们后同一套配置连续 4 次启动都正常。
 */
object StealthHooks {

  private const val TAG = "Stealth"

  fun plan(ctx: HookContext): HookPlan {
    // 顺序很重要：**先预热，再声明**。
    // 预热会把匹配 / 过滤用到的类（Matches、ArrayList、StringBuilder、HashMap、Cursor …）在
    // 「本 Surface 还没有任何 Hook」的时候加载并初始化，避免运行期懒加载与 Hook 相互卡住。
    warmUpSafely("trace") { StackCleaner.warm() }
    warmUpSafely("paths") { PathGuard.warm() }
    warmUpSafely("proc") { ProcFilter.warm() }
    warmUpSafely("shell") { ShellGuard.warm() }
    warmUpSafely("packages") { PackageHider.warm() }
    warmUpSafely("signals") { HiddenSignals.warm() }

    val plan = HookPlan(HookSurface.STEALTH, ctx)
    declareSafely("trace") { StackCleaner.declare(plan) }
    declareSafely("paths") { PathGuard.declare(plan) }
    declareSafely("proc") { ProcFilter.declare(plan) }
    declareSafely("shell") { ShellGuard.declare(plan) }
    declareSafely("packages") { PackageHider.declare(plan) }
    declareSafely("signals") { HiddenSignals.declare(plan) }
    ctx.log("StealthHooks: 内置环境隐藏已声明（无开关）")
    return plan
  }

  /** 不依赖 Hook 的一次性改写（`Build.TAGS` 这类静态字段只能反射改值）。 */
  fun applyStatic(ctx: HookContext) {
    try {
      EnvFingerprint.apply(ctx)
    } catch (t: Throwable) {
      ctx.warn("StealthHooks.applyStatic failed", t)
    }
  }

  private inline fun declareSafely(name: String, block: () -> Unit) {
    try {
      block()
    } catch (t: Throwable) {
      XLog.w(TAG, "declare $name failed", t)
    }
  }

  private inline fun warmUpSafely(name: String, block: () -> Unit) {
    try {
      block()
    } catch (t: Throwable) {
      XLog.w(TAG, "warmup $name failed", t)
    }
  }
}

/**
 * Hook 体里的「是否接管」判断。
 *
 * 没有用户开关：这些函数全部返回 **true**，保留成命名布尔值只是为了让 Hook 体读起来是 「如果这一类要接管」而不是硬编码。将来若要临时停用某一类（例如某个 ROM 上出问题），
 * 改这里一处即可，不需要动 20 个调用点。
 */
internal object Stealth {

  fun trace(): Boolean = true

  fun paths(): Boolean = true

  /** `/proc/{maps,smaps,mounts,mountinfo}` 的删行式清洗（内置常开）。 */
  fun procMaps(): Boolean = true

  fun shell(): Boolean = true

  fun packages(): Boolean = true

  fun mock(): Boolean = true

  fun debugger(): Boolean = true

  fun env(): Boolean = true
}
