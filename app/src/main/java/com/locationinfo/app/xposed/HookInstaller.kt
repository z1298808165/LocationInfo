package com.locationinfo.app.xposed

import com.locationinfo.app.xposed.engine.HookEngine
import com.locationinfo.app.xposed.engine.HookSurface
import com.locationinfo.app.xposed.hooks.ble.BleHooks
import com.locationinfo.app.xposed.hooks.camera.CameraHooks
import com.locationinfo.app.xposed.hooks.cellular.CellularHooks
import com.locationinfo.app.xposed.hooks.location.LocationHooks
import com.locationinfo.app.xposed.hooks.nfc.NfcHooks
import com.locationinfo.app.xposed.hooks.stealth.StealthHooks
import com.locationinfo.app.xposed.hooks.wifi.WifiHooks
import com.locationinfo.app.xposed.util.XLog

/**
 * Installs every feature hook for one injected process.
 *
 * 所有 Surface 都通过 [HookEngine] 安装：Wi-Fi / 蓝牙是纯声明式（`plan(ctx)`）， 其它 Surface 用 `installLegacy`
 * 适配（安装期切到录制模式，`ctx.hook(...)` 只记声明， 由引擎统一安装）。因此安装路径只有一条：策略过滤 → 统一 id → 安装 → 汇总。
 *
 * LSPosed 已经把注入范围限制在用户选择的作用域内，所以注入进程会安装全套 hook， 是否真正返回合成数据由各 handler 在调用时判断——作用域变更不需要重启目标应用。
 *
 * **环境隐藏面（STEALTH）不在 [install] 里装**，见 [installStealth] 的时序说明。
 */
object HookInstaller {

  private const val TAG = "Installer"

  /** `onPackageLoaded`（进程刚开始跑应用代码）时安装的功能 Hook。 */
  fun install(ctx: HookContext) {
    // 自己（管理端）不 hook；system_server 只在系统 Hook 模式下安装——这两条由引擎策略处理。
    val started = System.currentTimeMillis()
    var total = 0

    total += HookEngine.install(ctx, listOf(WifiHooks.plan(ctx), BleHooks.plan(ctx))).installed
    total += HookEngine.installLegacy(ctx, HookSurface.CELLULAR, CellularHooks::install).installed
    total += HookEngine.installLegacy(ctx, HookSurface.NFC, NfcHooks::install).installed
    total += HookEngine.installLegacy(ctx, HookSurface.CAMERA, CameraHooks::install).installed
    // 定位 / GNSS / 厂商 SDK：LocationHooks 内部再分派到 GnssHooks / VendorLocationHooks，
    // 录制模式会把它们声明的 hook 一并记进 LOCATION Surface。
    total += HookEngine.installLegacy(ctx, HookSurface.LOCATION, LocationHooks::install).installed

    XLog.i(
        TAG,
        "hooks installed for ${ctx.packageName} in ${System.currentTimeMillis() - started} ms " +
            "(methods=$total, systemServer=${ctx.isSystemServer})",
    )
  }

  /**
   * 环境隐藏面：**延后到 `onPackageReady` 才安装**。
   *
   * 为什么不能和功能 Hook 一起在 `onPackageLoaded` 装：加固壳（网易易盾 / 360 / 乐固）在 `Application.attachBaseContext`
   * 阶段就会扫描「本进程有没有框架方法被改过」，并在类加载路径上自校验。 那一刻进程里如果已经挂着 `File.exists` / `FileInputStream.read` /
   * `Class.forName` 这类 Hook， 壳会直接判定异常（酷安实测：启动即 `ClassNotFoundException` 崩）。
   *
   * 等到包 ready（Application 已创建、壳的启动期自校验已跑完）再装，壳的那一轮扫描看到的是干净进程； 之后的业务调用仍然全部由我们接管。定位 / Wi-Fi 等业务 Hook
   * 不涉及这个窗口，保持在 early 阶段装。
   */
  fun installStealth(ctx: HookContext) {
    val started = System.currentTimeMillis()
    val total = HookEngine.install(ctx, listOf(StealthHooks.plan(ctx))).installed
    // 不依赖 Hook 的一次性改写（Build / SystemProperties 指纹）：此时框架自身的类已全部就绪。
    StealthHooks.applyStatic(ctx)
    XLog.i(
        TAG,
        "stealth hooks installed for ${ctx.packageName} in ${System.currentTimeMillis() - started} ms " +
            "(methods=$total)",
    )
  }
}
