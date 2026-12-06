package com.locationinfo.app.core.cellular

import com.locationinfo.app.core.model.CellTower
import com.locationinfo.app.core.model.RadioType

/*
 * 基站模块的公共常量 + 纯函数小工具。
 *
 * 为什么单独一个文件：下面的换算 Hook 侧（NetworkType / Operator 取值）和 UI 侧
 * （列表副标题、运营商推断）都要用，而且完全不依赖 Android 运行时，可以单独单测。
 * 模型本身仍然复用 core/model/Models.kt 里的 CellTower / CellularProfile，不重复定义。
 */

// TelephonyManager.NETWORK_TYPE_* 的数值。
// 这里写死数字而不是引用常量：NETWORK_TYPE_NR 是 API 29 才出现的，
// 而这些常量的数值从 Android 1.0 起就没有变过。
const val NETWORK_TYPE_GSM: Int = 16
const val NETWORK_TYPE_UMTS: Int = 3
const val NETWORK_TYPE_LTE: Int = 13
const val NETWORK_TYPE_NR: Int = 20

/**
 * 运营商标识（MCC+MNC）。MNC 不足两位补零，这是 `getNetworkOperator()` 的约定： 460/0 -> "46000"，460/3 -> "46003"，460/11
 * -> "46011"。
 */
fun mccMncString(mcc: Int, mnc: Int): String {
  val safeMcc = mcc.coerceAtLeast(0)
  val safeMnc = mnc.coerceAtLeast(0)
  val mncPart = if (safeMnc < 10) "0$safeMnc" else safeMnc.toString()
  return "$safeMcc$mncPart"
}

/** 运营商名称：模板没填时按 MCC 粗略给一个中文默认值，避免 UI 出现空白。 */
fun operatorLabel(tower: CellTower): String {
  if (tower.operatorName.isNotBlank()) return tower.operatorName
  return when (tower.mcc) {
    460 -> "中国运营商"
    454,
    455 -> "中国港澳运营商"
    310,
    311,
    312,
    313,
    316 -> "美国运营商"
    else -> "Operator ${mccMncString(tower.mcc, tower.mnc)}"
  }
}

/** 制式 → `TelephonyManager.getNetworkType()` 常量。 */
fun networkTypeConstant(radio: RadioType): Int =
    when (radio) {
      RadioType.GSM -> NETWORK_TYPE_GSM
      RadioType.WCDMA -> NETWORK_TYPE_UMTS
      RadioType.LTE -> NETWORK_TYPE_LTE
      RadioType.NR -> NETWORK_TYPE_NR
    }

/** 网络类型常量 → 制式（扫描真实基站、解析 `networkType` 字符串时用）。 */
fun radioOfNetworkType(type: Int): RadioType =
    when (type) {
      NETWORK_TYPE_GSM -> RadioType.GSM
      NETWORK_TYPE_UMTS,
      9,
      10,
      15 -> RadioType.WCDMA // 9=HSDPA 10=HSUPA 15=HSPA
      NETWORK_TYPE_NR -> RadioType.NR
      else -> RadioType.LTE
    }

/** 列表 / 日志里用的小区三元组：`460-00-12345-678901`。 */
fun cellTowerKey(tower: CellTower): String =
    "${tower.mcc}-${pad2(tower.mnc)}-${tower.area}-${tower.cellId}"

private fun pad2(value: Int): String = if (value < 10) "0$value" else value.toString()
