package com.locationinfo.app.xposed

import android.content.SharedPreferences
import android.os.SystemClock
import com.locationinfo.app.core.geo.CoordSys
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.AppJson
import com.locationinfo.app.core.model.ConfigKeys
import com.locationinfo.app.core.model.LocationFix
import com.locationinfo.app.core.model.SimFeature
import com.locationinfo.app.core.model.SimTick
import com.locationinfo.app.core.route.Jitter
import com.locationinfo.app.xposed.util.SnapshotClient
import com.locationinfo.app.xposed.util.XLog

/**
 * Process local cache of the configuration produced by the manager app.
 *
 * Two channels are used:
 * - LSPosed remote preferences (initial snapshot, works in every injected process)
 * - the manager's read-only [com.locationinfo.app.data.ConfigProvider] (periodic pull, because
 *   remote preference change notifications are not delivered to already running processes on every
 *   ROM)
 *
 * Hooks only ever read [config] / [tick]; reading them triggers a throttled refresh so toggling a
 * feature in the manager takes effect within a second without restarting the target app.
 */
object ModuleState {

  private const val TAG = "State"
  private const val REFRESH_INTERVAL_MS = 700L

  @Volatile private var prefs: SharedPreferences? = null

  @Volatile private var configValue: AppConfig = AppConfig()

  @Volatile private var tickValue: SimTick = SimTick()

  @Volatile
  var attached: Boolean = false
    private set

  @Volatile
  var packageName: String = ""
    private set

  private val jitter = Jitter(System.nanoTime())

  /** 只打一次「使用了该应用的独立定位点」日志，避免 1 Hz 刷屏。 */
  @Volatile private var overrideLoggedFor: String = ""

  private var configRaw: String? = null
  private var tickRaw: String? = null
  private var lastRefresh = 0L

  /** Latest configuration; access is cheap because the provider is polled at most every 700 ms. */
  val config: AppConfig
    get() {
      refreshIfExpired()
      return configValue
    }

  /** Latest 1 Hz state published by the simulation service. */
  val tick: SimTick
    get() {
      refreshIfExpired()
      return tickValue
    }

  fun attach(preferences: SharedPreferences, pkg: String) {
    if (attached && prefs === preferences) return
    prefs = preferences
    packageName = pkg
    attached = true
    reloadConfig()
    reloadTick()
    try {
      preferences.registerOnSharedPreferenceChangeListener { _, key ->
        when (key) {
          ConfigKeys.CONFIG -> reloadConfig()
          ConfigKeys.TICK -> reloadTick()
        }
      }
    } catch (t: Throwable) {
      XLog.w(TAG, "unable to observe preferences", t)
    }
  }

  fun attachWithoutPrefs(pkg: String) {
    packageName = pkg
  }

  fun reloadConfig() {
    val raw =
        try {
          prefs?.getString(ConfigKeys.CONFIG, null)
        } catch (t: Throwable) {
          null
        } ?: return
    applyConfig(raw)
  }

  fun reloadTick() {
    val raw =
        try {
          prefs?.getString(ConfigKeys.TICK, null)
        } catch (t: Throwable) {
          null
        } ?: return
    applyTick(raw)
  }

  private fun applyConfig(raw: String) {
    if (raw == configRaw) return
    configRaw = raw
    configValue =
        runCatching { AppJson.decodeFromString(AppConfig.serializer(), raw) }
            .onFailure { XLog.w(TAG, "config parse failed", it) }
            .getOrElse { configValue }
    XLog.minLevel = levelToLogcat(configValue.logLevel)
    // 自检：把生效配置的关键字段打一行，便于 e2e 判断「模块到底读到了什么」
    XLog.i(
        TAG,
        "config applied: playing=${configValue.playing} sim=${configValue.simulationEnabled} " +
            "loc=${configValue.location.latitude},${configValue.location.longitude} " +
            "wifi=${configValue.wifi.enabled} ble=${configValue.ble.enabled} " +
            "nfc=${configValue.nfc.enabled} cell=${configValue.cellular.enabled} " +
            "len=${raw.length}",
    )
  }

  private fun applyTick(raw: String) {
    if (raw == tickRaw) return
    tickRaw = raw
    tickValue =
        runCatching { AppJson.decodeFromString(SimTick.serializer(), raw) }
            .onFailure { XLog.w(TAG, "tick parse failed", it) }
            .getOrElse { tickValue }
  }

  /**
   * Pulls a snapshot from the manager app. Runs on the calling thread; a local socket round trip is
   * a fraction of a millisecond and is throttled to once per [REFRESH_INTERVAL_MS].
   */
  fun refreshIfExpired(force: Boolean = false) {
    val now = SystemClock.elapsedRealtime()
    if (!force && now - lastRefresh < REFRESH_INTERVAL_MS) return
    lastRefresh = now
    val payload = SnapshotClient.fetch() ?: return
    runCatching {
          val json = org.json.JSONObject(payload)
          json.optString("config").takeIf { it.isNotEmpty() }?.let { applyConfig(it) }
          json.optString("tick").takeIf { it.isNotEmpty() }?.let { applyTick(it) }
        }
        .onFailure { XLog.w(TAG, "snapshot parse failed", it) }
  }

