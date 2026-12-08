package com.locationinfo.app.xposed.hooks.location

import android.location.GnssStatus
import android.location.LocationManager
import android.os.Handler
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.util.Reflect
import java.util.IdentityHashMap
import java.util.concurrent.Executor

/**
 * GNSS 星历状态伪造。
 *
 * 为什么需要单独一个文件：
 * 1. 它是**有状态**的 —— 注册进来的 callback 要自己维护注册表，并且周期性投递；
 * 2. 它必须**屏蔽真实状态** —— 真实 `onSatelliteStatusChanged` 会直接暴露可见卫星数 / 信号强度， 与伪造的经纬度对不上（例如北京坐标却只有 3
 *    颗星、或星下点在南半球），高精度风控会直接判定伪造。 所以这里 `registerGnssStatusCallback` **不调用 proceed**，直接返回 true，由我们补投
 *    `onStarted` / `onFirstFix` / `onSatelliteStatusChanged`，保持 App 的回调状态机完整。
 *
 * 合成参数（来自 `AppConfig.satelliteCount`，默认 18）：
 * - 星座：GPS / 北斗交替；
 * - cn0：25~45 dB-Hz；
 * - 仰角 5~85°、方位 0~360°：用**固定种子**随机，保证每次投递布局稳定 （数值跳变本身就是一个可疑特征）。
 */
object GnssHooks {

  private const val DELIVER_INTERVAL_MS = 2000L
  private const val FIRST_FIX_MS = 620
  private const val CARRIER_L1_HZ = 1575.42f

  private val lock = Any()

  /** 用 IdentityHashMap：同一个 callback 实例重复注册要覆盖，不同实例各自投递。 */
  private val registrations = IdentityHashMap<Any, Registration>()

  private var tickerRunning = false

  private var cachedCount = -1
  private var cachedStatus: GnssStatus? = null

  private class Registration(
      val callback: GnssStatus.Callback,
      val handler: Handler?,
      val executor: Executor?,
  )

  private class Satellite(
      val constellation: Int,
      val svid: Int,
      val cn0: Float,
      val elevation: Float,
      val azimuth: Float,
      val usedInFix: Boolean,
  )

  fun install(ctx: HookContext) {
    if (!Loc.gnssEnabled()) {
      ctx.debug("skip gnss hooks: AppConfig.gnssSimulation = false")
      return
    }
    val registered = installRegister(ctx)
    val unregistered = installUnregister(ctx)
    val status = installGetStatus(ctx)
    ctx.log(
        "gnss hooks installed (register=$registered unregister=$unregistered getStatus=$status)"
    )
  }

  // -----------------------------------------------------------------------
  // 注册 / 反注册
  // -----------------------------------------------------------------------

  private fun installRegister(ctx: HookContext): Int {
    val methods = ctx.anyMethod(LocationManager::class.java, "registerGnssStatusCallback")
    if (methods.isEmpty()) {
      ctx.debug("skip registerGnssStatusCallback: method not found")
      return 0
    }
    var installed = 0
    for ((index, method) in methods.withIndex()) {
      val params = method.parameterTypes
      val callbackIndex =
          params.indexOfFirst { GnssStatus.Callback::class.java.isAssignableFrom(it) }
      if (callbackIndex < 0) continue
      val handlerIndex = params.indexOfFirst { Handler::class.java.isAssignableFrom(it) }
      val executorIndex = params.indexOfFirst { Executor::class.java.isAssignableFrom(it) }
      val ok =
          ctx.hook(
              method,
              "li.gnss.register#$index",
              hooker =
                  hookerOf { chain ->
                    if (Loc.shouldSkip() || !Loc.gnssEnabled()) return@hookerOf chain.proceed()
                    val callback =
                        Loc.arg(chain, callbackIndex) as? GnssStatus.Callback
                            ?: return@hookerOf chain.proceed()
                    runCatching {
                          register(
                              ctx = ctx,
                              callback = callback,
                              handler = Loc.arg(chain, handlerIndex) as? Handler,
                              executor = Loc.arg(chain, executorIndex) as? Executor,
                          )
                        }
                        .onFailure { ctx.warn("gnss register failed", it) }
                    // 不 proceed：真实 GNSS 状态会泄漏真实卫星可见性
                    true
                  },
          )
      if (ok) installed++
    }
    if (installed == 0) ctx.warn("registerGnssStatusCallback 未安装任何 Hook")
    return installed
  }

