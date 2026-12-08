package com.locationinfo.app.xposed.hooks.location

import android.location.Location
import android.os.Bundle
import android.os.SystemClock
import com.locationinfo.app.core.geo.CoordSys
import com.locationinfo.app.core.geo.CoordinateTransforms
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.geo.wrapLongitude
import com.locationinfo.app.core.model.CoordSysOption
import com.locationinfo.app.core.model.LocationFix
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.xposed.ModuleState
import com.locationinfo.app.xposed.util.HiddenApi
import com.locationinfo.app.xposed.util.Reflect

/**
 * 合成 / 改写 `android.location.Location`。
 *
 * 关键取舍：
 * 1. **只用公开 API 构造**：`Location(provider)` + setter，绝不反射隐藏字段 （`Location` 的字段名在 AOSP 13~16 之间改过
 *    `mFields` 包裹，反射极不稳定）。
 * 2. **时间戳每次刷新**：`time` / `elapsedRealtimeNanos` 一律打“现在”。 很多 App（如外卖、打卡、风控 SDK）会丢弃超过数十秒的定位，或要求
 *    `elapsedRealtimeNanos` 与开机时长一致，否则判定为伪造 / 陈旧。
 * 3. **不遗留 mock 标记**：见 [markNotMock]。
 */
object LocationFactory {

  /** extras 中可能携带“模拟位置”标记的 key（AOSP / 厂商 ROM / 三方风控 SDK 都出现过不同写法）。 */
  private val MOCK_EXTRA_KEYS =
      arrayOf(
          "mockLocation",
          "mock_location",
          "isMock",
          "is_mock",
          "mock",
          "MOCK_LOCATION",
          "android.location.extra.IS_MOCK",
          "mock_location_enabled",
      )

  /** 默认 provider，模块配置里为空时使用。 */
  private const val FALLBACK_PROVIDER = "gps"

  // -----------------------------------------------------------------------
  // 构造 / 改写
  // -----------------------------------------------------------------------

  /** 构造一个全新的合成定位。 */
  fun build(fix: LocationFix, provider: String = ""): Location {
    val targetProvider = provider.ifBlank { fix.provider.ifBlank { defaultProvider() } }
    val location = Location(targetProvider)
    write(location, fix)
    return location
  }

  /** 构造 [count] 个合成定位（部分厂商 SDK 一次返回多条）。 */
  fun buildList(fix: LocationFix, provider: String = "", count: Int = 1): List<Location> {
    if (count <= 0) return emptyList()
    return ArrayList<Location>(count).also { list ->
      repeat(count) { list.add(build(fix, provider)) }
    }
  }

  /**
   * 对已有实例原地改写 —— 用于“克隆真实定位”场景： `proceed()` 拿到真实 Location 后只覆盖坐标 / 精度 / 时间，保留 provider、
   * extras、角度等原始味道，比整条替换更不容易被 App 的启发式识破。
   */
  fun applyTo(target: Location, fix: LocationFix) = write(target, fix)

  /**
   * 清除 mock 标记。
   *
   * `setMock(false)` 在 SDK 37 的 android.jar 里是 public，但在真机上它属于隐藏 / 系统 API， 直接调用可能被隐藏 API
   * 校验拦下，所以优先走反射（可配合 [HiddenApi] 豁免）， 反射拿不到方法时再退回直接调用（编译期存在该方法）。
   */
  fun markNotMock(location: Location) {
    var cleared = false
    quietly {
      val setter =
          HiddenApi.withExemption {
            Reflect.method(Location::class.java, "setMock", Boolean::class.javaPrimitiveType!!)
          }
      if (setter != null) {
        setter.invoke(location, false)
        cleared = true
      }
    }
    if (!cleared) quietly { location.setMock(false) }

    // extras 里的 mock 标记同样要清掉：不少 SDK 直接读 extras 判断真假
    quietly {
      val extras = location.getExtras() ?: return@quietly
      val copy = Bundle(extras)
      var removed = false
      for (key in MOCK_EXTRA_KEYS) {
        if (copy.containsKey(key)) {
          copy.remove(key)
          removed = true
        }
      }
      if (removed) location.setExtras(copy)
    }
  }

  // -----------------------------------------------------------------------
  // 坐标系处理（厂商 SDK 各要各的）
  // -----------------------------------------------------------------------

