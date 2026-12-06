package com.locationinfo.app.control

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.AppJson
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.service.SimulationService

/**
 * External control surface, disabled by default.
 *
 * The component is declared `android:enabled="false"` in the manifest; enabling it from 设置 →
 * 允许外部广播控制 flips the component state at runtime. Inputs are validated before use.
 */
class ExternalControlReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent) {
    AppStore.init(context)
    val action = intent.action ?: return
    val latitude = intent.getDoubleExtra("latitude", Double.NaN)
    val longitude = intent.getDoubleExtra("longitude", Double.NaN)
    val accuracy = intent.getFloatExtra("accuracy", -1f)
    val start = intent.getBooleanExtra("start", false)

    when (action) {
      ACTION_START -> {
        if (valid(latitude, longitude)) {
          applyLocation(latitude, longitude, accuracy)
        }
        AppStore.update { it.copy(simulationEnabled = true, playing = true) }
        SimulationService.start(context)
        AppLog.add("Control", "广播启动模拟")
      }

      ACTION_STOP -> {
        SimulationService.stop(context)
        AppStore.update { it.copy(simulationEnabled = false, playing = false) }
        AppLog.add("Control", "广播停止模拟")
      }

      ACTION_APPLY_CONFIG -> {
        // 三种传递方式，脚本优先用 jsonB64（无引号、shell 安全、也不受 /data/local/tmp 的 SELinux 限制）
        val inline = intent.getStringExtra("json")
        val b64 = intent.getStringExtra("jsonB64")
        val path = intent.getStringExtra("jsonPath")
        val json =
            when {
              !inline.isNullOrBlank() -> inline
              !b64.isNullOrBlank() ->
                  runCatching {
                        String(
                            android.util.Base64.decode(b64, android.util.Base64.NO_WRAP),
                            Charsets.UTF_8,
                        )
                      }
                      .getOrNull()
              !path.isNullOrBlank() ->
                  runCatching { java.io.File(path).readText() }.getOrNull()?.trim()
              else -> null
            }
        if (json.isNullOrBlank()) {
          AppLog.add("Control", "APPLY_CONFIG 缺少 json / jsonB64 / jsonPath")
          return
        }
        val parsed =
            runCatching { AppJson.decodeFromString(AppConfig.serializer(), json) }.getOrNull()
        if (parsed == null) {
          AppLog.add("Control", "APPLY_CONFIG 解析失败（${json.length} 字节）")
          return
        }
        AppStore.update { parsed }
        if (parsed.playing) SimulationService.start(context)
        AppLog.add(
            "Control",
            "广播应用完整配置（sim=${parsed.simulationEnabled} playing=${parsed.playing}，" +
                "wifi=${parsed.wifi.enabled} ble=${parsed.ble.enabled} nfc=${parsed.nfc.enabled} " +
                "cell=${parsed.cellular.enabled}）",
        )
      }

      ACTION_SET_LOCATION -> {
        if (!valid(latitude, longitude)) {
          AppLog.add("Control", "拒绝非法坐标 $latitude,$longitude")
          return
        }
        applyLocation(latitude, longitude, accuracy)
        if (start) {
          AppStore.update { it.copy(simulationEnabled = true, playing = true) }
          SimulationService.start(context)
        }
        AppLog.add("Control", "广播设置坐标 ${"%.5f".format(latitude)},${"%.5f".format(longitude)}")
      }
    }
  }

  private fun valid(latitude: Double, longitude: Double): Boolean =
      latitude.isFinite() &&
          longitude.isFinite() &&
          latitude in -90.0..90.0 &&
          longitude in -180.0..180.0

  private fun applyLocation(latitude: Double, longitude: Double, accuracy: Float) {
    AppStore.update { config ->
      config.copy(
          location =
              config.location.copy(
                  latitude = latitude,
                  longitude = longitude,
                  accuracy =
                      if (accuracy.isFinite() && accuracy in 0f..100000f) accuracy
                      else config.location.accuracy,
              )
      )
    }
  }

  companion object {
    const val ACTION_START = "com.locationinfo.app.action.START"
    const val ACTION_STOP = "com.locationinfo.app.action.STOP"
    const val ACTION_SET_LOCATION = "com.locationinfo.app.action.SET_LOCATION"
    const val ACTION_APPLY_CONFIG = "com.locationinfo.app.action.APPLY_CONFIG"
  }
}