  private fun installUnregister(ctx: HookContext): Int {
    var installed = 0
    for ((index, method) in
        ctx.anyMethod(LocationManager::class.java, "unregisterGnssStatusCallback").withIndex()) {
      val params = method.parameterTypes
      val callbackIndex =
          params.indexOfFirst { GnssStatus.Callback::class.java.isAssignableFrom(it) }
      if (callbackIndex < 0) continue
      val ok =
          ctx.hook(
              method,
              "li.gnss.unregister#$index",
              hooker =
                  hookerOf { chain ->
                    // 注意：这里必须同时判断 gnssEnabled —— 开关关闭时注册走的是真实实现，
                    // 反注册也必须交回真实实现，否则会留下一个无法注销的真实注册。
                    if (Loc.shouldSkip() || !Loc.gnssEnabled()) return@hookerOf chain.proceed()
                    val callback = Loc.arg(chain, callbackIndex)
                    if (callback != null) {
                      synchronized(lock) { registrations.remove(callback) }
                    }
                    // 我们从未真正注册过，直接回报成功
                    true
                  },
          )
      if (ok) installed++
    }
    return installed
  }

  private fun installGetStatus(ctx: HookContext): Int {
    var installed = 0
    // getGnssStatus() 是隐藏 API，只能按名字找
    for ((index, method) in
        ctx.anyMethod(LocationManager::class.java, "getGnssStatus").withIndex()) {
      if (method.parameterCount != 0) continue
      val ok =
          ctx.hook(
              method,
              "li.gnss.getStatus#$index",
              hooker =
                  hookerOf { chain ->
                    if (Loc.shouldSkip() || !Loc.gnssEnabled()) return@hookerOf chain.proceed()
                    statusFor(Loc.satelliteCount()) ?: chain.proceed()
                  },
          )
      if (ok) installed++
    }
    return installed
  }

  // -----------------------------------------------------------------------
  // 注册表 + 周期投递
  // -----------------------------------------------------------------------

  private fun register(
      ctx: HookContext,
      callback: GnssStatus.Callback,
      handler: Handler?,
      executor: Executor?,
  ) {
    val registration = Registration(callback, handler, executor)
    synchronized(lock) { registrations[callback] = registration }
    startTicker(ctx)
    // 真实注册被屏蔽，App 依赖的回调序列要由我们补齐
    deliver(registration) { callback.onStarted() }
    deliver(registration) { callback.onFirstFix(FIRST_FIX_MS) }
    statusFor(Loc.satelliteCount())?.let { status ->
      deliver(registration) { callback.onSatelliteStatusChanged(status) }
    }
  }

  private fun startTicker(ctx: HookContext) {
    synchronized(lock) {
      if (tickerRunning) return
      tickerRunning = true
    }
    val handler = Loc.mainHandler()
    if (handler == null) {
      synchronized(lock) { tickerRunning = false }
      ctx.warn("主线程 Handler 不可用，GNSS 周期投递无法启动")
      return
    }
    val task =
        object : Runnable {
          override fun run() {
            val snapshot = synchronized(lock) { registrations.values.toList() }
            if (snapshot.isEmpty() || Loc.shouldSkip() || !Loc.gnssEnabled()) {
              synchronized(lock) { tickerRunning = false }
              return
            }
            val status = statusFor(Loc.satelliteCount())
            if (status != null) {
              for (registration in snapshot) {
                deliver(registration) { registration.callback.onSatelliteStatusChanged(status) }
              }
            }
            handler.postDelayed(this, DELIVER_INTERVAL_MS)
          }
        }
    handler.postDelayed(task, DELIVER_INTERVAL_MS)
  }

