package com.locationinfo.app.xposed.hooks.wifi

import android.net.wifi.ScanResult
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import com.locationinfo.app.core.model.SimFeature
import com.locationinfo.app.core.model.WifiAp
import com.locationinfo.app.core.model.WifiProfile
import com.locationinfo.app.core.route.Jitter
import com.locationinfo.app.core.wifi.WifiFactory
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.ModuleState
import com.locationinfo.app.xposed.engine.HookEngine
import com.locationinfo.app.xposed.engine.HookPlan
import com.locationinfo.app.xposed.engine.HookSurface
import com.locationinfo.app.xposed.util.XLog
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wi-Fi 模拟 Hook。
 *
 * 生效条件统一为：`config.wifi.enabled && ModuleState.isPlaying() && ModuleState.isTargetProcess()`， 每个
 * hook 的**第一行**都会判断，未生效时立即 `chain.proceed()` 放行真实实现。
 *
 * 覆盖范围：
 * - `WifiManager.getScanResults()`（含 `getScanResults(WorkSource)` 等所有同名重载）→ 合成扫描列表
 * - `WifiManager.getConnectionInfo()` → 合成已连接信息
 * - `WifiInfo.get*` getter → 连接详情（SSID/BSSID/RSSI/频率/速率/IP/MAC/networkId …）
 * - `WifiManager.isWifiEnabled()` / `getWifiState()` → Wi-Fi 开关状态
 *
 * 为什么主要靠 `WifiInfo` 的 getter：`WifiInfo` 没有公开构造，即使反射造出来也可能是空壳 （不同 ROM 字段名不同），而「Hook
 * getter」不依赖任何隐藏字段，最稳。
 */
object WifiHooks {

  private val jitter = Jitter(System.nanoTime())

  /** WifiInfo getter 是否至少接管成功一个（决定 getConnectionInfo 的返回策略）。 */
  @Volatile private var infoGettersHooked: Boolean = false

  /** 反射构造 WifiInfo 成功的提示只打一次。 */
  private val fallbackLogged = AtomicBoolean(false)

  // -----------------------------------------------------------------------
  // 安装
  // -----------------------------------------------------------------------

  fun install(ctx: HookContext) {
    try {
      ctx.ensureHiddenApi()
      val report = HookEngine.install(ctx, listOf(plan(ctx)))
      infoGettersHooked =
          report.perSpec.entries.any { it.key.startsWith("wifi/info.") && it.value > 0 }
      ctx.log(
          "WifiHooks: ${report.installed} 个方法，" +
              "WifiInfo getter=${if (infoGettersHooked) "已接管" else "未接管"}"
      )
    } catch (t: Throwable) {
      ctx.warn("WifiHooks 安装异常", t)
    }
  }

  /** 声明本 Surface 的所有 Hook；安装由 [HookEngine] 统一完成。 */
  fun plan(ctx: HookContext): HookPlan {
    // getter 名 → 合成值生产者（返回 null 表示「没有可用模板」，放行真实值）
    val infoGetters: List<Pair<String, (WifiAp) -> Any?>> =
        listOf(
            "getSSID" to { ap -> quotedSsid(ap) },
            "getBSSID" to { ap -> WifiFactory.normalizeBssid(ap.bssid) },
            "getRssi" to { ap -> jitter.signalDbm(ap.level, 2) },
            "getFrequency" to { ap -> ap.frequency },
            "getLinkSpeed" to { ap -> WifiFactory.linkSpeedFor(ap) },
            "getTxLinkSpeedMbps" to { ap -> WifiFactory.linkSpeedFor(ap) },
            "getRxLinkSpeedMbps" to { ap -> WifiFactory.linkSpeedFor(ap) },
            "getMaxSupportedTxLinkSpeedMbps" to { ap -> WifiFactory.linkSpeedFor(ap) },
            "getMaxSupportedRxLinkSpeedMbps" to { ap -> WifiFactory.linkSpeedFor(ap) },
            "getIpAddress" to { ap -> WifiFactory.ipToInt(ap) },
            "getMacAddress" to { _ -> WifiFactory.SYNTH_MAC },
            "getNetworkId" to { _ -> WifiFactory.SYNTH_NETWORK_ID },
            "getHiddenSSID" to { ap -> ap.hidden },
            "getWifiStandard" to { ap -> WifiFactory.wifiStandardFor(ap.frequency) },
            // 已连接时 SupplicantState 必须是 COMPLETED，否则应用会认为「正在连接」
            "getSupplicantState" to { _ -> SupplicantState.COMPLETED },
        )
    return HookPlan(HookSurface.WIFI, ctx).apply {
      on("android.net.wifi.WifiManager", "getScanResults", "scanResults") { chain ->
        onScanResults(chain)
      }
      on("android.net.wifi.WifiManager", "getConnectionInfo", "connectionInfo") { chain ->
        onConnectionInfo(chain)
      }
      on("android.net.wifi.WifiManager", "isWifiEnabled", "isWifiEnabled") { chain ->
        if (!active()) chain.proceed() else wifiEnabledFlag()
      }
      on("android.net.wifi.WifiManager", "getWifiState", "getWifiState") { chain ->
        if (!active()) chain.proceed() else WifiManager.WIFI_STATE_ENABLED
      }
      for ((name, producer) in infoGetters) {
        on("android.net.wifi.WifiInfo", name, "info.$name") { chain ->
          if (!active()) {
            chain.proceed()
          } else {
            val ap = if (ModuleState.config.wifi.simulateConnection) connectedAp() else null
            if (ap == null) chain.proceed() else producer(ap)
          }
        }
      }
    }
  }

