package com.locationinfo.app.core.model

import com.locationinfo.app.core.geo.CoordSys
import com.locationinfo.app.core.geo.GeoPoint
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Global json instance shared by the manager app and the injected hooks. */
val AppJson: Json = Json {
  ignoreUnknownKeys = true
  encodeDefaults = true
  isLenient = true
  coerceInputValues = true
}

enum class RunMode(val label: String, val desc: String) {
  APP_HOOK("应用 Hook", "仅向 LSPosed 作用域内的应用提供模拟数据，最安全"),
  SYSTEM_HOOK("系统 Hook", "接管 system_server / 电话进程，全局生效，需要重启设备"),
  MOCK_PROVIDER("Mock 模式", "不依赖 Root / LSPosed，使用开发者选项的模拟位置，会被系统标记"),
}

enum class CoordSysOption(val label: String) {
  WGS84("WGS-84"),
  GCJ02("GCJ-02"),
  BD09("BD-09");

  fun toCoordSys(): CoordSys =
      when (this) {
        WGS84 -> CoordSys.WGS84
        GCJ02 -> CoordSys.GCJ02
        BD09 -> CoordSys.BD09
      }
}

/** User adjustable location output parameters. */
@Serializable
data class LocationParams(
    val latitude: Double = 39.9087,
    val longitude: Double = 116.3975,
    val altitude: Double = 45.0,
    val accuracy: Float = 5.0f,
    val speed: Float = 0.0f,
    val bearing: Float = 0.0f,
    val coordinateSystem: CoordSysOption = CoordSysOption.WGS84,
    val provider: String = "gps",
    val randomOffset: Boolean = false,
    val randomOffsetMeters: Double = 0.0,
    val altitudeRandom: Boolean = false,
) {
  fun point(): GeoPoint = GeoPoint(latitude, longitude)
}

/** A concrete location sample delivered to hooks. */
@Serializable
data class LocationFix(
    val latitude: Double = 39.9087,
    val longitude: Double = 116.3975,
    val altitude: Double = 45.0,
    val accuracy: Float = 5.0f,
    val speed: Float = 0.0f,
    val bearing: Float = 0.0f,
    val timeMillis: Long = 0L,
    val elapsedRealtimeNanos: Long = 0L,
    val provider: String = "gps",
    val coordinateSystem: CoordSysOption = CoordSysOption.WGS84,
    val verticalAccuracy: Float = 0f,
    val speedAccuracy: Float = 0f,
    val bearingAccuracy: Float = 0f,
) {
  fun point(): GeoPoint = GeoPoint(latitude, longitude)
}

// ---------------------------------------------------------------------------
// Cellular
// ---------------------------------------------------------------------------

enum class RadioType(val label: String) {
  GSM("GSM"),
  WCDMA("WCDMA"),
  LTE("LTE"),
  NR("NR");

  companion object {
    fun fromName(name: String?): RadioType =
        entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: LTE
  }
}

@Serializable
data class CellTower(
    val type: RadioType = RadioType.LTE,
    val mcc: Int = 460,
    val mnc: Int = 0,
    val area: Int = 0,
    val cellId: Int = 0,
    val pci: Int = 0,
    val arfcn: Int = 0,
    val band: Int = 0,
    val dbm: Int = -85,
    val asu: Int = 0,
    val level: Int = 3,
    val timingAdvance: Int = 0,
    val registered: Boolean = false,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val operatorName: String = "",
    val name: String = "",
) {
  fun key(): String = "${type.name}-$mcc-$mnc-$area-$cellId"
}

@Serializable
data class CellularProfile(
    val id: String = "",
    val name: String = "未命名基站",
    val serving: CellTower = CellTower(registered = true),
    val neighbors: List<CellTower> = emptyList(),
    val operatorName: String = "中国移动",
    val simOperator: String = "46000",
    val networkType: String = "LTE",
    val source: String = "manual",
)

@Serializable
data class CellularConfig(
    val enabled: Boolean = false,
    val activeProfileId: String = "",
    val followLocation: Boolean = true,
    val signalJitter: Boolean = true,
    val useDatabase: Boolean = false,
    val databaseId: String = "",
    val databasePath: String = "",
)

// ---------------------------------------------------------------------------
// Wi-Fi
// ---------------------------------------------------------------------------

@Serializable
data class WifiAp(
    val ssid: String = "FreeWiFi",
    val bssid: String = "02:00:00:00:00:01",
    val level: Int = -55,
    val frequency: Int = 2412,
    val capabilities: String = "[WPA2-PSK-CCMP][ESS]",
    val connected: Boolean = false,
    val hidden: Boolean = false,
    val linkSpeed: Int = 0,
    val ipAddress: String = "",
)

