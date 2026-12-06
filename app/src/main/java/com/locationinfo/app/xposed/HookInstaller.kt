package com.locationinfo.app.xposed

import com.locationinfo.app.xposed.engine.HookEngine
import com.locationinfo.app.xposed.engine.HookSurface
import com.locationinfo.app.xposed.hooks.ble.BleHooks
import com.locationinfo.app.xposed.hooks.cellular.CellularHooks
import com.locationinfo.app.xposed.hooks.location.LocationHooks
import com.locationinfo.app.xposed.hooks.nfc.NfcHooks
import com.locationinfo.app.xposed.hooks.wifi.WifiHooks
import com.locationinfo.app.xposed.util.XLog

/**
 * Installs every feature hook for one injected process.
 *
 * 所有 Surface 都通过 [HookEngine] 安装：Wi-Fi / 蓝牙是纯声明式（`plan(ctx)`）， 其它 Surface 用 `installLegacy`
 * 适配（安装期切到录制模式，`ctx.hook(...)` 只记声明， 由引擎统一安装）。因此安装路径只有一条：策略过滤 → 统一 id → 安装 → 汇总。
 *
 * LSPosed 已经把注入范围限制在用户选择的作用域内，所以注入进程会安装全套 hook， 是否真正返回合成数据由各 handler 在调用时判断——作用域变更不需要重启目标应用。
 */
object HookInstaller {

  private const val TAG = "Installer"

  fun install(ctx: HookContext) {
    // 自己（管理端）不 hook；system_server 只在系统 Hook 模式下安装——这两条由引擎策略处理。
    val started = System.currentTimeMillis()
    var total = 0

    total += HookEngine.install(ctx, listOf(WifiHooks.plan(ctx), BleHooks.plan(ctx))).installed
    total += HookEngine.installLegacy(ctx, HookSurface.CELLULAR, CellularHooks::install).installed
    total += HookEngine.installLegacy(ctx, HookSurface.NFC, NfcHooks::install).installed
    // 定位 / GNSS / 厂商 SDK：LocationHooks 内部再分派到 GnssHooks / VendorLocationHooks，
    // 录制模式会把它们声明的 hook 一并记进 LOCATION Surface。
    total += HookEngine.installLegacy(ctx, HookSurface.LOCATION, LocationHooks::install).installed

    XLog.i(
        TAG,
        "hooks installed for ${ctx.packageName} in ${System.currentTimeMillis() - started} ms " +
            "(methods=$total, systemServer=${ctx.isSystemServer})",
    )
  }
}
