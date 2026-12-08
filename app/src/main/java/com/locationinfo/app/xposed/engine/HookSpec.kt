package com.locationinfo.app.xposed.engine

import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.util.Reflect
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Method

/**
 * 一条已解析的 Hook：目标方法 + 稳定 id + 处理器。
 *
 * id 只在所属 [HookSurface] 内唯一，最终安装 id 由引擎拼成 `li.<surface>.<id>#<序号>`， 调用点不再自己拼 id 前缀、也不再直接调用
 * module.hook。
 */
data class PendingHook(
    val method: java.lang.reflect.Executable,
    val id: String,
    val handler: XposedInterface.Hooker,
    val priority: Int = XposedInterface.PRIORITY_DEFAULT,
)

/**
 * 一个 Surface 的 Hook 计划。
 *
 * 它同时是「同类 helper 的作用域」：`clazz / anyMethod / hook / hookByName / applyHooks / hookMatching / log /
 * warn` 这些名字与旧的 `HookContext` 一致，但语义从「立即安装」变成「记录声明」， 因此各功能文件只需要把 `install(ctx)` 改成
 * `plan(ctx)`，安装统一交给 [HookEngine]。
 */
class HookPlan(val surface: HookSurface, private val ctx: HookContext) {

  private val pending = ArrayList<PendingHook>(32)

  internal fun pending(): List<PendingHook> = pending

  // ---- 声明 API -----------------------------------------------------------

  fun on(
      owner: String,
      method: String,
      id: String,
      accept: ((Method) -> Boolean)? = null,
      priority: Int = XposedInterface.PRIORITY_DEFAULT,
      handler: XposedInterface.Hooker,
  ) {
    val ownerClass =
        ctx.clazz(owner)
            ?: run {
              ctx.debug("class not found: $owner ($id)")
              return
            }
    for (m in ctx.anyMethod(ownerClass, method)) {
      if (accept != null && !accept(m)) continue
      pending += PendingHook(m, id, handler, priority)
    }
  }

  fun onMatching(
      owner: String,
      id: String,
      prefixes: List<String>? = null,
      extra: (String) -> Boolean = { true },
      priority: Int = XposedInterface.PRIORITY_DEFAULT,
      handler: XposedInterface.Hooker,
  ) {
    val ownerClass =
        ctx.clazz(owner)
            ?: run {
              ctx.debug("class not found: $owner ($id)")
              return
            }
    for (m in Reflect.allMethods(ownerClass)) {
      if (prefixes != null && prefixes.none { m.name.startsWith(it) }) continue
      if (!extra(m.name)) continue
      pending += PendingHook(m, id, handler, priority)
    }
  }

  // ---- 与旧 HookContext 同名的 helper（记录而不是安装）-----------------------

  fun clazz(name: String): Class<*>? = ctx.clazz(name)

  fun classes(name: String): List<Class<*>> = ctx.classes(name)

  fun method(owner: Class<*>, name: String, vararg types: Class<*>): Method? =
      ctx.method(owner, name, *types)

  fun anyMethod(owner: Class<*>, name: String): List<Method> = ctx.anyMethod(owner, name)

  fun hook(
      method: Method,
      id: String,
      priority: Int = XposedInterface.PRIORITY_DEFAULT,
      hooker: XposedInterface.Hooker,
  ): Boolean = hook(method as java.lang.reflect.Executable, id, priority, hooker)

  fun hook(
      executable: java.lang.reflect.Executable,
      id: String,
      priority: Int = XposedInterface.PRIORITY_DEFAULT,
      hooker: XposedInterface.Hooker,
  ): Boolean {
    pending += PendingHook(executable, id, hooker, priority)
    return true
  }

  fun hookByName(
      ownerName: String,
      methodName: String,
      id: String,
      priority: Int = XposedInterface.PRIORITY_DEFAULT,
      hooker: XposedInterface.Hooker,
  ): Boolean {
    val owner =
        ctx.clazz(ownerName)
            ?: run {
              ctx.debug("class not found: $ownerName")
              return false
            }
    val methods = ctx.anyMethod(owner, methodName)
    if (methods.isEmpty()) {
      ctx.debug("method not found: $ownerName#$methodName")
      return false
    }
    methods.forEach { pending += PendingHook(it, id, hooker, priority) }
    return true
  }

  fun applyHooks(
      ownerName: String,
      methodName: String,
      idPrefix: String,
      priority: Int = XposedInterface.PRIORITY_DEFAULT,
      hooker: XposedInterface.Hooker,
  ): Int {
    val owner = ctx.clazz(ownerName) ?: return 0
    val methods = ctx.anyMethod(owner, methodName)
    methods.forEachIndexed { index, m ->
      pending += PendingHook(m, "$idPrefix#$index", hooker, priority)
    }
    return methods.size
  }

  fun hookMatching(
      ownerName: String,
      namePredicate: (String) -> Boolean,
      idPrefix: String,
      hooker: XposedInterface.Hooker,
  ): Int {
    val owner = ctx.clazz(ownerName) ?: return 0
    var count = 0
    for (m in Reflect.allMethods(owner)) {
      if (!namePredicate(m.name)) continue
      pending += PendingHook(m, "$idPrefix#${m.name}", hooker)
      count++
    }
    return count
  }

  // ---- 上下文访问（与 HookContext 同名）-------------------------------------

  val module: XposedModule
    get() = ctx.module

  val classLoader: ClassLoader
    get() = ctx.classLoader

  val packageName: String
    get() = ctx.packageName

  val processName: String
    get() = ctx.processName

  val isSystemServer: Boolean
    get() = ctx.isSystemServer

  val param: XposedModuleInterface.PackageLoadedParam?
    get() = ctx.param

  val tag: String
    get() = ctx.tag

  fun log(message: String) = ctx.log(message)

  fun debug(message: String) = ctx.debug(message)

  fun warn(message: String, t: Throwable? = null) = ctx.warn(message, t)

  fun ensureHiddenApi() = ctx.ensureHiddenApi()
}