@Serializable
data class WifiProfile(
    val id: String = "",
    val name: String = "默认 Wi-Fi 环境",
    val aps: List<WifiAp> = emptyList(),
    val wifiEnabled: Boolean = true,
    val connectedSsid: String = "",
)

@Serializable
data class WifiConfig(
    val enabled: Boolean = false,
    val profileId: String = "",
    val keepRealScanResults: Boolean = false,
    val simulateConnection: Boolean = true,
)

// ---------------------------------------------------------------------------
// Bluetooth / BLE
// ---------------------------------------------------------------------------

@Serializable
data class BleDevice(
    val name: String = "Mi Band",
    val address: String = "C8:0F:10:00:00:01",
    val rssi: Int = -60,
    val deviceType: Int = 2,
    val deviceClass: Int = 0x000104,
    val bonded: Boolean = false,
    val connectable: Boolean = true,
    val serviceUuids: List<String> = emptyList(),
    val manufacturerId: Int = 0x004C,
    val manufacturerData: String = "",
    val txPower: Int = -12,
)

@Serializable
data class BleProfile(
    val id: String = "",
    val name: String = "默认蓝牙环境",
    val devices: List<BleDevice> = emptyList(),
    val advertising: Boolean = false,
    val advertiseName: String = "LocationInfo",
    val advertiseServiceUuid: String = "0000FFF0-0000-1000-8000-00805F9B34FB",
)

@Serializable
data class BleConfig(
    val enabled: Boolean = false,
    val profileId: String = "",
    val keepRealScanResults: Boolean = false,
)

// ---------------------------------------------------------------------------
// NFC
// ---------------------------------------------------------------------------

@Serializable
data class NdefRecordSpec(
    val tnf: Int = 1,
    val type: String = "T",
    val payload: String = "",
    val payloadIsHex: Boolean = false,
    val id: String = "",
)

@Serializable
data class NfcTagSpec(
    val idHex: String = "04A1B2C3D4E5F6",
    val techList: List<String> = listOf("android.nfc.tech.Ndef"),
    val records: List<NdefRecordSpec> = emptyList(),
    val writable: Boolean = true,
    val maxSize: Int = 512,
    val atqa: Int = 0x0004,
    val sak: Int = 0x08,
)

@Serializable
data class NfcProfile(
    val id: String = "",
    val name: String = "默认 NFC 标签",
    val tag: NfcTagSpec = NfcTagSpec(),
    val repeatIntervalMs: Long = 3000,
)

@Serializable
data class NfcConfig(
    val enabled: Boolean = false,
    val profileId: String = "",
    val autoReplay: Boolean = true,
)

// ---------------------------------------------------------------------------
// Camera (virtual camera)
// ---------------------------------------------------------------------------

/** 素材类型：视频循环播放，图片当作静止画面。 */
enum class CameraMediaKind(val label: String) {
  VIDEO("视频"),
  IMAGE("图片"),
}

/**
 * 一段可以注入给目标应用相机画面的素材。
 *
 * [fileName] 是导入后落在模块私有目录 `files/camera/` 下的真实文件名，**不是**用户原始路径： 导入时就把文件复制进来了，避免后续用户在 SAF
 * 里撤销授权导致素材失效。 注入进程通过 LSPosed 远程文件拿到这个文件（目标应用读不到模块私有目录）。
 */
@Serializable
data class CameraMedia(
    val id: String = "",
    val name: String = "未命名素材",
    val fileName: String = "",
    val kind: CameraMediaKind = CameraMediaKind.VIDEO,
    /** 顺时针旋转角度，取值 [0, 90, 180, 270]，由渲染器在 GL 里做（不改原始文件）。 */
    val rotation: Int = 0,
    val mirror: Boolean = false,
    val loop: Boolean = true,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0L,
    val sizeBytes: Long = 0L,
) {
  /** 界面上的一行摘要，例如 `视频 · 1920×1080 · 00:12`。 */
  fun summary(): String {
    val size = if (width > 0 && height > 0) " · ${width}×${height}" else ""
    val time =
        if (kind == CameraMediaKind.VIDEO && durationMs > 0) {
          " · %d:%02d".format(durationMs / 60000, (durationMs % 60000) / 1000)
        } else {
          ""
        }
    return "${kind.label}$size$time"
  }
}

/**
 * 虚拟摄像头配置。
 *
 * 与其它能力一致：`enabled` 是全局开关，按应用可以在 [AppOverride.camera] 里单独覆盖， 素材可以在 [AppOverride.cameraMediaId]
 * 里按应用指定。
 */
