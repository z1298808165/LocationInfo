@file:Suppress("DEPRECATION") // 高德检索 SDK 的 PoiSearch 是官方标废弃的老入口，只有它兼容 AppKey 鉴权

package com.locationinfo.app.data

import com.amap.api.services.core.AMapException
import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.core.ServiceSettings
import com.amap.api.services.geocoder.GeocodeSearch
import com.amap.api.services.geocoder.RegeocodeQuery
import com.amap.api.services.poisearch.PoiSearch
import com.locationinfo.app.LocationInfoApp
import com.locationinfo.app.core.geo.CoordSys
import com.locationinfo.app.core.geo.CoordinateTransforms
import com.locationinfo.app.core.geo.GeoPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 高德搜索 SDK（`com.amap.api:search`）的 POI 搜索 / 逆地理编码。
 *
 * 为什么需要它：高德有两套凭证 —— 「Android 平台」AppKey（绑定包名 + SHA1）只能给 SDK 用， REST（`restapi.amap.com`）必须用「Web
 * 服务」Key。只填 AppKey 时 REST 会返回 `USERKEY_PLAT_NOMATCH`，而国内网络又访问不了 OSM Nominatim，于是搜索整条链路都是空的。 这里用
 * SDK + AppKey 兜住这种情况：用户填一个 Key 就能搜。
 *
 * 坐标系：SDK 全部走 GCJ-02，出口统一转成 WGS-84，与地图 / 模拟配置保持一致。
 */
object AmapSdkGeocoder {

  @Volatile private var appliedKey: String = ""

  /** 设置 Key（只需一次）。返回 false 表示当前没有可用 Key 或 SDK 初始化失败。 */
  private fun ensureKey(key: String): Boolean {
    if (key.isBlank()) return false
    if (key == appliedKey) return true
    return runCatching {
          val context = LocationInfoApp.context()
          // 合规：与地图 SDK 一样，必须先声明隐私政策同意再设置 Key
          ServiceSettings.updatePrivacyShow(context, true, true)
          ServiceSettings.updatePrivacyAgree(context, true)
          ServiceSettings.getInstance().setProtocol(ServiceSettings.HTTPS)
          ServiceSettings.getInstance().setConnectionTimeOut(8000)
          ServiceSettings.getInstance().setSoTimeOut(8000)
          ServiceSettings.getInstance().setApiKey(key)
          appliedKey = key
          true
        }
        .getOrElse {
          AppLog.add("Map", "高德搜索 SDK 初始化失败: ${describe(it)}")
          false
        }
  }

  suspend fun search(key: String, query: String, limit: Int): List<PlaceResult> =
      withContext(Dispatchers.IO) {
        if (query.isBlank() || !ensureKey(key)) return@withContext emptyList()
        runCatching {
              val poiQuery =
                  PoiSearch.Query(query, "").apply {
                    pageSize = limit.coerceIn(1, 25)
                    pageNum = 1
                    setCityLimit(false)
                  }
              val search = PoiSearch(LocationInfoApp.context(), poiQuery)
              search.searchPOI()?.pois.orEmpty().mapNotNull { item ->
                val location = item.latLonPoint ?: return@mapNotNull null
                PlaceResult(
                    name = item.title.orEmpty(),
                    address =
                        item.snippet.orEmpty().ifBlank {
                          listOfNotNull(item.provinceName, item.cityName, item.adName)
                              .joinToString("")
                        },
                    // 高德返回 GCJ-02，转成内部统一使用的 WGS-84
                    point =
                        CoordinateTransforms.gcj02ToWgs84(
                            GeoPoint(location.latitude, location.longitude)
                        ),
                )
              }
            }
            .onFailure { throwable -> AppLog.add("Map", "高德 SDK 搜索失败: ${describe(throwable)}") }
            .getOrDefault(emptyList())
      }

  suspend fun reverse(key: String, point: GeoPoint): String? =
      withContext(Dispatchers.IO) {
        if (!ensureKey(key)) return@withContext null
        runCatching {
              val gcj = point.toCoordSys(CoordSys.GCJ02)
              val search = GeocodeSearch(LocationInfoApp.context())
              val query =
                  RegeocodeQuery(LatLonPoint(gcj.latitude, gcj.longitude), 200f, GeocodeSearch.AMAP)
              search.getFromLocation(query)?.formatAddress?.ifBlank { null }
            }
            .onFailure { throwable -> AppLog.add("Map", "高德 SDK 逆地理编码失败: ${describe(throwable)}") }
            .getOrNull()
      }

  /** 把 SDK 异常翻成「错误码 + 说明」，方便在运行日志里直接对着高德错误表排查。 */
  private fun describe(throwable: Throwable): String =
      when (throwable) {
        is AMapException -> "${throwable.errorCode} ${throwable.errorMessage ?: ""}".trim()
        else -> throwable.javaClass.simpleName + (throwable.message?.let { ": $it" } ?: "")
      }
}
