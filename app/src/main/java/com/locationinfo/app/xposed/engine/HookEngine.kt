package com.locationinfo.app.xposed.engine

import com.locationinfo.app.BuildConfig
import com.locationinfo.app.core.model.RunMode
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.ModuleState
import com.locationinfo.app.xposed.util.XLog
import java.util.concurrent.atomic.AtomicInteger

/**
 * 唯一的 Hook 安装器。
 *
 * 各功能文件只负责「声明」（[HookPlan]），这里负责：策略过滤 → 统一 id → 安装 → 汇总。 与「每个功能自己遍历方法、自己调
 * module.hook、自己打日志」的旧写法相比，安装路径只有这一处。
 */
object HookEngine {

  private const val TAG = "Engine"

  data class Report(
      val installed: Int,
      val perSurface: Map<HookSurface, Int>,
      /** key = `<surface>/<specId>` */
      val perSpec: Map<String, Int>,
  )

  /**
   * 迁移期适配：把还写成「命令式 install(ctx)」的 Surface 也纳入引擎。
   *
   * 安装期间 [HookContext] 处于录制模式，`ctx.hook(...)` 只记录声明；安装结束后由引擎统一 走策略过滤、统一 id 命名空间并汇总，因此新旧 Surface
   * 的安装路径只有一条。
   */
  fun installLegacy(
      ctx: HookContext,
      surface: HookSurface,
      installer: (HookContext) -> Unit,
  ): Report {
    val plan = HookPlan(surface, ctx)
    ctx.beginRecording(plan)
    try {
      installer(ctx)
    } catch (t: Throwable) {
      XLog.e(TAG, "legacy installer '${surface.id}' crashed", t)
    } finally {
      ctx.endRecording()
    }
    return install(ctx, listOf(plan))
  }

  fun install(ctx: HookContext, plans: List<HookPlan>): Report {
    var total = 0
    val perSurface = LinkedHashMap<HookSurface, Int>()
    val perSpec = LinkedHashMap<String, Int>()
    for (plan in plans) {
      if (!HookPolicies.allow(ctx, plan.surface)) {
        XLog.d(TAG, "surface ${plan.surface.id} skipped by policy (${ctx.packageName})")
        continue
      }
      val counters = HashMap<String, AtomicInteger>()
      var count = 0
      for (spec in plan.pending()) {
        val seq = counters.getOrPut(spec.id) { AtomicInteger(0) }.getAndIncrement()
        val id = "li.${plan.surface.id}.${spec.id}#$seq"
        if (ctx.hook(spec.method, id, spec.priority, spec.handler)) {
          count++
          perSpec["${plan.surface.id}/${spec.id}"] =
              (perSpec["${plan.surface.id}/${spec.id}"] ?: 0) + 1
        }
      }
      perSurface[plan.surface] = count
      total += count
      XLog.i(TAG, "${plan.surface.id}: ${plan.pending().size} 条声明 -> $count 个方法")
    }
    return Report(total, perSurface, perSpec)
  }
}

/** 安装期策略：决定某个 Surface 在当前进程里要不要装。 */
object HookPolicies {

  /**
   * - 不 hook 自己（管理端进程）；
   * - system_server 只在「系统 Hook」模式安装；
   * - 环境隐藏只在应用进程安装：system_server 里没有意义，反而会拦住系统自身的 su / 包查询。
   * - 其余情况在注入进程里一律安装，运行期再由各 handler 判断是否生效。
   */
  private val rules: List<(HookContext, HookSurface) -> Boolean> =
      listOf(
          { ctx, _ -> ctx.packageName != BuildConfig.APPLICATION_ID },
          { ctx, _ -> !ctx.isSystemServer || ModuleState.config.mode == RunMode.SYSTEM_HOOK },
          { ctx, surface -> surface != HookSurface.STEALTH || !ctx.isSystemServer },
      )

  fun allow(ctx: HookContext, surface: HookSurface): Boolean = rules.all { it(ctx, surface) }
}
