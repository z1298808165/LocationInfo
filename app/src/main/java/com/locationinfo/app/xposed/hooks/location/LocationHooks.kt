package com.locationinfo.app.xposed.hooks.location

import android.os.Handler
import android.os.Looper
import com.locationinfo.app.core.model.LocationFix
import com.locationinfo.app.core.model.SimFeature
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.ModuleState
import io.github.libxposed.api.XposedInterface

/**
 * 位置模拟 Hook 总入口。
 *
 * 设计原则（与 docs/CONTRACTS.md 一致）：
 * 1. 任何一个子安装器抛异常，都不能影响其它安装器，更不能影响目标进程；
 * 2. 所有 Hook 体内只有 `chain.proceed()` 的异常会向上抛（和未 hook 时行为一致）， 我们自己合成的逻辑全部包在 `runCatching`
 *    里，宁可“不改”也不能崩；
 * 3. 是否生效统一由 [Loc.shouldSkip] 判断（`ModuleState.isPlaying() && isTargetProcess()`）。
 *
 * 子模块：
 * - [FrameworkLocationHooks]：`android.location.LocationManager` + `Location` 的 mock 标记
 * - [GnssHooks]：GNSS 星历状态伪造（独立文件，周期性投递）
 * - [VendorLocationHooks]：高德 / 百度 / 腾讯 / 华为 / GMS SDK 的结果对象 getter
 * - [SystemLocationHooks]：system_server 内的 LocationManagerService（仅系统 Hook 模式）
 */
object LocationHooks {

  fun install(ctx: HookContext) {
    ctx.log(
        "安装位置模拟 Hook: pkg=${ctx.packageName} process=${ctx.processName} " +
            "system=${ctx.isSystemServer} playing=${ModuleState.isPlaying()} target=${ModuleState.isTargetProcess()}"
    )
    installSafely(ctx, "FrameworkLocationHooks") { FrameworkLocationHooks.install(ctx) }
    installSafely(ctx, "GnssHooks") { GnssHooks.install(ctx) }
    installSafely(ctx, "VendorLocationHooks") { VendorLocationHooks.install(ctx) }
    if (ctx.isSystemServer) {
      installSafely(ctx, "SystemLocationHooks") { SystemLocationHooks.install(ctx) }
    } else {
      ctx.debug("skip SystemLocationHooks: 当前进程不是 system_server")
    }
    ctx.log("位置模拟 Hook 安装流程结束")
  }

  /** 子安装器隔离：单个失败只写日志。 */
  private inline fun installSafely(ctx: HookContext, name: String, block: () -> Unit) {
    try {
      block()
      ctx.debug("installer $name ok")
    } catch (t: Throwable) {
      ctx.warn("installer $name failed", t)
    }
  }
}

/**
 * 所有位置 Hook 共用的判定 / 取值助手。
 *
 * 注意：这里**不做任何反射**，只读 [ModuleState]（进程内的共享内存快照）， 因此可以在高频回调里放心调用。
 */
internal object Loc {

  /** 各 Hook 的第一行判定，契约要求的写法。 */
  fun shouldSkip(): Boolean =
      try {
        !ModuleState.featureEnabled(SimFeature.LOCATION)
      } catch (t: Throwable) {
        // 状态读取异常时选择“不介入”，保证目标 App 走原始逻辑
        true
      }

  /** 合成定位统一来源：已处理坐标系转换与随机偏移。 */
  fun fix(pkg: String = ModuleState.packageName): LocationFix =
      runCatching { ModuleState.fixFor(pkg) }.getOrElse { LocationFix() }

  /** GNSS 伪造开关（AppConfig.gnssSimulation）。 */
  fun gnssEnabled(): Boolean = runCatching { ModuleState.config.gnssSimulation }.getOrDefault(true)

  fun satelliteCount(): Int =
      runCatching { ModuleState.config.satelliteCount }.getOrDefault(18).coerceIn(0, 64)

  fun mainHandler(): Handler? = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()

  /** 取第 [index] 个入参，越界 / 类型不符都返回 null，不抛异常。 */
  fun arg(chain: XposedInterface.Chain, index: Int): Any? =
      if (index < 0) null else runCatching { chain.args.getOrNull(index) }.getOrNull()
}

/**
 * 把 Kotlin lambda 包成 [XposedInterface.Hooker]。
 *
 * 用函数（而不是 SAM 构造器）是为了让 Hook 体内可以用 `return@hookerOf` 提前返回， 保证“每个分支最多调用一次 chain.proceed()”。
 */
internal fun hookerOf(block: (XposedInterface.Chain) -> Any?): XposedInterface.Hooker =
    object : XposedInterface.Hooker {
      override fun intercept(chain: XposedInterface.Chain): Any? = block(chain)
    }
