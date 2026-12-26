package com.locationinfo.app.data

import androidx.annotation.VisibleForTesting
import com.locationinfo.app.core.geo.CoordSys
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.RadioType
import com.locationinfo.app.core.model.SimTick
import com.locationinfo.app.core.network.CoverageCell
import com.locationinfo.app.core.network.CoverageCredentials
import com.locationinfo.app.core.network.CoverageDraftFactory
import com.locationinfo.app.core.network.CoverageProblem
import com.locationinfo.app.core.network.CoverageQueryOutcome
import com.locationinfo.app.core.network.CoverageResult
import com.locationinfo.app.core.network.CoverageRules
import com.locationinfo.app.core.network.CoverageSource
import com.locationinfo.app.core.network.CoverageWiFi
import java.math.BigDecimal
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

internal interface CoverageTransport {
  /** Null URL means the operation must not make a request (e.g. missing consent). */
  fun get(url: String?, headers: Map<String, String>): CoverageTransportResponse
}

internal data class CoverageTransportResponse(val code: Int, val body: String)

internal data class CoverageAsyncResult(
    val outcome: CoverageQueryOutcome?,
    val failure: String?,
)

private object HttpsCoverageTransport {
  private const val MAX_BYTES = 512 * 1024

  suspend fun get(url: String?, headers: Map<String, String>): CoverageTransportResponse? {
    if (url == null) return CoverageTransportResponse(0, "")
    val connection =
        URL(url).openConnection() as? HttpURLConnection ?: return CoverageTransportResponse(0, "")
    return try {
      // Open only on IO after validating the caller; a cancelled job must not open a connection.
      withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        connection.requestMethod = "GET"
        connection.connectTimeout = 8_000
        connection.readTimeout = 10_000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/json")
        // Some providers gzip even with Accept: application/json. Read identity explicitly, since a
        // deployed Android HTTP stack may not negotiate/decode compression for this response.
        connection.setRequestProperty("Accept-Encoding", "identity")
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        val code = connection.responseCode
        currentCoroutineContext().ensureActive()
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val body =
            stream?.use {
              val data = ByteArray(MAX_BYTES + 1)
              var length = 0
              while (length < data.size) {
                val n = it.read(data, length, data.size - length)
                if (n < 0) break
                length += n
                currentCoroutineContext().ensureActive()
              }
              if (length > MAX_BYTES) return@withContext CoverageTransportResponse(-1, "")
              data.decodeToString(0, length)
            } ?: ""
        CoverageTransportResponse(code, body)
      }
    } finally {
      connection.disconnect()
    }
  }
}

/** Official read-only search endpoints. Queries run only on an explicit user action. */
internal object CoverageApi {
  private const val MAX_RECORDS = 24
  private const val USER_AGENT = "LocationInfo/Android"

  /** Resolve the selected virtual fix in the same coordinate system as a simulation tick. */
  internal fun queryPoint(
      config: com.locationinfo.app.core.model.AppConfig,
      tick: com.locationinfo.app.core.model.SimTick?,
      pkg: String? = null,
  ): Pair<GeoPoint, CoordSys> {
    val liveFix = tick?.takeIf { it.timestamp != 0L }?.fix
    val location = config.location
    val activeLat = liveFix?.latitude ?: location.latitude
    val activeLon = liveFix?.longitude ?: location.longitude
    val activeSystem =
        pkg?.let { config.coordinateSystemFor(it) } ?: location.coordinateSystem.toCoordSys()
    return GeoPoint(activeLat, activeLon).toCoordSys(activeSystem) to activeSystem
  }

  /**
   * Runs under the caller's lifetime, so cancelling the screen or its pending request cancels the
   * work.
   */
  internal suspend fun queryDraft(
      source: CoverageSource,
      credentials: CoverageCredentials,
      snapshot: AppConfig,
      tick: SimTick?,
      root: String,
  ): CoverageAsyncResult {
    return try {
      CoverageAsyncResult(queryDraftOutcome(source, credentials, snapshot, tick, root), null)
    } catch (t: Throwable) {
      if (t is CancellationException) throw t
      CoverageAsyncResult(null, t.javaClass.simpleName)
    }
  }