@Serializable
data class CameraConfig(
    val enabled: Boolean = false,
    val mediaId: String = "",
    val media: List<CameraMedia> = emptyList(),
    /** 拍照时把 JPEG 换成当前素材画面（关闭时拍出来的是真实摄像头画面）。 */
    val fakePhoto: Boolean = true,
    /** 素材自带音轨是否静音（默认静音：目标应用可能自己在录音，混在一起会很奇怪）。 */
    val muteAudio: Boolean = true,
    /**
     * 是否连**取景预览**一起替换（实验性，默认关）。
     *
     * 关掉时：相机会话完全不动（任何机型都不会报错），只替换「拍照 JPEG」与「录像成品文件」。 打开时：把应用交给相机的预览 Surface 换成我们的假 Surface 并渲染素材 ——
     * 部分平台（真机 MTK 实测）会拒绝这种会话，需要逐机型/逐应用验证。
     */
    val previewReplace: Boolean = false,
) {
  fun selected(id: String = mediaId): CameraMedia? =
      media.firstOrNull { it.id == id } ?: media.firstOrNull()
}

// ---------------------------------------------------------------------------
// Route / path simulation
// ---------------------------------------------------------------------------

enum class RouteMode(val label: String) {
  AUTO("自动路径"),
  JOYSTICK("摇杆控制"),
  FOLLOW("跟随实况"),
}

@Serializable
data class FavoriteLocation(
    val id: String = "",
    val name: String = "收藏地点",
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
)

@Serializable
data class Waypoint(
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val name: String = "",
    val dwellSeconds: Double = 0.0,
) {
  fun point(): GeoPoint = GeoPoint(latitude, longitude)
}

@Serializable
data class RoutePlan(
    val id: String = "",
    val name: String = "未命名路线",
    val points: List<Waypoint> = emptyList(),
    val speedMps: Double = 1.4,
    val loop: Boolean = false,
    val loopCount: Int = 0,
    val naturalSpeed: Boolean = true,
    val smoothing: Boolean = true,
    val mode: RouteMode = RouteMode.AUTO,
    val startIndex: Int = 0,
)

@Serializable
data class RouteRuntime(
    val planId: String = "",
    val playing: Boolean = false,
    val paused: Boolean = false,
    val distanceMeters: Double = 0.0,
    val totalMeters: Double = 0.0,
    val segmentIndex: Int = 0,
    val laps: Int = 0,
    val speedMps: Double = 1.4,
    val mode: RouteMode = RouteMode.AUTO,
)

// ---------------------------------------------------------------------------
// App scopes and overrides
// ---------------------------------------------------------------------------

/** 可单独开关的模拟能力（按应用可覆盖）。 */
@Serializable
enum class SimFeature(val label: String) {
  LOCATION("定位"),
  CELLULAR("基站"),
  WIFI("Wi-Fi"),
  BLE("蓝牙"),
  NFC("NFC"),
  CAMERA("摄像头"),
}

@Serializable
data class AppOverride(
    val packageName: String = "",
    val coordinateSystem: CoordSysOption? = null,
    // 三个取值：null = 跟随全局；true/false = 该应用单独开/关
    val location: Boolean? = null,
    val cellular: Boolean? = null,
    val wifi: Boolean? = null,
    val ble: Boolean? = null,
    val nfc: Boolean? = null,
    val camera: Boolean? = null,
    // 按应用的详细配置：指定这个应用用哪个位置 / 哪个模板；null = 跟随全局
    val latitude: Double? = null,
    val longitude: Double? = null,
    val wifiProfileId: String? = null,
    val cellularProfileId: String? = null,
    val bleProfileId: String? = null,
    val nfcProfileId: String? = null,
    /** 该应用使用的摄像头素材；null = 跟随全局 */
    val cameraMediaId: String? = null,
) {
  fun hasPoint(): Boolean = latitude != null && longitude != null

  fun feature(feature: SimFeature): Boolean? =
      when (feature) {
        SimFeature.LOCATION -> location
        SimFeature.CELLULAR -> cellular
        SimFeature.WIFI -> wifi
        SimFeature.BLE -> ble
        SimFeature.NFC -> nfc
        SimFeature.CAMERA -> camera
      }

  fun withFeature(feature: SimFeature, value: Boolean?): AppOverride =
      when (feature) {
        SimFeature.LOCATION -> copy(location = value)
        SimFeature.CELLULAR -> copy(cellular = value)
        SimFeature.WIFI -> copy(wifi = value)
        SimFeature.BLE -> copy(ble = value)
        SimFeature.NFC -> copy(nfc = value)
        SimFeature.CAMERA -> copy(camera = value)
      }
}