  fun isPlaying(): Boolean = tick.playing || config.playing

  /**
   * 是否应该向目标应用注入模拟数据。
   *
   * **只看配置里的持久化总开关**，不看「管理端应用是否打开 / 前台服务是否在跑」： 目标应用被 LSPosed 注入后读到配置就生效，这才符合模块的工作方式。
   */
  fun simulationActive(): Boolean = config.simulationEnabled

  /** True when the current process is part of the configured scope. */
  fun isTargetProcess(): Boolean {
    // LSPosed is authoritative: a process only receives this module when the user selected it
    // in the scope list. The in-app scope UI is a mirror for convenience.
    return true
  }

  fun coordinateSystemFor(pkg: String = packageName): CoordSys = config.coordinateSystemFor(pkg)

  /** 该应用是否启用某项模拟能力：`正在模拟 && 是目标进程 && （该应用的单独开关 ?: 全局开关）`。 Hook 统一走这里，才能在应用内给每个应用单独开关。 */
  /**
   * 某个能力是否生效。
   *
   * **只有定位需要「开始模拟」这个总开关**；Wi-Fi / 蓝牙 / 基站 / NFC 各自有独立开关，
   * 不应该被定位是否在跑牵连（否则用户打开 Wi-Fi 开关却什么都不发生）。
   */
  fun featureEnabled(feature: SimFeature, pkg: String = packageName): Boolean {
    val globalGate =
        when (feature) {
          SimFeature.LOCATION -> simulationActive()
          else -> true
        }
    return globalGate && isTargetProcess() && config.featureEnabled(feature, pkg)
  }

  /**
   * The fix that hooks should deliver, already converted into the coordinate system that was
   * configured for this package (defaults to the global setting).
   */
  fun fixFor(pkg: String = packageName, applyJitter: Boolean = true): LocationFix {
    // 没有 tick（管理端的前台服务没在跑）时退回配置里的固定坐标：
    // 这样只要在应用里「开始模拟」过一次，目标应用单独启动也能拿到位置，不需要模块常驻后台。
    val snapshot = tick
    val base =
        if (snapshot.timestamp != 0L) {
          snapshot.fix
        } else {
          LocationFix(
              latitude = config.location.latitude,
              longitude = config.location.longitude,
              altitude = config.location.altitude,
              accuracy = config.location.accuracy,
              provider = config.location.provider,
          )
        }
    var point = GeoPoint(base.latitude, base.longitude)
    // 按应用指定的位置优先（在「作用应用 → 点应用 → 详细配置 → 定位点」里选）
    config.overrideFor(pkg)?.let { override ->
      if (override.hasPoint()) {
        point = GeoPoint(override.latitude ?: point.latitude, override.longitude ?: point.longitude)
        if (overrideLoggedFor != pkg) {
          overrideLoggedFor = pkg
          XLog.i(TAG, "使用 $pkg 的独立定位点：${point.latitude},${point.longitude}")
        }
      }
    }
    if (applyJitter && config.location.randomOffset && config.location.randomOffsetMeters > 0.0) {
      point = jitter.offsetMeters(point, config.location.randomOffsetMeters)
    }
    val cs = config.coordinateSystemFor(pkg)
    if (cs != CoordSys.WGS84) {
      point = point.toCoordSys(cs)
    }
    val now = System.currentTimeMillis()
    val elapsed = SystemClock.elapsedRealtimeNanos()
    return base.copy(
        latitude = point.latitude,
        longitude = point.longitude,
        altitude =
            if (config.location.altitudeRandom) {
              base.altitude + jitter.nextGaussian(1.5)
            } else {
              base.altitude
            },
        accuracy = if (base.accuracy <= 0f) config.location.accuracy else base.accuracy,
        provider = config.location.provider,
        coordinateSystem = config.location.coordinateSystem,
        timeMillis = if (base.timeMillis == 0L) now else base.timeMillis,
        elapsedRealtimeNanos =
            if (base.elapsedRealtimeNanos == 0L) elapsed else base.elapsedRealtimeNanos,
    )
  }

  fun pointFor(pkg: String = packageName): GeoPoint {
    val fix = fixFor(pkg, applyJitter = false)
    return GeoPoint(fix.latitude, fix.longitude)
  }

  /** Signal fuzzing helper shared by cellular / wifi / ble hooks. */
  fun jitterSignal(base: Int, amplitude: Int = 2): Int =
      if (config.cellular.signalJitter) jitter.signalDbm(base, amplitude) else base

  fun randomDouble(scale: Double): Double = jitter.nextGaussian(scale)

  fun logSnapshot(): String =
      "pkg=$packageName active=${simulationActive()} playing=${isPlaying()} mode=${config.mode} " +
          "target=${isTargetProcess()} " +
          "tick=${tick.timestamp} fix=${tick.fix.latitude},${tick.fix.longitude}"

  private fun levelToLogcat(level: Int): Int =
      when (level) {
        0 -> android.util.Log.ERROR
        1 -> android.util.Log.WARN
        2 -> android.util.Log.INFO
        3 -> android.util.Log.DEBUG
        else -> android.util.Log.VERBOSE
      }
}