  internal suspend fun queryDraftOutcome(
      source: CoverageSource,
      credentials: CoverageCredentials,
      snapshot: AppConfig,
      tick: SimTick?,
      root: String,
  ): CoverageQueryOutcome {
    val (point, system) =
        wgsQueryPoint(snapshot, tick)
            ?: return CoverageQueryOutcome(problem = CoverageProblem.INVALID_LOCATION)
    if (source == CoverageSource.WIGLE) {
      return when (val result = wigleWiFi(credentials, point, system, 300)) {
        is CoverageResult.Failed -> {
          // Only classify the operation; never write query URLs, credentials or provider rows.
          AppLog.add("Coverage", "WiGLE ${result.problem.name}")
          CoverageQueryOutcome(problem = result.problem)
        }
        is CoverageResult.Found ->
            CoverageDraftFactory.wifi(result, point, root)?.let { CoverageQueryOutcome(draft = it) }
                ?: CoverageQueryOutcome(problem = CoverageProblem.NO_SIMULATABLE_RECORDS)
      }
    }
    return when (val result = openCellIdArea(credentials, point, system, 300)) {
      is CoverageResult.Failed -> {
        AppLog.add("Coverage", "OpenCelliD ${result.problem.name}")
        CoverageQueryOutcome(problem = result.problem)
      }
      is CoverageResult.Found ->
          CoverageDraftFactory.cell(result, point, system, root)?.let {
            CoverageQueryOutcome(draft = it)
          } ?: CoverageQueryOutcome(problem = CoverageProblem.NO_SIMULATABLE_RECORDS)
    }
  }

  suspend fun wigleWiFi(
      credentials: CoverageCredentials,
      point: GeoPoint,
      coordinateSystem: CoordSys,
      radiusMeters: Int,
      transport: CoverageTransport? = null,
  ): CoverageResult<CoverageWiFi> =
      withContext(Dispatchers.IO) {
        val wgs =
            CoverageRules.toWgs84(point, coordinateSystem)
                ?: return@withContext CoverageResult.Failed(CoverageProblem.INVALID_LOCATION)
        if (!credentials.consent)
            return@withContext CoverageResult.Failed(CoverageProblem.NO_CONSENT)
        if (!credentials.hasWiGle())
            return@withContext CoverageResult.Failed(CoverageProblem.MISSING_CREDENTIALS)
        val box =
            CoverageRules.bounds(wgs, radiusMeters)
                ?: return@withContext CoverageResult.Failed(CoverageProblem.INVALID_LOCATION)
        val query =
            linkedMapOf(
                "latrange1" to format(box[0].latitude),
                "latrange2" to format(box[2].latitude),
                "longrange1" to format(box[1].longitude),
                "longrange2" to format(box[3].longitude),
                "closestLat" to format(wgs.latitude),
                "closestLong" to format(wgs.longitude),
                "resultsPerPage" to "$MAX_RECORDS",
            )
        val auth =
            Base64.getEncoder()
                .encodeToString(
                    "${credentials.wigleName}:${credentials.wigleToken}"
                        .toByteArray(Charsets.UTF_8),
                )
        val response =
            request(
                "https://api.wigle.net/api/v2/network/search?${encoded(query)}",
                mapOf("Authorization" to "Basic $auth", "User-Agent" to USER_AGENT),
                transport,
            ) ?: return@withContext CoverageResult.Failed(CoverageProblem.NETWORK_ERROR)
        if (response.code != 200)
            return@withContext CoverageResult.Failed(problemForHttp(response.code))
        parseWiGle(response.body)
      }

  private fun wgsQueryPoint(config: AppConfig, tick: SimTick?): Pair<GeoPoint, CoordSys>? {
    val (point, system) = queryPoint(config, tick)
    val wgs = CoverageRules.toWgs84(point, system) ?: return null
    if (CoverageRules.bounds(wgs, 300) == null) return null
    return wgs to CoordSys.WGS84
  }

  suspend fun openCellIdArea(
      credentials: CoverageCredentials,
      point: GeoPoint,
      coordinateSystem: CoordSys,
      radiusMeters: Int,
      transport: CoverageTransport? = null,
  ): CoverageResult<CoverageCell> =
      withContext(Dispatchers.IO) {
        val wgs =
            CoverageRules.toWgs84(point, coordinateSystem)
                ?: return@withContext CoverageResult.Failed(CoverageProblem.INVALID_LOCATION)
        if (!credentials.consent)
            return@withContext CoverageResult.Failed(CoverageProblem.NO_CONSENT)
        if (!credentials.hasOpenCellId())
            return@withContext CoverageResult.Failed(CoverageProblem.MISSING_CREDENTIALS)
        val box =
            CoverageRules.bounds(wgs, radiusMeters)
                ?: return@withContext CoverageResult.Failed(CoverageProblem.INVALID_LOCATION)
        // The area endpoint caps the box at 4,000,000 m². Keep a conservative envelope for the
        // corners.
        val edge = radiusMeters.coerceAtMost(500) * 1.15 / 111_000.0
        val query =
            linkedMapOf(
                "key" to credentials.openCellIdKey,
                "BBOX" to
                    "${format(wgs.latitude - edge)},${format(wgs.longitude - edge)},${format(wgs.latitude + edge)},${format(wgs.longitude + edge)}",
                "limit" to "$MAX_RECORDS",
                "format" to "json",
            )
        val response =
            request(
                "https://opencellid.org/cell/getInArea?${encoded(query)}",
                mapOf("User-Agent" to USER_AGENT),
                transport,
            ) ?: return@withContext CoverageResult.Failed(CoverageProblem.NETWORK_ERROR)
        if (response.code != 200) {
          AppLog.add("Coverage", "OpenCelliD HTTP ${response.code}")
          return@withContext CoverageResult.Failed(problemForHttp(response.code))
        }
        parseOpenCellId(response.body).also {
          if (it is CoverageResult.Failed) AppLog.add("Coverage", "OpenCelliD ${it.problem.name}")
        }
      }

