package com.locationinfo.app.core.network

import com.locationinfo.app.core.cellular.CellDatabase
import com.locationinfo.app.core.cellular.TowerMatcher
import com.locationinfo.app.core.geo.CoordSys
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.CellularProfile
import com.locationinfo.app.core.model.WifiProfile

const val COVERAGE_DRAFT_TAG: String = "coverage-"
private const val COVERAGE_LIMIT = 24

/** A query outcome before the user confirms saving. Holds only converted simulation data. */
sealed interface CoverageDraft {
  data class WiFi(val profile: WifiProfile, val notice: String) : CoverageDraft

  data class Cellular(val profile: CellularProfile, val notice: String) : CoverageDraft
}

internal data class CoverageQueryOutcome(
    val draft: CoverageDraft? = null,
    val problem: CoverageProblem? = null,
)

/** Pure API result -> simulated profile conversion. No network, settings writes or hook calls. */
internal object CoverageDraftFactory {
  internal fun wifi(
      result: CoverageResult<CoverageWiFi>,
      origin: GeoPoint,
      root: String,
  ): CoverageDraft.WiFi? {
    val found = result as? CoverageResult.Found ?: return null
    val rows = found.records.take(COVERAGE_LIMIT)
    val aps =
        rows
            .mapNotNull { it.toSimulatedAp() }
            .ifEmpty {
              return null
            }
    val notice = buildString {
      append("数据来自 WiGLE；热点坐标为历史估算，信号强度为估计值，不代表当前在线。")
      if (found.truncated) append("仅保留前 24 条。")
      val missing = rows.count { it.point == null }
      if (missing > 0) append("其中 $missing 条缺少可校验的坐标。")
    }
    val profile =
        WifiProfile(
            id = root,
            name =
                "WiGLE ${origin.latitude.toString().take(8)}, ${origin.longitude.toString().take(8)}",
            aps = aps,
        )
    return CoverageDraft.WiFi(profile, notice)
  }

  internal fun cell(
      result: CoverageResult<CoverageCell>,
      origin: GeoPoint,
      system: CoordSys,
      root: String,
  ): CoverageDraft.Cellular? {
    val found = result as? CoverageResult.Found ?: return null
    val rows = found.records.take(COVERAGE_LIMIT)
    val point = CoverageRules.toWgs84(origin, system) ?: return null
    val towers =
        rows
            .mapNotNull { it.toSimulatedTower() }
            .distinctBy { it.key() }
            .let { TowerMatcher.byDistance(it, point) }
    if (towers.isEmpty()) return null
    val profile =
        CellDatabase.toProfile(
            root,
            "OpenCelliD ${origin.latitude.toString().take(8)}, ${origin.longitude.toString().take(8)}",
            towers,
            COVERAGE_LIMIT,
        ) ?: return null
    val dropped = rows.size - towers.size
    val notice = buildString {
      append("数据来自 OpenCelliD，CC BY-SA 4.0；坐标与信号为估计值，模板保留小区及邻区，不代表当前在线。")
      if (found.truncated) append("仅保留前 24 条。")
      if (dropped > 0) append("已跳过 $dropped 条不支持制式或编号超出范围的记录。")
    }
    return CoverageDraft.Cellular(profile, notice)
  }
}

/** Query/UI origin token; separate from AppConfig because it's an ephemeral transaction. */
class CoverageQueryGuard {
  private var running = false
  private var token = 0L

  fun begin(): Long? {
    if (running) return null
    token++
    running = true
    return token
  }

  fun isCurrent(value: Long): Boolean = running && value != 0L && value == token

  fun release(value: Long) {
    if (value == token) running = false
  }

  fun reset() {
    token++
    running = false
  }
}