  // -----------------------------------------------------------------------
  // 生效条件与模板读取
  // -----------------------------------------------------------------------

  private fun active(): Boolean = ModuleState.featureEnabled(SimFeature.WIFI)

  private fun profile(): WifiProfile? =
      ModuleState.config.activeWifiProfile(ModuleState.packageName)

  /** 模板里被标记为「已连接」的 AP，没有则返回 null。 */
  private fun connectedAp(): WifiAp? = profile()?.aps?.firstOrNull { it.connected }

  // -----------------------------------------------------------------------
  // 扫描结果
  // -----------------------------------------------------------------------

  private fun onScanResults(chain: XposedInterface.Chain): Any? {
    if (!active()) return chain.proceed()
    val prof = profile() ?: return chain.proceed()

    // 无论是否保留真实结果都要调用原方法：
    //  - 保持框架侧扫描缓存/统计正常；
    //  - 保留真实结果时直接复用原返回值，避免重复发起扫描。
    val real =
        try {
          chain.proceed() as? List<*>
        } catch (t: Throwable) {
          null
        }

    val synthetic = WifiFactory.buildScanResults(prof, jitter)
    if (synthetic.isEmpty()) {
      // 模板存在但没有 AP：用户明确想要「周围没有热点」的效果
      return emptyList<ScanResult>()
    }
    if (!ModuleState.config.wifi.keepRealScanResults || real.isNullOrEmpty()) {
      return synthetic
    }
    // 合并：同 BSSID 以合成结果为准，避免应用看到两条一模一样的热点
    val takenBssid = HashSet<String>(synthetic.size)
    for (item in synthetic) {
      val bssid = item.BSSID?.uppercase() ?: continue
      takenBssid += bssid
    }
    val merged = ArrayList<ScanResult>(synthetic.size + real.size)
    merged += synthetic
    for (item in real) {
      if (item !is ScanResult) continue
      val bssid = item.BSSID?.uppercase() ?: continue
      if (bssid in takenBssid) continue
      takenBssid += bssid
      merged += item
    }
    return merged
  }

  // -----------------------------------------------------------------------
  // 已连接信息
  // -----------------------------------------------------------------------

  private fun onConnectionInfo(chain: XposedInterface.Chain): Any? {
    if (!active()) return chain.proceed()
    val ap = if (ModuleState.config.wifi.simulateConnection) connectedAp() else null
    if (ap == null) return chain.proceed()

    // 真实对象仍然取一次：很多应用会把 WifiInfo 再传给系统接口，返回真对象最安全。
    val real =
        try {
          chain.proceed()
        } catch (t: Throwable) {
          null
        }
    // getter 已接管时返回真对象即可（getter 会返回合成值）；
    // getter 接管失败时退化为「直接返回反射构造的 WifiInfo」。
    if (infoGettersHooked) return real
    val synthetic = WifiFactory.buildWifiInfo(ap)
    if (synthetic != null && fallbackLogged.compareAndSet(false, true)) {
      // 只在第一次成功时记一条，避免 1Hz 刷屏
      XLog.i("wifi", "WifiInfo getter 接管失败，改用反射构造的 WifiInfo 实例")
    }
    return synthetic ?: real
  }

  /**
   * 逐个接管 [android.net.wifi.WifiInfo] 的 getter。
   *
   * 每个 getter 都单独 hook（`ctx.anyMethod` 遍历所有同名方法），其中一个不存在不影响其它； 全部返回值都在调用时读取当前配置，因此播放/停止、切换模板都能即时生效。
   */
  /** WifiInfo.getSSID() 返回的是带双引号的 SSID（系统约定），这里保持一致。 */
  private fun quotedSsid(ap: WifiAp): String = if (ap.hidden) "" else "\"${ap.ssid}\""

  // -----------------------------------------------------------------------
  // 开关状态
  // -----------------------------------------------------------------------

  /**
   * WifiConfig 本身没有 wifiEnabled 字段，开关状态放在模板（[WifiProfile.wifiEnabled]）里， 这样用户可以保存「Wi-Fi
   * 关闭」的环境而不用改全局配置。
   */
  private fun wifiEnabledFlag(): Boolean = profile()?.wifiEnabled ?: true
}
