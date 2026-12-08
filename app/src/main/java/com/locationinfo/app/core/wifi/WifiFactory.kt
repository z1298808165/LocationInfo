@file:Suppress("DEPRECATION") // 要模拟的正是系统已废弃、但目标应用仍在读的那套 API

package com.locationinfo.app.core.wifi

import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.os.SystemClock
import com.locationinfo.app.core.model.WifiAp
import com.locationinfo.app.core.model.WifiProfile
import com.locationinfo.app.core.route.Jitter
import com.locationinfo.app.xposed.util.Reflect
import java.net.InetAddress

/**
 * 纯数据工厂：把模板（[WifiAp]）转换成系统对象（[ScanResult] / [WifiInfo]）。
 *
 * 设计原则：
 * 1. 只使用公开 API 构造对象；隐藏 API（WifiInfo 的包私有构造、私有字段）一律走 [Reflect]， 并且每一步都吞掉异常 —— Hook
 *    侧失效时只会退化成「真实数据」，绝不能让目标应用崩溃。
 * 2. 这里不读配置、不写日志，配置取舍全部由调用方（Hook / UI）决定，方便复用与单测。
 * 3. 生成的 BSSID 一律使用 `02:` 开头的本地管理地址；真实环境里不存在这些热点， 但格式合法，不会让应用的 MAC 解析代码抛异常。
 */
object WifiFactory {

  /** 合成站点 MAC（本地管理位=1）。WifiInfo.getMacAddress() 使用。 */
  const val SYNTH_MAC: String = "02:11:22:33:44:55"

  /** 合成 networkId。已连接网络通常为 0，未连接是 -1。 */
  const val SYNTH_NETWORK_ID: Int = 0

  /** 默认网关 IP，[WifiAp.ipAddress] 为空时使用。 */
  private const val DEFAULT_IP: String = "192.168.1.100"

  // -----------------------------------------------------------------------
  // ScanResult
  // -----------------------------------------------------------------------

  /** 把一个模板配置转换成多个 [ScanResult]（每个 AP 一条）。 模板里不合法 / 构造失败的 AP 会被跳过，不会中断整批结果。 */
  fun buildScanResults(profile: WifiProfile, jitter: Jitter): List<ScanResult> {
    if (profile.aps.isEmpty()) return emptyList()
    val out = ArrayList<ScanResult>(profile.aps.size)
    for (ap in profile.aps) {
      buildScanResult(ap, jitter)?.let { out += it }
    }
    return out
  }

  /**
   * 构造单条扫描结果。
   *
   * `ScanResult()` 从 API 23 起就是公开无参构造，且 SSID/BSSID/capabilities/level/frequency/
   * timestamp/channelWidth 都是公开字段，因此这里直接赋值；只有 `wifiStandard` 在 SDK 里是 隐藏字段，用反射补上（失败也无所谓，应用通常不读它）。
   */
  fun buildScanResult(ap: WifiAp, jitter: Jitter): ScanResult? {
    return try {
      val result = ScanResult()
      result.SSID = if (ap.hidden) "" else ap.ssid
      result.BSSID = normalizeBssid(ap.bssid)
      result.capabilities = ap.capabilities
      // 信号强度按 ±2 dBm 微抖，避免同一秒内多次扫描结果完全一致
      result.level = jitter.signalDbm(ap.level, 2)
      result.frequency = ap.frequency.coerceAtLeast(2412)
      // ScanResult.timestamp 单位是微秒（自开机起）
      result.timestamp = SystemClock.elapsedRealtimeNanos() / 1000L
      val width = channelWidthFor(result.frequency)
      result.channelWidth = width
      result.centerFreq0 = centerFrequencyFor(result.frequency)
      result.centerFreq1 = 0
      Reflect.setField(result, "wifiStandard", wifiStandardFor(result.frequency))
      result
    } catch (t: Throwable) {
      null
    }
  }

  /** 频段宽度：2.4G 20MHz / 5G 80MHz / 6G 160MHz。 */
  fun channelWidthFor(frequency: Int): Int =
      when {
        frequency >= 5925 -> ScanResult.CHANNEL_WIDTH_160MHZ
        frequency >= 4900 -> ScanResult.CHANNEL_WIDTH_80MHZ
        else -> ScanResult.CHANNEL_WIDTH_20MHZ
      }

