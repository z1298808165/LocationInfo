package com.locationinfo.app.xposed

import android.util.Log
import com.locationinfo.app.xposed.util.HiddenApi
import com.locationinfo.app.xposed.util.Reflect
import com.locationinfo.app.xposed.util.XLog
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Method

/**
 * Everything a feature hook installer needs: the module handle, the target class loader, process
 * identity and a set of defensive hook helpers.
 */
class HookContext(
    val module: XposedModule,
    val classLoader: ClassLoader,
    val packageName: String,
    val processName: String,
    val isSystemServer: Boolean,
    val param: XposedModuleInterface.PackageLoadedParam? = null,
) {

  val tag: String = "$packageName"

  fun clazz(name: String): Class<*>? = Reflect.resolveClass(name, classLoader)

  fun classes(name: String): List<Class<*>> = Reflect.classes(name, classLoader)

  fun method(owner: Class<*>, name: String, vararg types: Class<*>): Method? =
      Reflect.method(owner, name, *types)

  fun anyMethod(owner: Class<*>, name: String): List<Method> = Reflect.anyMethod(owner, name)

  /**
   * Installs a hook, swallowing every error: a single missing method must never prevent the
   * remaining hooks (or the target app) from working.
   */
  /** 录制模式：engine 迁移期使用——hook() 只把声明记进 plan，不真的安装。 */
  private var recorder: com.locationinfo.app.xposed.engine.HookPlan? = null

  fun beginRecording(plan: com.locationinfo.app.xposed.engine.HookPlan) {
    recorder = plan
  }

  fun endRecording() {
    recorder = null
  }

  fun hook(
      method: Method,
      id: String,
      priority: Int = XposedInterface.PRIORITY_DEFAULT,
      hooker: XposedInterface.Hooker,
  ): Boolean = hook(method as java.lang.reflect.Executable, id, priority, hooker)

  /** 同上，但接受任意 `Executable`（构造函数 / 方法都行，构造器 hook 用得到）。 */
  fun hook(
      executable: java.lang.reflect.Executable,
      id: String,
      priority: Int = XposedInterface.PRIORITY_DEFAULT,
      hooker: XposedInterface.Hooker,
  ): Boolean {
    recorder?.let { plan ->
      plan.hook(executable, id, priority, hooker)
      return true
    }
    return try {
      module.hook(executable).setId(id).setPriority(priority).intercept(hooker)
      XLog.d(
          tag,
          "hooked ${executable.declaringClass.simpleName}#${executable.name} ($id)",
      )
      true
    } catch (t: Throwable) {
      XLog.w(tag, "hook failed: ${executable.declaringClass.name}#${executable.name} ($id)", t)
      false
    }
  }

  fun hookByName(
      ownerName: String,
      methodName: String,
      id: String,
      priority: Int = XposedInterface.PRIORITY_DEFAULT,
      hooker: XposedInterface.Hooker,
  ): Boolean {
    val owner =
        clazz(ownerName)
            ?: run {
              XLog.d(tag, "class not found: $ownerName")
              return false
            }
    var installed = false
    for (m in anyMethod(owner, methodName)) {
      installed = hook(m, id, priority, hooker) || installed
    }
    if (!installed) XLog.d(tag, "method not found: $ownerName#$methodName")
    return installed
  }

  fun applyHooks(
      ownerName: String,
      methodName: String,
      idPrefix: String,
      priority: Int = XposedInterface.PRIORITY_DEFAULT,
      hooker: XposedInterface.Hooker,
  ): Int {
    val owner = clazz(ownerName) ?: return 0
    var count = 0
    anyMethod(owner, methodName).forEachIndexed { index, m ->
      if (hook(m, "$idPrefix#$index", priority, hooker)) count++
    }
    return count
  }

  /** Hooks every method of [ownerName] whose name starts with [prefix]. */
  fun hookMatching(
      ownerName: String,
      namePredicate: (String) -> Boolean,
      idPrefix: String,
      hooker: XposedInterface.Hooker,
  ): Int {
    val owner = clazz(ownerName) ?: return 0
    var count = 0
    for (m in Reflect.allMethods(owner)) {
      if (!namePredicate(m.name)) continue
      if (hook(m, "$idPrefix#${m.name}", XposedInterface.PRIORITY_DEFAULT, hooker)) count++
    }
    return count
  }

  fun log(message: String) = XLog.i(tag, message)

  fun debug(message: String) = XLog.d(tag, message)

  fun warn(message: String, t: Throwable? = null) = XLog.w(tag, message, t)

  fun ensureHiddenApi() = HiddenApi.ensureExempt()

  override fun toString(): String =
      "HookContext(pkg=$packageName, process=$processName, system=$isSystemServer)"
}

/** Convenience accessors for hook chains. */
object ChainExt {
  fun XposedInterface.Chain.intArg(index: Int): Int? =
      runCatching { getArg(index) as? Int }.getOrNull()

  fun XposedInterface.Chain.stringArg(index: Int): String? =
      runCatching { getArg(index) as? String }.getOrNull()

  fun XposedInterface.Chain.thisOrNull(): Any? = runCatching { thisObject }.getOrNull()

  fun XposedInterface.Chain.proceedOrNull(): Any? =
      try {
        proceed()
      } catch (t: Throwable) {
        Log.w("LocationInfo", "proceed failed", t)
        null
      }
}
