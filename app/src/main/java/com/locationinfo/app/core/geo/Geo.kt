package com.locationinfo.app.core.geo

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Earth mean radius in meters (WGS84 semi-major axis based mean). */
const val EARTH_RADIUS_M = 6371008.8

enum class CoordSys(val label: String) {
  WGS84("WGS-84"),
  GCJ02("GCJ-02 火星坐标"),
  BD09("BD-09 百度坐标");

  companion object {
    fun fromName(name: String?): CoordSys =
        entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: WGS84
  }
}

data class GeoPoint(val latitude: Double, val longitude: Double) {

  fun isValid(): Boolean =
      latitude.isFinite() &&
          longitude.isFinite() &&
          latitude in -90.0..90.0 &&
          longitude in -180.0..180.0

  /** Great-circle distance in meters (haversine). */
  fun distanceTo(other: GeoPoint): Double {
    val lat1 = Math.toRadians(latitude)
    val lat2 = Math.toRadians(other.latitude)
    val dLat = lat2 - lat1
    val dLon = Math.toRadians(other.longitude - longitude)
    val a = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
    return 2 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
  }

  /** Initial bearing from this point to [other] in degrees [0, 360). */
  fun bearingTo(other: GeoPoint): Double {
    val lat1 = Math.toRadians(latitude)
    val lat2 = Math.toRadians(other.latitude)
    val dLon = Math.toRadians(other.longitude - longitude)
    val y = sin(dLon) * cos(lat2)
    val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
    return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
  }

  /** Moves [distanceMeters] along [bearingDegrees]. */
  fun offset(distanceMeters: Double, bearingDegrees: Double): GeoPoint {
    val angular = distanceMeters / EARTH_RADIUS_M
    val bearing = Math.toRadians(bearingDegrees)
    val lat1 = Math.toRadians(latitude)
    val lon1 = Math.toRadians(longitude)
    val lat2 = asin(sin(lat1) * cos(angular) + cos(lat1) * sin(angular) * cos(bearing))
    val lon2 =
        lon1 + atan2(sin(bearing) * sin(angular) * cos(lat1), cos(angular) - sin(lat1) * sin(lat2))
    return GeoPoint(Math.toDegrees(lat2), wrapLongitude(Math.toDegrees(lon2)))
  }

  fun toCoordSys(target: CoordSys): GeoPoint =
      when (target) {
        CoordSys.WGS84 -> this
        CoordSys.GCJ02 -> CoordinateTransforms.wgs84ToGcj02(this)
        CoordSys.BD09 -> CoordinateTransforms.gcj02ToBd09(CoordinateTransforms.wgs84ToGcj02(this))
      }

  companion object {
    val ZERO = GeoPoint(0.0, 0.0)
  }
}

fun wrapLongitude(lon: Double): Double {
  var value = lon
  while (value > 180.0) value -= 360.0
  while (value < -180.0) value += 360.0
  return value
}

/**
 * Chinese offset coordinate transforms (WGS-84 <-> GCJ-02 <-> BD-09). Algorithms follow the widely
 * used public domain implementations.
 */
object CoordinateTransforms {

  private const val A = 6378245.0
  private const val EE = 0.00669342162296594323
  private const val X_PI = Math.PI * 3000.0 / 180.0

  fun outOfChina(point: GeoPoint): Boolean {
    return point.longitude < 72.004 ||
        point.longitude > 137.8347 ||
        point.latitude < 0.8293 ||
        point.latitude > 55.8271
  }

  fun wgs84ToGcj02(point: GeoPoint): GeoPoint {
    if (outOfChina(point)) return point
    val dLat = transformLat(point.longitude - 105.0, point.latitude - 35.0)
    val dLon = transformLon(point.longitude - 105.0, point.latitude - 35.0)
    val radLat = point.latitude / 180.0 * Math.PI
    var magic = sin(radLat)
    magic = 1 - EE * magic * magic
    val sqrtMagic = sqrt(magic)
    val lat = point.latitude + (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * Math.PI)
    val lon = point.longitude + (dLon * 180.0) / (A / sqrtMagic * cos(radLat) * Math.PI)
    return GeoPoint(lat, lon)
  }

  fun gcj02ToWgs84(point: GeoPoint): GeoPoint {
    if (outOfChina(point)) return point
    // Iterative refinement keeps error below ~0.5 m.
    var wgs = point
    repeat(3) {
      val gcj = wgs84ToGcj02(wgs)
      wgs =
          GeoPoint(
              wgs.latitude + (point.latitude - gcj.latitude),
              wgs.longitude + (point.longitude - gcj.longitude),
          )
    }
    return wgs
  }

  fun gcj02ToBd09(point: GeoPoint): GeoPoint {
    val z =
        sqrt(point.longitude * point.longitude + point.latitude * point.latitude) +
            0.00002 * sin(point.latitude * X_PI)
    val theta = atan2(point.latitude, point.longitude) + 0.000003 * cos(point.longitude * X_PI)
    val lon = z * cos(theta) + 0.0065
    val lat = z * sin(theta) + 0.006
    return GeoPoint(lat, lon)
  }

  fun bd09ToGcj02(point: GeoPoint): GeoPoint {
    val x = point.longitude - 0.0065
    val y = point.latitude - 0.006
    val z = sqrt(x * x + y * y) - 0.00002 * sin(y * X_PI)
    val theta = atan2(y, x) - 0.000003 * cos(x * X_PI)
    return GeoPoint(z * sin(theta), z * cos(theta))
  }

  private fun transformLat(x: Double, y: Double): Double {
    var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
    ret += (20.0 * sin(6.0 * x * Math.PI) + 20.0 * sin(2.0 * x * Math.PI)) * 2.0 / 3.0
    ret += (20.0 * sin(y * Math.PI) + 40.0 * sin(y / 3.0 * Math.PI)) * 2.0 / 3.0
    ret += (160.0 * sin(y / 12.0 * Math.PI) + 320 * sin(y * Math.PI / 30.0)) * 2.0 / 3.0
    return ret
  }

  private fun transformLon(x: Double, y: Double): Double {
    var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
    ret += (20.0 * sin(6.0 * x * Math.PI) + 20.0 * sin(2.0 * x * Math.PI)) * 2.0 / 3.0
    ret += (20.0 * sin(x * Math.PI) + 40.0 * sin(x / 3.0 * Math.PI)) * 2.0 / 3.0
    ret += (150.0 * sin(x / 12.0 * Math.PI) + 300.0 * sin(x / 30.0 * Math.PI)) * 2.0 / 3.0
    return ret
  }
}

/** Formats a point for UI/logs. */
fun GeoPoint.format(digits: Int = 6): String =
    "%.${digits}f, %.${digits}f".format(latitude, longitude)