  /** 主信道所在信道的中心频率。80MHz 时按 5G 的 80MHz 分段（5180 起，每 80MHz 一段， 段中心 +30MHz）粗略推算，够应用画信号条用。 */
  fun centerFrequencyFor(frequency: Int): Int {
    val width = channelWidthFor(frequency)
    return if (width == ScanResult.CHANNEL_WIDTH_80MHZ && frequency >= 5180) {
      5180 + ((frequency - 5180) / 80) * 80 + 30
    } else {
      frequency
    }
  }

  /** 802.11 协议标准：5G/6G 视为 11ac，2.4G 视为 11n。 */
  fun wifiStandardFor(frequency: Int): Int =
      if (frequency >= 4900) {
        ScanResult.WIFI_STANDARD_11AC
      } else {
        ScanResult.WIFI_STANDARD_11N
      }

  /** 频段中文说明，UI 使用。 */
  fun bandLabel(frequency: Int): String =
      when {
        frequency >= 5925 -> "6G"
        frequency >= 4900 -> "5G"
        else -> "2.4G"
      }

  // -----------------------------------------------------------------------
  // WifiInfo
  // -----------------------------------------------------------------------

  /**
   * 构造一个合成的 [WifiInfo]。
   *
   * `WifiInfo()` 在 SDK 里是包私有构造（`android.net.wifi.WifiInfo()` 不带 public）， 因此只能反射创建；部分 ROM（含 hidden
   * API 限制）会失败，此时返回 null， 由 `WifiHooks` 退化为「Hook WifiInfo 的 getter」这条路。
   */
  fun buildWifiInfo(ap: WifiAp): WifiInfo? {
    val info =
        try {
          Reflect.newReflectiveInstance(WifiInfo::class.java) as? WifiInfo
        } catch (t: Throwable) {
          null
        } ?: return null

    return try {
      // 字段名来自 AOSP WifiInfo 的私有成员；不同版本可能改名，失败即忽略。
      Reflect.setField(info, "mSSID", if (ap.hidden) "" else ap.ssid)
      Reflect.setField(info, "mBSSID", normalizeBssid(ap.bssid))
      Reflect.setField(info, "mNetworkId", SYNTH_NETWORK_ID)
      Reflect.setField(info, "mRssi", ap.level)
      Reflect.setField(info, "mFrequency", ap.frequency)
      Reflect.setField(info, "mLinkSpeed", linkSpeedFor(ap))
      Reflect.setField(info, "mMaxSupportedTxLinkSpeed", linkSpeedFor(ap))
      Reflect.setField(info, "mMaxSupportedRxLinkSpeed", linkSpeedFor(ap))
      Reflect.setField(info, "mTxLinkSpeed", linkSpeedFor(ap))
      Reflect.setField(info, "mRxLinkSpeed", linkSpeedFor(ap))
      Reflect.setField(info, "mMacAddress", SYNTH_MAC)
      Reflect.setField(info, "mHiddenSSID", ap.hidden)
      Reflect.setField(info, "mIpAddress", ipAddressOf(ap))
      Reflect.setField(info, "mWifiStandard", wifiStandardFor(ap.frequency))
      info
    } catch (t: Throwable) {
      null
    }
  }

  /** 链路速率（Mbps）：模板里有值就用，否则按频段给一个常见值。 */
  fun linkSpeedFor(ap: WifiAp): Int =
      when {
        ap.linkSpeed > 0 -> ap.linkSpeed
        ap.frequency >= 4900 -> 866
        else -> 72
      }

  /** WifiInfo.getIpAddress() 需要 int 形式的 IPv4（大端打包）。 */
  fun ipToInt(ap: WifiAp): Int {
    val text = ap.ipAddress.ifBlank { DEFAULT_IP }
    val parts = text.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size != 4 || parts.any { it !in 0..255 }) {
      return ipToIntOf(DEFAULT_IP)
    }
    return (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
  }

  /** WifiInfo.mIpAddress 是 InetAddress，构造失败时返回 null（对应「未连接」）。 */
  fun ipAddressOf(ap: WifiAp): InetAddress? =
      try {
        val text = ap.ipAddress.ifBlank { DEFAULT_IP }
        InetAddress.getByName(text)
      } catch (t: Throwable) {
        null
      }

