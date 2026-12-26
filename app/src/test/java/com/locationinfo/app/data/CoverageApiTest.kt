package com.locationinfo.app.data

import com.locationinfo.app.core.cellular.CellDatabase
import com.locationinfo.app.core.cellular.TowerMatcher
import com.locationinfo.app.core.geo.CoordSys
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.CellTower
import com.locationinfo.app.core.model.CoordSysOption
import com.locationinfo.app.core.model.LocationFix
import com.locationinfo.app.core.model.LocationParams
import com.locationinfo.app.core.model.RadioType
import com.locationinfo.app.core.model.SimTick
import com.locationinfo.app.core.network.CoverageCell
import com.locationinfo.app.core.network.CoverageCredentials
import com.locationinfo.app.core.network.CoverageDraftFactory
import com.locationinfo.app.core.network.CoverageProblem
import com.locationinfo.app.core.network.CoverageQueryGuard
import com.locationinfo.app.core.network.CoverageResult
import com.locationinfo.app.core.network.CoverageRules
import com.locationinfo.app.core.network.CoverageSource
import com.locationinfo.app.core.network.CoverageWiFi
import com.locationinfo.app.core.network.toSimulatedAp
import com.locationinfo.app.core.network.toSimulatedTower
import java.net.URLDecoder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverageApiTest {
  private val credentials = CoverageCredentials("demo-user", "demo-token", "demo-key", true)
  private val point = GeoPoint(31.230416, 121.473701)
  private val offshorePoint = GeoPoint(19.4, -99.1)

  private class Fixture(
      private val code: Int = 200,
      private val body: String = "",
      private val failure: Throwable? = null,
  ) : CoverageTransport {
    fun respond(): String = body

    var requestedUrl: String? = null
    var requestedHeaders: Map<String, String> = emptyMap()
    var calls = 0

    override fun get(url: String?, headers: Map<String, String>): CoverageTransportResponse {
      calls++
      requestedUrl = url
      requestedHeaders = headers
      failure?.let { throw it }
      return CoverageTransportResponse(code, body)
    }
  }

  private fun query(url: String): Map<String, String> =
      URLDecoder.decode(url.substringAfter('?'), "UTF-8").split('&').associate {
        it.substringBefore('=') to it.substringAfter('=')
      }

  @Test
  fun wigle_wifi_maps_bssid_and_uses_basic_api_credentials() = runBlocking {
    val transport =
        Fixture(
            body =
                """{"success":true,"totalResults":1,"resultCount":1,"results":[{"netid":"aa-bb-cc-dd-ee-01","ssid":"Cafe","channel":149,"encryption":"WPA2","trilat":31.2304,"trilong":121.4737,"qos":15}]}""",
        )
    val result = CoverageApi.wigleWiFi(credentials, point, CoordSys.WGS84, 300, transport)
    val found = result as CoverageResult.Found
    val ap = found.records.single().toSimulatedAp()!!
    assertEquals("AA:BB:CC:DD:EE:01", ap.bssid)
    assertEquals("Cafe", ap.ssid)
    assertEquals(5745, ap.frequency)
    assertEquals(-55, ap.level)
    assertEquals("[WPA2-PSK-CCMP][ESS]", ap.capabilities)
    assertFalse(ap.connected)
    val url = transport.requestedUrl!!
    assertTrue(url.startsWith("https://api.wigle.net/api/v2/network/search?"))
    assertEquals(
        "Basic ZGVtby11c2VyOmRlbW8tdG9rZW4=",
        transport.requestedHeaders["Authorization"],
    )
    val q = query(url)
    assertEquals("31.230416", q["closestLat"])
    assertEquals("121.473701", q["closestLong"])
    assertEquals("24", q["resultsPerPage"])
    assertTrue(q["latrange1"]!!.toDouble() < point.latitude)
    assertTrue(q["latrange2"]!!.toDouble() > point.latitude)
  }

  @Test
  fun wigle_missing_bssid_or_invalid_coordinate_is_not_a_hotspot() {
    assertNull(CoverageWiFi("not-a-mac", "x").toSimulatedAp())
    val result = CoverageApi.parseWiGle("""{"success":true,"results":[{"ssid":"bad-mac"}]}""")
    assertEquals(CoverageResult.Failed(CoverageProblem.NO_MATCHES), result)
    val unknownEncryption =
        CoverageWiFi("aa:bb:cc:dd:ee:01", "x", encryption = "???").toSimulatedAp()!!
    assertTrue(unknownEncryption.capabilities.isEmpty())
  }

  @Test
  fun opencellid_zero_signal_sample_is_unknown_not_full_bars() {
    val raw =
        """{"count":24,"cells":[{"lat":19.4,"lon":-99.1,"mcc":114,"mnc":11,"lac":101,"cellid":1801,"averageSignalStrength":0,"range":1000,"samples":1,"radio":"LTE"},{"lat":19.401,"lon":-99.102,"mcc":114,"mnc":11,"lac":102,"cellid":1802,"averageSignalStrength":0,"range":1000,"samples":1,"radio":"UMTS"}]}"""
    val result = CoverageApi.parseOpenCellId(raw) as CoverageResult.Found
    assertEquals(2, result.records.size)
    val towers = result.records.map { it.toSimulatedTower()!! }
    assertTrue(towers.all { it.dbm == -85 && it.level == 4 && it.asu == 27 })
    assertEquals(listOf(RadioType.LTE, RadioType.WCDMA), towers.map { it.type })
    assertEquals(1801, towers.first().cellId)
  }

  @Test
  fun wigle_known_total_with_zero_count_and_same_bssid_does_not_claim_a_full_page() {
    val row =
        """{"netid":"AA:11:22:33:44:55","ssid":"fixture","frequency":2412,"channel":1,"encryption":"WPA2","trilat":31.23,"trilong":121.47}"""
    val raw = """{"success":true,"totalResults":24,"resultCount":0,"results":[$row,$row]}"""
    val found = CoverageApi.parseWiGle(raw) as CoverageResult.Found
    assertEquals(1, found.records.size)
    assertFalse(found.truncated)
    assertEquals("AA:11:22:33:44:55", found.records.single().toSimulatedAp()!!.bssid)
  }

  @Test
  fun opencellid_area_uses_wgs_bounds_json_and_read_only_endpoint() = runBlocking {
    val point = offshorePoint
    val transport =
        Fixture(
            body =
                """{"count":1,"cells":[{"lat":19.4002,"lon":-99.0998,"mcc":114,"mnc":11,"lac":1234,"cellid":56789,"averageSignalStrength":-85,"radio":"LTE","range":700,"samples":4}]}""",
        )
    val result = CoverageApi.openCellIdArea(credentials, point, CoordSys.WGS84, 300, transport)
    val record = (result as CoverageResult.Found).records.single()
    val tower = record.toSimulatedTower()!!
    assertEquals(RadioType.LTE, tower.type)
    assertEquals(56789, tower.cellId)
    assertEquals(1234, tower.area)
    assertEquals(-85, tower.dbm)
    val url = transport.requestedUrl!!
    assertTrue(url.startsWith("https://opencellid.org/cell/getInArea?"))
    val q = query(url)
    assertEquals("json", q["format"])
    assertEquals("demo-key", q["key"])
    assertEquals("24", q["limit"])
    val box = q["BBOX"]!!.split(',').map(String::toDouble)
    val parsed = CoverageApi.parseOpenCellId(transport.respond()) as CoverageResult.Found
    assertEquals("19.396892,-99.103108,19.403108,-99.096892", q["BBOX"])
    val rough = 300.0 * 1.15 / 111_000.0
    assertEquals(point.latitude - rough, box[0], 0.000003)
    assertEquals(point.longitude - rough, box[1], 0.000001)
    assertEquals(point.latitude + rough, box[2], 0.000003)
    assertEquals(point.longitude + rough, box[3], 0.000001)
    val sw = GeoPoint(box[0], box[1])
    val ne = GeoPoint(box[2], box[3])
    assertTrue(box[0] < point.latitude && box[2] > point.latitude)
    assertTrue(box[1] < point.longitude && box[3] > point.longitude)
    val width = sw.distanceTo(GeoPoint(box[2], box[1]))
    val height = sw.distanceTo(GeoPoint(box[0], box[3]))
    assertTrue(width * height < 4_000_000)
    assertTrue("getInArea must not submit observations", !url.contains("measure"))
  }

  @Test
  fun opencellid_error_codes_are_not_http_only() = runBlocking {
    val cases =
        mapOf(
            1 to CoverageProblem.NO_MATCHES,
            2 to CoverageProblem.INVALID_CREDENTIALS,
            3 to CoverageProblem.INVALID_REQUEST,
            7 to CoverageProblem.RATE_LIMITED,
        )
    for ((code, problem) in cases) {
      val transport = Fixture(body = """{"error":"status","code":$code}""")
      assertEquals(
          CoverageResult.Failed(problem),
          CoverageApi.openCellIdArea(credentials, point, CoordSys.WGS84, 300, transport),
      )
    }
    assertEquals(
        CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE),
        CoverageApi.openCellIdArea(
            credentials,
            point,
            CoordSys.WGS84,
            300,
            Fixture(body = "not-json"),
        ),
    )
  }

  @Test
  fun opencellid_identifies_missing_data_invalid_keys_and_server_faults_separately() = runBlocking {
    // Code 1 can also accompany a temporary upstream outage, not only an empty dataset.
    val unavailable =
        """{"error":"Service temporarily unavailable","code":1,"notice":"Service temporarily unavailable"}"""
    assertEquals(
        CoverageResult.Failed(CoverageProblem.SERVICE_UNAVAILABLE),
        CoverageApi.openCellIdArea(
            credentials,
            point,
            CoordSys.WGS84,
            300,
            Fixture(body = unavailable),
        ),
    )
    assertEquals(
        CoverageResult.Failed(CoverageProblem.NO_MATCHES),
        CoverageApi.parseOpenCellId("""{"error":"Cell not found","code":1,"notice":""}"""),
    )
    val fault = Fixture(body = """{"error":"Internal server error","code":5}""")
    assertEquals(
        CoverageResult.Failed(CoverageProblem.SERVICE_UNAVAILABLE),
        CoverageApi.openCellIdArea(credentials, point, CoordSys.WGS84, 300, fault),
    )
    assertEquals(1, fault.calls)
    val invalid =
        Fixture(
            code = 401,
            body = """{"code":2,"error":"API Key not known"}""",
        )
    assertEquals(
        CoverageResult.Failed(CoverageProblem.INVALID_CREDENTIALS),
        CoverageApi.openCellIdArea(credentials, point, CoordSys.WGS84, 300, invalid),
    )
    assertEquals(1, invalid.calls)
    val empty = Fixture(body = """{"count":0,"cells":[]}""")
    assertEquals(
        CoverageResult.Failed(CoverageProblem.NO_MATCHES),
        CoverageApi.openCellIdArea(credentials, point, CoordSys.WGS84, 300, empty),
    )
    assertEquals(1, empty.calls)
  }

  @Test
  fun missing_credentials_or_consent_and_zero_location_make_no_requests() = runBlocking {
    for (cred in listOf(credentials.copy(consent = false), credentials.copy(openCellIdKey = ""))) {
      val transport = Fixture()
      assertEquals(
          CoverageResult.Failed(
              if (!cred.consent) CoverageProblem.NO_CONSENT
              else CoverageProblem.MISSING_CREDENTIALS,
          ),
          CoverageApi.openCellIdArea(cred, point, CoordSys.WGS84, 300, transport),
      )
      assertEquals(0, transport.calls)
    }
    val transport = Fixture()
    assertEquals(
        CoverageResult.Failed(CoverageProblem.INVALID_LOCATION),
        CoverageApi.wigleWiFi(credentials, GeoPoint.ZERO, CoordSys.WGS84, 300, transport),
    )
    assertEquals(0, transport.calls)
  }

  @Test
  fun wigle_unverified_email_is_not_reported_as_bad_credentials() = runBlocking {
    // Real endpoint currently answers an unverified account with HTTP 412 and success=false.
    val transport =
        Fixture(code = 412, body = """{"success":false,"message":"Email is not verified"}""")
    assertEquals(
        CoverageResult.Failed(CoverageProblem.ACCOUNT_UNAVAILABLE),
        CoverageApi.wigleWiFi(credentials, point, CoordSys.WGS84, 300, transport),
    )
    assertEquals(
        CoverageResult.Failed(CoverageProblem.ACCOUNT_UNAVAILABLE),
        CoverageApi.openCellIdArea(credentials, point, CoordSys.WGS84, 300, transport),
    )
  }

  @Test
  fun gcj_point_is_converted_before_search() = runBlocking {
    val gcj = point.toCoordSys(CoordSys.GCJ02)
    val transport = Fixture(body = """{"success":true,"totalResults":0,"results":[]}""")
    assertEquals(
        CoverageResult.Failed(CoverageProblem.NO_MATCHES),
        CoverageApi.wigleWiFi(credentials, gcj, CoordSys.GCJ02, 300, transport),
    )
    val q = query(transport.requestedUrl!!)
    val wgs = point.toCoordSys(CoordSys.WGS84)
    assertEquals(wgs.latitude, q["closestLat"]!!.toDouble(), 0.000005)
    assertEquals(wgs.longitude, q["closestLong"]!!.toDouble(), 0.000005)
  }

  @Test
  fun rate_limit_and_network_failures_never_become_empty_templates() = runBlocking {
    assertEquals(
        CoverageResult.Failed(CoverageProblem.RATE_LIMITED),
        CoverageApi.wigleWiFi(credentials, point, CoordSys.WGS84, 300, Fixture(code = 429)),
    )
    assertEquals(
        CoverageResult.Failed(CoverageProblem.NETWORK_ERROR),
        CoverageApi.wigleWiFi(
            credentials,
            point,
            CoordSys.WGS84,
            300,
            Fixture(failure = Exception()),
        ),
    )
    assertEquals(
        CoverageResult.Failed(CoverageProblem.INVALID_CREDENTIALS),
        CoverageApi.wigleWiFi(credentials, point, CoordSys.WGS84, 300, Fixture(code = 401)),
    )
  }

  @Test
  fun cells_validate_long_id_and_unknown_radio() {
    val base = CoverageCell(RadioType.NR, 460, 0, 10, 1L, 31.0, 121.0)
    assertNotNull(base.toSimulatedTower())
    assertNull(base.copy(cellId = Int.MAX_VALUE + 1L).toSimulatedTower())
    assertNull(base.copy(radio = null).toSimulatedTower())
    assertNull(base.copy(latitude = Double.NaN).toSimulatedTower())
    val parsed =
        CoverageApi.parseOpenCellId(
            """{"cells":[{"mcc":"460","mnc":0,"lac":1,"cellid":2,"lat":1,"lon":2}]}""",
        )
    assertEquals(CoverageResult.Failed(CoverageProblem.NO_MATCHES), parsed)
  }

  @Test
  fun bounds_reject_antimeridian_and_out_of_range_radii() {
    assertNull(CoverageRules.bounds(point, 49))
    assertNull(CoverageRules.bounds(point, 2001))
    assertNull(CoverageRules.bounds(GeoPoint(0.0, 179.9999), 1000))
  }

  @Test
  fun draft_preview_limits_only_validation_keeps_normalized_wifi_and_cell_towers() {
    val wifi =
        (1..26).map { i ->
          CoverageWiFi(
              "02:00:00:00:00:%02X".format(java.util.Locale.ROOT, i),
              "test-$i",
              frequency = 5180,
              lastSeen = "2020-01-01",
          )
        }
    val result =
        CoverageDraftFactory.wifi(
            CoverageResult.Found(wifi, total = 50, truncated = true),
            point,
            "wigle-1-test",
        )
    assertNotNull(result)
    result!!
    assertEquals("wigle-1-test", result.profile.id)
    assertEquals(24, result.profile.aps.size)
    assertEquals("02:00:00:00:00:01", result.profile.aps.first().bssid)
    assertFalse(result.profile.aps.first().connected)
    assertTrue(result.notice.contains("WiGLE"))
    assertTrue(result.notice.contains("估计"))
    assertTrue(result.notice.contains("24"))
    val single =
        CoverageDraftFactory.wifi(
            CoverageResult.Found(
                listOf(
                    CoverageWiFi("zz-invalid", "cannot-parse", latitude = 31.2, longitude = 121.2)
                ),
                1,
            ),
            point,
            "wiggle-2-test",
        )
    assertNull(single)
    val mixed =
        CoverageDraftFactory.wifi(
            CoverageResult.Found(
                listOf(
                    CoverageWiFi(
                        " 02-00-00-00-00-30 ",
                        "valid",
                        latitude = 31.2,
                        longitude = 121.2,
                    ),
                    CoverageWiFi("02:00:00:00:00:31", "missing-position"),
                ),
                2,
            ),
            point,
            "wigle-3-test",
        )!!
    assertEquals(2, mixed.profile.aps.size)
    assertTrue(mixed.notice.contains("1 条缺少"))
  }

  @Test
  fun cellular_drafts_are_separate_profiles_and_count_serving_plus_neighbors() {
    val rows =
        (1..26).map { i ->
          CoverageCell(RadioType.LTE, 460, 0, 10, i.toLong(), 31.2 + i * 0.0001, 121.2)
        }
    val converted =
        CoverageDraftFactory.cell(
            CoverageResult.Found(rows, total = 50, truncated = true),
            point,
            CoordSys.WGS84,
            "opencellid-9-test",
        )
    assertNotNull(converted)
    converted!!
    assertEquals("opencellid-9-test", converted.profile.id)
    assertEquals(CellDatabase.SOURCE_DATABASE, converted.profile.source)
    val towers = listOf(converted.profile.serving) + converted.profile.neighbors
    assertEquals(24, towers.size)
    assertEquals(24, towers.distinctBy { it.key() }.size)
    assertEquals(1, towers.count { it.registered })
    assertTrue(converted.profile.serving.registered)
    assertTrue(converted.notice.contains("24"))
  }

  @Test
  fun provider_json_reaches_confirmed_drafts_without_connecting_a_wifi_network() = runBlocking {
    val wifiResponse =
        """{"success":true,"totalResults":30,"resultCount":1,"results":[{"netid":"02-11-22-33-44-55","ssid":"Router","channel":6,"encryption":"WPA2","trilat":31.23456,"trilong":121.45678}]}"""
    val wifiTransport = Fixture(body = wifiResponse)
    val wifiCredentials =
        CoverageCredentials(
            wigleName = "sample-api-name",
            wigleToken = "sample-token",
            consent = true,
        )
    val wifiResult =
        CoverageApi.wigleWiFi(wifiCredentials, point, CoordSys.WGS84, 300, wifiTransport)
    val wifiDraft =
        CoverageDraftFactory.wifi(
            wifiResult,
            point,
            "coverage-1-saved",
        )!!
    val ap = wifiDraft.profile.aps.single()
    assertEquals("Router", ap.ssid)
    assertEquals("02:11:22:33:44:55", ap.bssid)
    assertFalse(ap.connected)
    assertFalse((wifiResult as CoverageResult.Found).truncated)
    assertTrue(wifiDraft.notice.contains("不代表当前在线"))

    val cellResponse =
        """{"status":"ok","cells":[{"radio":"LTE","mcc":460,"mnc":0,"lac":7,"cellid":98765,"lon":121.45678,"lat":31.23456,"range":124,"samples":2,"averageSignalStrength":-78}]}"""
    val cellTransport = Fixture(body = cellResponse)
    val cellResult =
        CoverageApi.openCellIdArea(
            CoverageCredentials(openCellIdKey = "sample-test-key", consent = true),
            point,
            CoordSys.WGS84,
            300,
            cellTransport,
        )
    val cellDraft =
        CoverageDraftFactory.cell(
            cellResult,
            point,
            CoordSys.WGS84,
            "coverage-2-saved",
        )!!
    assertEquals(RadioType.LTE, cellDraft.profile.serving.type)
    assertEquals(98765, cellDraft.profile.serving.cellId)
    assertEquals(7, cellDraft.profile.serving.area)
    // The area feed's positive averageSignalStrength is not a dBm reading; avoid inventing RSSI.
    assertEquals(-85, cellDraft.profile.serving.dbm)
    assertTrue(cellDraft.notice.contains("OpenCelliD"))
    assertEquals(1, wifiTransport.calls)
    assertEquals(1, cellTransport.calls)
  }

  @Test
  fun sparse_wifi_page_is_not_truncated_by_total_and_saves_no_duplicate_bssids() {
    val row =
        """{"netid":"02:11:22:33:44:55","ssid":"Router","frequency":2418,"encryption":"WPA2","trilat":31.23456,"trilong":121.45678}"""
    val result =
        CoverageApi.parseWiGle(
            """{"success":true,"totalResults":30,"resultCount":1,"results":[$row,$row]}"""
        )
    val found = result as CoverageResult.Found
    assertFalse(found.truncated)
    assertEquals(1, found.records.size)
    val draft = CoverageDraftFactory.wifi(found, point, "coverage-3-saved")!!
    assertEquals(1, draft.profile.aps.size)
    assertTrue(draft.notice.contains("不代表当前在线"))
    assertFalse(draft.notice.contains("仅保留前 24 条"))
  }

  @Test
  fun queried_zone_uses_tick_over_static_and_returns_wgs_and_display_point() {
    val cfg =
        AppConfig(
            location =
                AppConfig()
                    .location
                    .copy(
                        latitude = 31.230416,
                        longitude = 121.473701,
                        coordinateSystem = com.locationinfo.app.core.model.CoordSysOption.WGS84,
                    ),
        )
    val (point, system) = CoverageApi.queryPoint(cfg, null)
    assertEquals(CoordSys.WGS84, system)
    assertEquals(31.230416, point.latitude, 1e-8)
    val tick =
        com.locationinfo.app.core.model.SimTick(
            timestamp = 42L,
            fix =
                com.locationinfo.app.core.model.LocationFix(
                    latitude = point.latitude,
                    longitude = point.longitude,
                    coordinateSystem = com.locationinfo.app.core.model.CoordSysOption.BD09,
                ),
        )
    assertEquals(CoordSys.WGS84, CoverageApi.queryPoint(cfg, tick).second)
    assertEquals(0x0200, 0x02 shl 8)
    val configuredWgs = point.toCoordSys(CoordSys.WGS84)
    assertEquals(
        cfg.coordinateSystemFor("demo.app"),
        CoverageApi.queryPoint(cfg, null, "demo.app").second,
    )
    val withOverride =
        cfg.copy(
            scope =
                cfg.scope.copy(
                    overrides =
                        mapOf(
                            "demo.app" to
                                com.locationinfo.app.core.model.AppOverride(
                                    coordinateSystem =
                                        com.locationinfo.app.core.model.CoordSysOption.BD09,
                                ),
                        ),
                ),
        )
    assertEquals(CoordSys.BD09, CoverageApi.queryPoint(withOverride, null, "demo.app").second)
    assertEquals(configuredWgs, CoverageRules.toWgs84(configuredWgs, CoordSys.WGS84))
    assertTrue(configuredWgs.isValid())
  }

  @Test
  fun stale_query_guard_cannot_block_or_release_new_owner() {
    val guard = CoverageQueryGuard()
    val old = guard.begin()!!
    assertNull(guard.begin())
    guard.reset()
    assertFalse(guard.isCurrent(old))
    guard.release(old)
    val new = guard.begin()!!
    assertTrue(guard.isCurrent(new))
    guard.release(new)
    assertFalse(guard.isCurrent(new))
  }

  @Test
  fun provider_metadata_and_numbers_cannot_inflate_or_hide_results() {
    val row = """{"netid":"AA:11:22:33:44:55","ssid":"fixture","trilat":31.23,"trilong":121.47}"""
    for (raw in
        listOf(
            """{"success":true,"totalResults":-1,"results":[$row]}""",
            """{"success":true,"totalResults":24.5,"results":[$row]}""",
            """{"success":true,"totalResults":0,"resultCount":-1,"results":[]}""",
            """{"success":true,"totalResults":"1","results":[$row]}""",
            """{"success":true,"totalResults":1,"resultCount":"1","results":[$row]}""",
        )) {
      assertEquals(
          raw,
          CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE),
          CoverageApi.parseWiGle(raw),
      )
    }
    assertEquals(
        CoverageResult.Failed(CoverageProblem.NO_MATCHES),
        CoverageApi.parseWiGle("""{"success":true,"results":[]}"""),
    )
    val cell =
        """{"mcc":460,"mnc":0,"lac":100,"cellid":4321,"lat":31.2,"lon":121.4,"radio":"LTE","samples":1,"averageSignalStrength":-85,"range":700}"""
    assertEquals(
        CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE),
        CoverageApi.parseOpenCellId("""{"code":7.5,"error":"rate"}"""),
    )
    assertEquals(
        CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE),
        CoverageApi.parseOpenCellId("""{"code":"2","error":"credentials"}"""),
    )
    assertEquals(
        CoverageResult.Failed(CoverageProblem.INVALID_REQUEST),
        CoverageApi.parseOpenCellId("""{"code":3,"error":"Invalid input data"}"""),
    )
    val shortCount =
        CoverageApi.parseOpenCellId("""{"count":0,"cells":[$cell]}""") as CoverageResult.Found
    assertEquals(0L, shortCount.total)
    assertTrue(shortCount.truncated)
    assertEquals(
        CoverageResult.Failed(CoverageProblem.INVALID_RESPONSE),
        CoverageApi.parseOpenCellId("""{"count":-1,"cells":[]}"""),
    )
    val parsed =
        CoverageApi.parseOpenCellId("""{"count":2,"cells":[$cell]}""") as CoverageResult.Found
    assertEquals(4321, parsed.records.single().cellId)
    assertFalse(parsed.truncated)
    val signalled =
        CoverageApi.parseOpenCellId(
            """{"count":1,"cells":[$cell]}"""
                .replace(
                    "\"samples\":null,\"averageSignalStrength\":null,\"range\":null",
                    "\"samples\":1,\"averageSignalStrength\":null,\"range\":700",
                ),
        ) as CoverageResult.Found
    assertEquals(1, signalled.records.size)
    assertNull(signalled.records.single().signal)
    assertEquals(700, signalled.records.single().range)
    assertEquals(-85, parsed.records.single().toSimulatedTower()!!.dbm)
  }

  @Test
  fun cell_optional_values_keep_sample_units_and_invalid_known_signal_policy() {
    val base =
        """{"mcc":460,"mnc":0,"lac":100,"cellid":4321,"lat":31.2,"lon":121.4,"radio":"other","samples":-1,"averageSignalStrength":0,"range":"bad"}"""
    val badRange =
        CoverageApi.parseOpenCellId(
            """{"cells":[{"mcc":460,"mnc":0,"lac":100,"cellid":4321,"lat":31.2,"lon":121.4,"range":"bad"}]}""",
        )
    assertTrue(
        badRange is CoverageResult.Failed || (badRange as CoverageResult.Found).records.isEmpty(),
    )
    // Do not invent RSSI from the semantically ambiguous positive value 0.
    val ambiguousSignal =
        CoverageApi.parseOpenCellId(
            """{"cells":[{"mcc":460,"mnc":0,"lac":100,"cellid":4321,"lat":31.2,"lon":121.4,"radio":"LTE","samples":1,"averageSignalStrength":0,"range":700}]}""",
        ) as CoverageResult.Found
    assertEquals(-85, ambiguousSignal.records.single().toSimulatedTower()!!.dbm)
    // Numeric fractional protocol fields are clipped, not parsed as ints and rejected as records.
    val doubles =
        String.format(
            Locale.ROOT,
            """{"mcc":460,"mnc":0,"lac":100,"cellid":4321,"lat":31.2,"lon":121.4,"radio":"LTE","samples":4.5,"averageSignalStrength":0,"range":%.1f}""",
            1898.5,
        )
    val fractional =
        CoverageApi.parseOpenCellId("""{"count":1,"cells":[$doubles]}""") as CoverageResult.Found
    assertEquals(4321L, fractional.records.single().cellId)
    assertEquals(-85, fractional.records.single().toSimulatedTower()!!.dbm)
    assertEquals(1898, fractional.records.single().range)
  }

  @Test
  fun live_zone_overrides_static_location_and_uses_its_own_coordinate_system() {
    val stored =
        LocationParams(latitude = 25.0, longitude = 117.0, coordinateSystem = CoordSysOption.GCJ02)
    val config = AppConfig(location = stored)
    val live =
        LocationFix(
            latitude = 31.2345,
            longitude = 121.4567,
            coordinateSystem = CoordSysOption.GCJ02,
        )
    val tick = SimTick(timestamp = 17L, fix = live)
    val expected = GeoPoint(live.latitude, live.longitude).toCoordSys(CoordSys.GCJ02)

    // A playback tick at the old virtual point is still the active simulated input, not its
    // configured coordinate-system output. No permission or live device fix is consulted here.
    val (point, system) = CoverageApi.queryPoint(config, tick)
    assertEquals(CoordSys.GCJ02, system)
    assertEquals(expected.latitude, point.latitude, 1e-8)
    assertEquals(expected.longitude, point.longitude, 1e-8)
  }

  @Test
  fun cell_draft_can_be_saved_as_database_without_displacing_an_existing_database() {
    val existing = CellTower(mcc = 460, mnc = 0, area = 1, cellId = 1)
    val original = CellDatabase.toProfile("db-original", "现有基站数据库", listOf(existing))!!
    val cell =
        CoverageCell(
            radio = RadioType.LTE,
            mcc = 460,
            mnc = 0,
            area = 100,
            cellId = 4321,
            latitude = 31.2,
            longitude = 121.4,
        )
    val draft =
        CoverageDraftFactory.cell(
            CoverageResult.Found(listOf(cell), total = 1),
            point,
            CoordSys.WGS84,
            "coverage-1-saved",
        )!!
    val initial = AppConfig(cellularProfiles = listOf(original))
    val selected = initial.copy(cellularProfiles = initial.cellularProfiles + draft.profile)
    val db =
        CellDatabase.findDatabaseProfile(selected.cellularProfiles, selected.cellular.databaseId)!!
    assertEquals(original.id, db.id)
    assertFalse(TowerMatcher.towersOf(db).any { it.cellId == 4321 })
    assertEquals(draft.profile.id, selected.cellularProfiles.last().id)
    assertEquals(CellDatabase.SOURCE_DATABASE, selected.cellularProfiles.last().source)
  }

  @Test
  fun query_draft_returns_an_async_work_failure_without_a_draft() = runBlocking {
    val snapshot = AppConfig(location = LocationParams(latitude = 31.2, longitude = 121.4))
    val unconsented =
        withTimeout(5_000) {
          CoverageApi.queryDraft(
              CoverageSource.OPENCELLID,
              CoverageCredentials(),
              snapshot,
              null,
              "coverage-test-async",
          )
        }
    assertEquals(CoverageProblem.NO_CONSENT, unconsented.outcome?.problem)
    assertNull(unconsented.outcome?.draft)
    // A rejection before supplier access still resolves so the UI can release its running state.
    assertNull(unconsented.failure)
  }

  @Test
  fun query_draft_keeps_the_cancelled_job_cancelled_without_a_result() = runBlocking {
    val snapshot = AppConfig(location = LocationParams(latitude = 31.2, longitude = 121.4))
    val result = CompletableDeferred<CoverageAsyncResult>()
    val ready = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()
    // Do not pass valid credentials: a cancellation regression must never contact either service.
    // The coroutine handles cancellation without rethrowing into this test's parent runBlocking.
    val job =
        launch(start = CoroutineStart.LAZY) {
          try {
            ready.complete(Unit)
            gate.await()
            result.complete(
                CoverageApi.queryDraft(
                    CoverageSource.WIGLE,
                    CoverageCredentials(),
                    snapshot,
                    null,
                    "coverage-test-cancel",
                ),
            )
          } catch (_: CancellationException) {
            // A suspend cancellation is expected cancellation, not a query result.
          }
        }
    job.start()
    withTimeout(5_000) { ready.await() }
    job.cancel()
    withTimeout(5_000) { job.join() }
    assertTrue(job.isCancelled)
    assertTrue(ready.isCompleted)
    assertFalse(result.isCompleted)
  }

  @Test
  fun missing_credentials_reach_both_service_gates_through_the_synchronous_api() = runBlocking {
    val blank =
        CoverageCredentials(wigleName = " ", wigleToken = " ", openCellIdKey = " ", consent = true)
    assertEquals(
        CoverageResult.Failed(CoverageProblem.MISSING_CREDENTIALS),
        CoverageApi.wigleWiFi(blank, point, CoordSys.WGS84, 300),
    )
    assertEquals(
        CoverageResult.Failed(CoverageProblem.MISSING_CREDENTIALS),
        CoverageApi.openCellIdArea(blank, point, CoordSys.WGS84, 300),
    )
  }

  @Test
  fun credential_envelope_keeps_provider_fields_distinct_and_rejects_invalid_lengths() {
    val sources =
        listOf(
            credentials,
            credentials.copy(
                wigleName = "name:with-colons",
                wigleToken = "token:with:colons",
                openCellIdKey = "key-不同服务",
            ),
            credentials.copy(wigleToken = "", openCellIdKey = "", consent = false),
        )
    for (value in sources) {
      assertEquals(value, parseCredentials(value.encode()))
    }
    assertFalse(credentials.copy(wigleName = "", wigleToken = "", openCellIdKey = "").hasWiGle())
    assertFalse(
        credentials.copy(wigleName = "", wigleToken = "", openCellIdKey = "").hasOpenCellId(),
    )
    assertFalse(credentials.copy(wigleName = "", wigleToken = "", consent = true).hasWiGle())
    val onlyOpenCell = credentials.copy(wigleName = "", wigleToken = "")
    assertFalse(onlyOpenCell.hasWiGle())
    assertTrue(onlyOpenCell.hasOpenCellId())
    // Encoding is internal storage framing, distinct from the optional trim on public save. At
    // this layer, punctuation and non-ASCII input must survive untouched and not collide as IDs.
    val special = parseCredentials(sources[1].encode())
    assertEquals("name:with-colons", special.wigleName)
    assertEquals("token:with:colons", special.wigleToken)
    assertEquals("key-不同服务", special.openCellIdKey)
    assertEquals(sources[1], special)
    val wigle = credentials.copy(wigleToken = "only-wigle", openCellIdKey = "")
    assertTrue(wigle.encode().endsWith(":${wigle.wigleName}${wigle.wigleToken}"))
    assertFalse(wigle.encode().contains("demo-key"))
    val malformed =
        listOf(
            "",
            "0:0:0:true",
            "1:0:0:true",
            "2:0:0:true:a",
            "1:1:0:yes:a",
            "-1:1:0:true:a",
            "1:1:1:true:a",
        )
    for (raw in malformed) {
      var rejected = false
      try {
        parseCredentials(raw)
      } catch (_: IllegalStateException) {
        rejected = true
      }
      assertTrue("Malformed envelope accepted: $raw", rejected)
    }
  }
}