@Serializable
data class AppScopeConfig(
    val packages: List<String> = emptyList(),
    val overrides: Map<String, AppOverride> = emptyMap(),
    /**
     * 历史字段，**没有生效路径**：模块只能被 LSPosed 注入到作用域内的应用，配置层无法"全局注入"。 保留只是为了兼容旧配置的反序列化；界面上的开关已移除（见
     * `AppsScreen` 的作用域提示）。
     */
    val hookAllApps: Boolean = false,
    /** 应用列表是否隐藏系统应用（含没有启动图标的系统包）。 */
    val excludeSystemApps: Boolean = true,
)

enum class MapTileSource(val label: String, val jsName: String) {
  OSM("OSM", "osm"),
  AMAP("高德", "amap"),
  AMAP_SAT("高德卫星", "amapSat");

  companion object {
    fun fromName(name: String?): MapTileSource = entries.firstOrNull { it.jsName == name } ?: OSM
  }
}

enum class GeocodeProvider(val label: String, val needsKey: Boolean) {
  OSM("OSM 免费", false),
  AMAP("高德", true),
  BAIDU("百度", true),
  GOOGLE("Google", true),
}

/**
 * 地图与地点搜索配置。
 *
 * 地图凭证由用户自带：允许填入自己的高德 Key / 百度 AK / Google API Key， 用于「地点搜索」与「逆地理编码」；瓦片本身走公开瓦片服务，不需要 Key。
 */
@Serializable
data class MapConfig(
    val tileSource: MapTileSource = MapTileSource.OSM,
    val provider: GeocodeProvider = GeocodeProvider.OSM,
    /** 高德 Android 平台「应用 Key」（AppKey，绑定包名 + 签名 SHA1），与 DDxianren 的接入方式一致 */
    val amapAppKey: String = "",
    /** 可选：高德 Web 服务 Key，用于 REST 搜索 / 逆地理编码（应用 Key 不能用于 Web API） */
    val amapWebKey: String = "",
    val baiduAk: String = "",
    val googleKey: String = "",
) {
  /** 当前搜索通道是否已具备可用凭证。 */
  fun isReady(): Boolean =
      when (provider) {
        GeocodeProvider.OSM -> true
        // 有 Web 服务 Key 走 REST；只有 AppKey 时走高德搜索 SDK，两者都算可用
        GeocodeProvider.AMAP -> amapWebKey.isNotBlank() || amapAppKey.isNotBlank()
        GeocodeProvider.BAIDU -> baiduAk.isNotBlank()
        GeocodeProvider.GOOGLE -> googleKey.isNotBlank()
      }

  fun keyHint(): String =
      when (provider) {
        GeocodeProvider.OSM -> "无需 Key"
        GeocodeProvider.AMAP ->
            when {
              amapWebKey.isNotBlank() -> "已配置高德 Web 服务 Key"
              amapAppKey.isNotBlank() -> "已配置应用 Key（搜索走高德 SDK，无需 Web 服务 Key）"
              else -> "请填写高德应用 Key（AppKey）"
            }
        GeocodeProvider.BAIDU -> if (baiduAk.isBlank()) "请填写百度 AK（浏览器端）" else "已配置百度 AK"
        GeocodeProvider.GOOGLE ->
            if (googleKey.isBlank()) "请填写 Google Maps API Key" else "已配置 Google Key"
      }
}

// ---------------------------------------------------------------------------
// Root configuration written by the manager app, read by hooks
// ---------------------------------------------------------------------------