  private fun ipToIntOf(text: String): Int {
    val parts = text.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size != 4) return 0
    return (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
  }

  // -----------------------------------------------------------------------
  // 工具
  // -----------------------------------------------------------------------

  /** 归一化 BSSID：大写、冒号分隔、非十六进制字符丢弃。 */
  fun normalizeBssid(raw: String): String {
    val hex = raw.filter { it.isLetterOrDigit() }.uppercase()
    if (hex.length != 12) return raw.uppercase()
    return buildString(17) {
      for (i in 0 until 6) {
        if (i > 0) append(':')
        append(hex, i * 2, i * 2 + 2)
      }
    }
  }

  /** BSSID 是否合法（6 组十六进制、冒号分隔）。 */
  fun isValidBssid(raw: String): Boolean =
      Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$").matches(raw.trim())

  /** 由 SSID 派生一个稳定的本地管理 BSSID，UI「新增」时用。 */
  fun bssidFor(seed: String): String {
    var hash = 0x5F
    for (ch in seed) hash = (hash * 31 + ch.code) and 0xFFFFFF
    val bytes =
        intArrayOf(0x02, (hash shr 16) and 0xFF, (hash shr 8) and 0xFF, hash and 0xFF, 0x11, 0x22)
    return bytes.joinToString(":") { "%02X".format(it) }
  }

  // -----------------------------------------------------------------------
  // 默认模板
  // -----------------------------------------------------------------------

  /**
   * 默认 Wi-Fi 环境：7 个常见热点（2.4G / 5G 混合），BSSID 全部是 `02:` 本地管理地址， 其中 `MyHome` 标记为已连接，方便一键演示「已连接
   * Wi-Fi」效果。
   */
  fun defaultProfile(): WifiProfile =
      WifiProfile(
          id = "wifi-default",
          name = "默认 Wi-Fi 环境",
          wifiEnabled = true,
          connectedSsid = "MyHome",
          aps =
              listOf(
                  WifiAp(
                      ssid = "MyHome",
                      bssid = "02:BE:2F:AA:BB:CC",
                      level = -45,
                      frequency = 2412,
                      capabilities = "[WPA2-PSK-CCMP][ESS]",
                      connected = true,
                      linkSpeed = 72,
                      ipAddress = "192.168.1.23",
                  ),
                  WifiAp(
                      ssid = "MyHome_5G",
                      bssid = "02:BE:2F:AA:BB:CD",
                      level = -58,
                      frequency = 5180,
                      capabilities = "[WPA2-PSK-CCMP][ESS]",
                      linkSpeed = 866,
                  ),
                  WifiAp(
                      ssid = "ChinaNet-2.4G",
                      bssid = "02:11:4A:00:10:01",
                      level = -62,
                      frequency = 2437,
                      capabilities = "[WPA-PSK-TKIP+CCMP][ESS]",
                  ),
                  WifiAp(
                      ssid = "CMCC-WEB",
                      bssid = "02:33:7C:12:34:01",
                      level = -70,
                      frequency = 2462,
                      capabilities = "[ESS]",
                  ),
                  WifiAp(
                      ssid = "Xiaomi_Router_5G",
                      bssid = "02:5E:9A:11:22:33",
                      level = -66,
                      frequency = 5745,
                      capabilities = "[WPA2-PSK-CCMP][WPA3-SAE-CCMP][ESS]",
                  ),
                  WifiAp(
                      ssid = "TP-LINK_2.4G",
                      bssid = "02:7A:3B:44:55:66",
                      level = -78,
                      frequency = 2412,
                      capabilities = "[WPA2-PSK-CCMP][ESS]",
                  ),
                  WifiAp(
                      ssid = "Starbucks WiFi",
                      bssid = "02:9C:1D:77:88:99",
                      level = -83,
                      frequency = 2412,
                      capabilities = "[ESS]",
                  ),
              ),
      )

  /** 空模板：用户想从零开始配置时使用。 */
  fun emptyProfile(id: String, name: String = "空白 Wi-Fi 环境"): WifiProfile =
      WifiProfile(id = id, name = name, aps = emptyList())
}
