package com.locationinfo.app.xposed.hooks.location

import android.location.Location
import com.locationinfo.app.core.model.LocationFix
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.ModuleState
import com.locationinfo.app.xposed.util.Reflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 系统级位置 Hook（仅 `RunMode.SYSTEM_HOOK` / system_server 进程）。
 *
 * 目标：在 **system_server** 里把 `LocationManagerService` 这一层的 `Location` 换掉， 这样所有 App（含使用
 * PendingIntent、或者完全绕过客户端 API 的）都只能看到假坐标， 而且真实 provider 的缓存会被直接污染成假值 —— 这是比“逐 App Hook 客户端”更强的一层。
 *
 * 实现注意：
 * - 这些类全是 **隐藏 API**（`@hide`），编译期绝对不能引用符号，只能按类名字符串 + 反射查找；
 * - 方法签名在 AOSP 13 / 14 / 15 / 16 之间差异很大（`LocationProviderManager` 是 12 才引入的）， 因此按“方法名 + 参数里有没有
 *   Location”来匹配，而不是按精确签名；
 * - 找不到类 / 找不到方法 → 写日志退出，**绝不抛异常**（system_server 崩了就是整机重启）。
 *
 * 已知限制：
 * - system_server 里的定位分发有大量路径（`LocationResult`、`PendingIntent`、`GnssStatus`、
 *   `LocationMetrics`…），这里只覆盖“同名的核心方法”；
 * - 某些 OEM 的 `LocationManagerService` 被高度重写，可能一个方法都对不上，此时只能依赖 App 进程侧的
 *   Hook（[FrameworkLocationHooks] / [VendorLocationHooks]）。
 */
object SystemLocationHooks {

  /** AOSP 12 之前 / 之后 / 厂商分支的类名。 */
  private val OWNER_CLASSES =
      listOf(
          "com.android.server.location.LocationManagerService",
          "com.android.server.LocationManagerService",
          "com.android.server.location.provider.LocationProviderManager",
      )

  /** 需要接管的同名方法（会顺带匹配 `xxxLocked` / `xxxInternal` 变体）。 */
  private val METHOD_NAMES =
      hashSetOf(
          "getLastLocation",
          "getLastKnownLocation",
          "getLastLocationUnchecked",
          "getCurrentLocation",
          "acceptLocationChange",
          "onReportLocation",
          "reportLocation",
      )

  fun install(ctx: HookContext) {
    if (!ctx.isSystemServer) {
      ctx.debug("skip system hooks: 当前进程不是 system_server")
      return
    }
    // 系统服务类基本都是隐藏 API，先把豁免装上（LSPosed 一般已处理，这里是双保险）
    quietly { ctx.ensureHiddenApi() }

    var owners = 0
    var methods = 0
    for (className in OWNER_CLASSES) {
      val owner = ctx.clazz(className)
      if (owner == null) {
        ctx.debug("skip $className: class not found")
        continue
      }
      owners++
      methods += hookOwner(ctx, owner, className)

      // 内部类：LocationRegistration#acceptLocationChange / 各类 *Registration* 分发器
      val nested = runCatching { owner.declaredClasses }.getOrDefault(emptyArray())
      for (inner in nested) {
        val simple = inner.simpleName ?: continue
        if (!simple.contains("Registration", ignoreCase = true)) continue
        methods += hookOwner(ctx, inner, "$className\$$simple")
      }
    }

    if (owners == 0) {
      ctx.log("系统位置 Hook：没找到任何 LocationManagerService，已安全跳过（不影响系统启动）")
    } else {
      ctx.log("系统位置 Hook 已安装: classes=$owners methods=$methods")
    }
  }

  // -----------------------------------------------------------------------

  private fun hookOwner(ctx: HookContext, owner: Class<*>, label: String): Int {
    val targets =
        runCatching { Reflect.allMethods(owner).filter { baseName(it.name) in METHOD_NAMES } }
            .getOrDefault(emptyList())
    if (targets.isEmpty()) {
      ctx.debug("$label: 没有匹配的方法")
      return 0
    }
    var installed = 0
    for ((index, method) in targets.withIndex()) {
      // abstract / native 方法没有可 hook 的代码体
      if (Modifier.isAbstract(method.modifiers) || Modifier.isNative(method.modifiers)) continue
      val ok =
          ctx.hook(
              method,
              "li.sys.loc#${owner.simpleName}.${method.name}#$index",
              hooker = hookerOf { chain -> intercept(chain, method, ctx) },
          )
      if (ok) installed++
    }
    if (installed > 0) ctx.debug("$label: hooks=$installed")
    return installed
  }

  private fun baseName(name: String): String =
      name.removeSuffix("Locked").removeSuffix("Internal").removeSuffix("Sync")

  /**
   * 统一拦截逻辑：
   * - 返回 `Location` 的方法（getLastLocation / getLastKnownLocation…）：先 proceed，再原地改写返回值；
   * - 其它方法（acceptLocationChange / onReportLocation…）：把**入参**里的 `Location` 原地改写， 相当于在系统把结果写进缓存之前就换掉
   *   —— 之后所有 App 读到的都是假值。
   *
   * 原地改写（而不是替换参数）是刻意的：系统服务大量方法带基本类型参数， 重新组装 Object[] 一旦有一个装箱类型不对就会 MethodHandle 抛异常，风险远大于收益。
   */
  private fun intercept(chain: XposedInterface.Chain, method: Method, ctx: HookContext): Any? {
    if (Loc.shouldSkip()) return chain.proceed()
    val fix =
        runCatching { ModuleState.fixFor(ctx.packageName) }.getOrNull() ?: return chain.proceed()

    if (Location::class.java.isAssignableFrom(method.returnType)) {
      val result = chain.proceed()
      if (result is Location) {
        runCatching { LocationFactory.applyTo(result, fix) }
            .onFailure { ctx.warn("system rewrite last location failed", it) }
      }
      return result
    }

    // 入参改写：先直接命中 Location，再尝试进 LocationResult 之类的容器
    quietly {
      val args = chain.args
      for (value in args) {
        when {
          value is Location -> LocationFactory.applyTo(value, fix)
          value is List<*> ->
              value.forEach { element ->
                if (element is Location) LocationFactory.applyTo(element, fix)
              }
          value != null -> rewriteNested(value, fix)
        }
      }
    }
    return chain.proceed()
  }

  /**
   * 有些方法是把 `LocationResult` / `LocationResultInternal` 丢进来的， 里面的 ArrayList 才是真正的坐标。这里只在类名带 Location
   * 时才去调用 `getLocations()`， 避免命中无关重载（例如 `LocationRequest`、`Criteria` 之类）。
   */
  private fun rewriteNested(value: Any, fix: LocationFix) {
    val className = value.javaClass.name
    if (!className.contains("Location", ignoreCase = true)) return
    val nested =
        runCatching { Reflect.callByName(value, "getLocations") }.getOrNull() as? List<*> ?: return
    for (element in nested) {
      if (element is Location) quietly { LocationFactory.applyTo(element, fix) }
    }
  }
}