@Serializable
data class AppConfig(
    val updatedAt: Long = 0L,
    /** 主题与外观（顶栏/底栏样式、模糊、手势、界面缩放）。 */
    val appearance: AppearanceConfig = AppearanceConfig(),
    val mode: RunMode = RunMode.APP_HOOK,
    /** 模拟总开关（持久化）。Hook 侧只认它，不看「前台服务是否在跑 / 应用是否打开」—— 目标应用被 LSPosed 注入后读到配置就能按自己的按应用配置生效。 */
    val simulationEnabled: Boolean = true,
    /** 前台服务是否在推进（路径 / 每秒 tick），由服务自己维护，不参与生效判断。 */
    val playing: Boolean = false,
    val location: LocationParams = LocationParams(),
    val route: RouteRuntime = RouteRuntime(),
    val routePlan: RoutePlan = RoutePlan(),
    val cellular: CellularConfig = CellularConfig(),
    val cellularProfiles: List<CellularProfile> = emptyList(),
    val wifi: WifiConfig = WifiConfig(),
    val wifiProfiles: List<WifiProfile> = emptyList(),
    val ble: BleConfig = BleConfig(),
    val bleProfiles: List<BleProfile> = emptyList(),
    val nfc: NfcConfig = NfcConfig(),
    val nfcProfiles: List<NfcProfile> = emptyList(),
    val camera: CameraConfig = CameraConfig(),
    val scope: AppScopeConfig = AppScopeConfig(),
    val favorites: List<FavoriteLocation> = emptyList(),
    val savedRoutes: List<RoutePlan> = emptyList(),
    val map: MapConfig = MapConfig(),
    val logLevel: Int = 2,
    val externalControl: Boolean = false,
    /** 是否已看完首次启动引导（引导页「我已阅读并同意」后置 true）。 */
    val onboarded: Boolean = false,
    val gnssSimulation: Boolean = true,
    val satelliteCount: Int = 18,
) {
  fun activeCellularProfile(pkg: String? = null): CellularProfile? {
    val id = pkg?.let { overrideFor(it)?.cellularProfileId } ?: cellular.activeProfileId
    return cellularProfiles.firstOrNull { it.id == id } ?: cellularProfiles.firstOrNull()
  }

  fun activeWifiProfile(pkg: String? = null): WifiProfile? {
    val id = pkg?.let { overrideFor(it)?.wifiProfileId } ?: wifi.profileId
    return wifiProfiles.firstOrNull { it.id == id } ?: wifiProfiles.firstOrNull()
  }

  fun activeBleProfile(pkg: String? = null): BleProfile? {
    val id = pkg?.let { overrideFor(it)?.bleProfileId } ?: ble.profileId
    return bleProfiles.firstOrNull { it.id == id } ?: bleProfiles.firstOrNull()
  }

  fun activeNfcProfile(pkg: String? = null): NfcProfile? {
    val id = pkg?.let { overrideFor(it)?.nfcProfileId } ?: nfc.profileId
    return nfcProfiles.firstOrNull { it.id == id } ?: nfcProfiles.firstOrNull()
  }

  /** 该应用（未指定则全局）使用的摄像头素材。 */
  fun activeCameraMedia(pkg: String? = null): CameraMedia? {
    val id = pkg?.let { overrideFor(it)?.cameraMediaId } ?: camera.mediaId
    return camera.selected(id ?: "")
  }

  fun overrideFor(pkg: String): AppOverride? = scope.overrides[pkg]

  fun isTargetApp(pkg: String): Boolean {
    if (pkg == "android" || pkg == "com.android.phone" || pkg == "system") return true
    if (scope.hookAllApps) return true
    return scope.packages.contains(pkg)
  }

  fun coordinateSystemFor(pkg: String): CoordSys =
      (overrideFor(pkg)?.coordinateSystem ?: location.coordinateSystem).toCoordSys()

  /** 某个应用是否启用某项模拟能力：优先取该应用的单独开关，没设置就跟随全局。 定位没有全局开关（由「开始模拟」控制），默认跟随全局 = 开。 */
  fun featureEnabled(feature: SimFeature, pkg: String): Boolean {
    overrideFor(pkg)?.feature(feature)?.let {
      return it
    }
    // 「注入全部应用」打开后 = 默认全部开启：没有单独配置过的应用一律按开启处理
    if (scope.hookAllApps) return true
    return when (feature) {
      SimFeature.LOCATION -> true
      SimFeature.CELLULAR -> cellular.enabled
      SimFeature.WIFI -> wifi.enabled
      SimFeature.BLE -> ble.enabled
      SimFeature.NFC -> nfc.enabled
      SimFeature.CAMERA -> camera.enabled
    }
  }

  /** 全局默认值（用于界面展示「跟随全局」时的状态）。 */
  fun globalFeatureEnabled(feature: SimFeature): Boolean =
      when (feature) {
        SimFeature.LOCATION -> true
        SimFeature.CELLULAR -> cellular.enabled
        SimFeature.WIFI -> wifi.enabled
        SimFeature.BLE -> ble.enabled
        SimFeature.NFC -> nfc.enabled
        SimFeature.CAMERA -> camera.enabled
      }
}

/** High frequency state published by the simulation service (1 Hz while playing). */
@Serializable
data class SimTick(
    val timestamp: Long = 0L,
    val playing: Boolean = false,
    val fix: LocationFix = LocationFix(),
    val route: RouteRuntime = RouteRuntime(),
    val address: String = "",
)

/** Preference group / keys shared between manager and hooks. */
object ConfigKeys {
  const val GROUP = "locationinfo"
  const val CONFIG = "config"
  const val TICK = "tick"
  const val HEARTBEAT = "heartbeat"
  const val LOG = "log"
}
