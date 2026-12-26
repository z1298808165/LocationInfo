package com.locationinfo.app.core.network

import com.locationinfo.app.core.cellular.TowerMatcher
import com.locationinfo.app.core.geo.CoordSys
import com.locationinfo.app.core.geo.CoordinateTransforms
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.CellTower
import com.locationinfo.app.core.model.RadioType
import com.locationinfo.app.core.model.WifiAp
import java.util.Locale

enum class CoverageSource(val label: String, val docsUrl: String) {
  WIGLE("WiGLE", "https://api.wigle.net/"),
  OPENCELLID("OpenCelliD", "https://wiki.opencellid.org/docs/api/cells-in-area"),
}

/** Credentials are manager-only: never put these fields in AppConfig or a template. */
data class CoverageCredentials(
    val wigleName: String = "",
    val wigleToken: String = "",
    val openCellIdKey: String = "",
    val consent: Boolean = false,
) {
  fun hasWiGle(): Boolean = wigleName.isNotBlank() && wigleToken.isNotBlank()

  fun hasOpenCellId(): Boolean = openCellIdKey.isNotBlank()
}

data class CoverageWiFi(
    val bssid: String,
    val ssid: String,
    val channel: Int = 0,
    val frequency: Int = 0,
    val encryption: String = "",
    val lastSeen: String = "",
    val latitude: Double = Double.NaN,
    val longitude: Double = Double.NaN,
) {
  val point: GeoPoint?
    get() = GeoPoint(latitude, longitude).takeIf { it.isValid() && it != GeoPoint.ZERO }
}

data class CoverageCell(
    val radio: RadioType? = null,
    val mcc: Int,
    val mnc: Int,
    val area: Int,
    val cellId: Long,
    val latitude: Double,
    val longitude: Double,
    val signal: Int? = null,
    val range: Int? = null,
    val samples: Long? = null,
) {
  val key: String
    get() = "${radio?.name.orEmpty()}-$mcc-$mnc-$area-$cellId"

  /** CellTower.cellId is an Int, so an NR record outside its range must not be truncated. */
  fun canSimulate(): Boolean =
      radio in RadioType.entries &&
          mcc in 1..999 &&
          mnc in 0..999 &&
          area in 0..Int.MAX_VALUE &&
          cellId in 0..Int.MAX_VALUE.toLong() &&
          cellId != 0L &&
          GeoPoint(latitude, longitude).let { it.isValid() && it != GeoPoint.ZERO }
}

enum class CoverageProblem {
  MISSING_CREDENTIALS,
  NO_CONSENT,
  INVALID_LOCATION,
  NO_MATCHES,
  NO_SIMULATABLE_RECORDS,
  INVALID_CREDENTIALS,
  ACCOUNT_UNAVAILABLE,
  SERVICE_UNAVAILABLE,
  RATE_LIMITED,
  INVALID_REQUEST,
  SERVER_ERROR,
  NETWORK_ERROR,
  INVALID_RESPONSE,
}

sealed interface CoverageResult<out T> {
  data class Found<T>(
      val records: List<T>,
      val total: Long,
      val truncated: Boolean = false,
  ) : CoverageResult<T>

  data class Failed(val problem: CoverageProblem) : CoverageResult<Nothing>
}

internal object CoverageRules {
  /** Rounded north/east at the virtual point; never follow the real device fix. */
  fun bounds(origin: GeoPoint, radiusMeters: Int): List<GeoPoint>? {
    if (!origin.isValid() || origin == GeoPoint.ZERO || radiusMeters !in 50..2_000) return null
    val west = origin.offset(radiusMeters.toDouble(), 270.0)
    val east = origin.offset(radiusMeters.toDouble(), 90.0)
    val south = origin.offset(radiusMeters.toDouble(), 180.0)
    val north = origin.offset(radiusMeters.toDouble(), 0.0)
    // Avoid a longitude seam spanning almost the whole globe in a bounding-box request.
    if (west.longitude > east.longitude || south.latitude > north.latitude) return null
    return listOf(south, west, north, east)
  }

  fun toWgs84(point: GeoPoint, source: CoordSys): GeoPoint? {
    if (!point.isValid() || point == GeoPoint.ZERO) return null
    return when (source) {
      CoordSys.WGS84 -> point
      CoordSys.GCJ02 -> CoordinateTransforms.gcj02ToWgs84(point)
      CoordSys.BD09 -> CoordinateTransforms.gcj02ToWgs84(CoordinateTransforms.bd09ToGcj02(point))
    }
  }
}

fun CoverageWiFi.toSimulatedAp(): WifiAp? {
  val bssid = this.bssid.trim().uppercase(Locale.ROOT).replace('-', ':')
  if (!Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$").matches(bssid)) return null
  if (bssid == "00:00:00:00:00:00") return null
  val channel = this.channel
  val frequency =
      this.frequency.takeIf { it in 2412..7125 }
          ?: when (channel) {
            1 -> 2412
            2 -> 2417
            3 -> 2422
            4 -> 2427
            5 -> 2432
            6 -> 2437
            7 -> 2442
            8 -> 2447
            9 -> 2452
            10 -> 2457
            11 -> 2462
            12 -> 2467
            13 -> 2472
            14 -> 2484
            32 -> 5160
            34 -> 5170
            36 -> 5180
            38 -> 5190
            40 -> 5200
            42 -> 5210
            44 -> 5220
            46 -> 5230
            48 -> 5240
            50 -> 5250
            52 -> 5260
            54 -> 5270
            56 -> 5280
            58 -> 5290
            60 -> 5300
            62 -> 5310
            64 -> 5320
            100 -> 5500
            104 -> 5520
            108 -> 5540
            112 -> 5560
            116 -> 5580
            120 -> 5600
            124 -> 5620
            128 -> 5640
            132 -> 5660
            136 -> 5680
            140 -> 5700
            144 -> 5720
            149 -> 5745
            153 -> 5765
            157 -> 5785
            161 -> 5805
            165 -> 5825
            else -> 0
          }
  val protocol =
      when (this.encryption.trim().uppercase(Locale.ROOT)) {
        "WPA3" -> "WPA3-SAE"
        "WPA2" -> "WPA2-PSK"
        "WPA" -> "WPA-PSK"
        "WEP" -> "WEP"
        else -> null
      }
  return WifiAp(
      ssid = this.ssid.take(32),
      bssid = bssid,
      // WiGLE's QoS is not dBm; leave RSSI at the template default rather than inventing signal.
      frequency = frequency,
      capabilities = if (protocol == null) "" else "[$protocol-CCMP][ESS]",
      hidden = this.ssid.isBlank(),
      connected = false,
  )
}

fun CoverageCell.toSimulatedTower(): CellTower? {
  if (!canSimulate()) return null
  val radio = radio ?: return null
  // averageSignalStrength=0 is also what the area feed returns for unknown signal (or RSSI/2 on
  // some 2G entries). With no scale metadata we cannot infer dBm from zero; use the default.
  val dbm = signal?.takeIf { it in -140..-25 } ?: -85
  return CellTower(
      type = radio,
      mcc = mcc,
      mnc = mnc,
      area = area,
      cellId = cellId.toInt(),
      dbm = dbm,
      level = TowerMatcher.levelForDbm(dbm),
      asu = TowerMatcher.asuForDbm(dbm),
      latitude = latitude,
      longitude = longitude,
  )
}
