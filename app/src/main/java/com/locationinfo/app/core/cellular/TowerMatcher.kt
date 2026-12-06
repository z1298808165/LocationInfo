package com.locationinfo.app.core.cellular

import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.CellTower
import com.locationinfo.app.core.model.CellularProfile
import com.locationinfo.app.core.route.Jitter
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 基站与「当前位置」之间的匹配规则（纯逻辑，不碰 Android 运行时，可直接单测）。
 *
 * 两件事：
 * 1. [nearest] / [byDistance]：从基站数据库里按距离找服务小区和邻区；
 * 2. [pathLossDbm]：用简化的对数路径损耗模型，由距离推算信号强度， 这样「沿着路线走」时信号会自然地由强变弱，而不是一个固定值。
 *
 * 信号模型（与需求一致）：
 *
 * ```
 * dbm = -60 - 30 * log10(max(d, 1) / 50)          // d 单位：米
 * ```
 * - d = 50m -> -60 dBm（很近，强）
 * - d = 500m -> -90 dBm
 * - d = 5km -> -120 dBm（基本掉话） 最后 clamp 到 [-120, -50]。
 */
object TowerMatcher {

  /** 一个模板最多带多少个邻区（真实手机一般同时看到 3~8 个小区）。 */
  const val MAX_NEIGHBORS: Int = 5

  const val MIN_DBM: Int = -120
  const val MAX_DBM: Int = -50

  // -----------------------------------------------------------------------
  // 距离 / 信号
  // -----------------------------------------------------------------------

  /** 基站坐标是否可用（CSV 里没有经纬度的行会保持 0,0）。 */
  fun hasCoordinate(tower: CellTower): Boolean =
      !(tower.latitude == 0.0 && tower.longitude == 0.0) &&
          tower.latitude.isFinite() &&
          tower.longitude.isFinite() &&
          tower.latitude in -90.0..90.0 &&
          tower.longitude in -180.0..180.0

  /** 基站到 [point] 的距离；没有坐标时返回 null（不参与排序）。 */
  fun distanceOrNull(tower: CellTower, point: GeoPoint): Double? =
      if (hasCoordinate(tower)) point.distanceTo(GeoPoint(tower.latitude, tower.longitude))
      else null

  /** 简化路径损耗：距离 -> dBm。 */
  fun pathLossDbm(distanceMeters: Double): Int {
    val d = if (distanceMeters.isFinite() && distanceMeters > 0.0) distanceMeters else 1.0
    val raw = -60.0 - 30.0 * log10(max(d, 1.0) / 50.0)
    return raw.roundToInt().coerceIn(MIN_DBM, MAX_DBM)
  }

  /** dBm -> 信号格（0=无信号 … 4=满格），取值与 AOSP `CellSignalStrength` 的 level 一致。 */
  fun levelForDbm(dbm: Int): Int =
      when {
        dbm >= -85 -> 4
        dbm >= -95 -> 3
        dbm >= -105 -> 2
        dbm >= -115 -> 1
        else -> 0
      }

  /** dBm -> ASU。真实算法各制式不同，这里给一个 0..97 的线性近似，够应用画信号条。 */
  fun asuForDbm(dbm: Int): Int = ((dbm + 140) / 2).coerceIn(0, 97)

  /**
   * 计算某个基站当前应该上报的信号强度。
   * - 有坐标：按到 [point] 的距离算路径损耗；
   * - 没坐标：沿用模板里手填的 [CellTower.dbm]；
   * - [jitter] 不为 null 且 [jitterAmplitude] > 0 时叠加 ±amplitude 的抖动。
   */
  fun signalFor(
      tower: CellTower,
      point: GeoPoint,
      jitter: Jitter? = null,
      jitterAmplitude: Int = 2,
  ): Int {
    val base = distanceOrNull(tower, point)?.let { pathLossDbm(it) } ?: tower.dbm
    val noisy =
        if (jitter != null && jitterAmplitude > 0) jitter.signalDbm(base, jitterAmplitude) else base
    return noisy.coerceIn(MIN_DBM, MAX_DBM)
  }

