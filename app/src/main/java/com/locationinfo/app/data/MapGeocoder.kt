package com.locationinfo.app.data

import com.locationinfo.app.core.geo.CoordSys
import com.locationinfo.app.core.geo.CoordinateTransforms
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.GeocodeProvider
import com.locationinfo.app.core.model.MapConfig
import com.locationinfo.app.core.util.quietly
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 地点搜索 / 逆地理编码统一入口。
 *
 * 默认使用免费的 OpenStreetMap；用户在「设置 → 地图服务」里填了自己的高德 Key、百度 AK 或 Google API Key 时切到对应服务，凭证一律用户自带。
 * 所有结果统一转换为 WGS-84 供内部使用。
 */
object MapGeocoder {

  private const val UA = "LocationInfo/1.0 (Android test tool)"

  suspend fun search(config: MapConfig, query: String, limit: Int = 8): List<PlaceResult> =
      withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        when (config.provider) {
          GeocodeProvider.OSM -> OsmGeocoder.search(query, limit)
          GeocodeProvider.AMAP -> {
            // 1) 有「Web 服务」Key 时走官方 REST（结果最全）
            if (config.amapWebKey.isNotBlank()) {
              searchAmap(config, query, limit)
                  .takeIf { it.isNotEmpty() }
                  ?.let {
                    return@withContext it
                  }
              AppLog.add("Map", "高德 Web 服务 Key 未返回结果，改用搜索 SDK")
            }
            // 2) 只有「Android 平台」AppKey 时走搜索 SDK（同一个 Key，能搜国内 POI）
            if (config.amapAppKey.isNotBlank()) {
              AmapSdkGeocoder.search(config.amapAppKey, query, limit)
                  .takeIf { it.isNotEmpty() }
                  ?.let {
                    return@withContext it
                  }
            }
            // 3) 都没有（或都失败）→ 免费通道兜底，避免搜索框「点了没反应」
            AppLog.add("Map", "高德搜索不可用（${config.keyHint()}），回退 OpenStreetMap / Photon")
            OsmGeocoder.search(query, limit)
          }
          GeocodeProvider.BAIDU ->
              if (config.baiduAk.isBlank()) {
                AppLog.add("Map", "未填百度 AK，回退 OpenStreetMap / Photon")
                OsmGeocoder.search(query, limit)
              } else {
                searchBaidu(config, query, limit)
              }
          GeocodeProvider.GOOGLE ->
              if (config.googleKey.isBlank()) {
                AppLog.add("Map", "未填 Google Key，回退 OpenStreetMap / Photon")
                OsmGeocoder.search(query, limit)
              } else {
                searchGoogle(config, query, limit)
              }
        }
      }

  suspend fun reverse(config: MapConfig, point: GeoPoint): String? =
      withContext(Dispatchers.IO) {
        when (config.provider) {
          GeocodeProvider.OSM -> OsmGeocoder.reverse(point)
          GeocodeProvider.AMAP -> {
            if (config.amapWebKey.isNotBlank()) {
              reverseAmap(config, point)?.let {
                return@withContext it
              }
            }
            if (config.amapAppKey.isNotBlank()) {
              AmapSdkGeocoder.reverse(config.amapAppKey, point)?.let {
                return@withContext it
              }
            }
            OsmGeocoder.reverse(point)
          }
          GeocodeProvider.BAIDU ->
              if (config.baiduAk.isBlank()) {
                OsmGeocoder.reverse(point)
              } else {
                reverseBaidu(config, point)
              }
          GeocodeProvider.GOOGLE ->
              if (config.googleKey.isBlank()) {
                OsmGeocoder.reverse(point)
              } else {
                reverseGoogle(config, point)
              }
        }
      }

  // ------------------------------------------------------------------ 高德
  private fun searchAmap(config: MapConfig, query: String, limit: Int): List<PlaceResult> {
    val url =
        "https://restapi.amap.com/v3/place/text?key=${config.amapWebKey}" +
            "&keywords=${enc(query)}&offset=$limit&page=1&extensions=base&citylimit=false"
    val body = httpGet(url) ?: return emptyList()
    return runCatching {
          val json = JSONObject(body)
          if (json.optString("status") != "1") {
            // 常见：USERKEY_PLAT_NOMATCH（AppKey 当 Web 服务 Key 用）、INVALID_USER_SCODE（SHA1 不匹配）
            AppLog.add(
                "Map",
                "高德 REST 搜索失败: ${json.optString("info")} (${json.optString("infocode")})",
            )
            return emptyList()
          }
          val pois = json.optJSONArray("pois") ?: JSONArray()
          (0 until pois.length()).mapNotNull { i ->
            val poi = pois.optJSONObject(i) ?: return@mapNotNull null
            val location = poi.optString("location")
            val parts = location.split(',')
            if (parts.size != 2) return@mapNotNull null
            val gcj =
                GeoPoint(
                    parts[1].toDoubleOrNull() ?: return@mapNotNull null,
                    parts[0].toDoubleOrNull() ?: return@mapNotNull null,
                )
            val wgs = CoordinateTransforms.gcj02ToWgs84(gcj)
            PlaceResult(
                name = poi.optString("name"),
                address =
                    poi.optString("address").ifBlank {
                      poi.optString("pname") + poi.optString("cityname") + poi.optString("adname")
                    },
                point = wgs,
            )
          }
        }
        .onFailure { AppLog.add("Map", "高德搜索失败: ${it.javaClass.simpleName}") }
        .getOrDefault(emptyList())
  }

  private fun reverseAmap(config: MapConfig, point: GeoPoint): String? {
    val gcj = point.toCoordSys(CoordSys.GCJ02)
    val url =
        "https://restapi.amap.com/v3/geocode/regeo?key=${config.amapWebKey}" +
            "&location=${gcj.longitude},${gcj.latitude}&extensions=base"
    val body = httpGet(url) ?: return null
    return runCatching {
          val json = JSONObject(body)
          if (json.optString("status") != "1") {
            AppLog.add(
                "Map",
                "高德 REST 逆地理失败: ${json.optString("info")} (${json.optString("infocode")})",
            )
            return null
          }
          json.optJSONObject("regeocode")?.optString("formatted_address")?.ifBlank { null }
        }
        .getOrNull()
  }

  // ------------------------------------------------------------------ 百度
  private fun searchBaidu(config: MapConfig, query: String, limit: Int): List<PlaceResult> {
    val url =
        "https://api.map.baidu.com/place/v2/search?query=${enc(query)}" +
            "&region=${enc("全国")}&output=json&page_size=$limit&ak=${config.baiduAk}"
    val body = httpGet(url) ?: return emptyList()
    return runCatching {
          val results = JSONObject(body).optJSONArray("results") ?: JSONArray()
          (0 until results.length()).mapNotNull { i ->
            val item = results.optJSONObject(i) ?: return@mapNotNull null
            val location = item.optJSONObject("location") ?: return@mapNotNull null
            val bd = GeoPoint(location.optDouble("lat"), location.optDouble("lng"))
            val wgs = CoordinateTransforms.gcj02ToWgs84(CoordinateTransforms.bd09ToGcj02(bd))
            PlaceResult(
                name = item.optString("name"),
                address = item.optString("address").ifBlank { item.optString("area") },
                point = wgs,
            )
          }
        }
        .onFailure { AppLog.add("Map", "百度搜索失败: ${it.javaClass.simpleName}") }
        .getOrDefault(emptyList())
  }

  private fun reverseBaidu(config: MapConfig, point: GeoPoint): String? {
    val bd = CoordinateTransforms.gcj02ToBd09(point.toCoordSys(CoordSys.GCJ02))
    val url =
        "https://api.map.baidu.com/reverse_geocoding/v3/?ak=${config.baiduAk}" +
            "&output=json&location=${bd.latitude},${bd.longitude}"
    val body = httpGet(url) ?: return null
    return runCatching {
          val result = JSONObject(body).optJSONObject("result") ?: return@runCatching null
          result
              .optString("formatted_address")
              .ifBlank { result.optJSONObject("addressComponent")?.optString("city") ?: "" }
              .ifBlank { null }
        }
        .getOrNull()
  }

  // ------------------------------------------------------------------ Google
  private fun searchGoogle(config: MapConfig, query: String, limit: Int): List<PlaceResult> {
    val url =
        "https://maps.googleapis.com/maps/api/geocode/json?address=${enc(query)}" +
            "&language=zh-CN&key=${config.googleKey}"
    val body = httpGet(url) ?: return emptyList()
    return runCatching {
          val results = JSONObject(body).optJSONArray("results") ?: JSONArray()
          (0 until minOf(results.length(), limit)).mapNotNull { i ->
            val item = results.optJSONObject(i) ?: return@mapNotNull null
            val location =
                item.optJSONObject("geometry")?.optJSONObject("location") ?: return@mapNotNull null
            PlaceResult(
                name = item.optString("formatted_address"),
                address = item.optString("formatted_address"),
                point = GeoPoint(location.optDouble("lat"), location.optDouble("lng")),
            )
          }
        }
        .onFailure { AppLog.add("Map", "Google 搜索失败: ${it.javaClass.simpleName}") }
        .getOrDefault(emptyList())
  }

  private fun reverseGoogle(config: MapConfig, point: GeoPoint): String? {
    val url =
        "https://maps.googleapis.com/maps/api/geocode/json?latlng=${point.latitude},${point.longitude}" +
            "&language=zh-CN&key=${config.googleKey}"
    val body = httpGet(url) ?: return null
    return runCatching {
          JSONObject(body)
              .optJSONArray("results")
              ?.optJSONObject(0)
              ?.optString("formatted_address")
              ?.ifBlank { null }
        }
        .getOrNull()
  }

  // ------------------------------------------------------------------ http
  private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

  private fun httpGet(url: String): String? {
    var connection: HttpURLConnection? = null
    return try {
      connection =
          (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "application/json")
          }
      if (connection.responseCode !in 200..299) return null
      connection.inputStream.bufferedReader().use { it.readText() }
    } catch (t: Throwable) {
      AppLog.add("Map", "请求失败: ${t.javaClass.simpleName}")
      null
    } finally {
      quietly { connection?.disconnect() }
    }
  }
}
