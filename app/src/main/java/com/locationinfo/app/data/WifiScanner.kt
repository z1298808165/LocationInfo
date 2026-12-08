@file:Suppress("DEPRECATION") // 扫描与连接信息用的就是目标应用会读的那套（含废弃的 startScan / connectionInfo）

package com.locationinfo.app.data

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import com.locationinfo.app.core.model.WifiAp
import com.locationinfo.app.core.model.WifiProfile
import com.locationinfo.app.core.util.quietly
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 采集本机当前真实 Wi-Fi 环境并转成模拟模板。
 *
 * 一键把周围真实热点 + 当前连接信息保存为模板，之后可以在此基础上 增删改，而不必手工输入 SSID/BSSID。
 */
object WifiScanner {

  @SuppressLint("MissingPermission")
  suspend fun scan(context: Context): WifiProfile? =
      withContext(Dispatchers.IO) {
        val manager = context.applicationContext.getSystemService(WifiManager::class.java)
        if (manager == null) {
          AppLog.add("WiFi", "本机没有 Wi-Fi 服务")
          return@withContext null
        }
        // 主动触发一次扫描：部分系统只在有前台请求时才更新缓存结果
        quietly { manager.startScan() }
        delay(600)
        val results = runCatching { manager.scanResults }.getOrNull().orEmpty()
        val info = runCatching { manager.connectionInfo }.getOrNull()
        val connectedSsid = info?.ssid?.trim('"').orEmpty()
        val connectedBssid = info?.bssid?.lowercase(Locale.US).orEmpty()

        // 只采集当前连接的网络：周边热点不写入模板（用户希望模板只包含"我现在连的 Wi-Fi"）
        val connected =
            if (connectedSsid.isNotBlank()) {
              WifiAp(
                  ssid = connectedSsid,
                  bssid = connectedBssid,
                  level = info?.rssi ?: -55,
                  frequency = info?.frequency ?: 2412,
                  capabilities = "[WPA2-PSK-CCMP][ESS]",
                  connected = true,
                  linkSpeed = info?.linkSpeed ?: 0,
              )
            } else {
              null
            }
        val aps = listOfNotNull(connected)

        if (aps.isEmpty()) {
          if (connectedSsid.isBlank()) {
            AppLog.add("WiFi", "扫描结果为空：请确认 Wi-Fi 已开启、定位权限已授予并打开系统定位开关")
            return@withContext null
          }
          val fallback =
              WifiAp(
                  ssid = connectedSsid,
                  bssid = connectedBssid,
                  level = info?.rssi ?: -55,
                  frequency = info?.frequency ?: 2412,
                  capabilities = "[WPA2-PSK-CCMP][ESS]",
                  connected = true,
                  linkSpeed = info?.linkSpeed ?: 0,
              )
          AppLog.add("WiFi", "系统未返回扫描列表，仅采集当前连接的 $connectedSsid")
          return@withContext buildProfile(listOf(fallback), connectedSsid)
        }

        AppLog.add("WiFi", "已扫描到 ${aps.size} 个热点，当前连接：${connectedSsid.ifBlank { "无" }}")
        buildProfile(aps, connectedSsid)
      }

  private fun buildProfile(aps: List<WifiAp>, connectedSsid: String): WifiProfile {
    val name = "扫描 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
    return WifiProfile(
        id = "scan-" + System.currentTimeMillis().toString(36),
        name = name,
        aps = aps,
        wifiEnabled = true,
        connectedSsid = connectedSsid,
    )
  }
}