  /** 把算好的信号写回一个 CellTower 副本（同时刷新 level / asu）。 */
  fun withSignal(tower: CellTower, dbm: Int): CellTower {
    val clamped = dbm.coerceIn(MIN_DBM, MAX_DBM)
    return tower.copy(dbm = clamped, level = levelForDbm(clamped), asu = asuForDbm(clamped))
  }

  // -----------------------------------------------------------------------
  // 匹配
  // -----------------------------------------------------------------------

  /** 按距离升序；没有坐标的基站排在最后（保持原顺序）。 */
  fun byDistance(towers: List<CellTower>, point: GeoPoint): List<CellTower> {
    if (towers.size <= 1) return towers
    return towers.sortedBy { distanceOrNull(it, point) ?: Double.MAX_VALUE }
  }

  /** 最近的基站；数据库为空时返回 null。 */
  fun nearest(towers: List<CellTower>, point: GeoPoint): CellTower? {
    var best: CellTower? = null
    var bestDistance = Double.MAX_VALUE
    for (tower in towers) {
      val d = distanceOrNull(tower, point) ?: continue
      if (d < bestDistance) {
        bestDistance = d
        best = tower
      }
    }
    // 全部没有坐标时退化成第一条，至少给应用一个「有信号」的假象
    return best ?: towers.firstOrNull()
  }

  /**
   * 用基站数据库 + 当前位置合成一个动态模板。
   * - serving = 最近的基站（即使离得很远也仍然用它，只是信号会被 clamp 到 -120 dBm， 表现上就是「信号很弱」，不会因为出城就突然换成本机真实基站）；
   * - neighbors = 其余最近的 [MAX_NEIGHBORS] 个；
   * - 信号强度由距离算出，可选叠加抖动。
   *
   * @param jitter null 表示不做信号抖动（对应 `cellular.signalJitter = false`）
   */
  fun syntheticProfileFromDatabase(
      towers: List<CellTower>,
      point: GeoPoint,
      jitter: Jitter?,
      jitterAmplitude: Int = 2,
  ): CellularProfile? {
    if (towers.isEmpty()) return null
    val sorted = byDistance(towers, point)
    val servingTower = sorted.first()
    val serving =
        withSignal(
            tower = servingTower.copy(registered = true),
            dbm = signalFor(servingTower, point, jitter, jitterAmplitude),
        )
    val neighbors = ArrayList<CellTower>(MAX_NEIGHBORS)
    for (tower in sorted.drop(1)) {
      if (neighbors.size >= MAX_NEIGHBORS) break
      neighbors +=
          withSignal(
              tower = tower.copy(registered = false),
              dbm = signalFor(tower, point, jitter, jitterAmplitude),
          )
    }
    return CellularProfile(
        // 动态模板没有持久 id，用固定前缀，方便 Hook 侧做缓存 key
        id = DYNAMIC_PROFILE_ID,
        name = "数据库匹配（${servingTower.name.ifBlank { cellTowerKey(servingTower) }}）",
        serving = serving,
        neighbors = neighbors,
        operatorName = operatorLabel(servingTower),
        simOperator = mccMncString(servingTower.mcc, servingTower.mnc),
        networkType = servingTower.type.name,
        source = SOURCE_DYNAMIC,
    )
  }

  /** 一个模板覆盖的全部小区（serving + neighbors）。 */
  fun towersOf(profile: CellularProfile): List<CellTower> =
      buildList(profile.neighbors.size + 1) {
        add(profile.serving)
        addAll(profile.neighbors)
      }

  const val DYNAMIC_PROFILE_ID: String = "cell-dynamic-db"
  const val SOURCE_DYNAMIC: String = "database-dynamic"
}
