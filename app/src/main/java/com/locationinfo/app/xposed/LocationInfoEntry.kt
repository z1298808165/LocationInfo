package com.locationinfo.app.xposed

import android.util.Log
import com.locationinfo.app.BuildConfig
import com.locationinfo.app.core.model.ConfigKeys
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.xposed.util.HiddenApi
import com.locationinfo.app.xposed.util.XLog
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam

/**
 * libxposed API 102 entry point.
 *
 * `onPackageLoaded` fires once per injected process before the application code runs, which is
 * where the hooks must be installed. `onSystemServerStarting` covers the system-wide mode.
 */
class LocationInfoEntry : XposedModule() {

  /** 真实进程名（`com.tencent.mm:appbrand0` 这种），用来推导目标包名。 */
  private var processName: String = ""

  override fun onModuleLoaded(param: ModuleLoadedParam) {
    XLog.attach(this)
    ModuleRef.attach(this)
    processName = param.processName
    XLog.i(TAG, "module loaded in ${param.processName} (systemServer=${param.isSystemServer})")
  }

  override fun onPackageLoaded(param: PackageLoadedParam) {
    XLog.attach(this)
    ModuleRef.attach(this)
    // 注意：`PackageLoadedParam.packageName` 是「本进程里加载的某个包」，多包进程（微信会注入
    // com.miui.contentcatcher 之类）里它可能不是目标应用，拿它去查按应用配置会永远查不到。
    // 目标应用身份统一用进程名推导：com.tencent.mm:appbrand0 → com.tencent.mm。
    val targetPackage = processName.substringBefore(':').ifBlank { param.packageName }
    val preferences = runCatching { getRemotePreferences(ConfigKeys.GROUP) }.getOrNull()
    if (preferences != null) {
      ModuleState.attach(preferences, targetPackage)
    } else {
      ModuleState.attachWithoutPrefs(targetPackage)
      XLog.w(TAG, "remote preferences unavailable in $targetPackage")
    }
    // 一个进程可能回调多次（每个加载进来的包一次）：只在首个包上装 Hook，
    // 否则同一批框架方法会被重复 Hook（回调重复、兜底表翻倍）。
    if (!param.isFirstPackage) {
      XLog.d(
          TAG,
          "skip hook install for secondary package ${param.packageName} (target=$targetPackage)",
      )
      return
    }
    // Hidden API exemption must happen before any reflective construction of framework objects.
    quietly { HiddenApi.ensureExempt() }
    val context =
        HookContext(
            module = this,
            classLoader = param.defaultClassLoader,
            packageName = targetPackage,
            processName = processName.ifBlank { param.packageName },
            isSystemServer = false,
            param = param,
        )
    HookInstaller.install(context)
    XLog.i(
        TAG,
        "package loaded: target=$targetPackage process=$processName, ${ModuleState.logSnapshot()}",
    )
  }

  override fun onPackageReady(param: PackageReadyParam) {
    // 环境隐藏面延后到这里装（加固壳的启动期自校验已经跑完），每个进程只装一次。
    // 参考实现：coolapk-purifier 也是在 onPackageReady 才 hook，且只 hook 宿主自己的类。
    val targetPackage = processName.substringBefore(':').ifBlank { param.packageName }
    if (!stealthInstalled.compareAndSet(false, true)) return
    if (targetPackage == BuildConfig.APPLICATION_ID || targetPackage == "android") return
    try {
      val context =
          HookContext(
              module = this,
              classLoader = param.classLoader,
              packageName = targetPackage,
              processName = processName.ifBlank { param.packageName },
              isSystemServer = false,
          )
      HookInstaller.installStealth(context)
    } catch (t: Throwable) {
      stealthInstalled.set(false)
      XLog.w(TAG, "stealth install in onPackageReady failed for $targetPackage", t)
    }
    XLog.d(TAG, "package ready: ${param.packageName}")
  }

  override fun onSystemServerStarting(param: SystemServerStartingParam) {
    XLog.attach(this)
    val preferences = runCatching { getRemotePreferences(ConfigKeys.GROUP) }.getOrNull()
    if (preferences != null) {
      ModuleState.attach(preferences, "android")
    } else {
      ModuleState.attachWithoutPrefs("android")
    }
    quietly { HiddenApi.ensureExempt() }
    val context =
        HookContext(
            module = this,
            classLoader = param.classLoader,
            packageName = "android",
            processName = "system",
            isSystemServer = true,
        )
    HookInstaller.install(context)
    log(Log.INFO, TAG, "system server hooks installed")
  }

  companion object {
    const val TAG = "LocationInfo"

    /** 环境隐藏面每个进程只装一次（`onPackageReady` 可能对多包进程回调多次）。 */
    private val stealthInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
  }
}