  /**
   * 厂商 SDK 需要的 fix：
   * - 高德 / 腾讯：GCJ-02
   * - 百度：BD-09
   * - 华为 / GMS：跟随模块配置（默认 WGS-84）
   *
   * [target] 为 null 表示“跟随配置”，直接返回 [ModuleState.fixFor] 的结果。 重投影是幂等的：只有在“配置的坐标系 ≠ SDK 要求的坐标系”时才转换，
   * 避免用户已经在设置里选了 GCJ-02 时被二次偏移（二次偏移会偏出 500 m 以上）。
   */
  fun vendorFix(pkg: String, target: CoordSys?): LocationFix {
    val fix = runCatching { ModuleState.fixFor(pkg) }.getOrElse { LocationFix() }
    if (target == null) return fix
    val current = runCatching { ModuleState.coordinateSystemFor(pkg) }.getOrDefault(CoordSys.WGS84)
    return reproject(fix, current, target)
  }

  /** 把 [fix] 从坐标系 [from] 重投影到 [to]。 */
  fun reproject(fix: LocationFix, from: CoordSys, to: CoordSys): LocationFix {
    if (from == to) return fix
    if (!fix.latitude.isFinite() || !fix.longitude.isFinite()) return fix
    val wgs = toWgs84(GeoPoint(fix.latitude, fix.longitude), from)
    val out = if (to == CoordSys.WGS84) wgs else wgs.toCoordSys(to)
    if (!out.isValid()) return fix
    val option = CoordSysOption.entries.firstOrNull { it.name == to.name } ?: fix.coordinateSystem
    return fix.copy(latitude = out.latitude, longitude = out.longitude, coordinateSystem = option)
  }

  private fun toWgs84(point: GeoPoint, from: CoordSys): GeoPoint =
      when (from) {
        CoordSys.WGS84 -> point
        CoordSys.GCJ02 -> CoordinateTransforms.gcj02ToWgs84(point)
        CoordSys.BD09 -> CoordinateTransforms.gcj02ToWgs84(CoordinateTransforms.bd09ToGcj02(point))
      }

  // -----------------------------------------------------------------------
  // 内部写入
  // -----------------------------------------------------------------------

  private fun write(location: Location, fix: LocationFix) {
    // 坐标：非法值直接跳过，绝不把 NaN / 越界值灌进框架（会污染真实 provider 的缓存）
    if (fix.latitude.isFinite()) {
      location.setLatitude(fix.latitude.coerceIn(-90.0, 90.0))
    }
    if (fix.longitude.isFinite()) {
      location.setLongitude(wrapLongitude(fix.longitude))
    }
    if (fix.altitude.isFinite()) {
      location.setAltitude(fix.altitude)
    }
    val accuracy = if (fix.accuracy > 0f) fix.accuracy else defaultAccuracy()
    location.setAccuracy(accuracy)
    location.setSpeed(fix.speed.coerceAtLeast(0f))
    location.setBearing(normalizeBearing(fix.bearing))

    // 每次投递都刷新时间：陈旧定位会被大量 App 直接丢弃
    location.setTime(System.currentTimeMillis())
    location.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos())

    // 垂直 / 速度 / 方位精度是 API 26+ 的公开 setter；个别 ROM 会抛，逐个兜底。
    // 0 表示“未知”，此时宁可不设，也不要谎报 0（0 精度会被风控当成可疑数据）。
    val vertical = if (fix.verticalAccuracy > 0f) fix.verticalAccuracy else accuracy
    quietly { location.setVerticalAccuracyMeters(vertical) }
    if (fix.speedAccuracy > 0f) {
      quietly { location.setSpeedAccuracyMetersPerSecond(fix.speedAccuracy) }
    }
    if (fix.bearingAccuracy > 0f) {
      quietly { location.setBearingAccuracyDegrees(fix.bearingAccuracy) }
    }

    markNotMock(location)
  }

  private fun normalizeBearing(bearing: Float): Float {
    if (!bearing.isFinite()) return 0f
    val normalized = bearing % 360f
    return if (normalized < 0f) normalized + 360f else normalized
  }

  private fun defaultProvider(): String =
      runCatching { ModuleState.config.location.provider }
          .getOrDefault(FALLBACK_PROVIDER)
          .ifBlank { FALLBACK_PROVIDER }

  private fun defaultAccuracy(): Float {
    val configured = runCatching { ModuleState.config.location.accuracy }.getOrDefault(5f)
    return if (configured > 0f) configured else 5f
  }
}
