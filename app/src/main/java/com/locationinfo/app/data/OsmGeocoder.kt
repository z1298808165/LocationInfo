package com.locationinfo.app.data

import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.util.quietly
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A place returned by the geocoder. */
data class PlaceResult(val name: String, val address: String, val point: GeoPoint)

/**
 * 免费地点搜索 / 逆地理编码：OpenStreetMap 的 Nominatim，失败时回退 Photon。
 *
 * 为什么要两个：Nominatim（`nominatim.openstreetmap.org`）在国内网络经常直接不可达 （实测 ICMP 全丢、HTTPS 8s 超时），只挂它的话「OSM
 * 免费」通道等于不可用； Photon（`photon.komoot.io`，同样基于 OSM 数据、无需 Key）实测可访问，作为第二跳兜底。
 * 两者都遵守各自的使用策略：只在用户点「搜索」时发起请求，并带描述性 User-Agent。
 */
object OsmGeocoder {

  private const val UA = "LocationInfo/1.0 (Android test tool)"

  suspend fun search(query: String, limit: Int = 8): List<PlaceResult> =
      withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val encoded = URLEncoder.encode(query, "UTF-8")

        val nominatim =
            runCatching {
                  val url =
                      "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=$limit" +
                          "&accept-language=zh-CN&q=$encoded"
                  val body = httpGet(url, timeoutMs = 6000) ?: return@runCatching emptyList()
                  val array = JSONArray(body)
                  (0 until array.length()).mapNotNull { i ->
                    val item = array.optJSONObject(i) ?: return@mapNotNull null
                    val lat = item.optString("lat").toDoubleOrNull() ?: return@mapNotNull null
                    val lon = item.optString("lon").toDoubleOrNull() ?: return@mapNotNull null
                    PlaceResult(
                        name = item.optString("name").ifBlank { item.optString("display_name") },
                        address = item.optString("display_name"),
                        point = GeoPoint(lat, lon),
                    )
                  }
                }
                .getOrDefault(emptyList())
        if (nominatim.isNotEmpty()) return@withContext nominatim

        AppLog.add("Geo", "Nominatim 无结果或不可达，改用 Photon")
        searchPhoton(encoded, limit)
      }

  suspend fun reverse(point: GeoPoint): String? =
      withContext(Dispatchers.IO) {
        val nominatim =
            runCatching {
                  val url =
                      "https://nominatim.openstreetmap.org/reverse?format=jsonv2&accept-language=zh-CN" +
                          "&lat=${point.latitude}&lon=${point.longitude}"
                  val body = httpGet(url, timeoutMs = 6000) ?: return@runCatching null
                  JSONObject(body).optString("display_name").ifBlank { null }
                }
                .getOrNull()
        if (nominatim != null) return@withContext nominatim

        reversePhoton(point)
      }

  // ------------------------------------------------------------------ Photon
  private fun searchPhoton(encodedQuery: String, limit: Int): List<PlaceResult> {
    val url = "https://photon.komoot.io/api/?q=$encodedQuery&limit=$limit&lang=zh"
    val body = httpGet(url) ?: return emptyList()
    return runCatching {
          val features = JSONObject(body).optJSONArray("features") ?: JSONArray()
          (0 until features.length()).mapNotNull { i ->
            val feature = features.optJSONObject(i) ?: return@mapNotNull null
            val properties = feature.optJSONObject("properties") ?: return@mapNotNull null
            val coordinates =
                feature.optJSONObject("geometry")?.optJSONArray("coordinates")
                    ?: return@mapNotNull null
            if (coordinates.length() < 2) return@mapNotNull null
            val lon = coordinates.optDouble(0)
            val lat = coordinates.optDouble(1)
            if (lat.isNaN() || lon.isNaN()) return@mapNotNull null
            PlaceResult(
                name = properties.optString("name").ifBlank { properties.optString("city") },
                address = photonAddress(properties),
                point = GeoPoint(lat, lon),
            )
          }
        }
        .onFailure { AppLog.add("Geo", "Photon 搜索失败: ${it.javaClass.simpleName}") }
        .getOrDefault(emptyList())
  }

  private fun reversePhoton(point: GeoPoint): String? {
    val url =
        "https://photon.komoot.io/reverse?lon=${point.longitude}&lat=${point.latitude}&lang=zh"
    val body = httpGet(url) ?: return null
    return runCatching {
          val features = JSONObject(body).optJSONArray("features") ?: return@runCatching null
          val properties =
              features.optJSONObject(0)?.optJSONObject("properties") ?: return@runCatching null
          photonAddress(properties).ifBlank { null }
        }
        .getOrNull()
  }

  private fun photonAddress(properties: JSONObject): String =
      listOf(
              properties.optString("name"),
              properties.optString("street"),
              properties.optString("district"),
              properties.optString("city"),
              properties.optString("state"),
              properties.optString("country"),
          )
          .filter { it.isNotBlank() }
          .distinct()
          .joinToString(" ")

  // ------------------------------------------------------------------ http
  private fun httpGet(url: String, timeoutMs: Int = 8000): String? {
    var connection: HttpURLConnection? = null
    return try {
      connection = URL(url).openConnection() as HttpURLConnection
      connection.requestMethod = "GET"
      connection.connectTimeout = timeoutMs
      connection.readTimeout = timeoutMs
      connection.setRequestProperty("User-Agent", UA)
      connection.setRequestProperty("Accept", "application/json")
      if (connection.responseCode !in 200..299) return null
      connection.inputStream.bufferedReader().use { it.readText() }
    } catch (t: Throwable) {
      AppLog.add("Geo", "搜索失败: ${t.javaClass.simpleName}")
      null
    } finally {
      quietly { connection?.disconnect() }
    }
  }
}