  /**
   * 按注册时给的 Handler / Executor 投递；两者都没有就回落到主线程。 绝不直接在 ticker 线程里跑 App 的小写代码以外的东西 —— 全部包 runCatching。
   */
  private fun deliver(registration: Registration, block: () -> Unit) {
    val run = Runnable { quietly { block() } }
    val executor = registration.executor
    val handler = registration.handler ?: Loc.mainHandler()
    if (executor != null) {
      if (handler != null) {
        handler.post { quietly { executor.execute(run) } }
      } else {
        quietly { executor.execute(run) }
      }
    } else {
      if (handler != null) handler.post(run) else run.run()
    }
  }

  // -----------------------------------------------------------------------
  // GnssStatus 合成
  // -----------------------------------------------------------------------

  private fun statusFor(count: Int): GnssStatus? {
    if (count <= 0) return null
    synchronized(lock) {
      if (count == cachedCount) {
        cachedStatus?.let {
          return it
        }
      }
    }
    val sats = satellitesFor(count)
    val status = buildStatus(sats)
    synchronized(lock) {
      cachedCount = count
      cachedStatus = status
    }
    return status
  }

  private fun satellitesFor(count: Int): List<Satellite> {
    // 固定种子：同一卫星数下布局恒定，跨投递不跳动
    val random = java.util.Random(0x10CA7100L + count)
    val list = ArrayList<Satellite>(count)
    var gpsSvid = 2
    var bdsSvid = 204
    for (i in 0 until count) {
      val beidou = i % 2 == 1
      val svid = if (beidou) bdsSvid++ else gpsSvid++
      val cn0 = 25f + random.nextFloat() * 20f
      val elevation = 5f + random.nextFloat() * 80f
      val azimuth = random.nextFloat() * 360f
      list.add(
          Satellite(
              constellation =
                  if (beidou) GnssStatus.CONSTELLATION_BEIDOU else GnssStatus.CONSTELLATION_GPS,
              svid = svid,
              cn0 = cn0,
              elevation = elevation,
              azimuth = azimuth,
              usedInFix = cn0 > 30f || i < 3,
          )
      )
    }
    return list
  }

  private fun buildStatus(sats: List<Satellite>): GnssStatus? {
    val full = runCatching { buildWithFullBuilder(sats) }.getOrNull()
    if (full != null && full.satelliteCount > 0) return full
    // 兜底：部分老 ROM 只有 API 24 的 5 参 addSatellite(svid, cn0, elevation, azimuth, carrierFreq)
    val legacy = runCatching { buildWithLegacyBuilder(sats) }.getOrNull()
    if (legacy != null && legacy.satelliteCount > 0) return legacy
    return null
  }

  /** 公开 API：[GnssStatus.Builder] 的 12 参重载，可指定星座类型。 */
  private fun buildWithFullBuilder(sats: List<Satellite>): GnssStatus {
    val builder = GnssStatus.Builder()
    for (sat in sats) {
      builder.addSatellite(
          sat.constellation,
          sat.svid,
          sat.cn0,
          sat.elevation,
          sat.azimuth,
          true,
          true,
          sat.usedInFix,
          true,
          CARRIER_L1_HZ,
          true,
          (sat.cn0 - 4f).coerceAtLeast(10f),
      )
    }
    return builder.build()
  }

  private fun buildWithLegacyBuilder(sats: List<Satellite>): GnssStatus {
    val builder = GnssStatus.Builder()
    for (sat in sats) {
      Reflect.callByName(
          builder,
          "addSatellite",
          sat.svid,
          sat.cn0,
          sat.elevation,
          sat.azimuth,
          CARRIER_L1_HZ,
      )
    }
    return builder.build()
  }
}