  private suspend fun request(
      url: String,
      headers: Map<String, String>,
      transport: CoverageTransport?,
  ): CoverageTransportResponse? =
      if (transport == null) {
        HttpsCoverageTransport.get(url, headers)
      } else {
        withContext(Dispatchers.IO) { runCatching { transport.get(url, headers) }.getOrNull() }
      }

  @VisibleForTesting
  internal fun parseWiGle(raw: String): CoverageResult<CoverageWiFi> {
    val json = tryJson(raw) ?: return CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE)
    if (json.bool("success") != true) return CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE)
    val rows =
        json.array("results") ?: return CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE)
    val records =
        rows
            .mapNotNull { it as? JsonObject }
            .map { row ->
              CoverageWiFi(
                  bssid = row.text("netid").uppercase().replace('-', ':'),
                  ssid = row.text("ssid"),
                  channel = row.number("channel")?.takeIf(::isInt)?.toInt() ?: 0,
                  frequency = row.number("frequency")?.takeIf(::isInt)?.toInt() ?: 0,
                  encryption = row.text("encryption"),
                  lastSeen = row.text("lastupdt"),
                  latitude = row.number("trilat").orNaN(),
                  longitude = row.number("trilong").orNaN(),
              )
            }
            .filter { it.point != null }
    for (key in arrayOf("totalResults", "resultCount")) {
      val value = json.get(key)
      if (value != null && (value as? JsonPrimitive)?.let(::nonnegativeSafeInt) == null)
          return CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE)
    }
    val total =
        (json.get("totalResults") as? JsonPrimitive)?.let(::nonnegativeSafeInt)?.toLong()
            ?: records.size.toLong()
    val count =
        (json.get("resultCount") as? JsonPrimitive)?.let(::nonnegativeSafeInt)?.toLong()
            ?: rows.size.toLong()
    if (total > 0 && records.size.toLong() > total)
        return CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE)
    return recordsFound(
        records.distinctBy { it.bssid },
        if (total > 0 && (count >= total || records.size.toLong() >= total)) total
        else Long.MAX_VALUE,
    )
  }

  @VisibleForTesting
  internal fun parseOpenCellId(raw: String): CoverageResult<CoverageCell> {
    val json = tryJson(raw) ?: return CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE)
    json.get("code")?.let { value ->
      val code = (value as? JsonPrimitive)?.let(::safeInt)
      val notice = (json.get("notice") as? JsonPrimitive)?.takeUnless { it is JsonNull }
      if (code == 1 && !notice?.content.isNullOrBlank() && json.get("cells") !is JsonArray) {
        return CoverageResult.Failed(CoverageProblem.SERVICE_UNAVAILABLE)
      }
      return CoverageResult.Failed(
          if (code == null) CoverageProblem.INVALID_RESPONSE else openCellProblem(code),
      )
    }
    val rows = json.array("cells") ?: return CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE)
    val reported =
        json.get("count")?.let { value ->
          (value as? JsonPrimitive)?.let(::nonnegativeSafeInt)
              ?: return CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE)
        }
    val records =
        rows
            .mapNotNull { it as? JsonObject }
            .mapNotNull { row ->
              val mcc = (row.get("mcc") as? JsonPrimitive)?.let(::safeInt) ?: return@mapNotNull null
              val mnc = (row.get("mnc") as? JsonPrimitive)?.let(::safeInt) ?: return@mapNotNull null
              val area =
                  (row.get("lac") as? JsonPrimitive)?.let(::safeInt) ?: return@mapNotNull null
              val cellId =
                  (row.get("cellid") as? JsonPrimitive)?.let(::safeInt)?.takeIf { it >= 0 }
                      ?: return@mapNotNull null
              val lat = row.number("lat").orNaN()
              val lon = row.number("lon").orNaN()
              val radio =
                  when (row.text("radio").uppercase(Locale.US)) {
                    "GSM" -> RadioType.GSM
                    "WCDMA",
                    "UMTS" -> RadioType.WCDMA
                    "LTE" -> RadioType.LTE
                    "NR" -> RadioType.NR
                    else -> null
                  }
              // Missing values may use the display defaults. Present malformed values must not.
              val rangeValue = row.get("range")
              if (rangeValue != null && rangeValue !is JsonNull) {
                val parsedRange = rangeValue.numericValue() ?: return@mapNotNull null
                if (!parsedRange.isFinite() || parsedRange !in 0.0..Int.MAX_VALUE.toDouble())
                    return@mapNotNull null
              }
              val signalValue = row.get("averageSignalStrength")
              val signal =
                  when {
                    signalValue == null || signalValue is JsonNull -> null
                    signalValue is JsonPrimitive && !signalValue.isString ->
                        signalValue.numericValue()?.takeIf(::isInt)?.toInt()?.takeIf { it >= 0 }
                    // Some upstream feeds serialize the optional sample signal as a numeric string.
                    signalValue is JsonPrimitive -> {
                      val parsed = signalValue.content.toIntOrNull()?.takeIf { it >= 0 }
                      if (parsed == null) return@mapNotNull null
                      parsed
                    }
                    else -> return@mapNotNull null
                  }
              CoverageCell(
                  radio = radio,
                  mcc = mcc,
                  mnc = mnc,
                  area = area,
                  cellId = cellId.toLong(),
                  latitude = lat,
                  longitude = lon,
                  signal = signal,
                  range = row.number("range")?.toInt() ?: 0,
                  samples =
                      row.number("samples")?.takeIf { it >= 0 }?.toLong()
                          ?: 0L.takeIf { row.get("samples") == null },
              )
            }
    val unique = records.distinctBy { it.key }
    val rowCount = rows.size.toLong()
    val reportedCount = reported?.toLong() ?: rowCount
    return recordsFound(
        unique,
        if (reportedCount < rowCount) reportedCount else Long.MAX_VALUE,
    )
  }

  private fun JsonElement?.numericValue(): Double? =
      (this as? JsonPrimitive)?.let { if (it.isString) null else it.doubleOrNull }

  private fun safeInt(value: JsonPrimitive): Int? =
      if (value.isString) null
      else
          runCatching {
                val number = BigDecimal(value.content)
                if (number.signum() < 0 && number.stripTrailingZeros().signum() == 0) 0
                else number.intValueExact()
              }
              .getOrNull()

  private fun nonnegativeSafeInt(value: JsonElement): Int? =
      (value as? JsonPrimitive)?.let(::safeInt)?.takeIf { it >= 0 }

  private fun isInt(value: Double): Boolean =
      value.isFinite() &&
          value in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble() &&
          value.toLong().toDouble() == value

  private fun Double?.orNaN(): Double = this?.takeIf { it.isFinite() } ?: Double.NaN

  private fun JsonObject.number(name: String): Double? = get(name)?.numericValue()

  private fun JsonObject.bool(name: String): Boolean? =
      (get(name) as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

  private fun JsonObject.text(name: String): String =
      (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

  private fun JsonObject.array(name: String): JsonArray? = get(name) as? JsonArray

  private fun tryJson(raw: String): JsonObject? =
      runCatching { Json.parseToJsonElement(raw) as JsonObject }.getOrNull()

  private fun <T> recordsFound(
      records: List<T>,
      extent: Long,
  ): CoverageResult<T> =
      if (records.isEmpty()) CoverageResult.Failed(CoverageProblem.NO_MATCHES)
      else CoverageResult.Found(records, extent, extent != Long.MAX_VALUE)

  private fun problemForHttp(code: Int): CoverageProblem =
      when (code) {
        400,
        404 -> CoverageProblem.INVALID_REQUEST
        401,
        403 -> CoverageProblem.INVALID_CREDENTIALS
        // WiGLE returns this for accounts that have not verified their email, not an API auth
        // failure. Keep it distinct from invalid credentials and transient quota errors.
        412 -> CoverageProblem.ACCOUNT_UNAVAILABLE
        429 -> CoverageProblem.RATE_LIMITED
        in 500..599 -> CoverageProblem.SERVER_ERROR
        else -> CoverageProblem.NETWORK_ERROR
      }

  private fun openCellProblem(code: Int): CoverageProblem =
      openCellProblems[code] ?: CoverageProblem.SERVER_ERROR

  private val openCellProblems =
      mapOf(
          1 to CoverageProblem.NO_MATCHES,
          2 to CoverageProblem.INVALID_CREDENTIALS,
          3 to CoverageProblem.INVALID_REQUEST,
          5 to CoverageProblem.SERVICE_UNAVAILABLE,
          7 to CoverageProblem.RATE_LIMITED,
      )

  private fun encoded(query: Map<String, String>): String =
      query.entries.joinToString("&") { (k, v) ->
        "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
      }

  private fun format(value: Double): String = String.format(Locale.ROOT, "%.6f", value)
}
