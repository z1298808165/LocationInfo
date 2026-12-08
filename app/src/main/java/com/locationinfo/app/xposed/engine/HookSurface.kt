package com.locationinfo.app.xposed.engine

import com.locationinfo.app.core.model.SimFeature

/**
 * Hook 的「场景」分类。
 *
 * 与旧版「一个功能一个 Installer 对象、各自 hook」不同，这里把每个功能域当成一个 Surface： 所有声明（[HookSpec]）都挂在 Surface 下，由
 * [HookEngine] 统一解析、去重、安装并汇总， 安装期的开关由 [HookPolicies] 决定，运行期的开关仍由各 handler 自己判断。
 */
enum class HookSurface(val id: String, val feature: SimFeature?) {
  LOCATION("location", SimFeature.LOCATION),
  GNSS("gnss", SimFeature.LOCATION),
  CELLULAR("cellular", SimFeature.CELLULAR),
  WIFI("wifi", SimFeature.WIFI),
  BLE("ble", SimFeature.BLE),
  NFC("nfc", SimFeature.NFC),
  VENDOR("vendor", SimFeature.LOCATION),

  /** 虚拟摄像头：接管 `Camera` / `camera2` 的预览与拍照输出。 */
  CAMERA("camera", SimFeature.CAMERA),

  /** 环境隐藏：不产出模拟数据，只清洗「被 hook / 被注入」的证据（见 StealthHooks）。 */
  STEALTH("stealth", null),
}
