package com.locationinfo.app.xposed.hooks.location

import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import com.locationinfo.app.xposed.HookContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

/**
 * `android.location.LocationManager` 与 `android.location.Location` 的框架层 Hook。
 *
 * 覆盖点：
 * 1. `getLastKnownLocation(String)` —— 改写真实缓存 / 无缓存时直接给合成值；
 * 2. `getCurrentLocation(...)` 全部重载 —— 取走 Consumer，主线程投递合成定位并返回；
 * 3. `requestLocationUpdates(...)` 全部重载 —— **不阻止真实注册**，改写发生在
 *    `LocationManager$LocationListenerTransport#onLocationChanged`； transport 不可用时退化为“记录 listener +
 *    定时兜底投递”； 3b. `requestSingleUpdate(...)` —— 一次性请求直接投递合成定位（微信等 SDK 常用这条路径）；
 * 4. `getProviders` / `isProviderEnabled` / `getBestProvider` / `isLocationEnabled` / `hasProvider`
 *    —— 报告 gps / network 始终可用；
 * 5. `Location.isMock()` / `Location.isFromMockProvider()` / `Location.getExtras()` —— 抹掉 mock 标记。
 *
 * 说明（已知限制）：
 * - `PendingIntent` 形态的定位请求（`requestLocationUpdates(..., PendingIntent)`）由系统进程 直接给 PendingIntent
 *   发送结果，本进程无法改写；只有系统 Hook 模式 （[SystemLocationHooks]）才会覆盖到这类调用。
 * - 只 Hook 本进程可见的 `android.location.*` 实现；厂商自研 provider 若绕过 LocationManager 直接读 HAL，需要
 *   [SystemLocationHooks] 或 [VendorLocationHooks] 兜底。
 */
object FrameworkLocationHooks {

  /** 我们强制声称可用的 provider（gps/network 是绝大多数 App 探测的两个）。 */
  private val ALWAYS_PROVIDERS =
      listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)

  /** 退化模式：用 Handler 定时投递时需要维护的注册表。 */
  private val fallbackRegistrations = CopyOnWriteArrayList<ListenerRegistration>()
  private val fallbackTickerRunning = AtomicBoolean(false)

  fun install(ctx: HookContext) {
    installLastKnownLocation(ctx)
    installCurrentLocation(ctx)
    val transportHooked = installListenerTransport(ctx)
    installRequestLocationUpdates(ctx, transportHooked)
    installRequestSingleUpdate(ctx)
    installRegisterLocationListener(ctx)
    installRemoveUpdates(ctx)
    installProviderQueries(ctx)
    installLocationFlags(ctx)
    ctx.log("framework location hooks installed (transport=$transportHooked)")
  }

  // -----------------------------------------------------------------------
  // 1. getLastKnownLocation
  // -----------------------------------------------------------------------

  private fun installLastKnownLocation(ctx: HookContext) {
    val methods = ctx.anyMethod(LocationManager::class.java, "getLastKnownLocation")
    if (methods.isEmpty()) {
      ctx.debug("skip getLastKnownLocation: method not found")
      return
    }
    var installed = 0
    for ((index, method) in methods.withIndex()) {
      // 只处理 (String) 形态；个别 ROM 还有 (String, CancellationSignal) 之类的隐藏重载，
      // 这里统一按“第一个参数是 provider 名”处理即可。
      val params = method.parameterTypes
      if (params.isEmpty() || !String::class.java.isAssignableFrom(params[0])) {
        ctx.debug("skip getLastKnownLocation#$index: 参数形态不匹配")
        continue
      }
      val ok =
          ctx.hook(
              method,
              "li.loc.lastKnown#$index",
              hooker =
                  hookerOf { chain ->
                    if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                    val provider = Loc.arg(chain, 0) as? String
                    // 调试级别日志：排查「某个 App 为什么没生效」时能看到它到底调了哪些定位接口
                    ctx.debug("getLastKnownLocation($provider) 命中")
                    val real = chain.proceed()
                    if (real is Location) {
                      // 克隆真实定位：保留 provider / extras，只覆盖坐标与时间
                      val fix = Loc.fix(ctx.packageName)
                      runCatching { LocationFactory.applyTo(real, fix) }
                      real
                    } else {
                      // 系统没有缓存（或真实实现返回 null）：直接造一条
                      LocationFactory.build(Loc.fix(ctx.packageName), provider.orEmpty())
                    }
                  },
          )
      if (ok) installed++
    }
    if (installed == 0) ctx.warn("getLastKnownLocation 未安装任何 Hook")
    else ctx.debug("getLastKnownLocation hooks=$installed")
  }

  // -----------------------------------------------------------------------
  // 2. getCurrentLocation（所有重载）
  // -----------------------------------------------------------------------

  private fun installCurrentLocation(ctx: HookContext) {
    val methods = ctx.anyMethod(LocationManager::class.java, "getCurrentLocation")
    if (methods.isEmpty()) {
      ctx.debug("skip getCurrentLocation: method not found")
      return
    }
    var installed = 0
    for ((index, method) in methods.withIndex()) {
      val params = method.parameterTypes
      // 签名在各版本间差异很大：靠参数类型定位 Consumer / Executor / CancellationSignal / provider
      val consumerIndex = params.indexOfFirst { Consumer::class.java.isAssignableFrom(it) }
      if (consumerIndex < 0) {
        ctx.debug("skip getCurrentLocation#$index: 没有 Consumer 参数")
        continue
      }
      val executorIndex = params.indexOfFirst { Executor::class.java.isAssignableFrom(it) }
      val signalIndex = params.indexOfFirst { CancellationSignal::class.java.isAssignableFrom(it) }
      val providerIndex = params.indexOfFirst { String::class.java.isAssignableFrom(it) }
      val ok =
          ctx.hook(
              method,
              "li.loc.current#$index",
              hooker =
                  hookerOf { chain ->
                    if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                    val consumer =
                        Loc.arg(chain, consumerIndex) as? Consumer<*>
                            ?: return@hookerOf chain.proceed()
                    val signal = Loc.arg(chain, signalIndex) as? CancellationSignal
                    if (signal != null) {
                      val canceled = runCatching { signal.isCanceled }.getOrDefault(false)
                      if (canceled) {
                        // 已经被取消：保持“无回调”的语义
                        return@hookerOf null
                      }
                    }
                    val provider = (Loc.arg(chain, providerIndex) as? String).orEmpty()
                    val executor = Loc.arg(chain, executorIndex) as? Executor
                    postCurrentLocation(ctx, consumer, executor, provider)
                    // 返回 null（void 方法）：真实实现不再回调，避免真实定位泄漏给 App
                    null
                  },
          )
      if (ok) installed++
    }
    if (installed == 0) ctx.warn("getCurrentLocation 未安装任何 Hook")
    else ctx.debug("getCurrentLocation hooks=$installed")
  }

  /**
   * 投递合成定位给 Consumer。
   *
   * 优先用调用方传入的 Executor（App 可能依赖它切回自己的线程）； 没有 Executor 时用主线程 Handler，保证回调不会在 binder 线程上触发 （很多 App
   * 直接在主线程回调里操作 UI，binder 线程投递会 ANR/崩溃）。
   */
  private fun postCurrentLocation(
      ctx: HookContext,
      consumer: Consumer<*>,
      executor: Executor?,
      provider: String,
  ) {
    val fix = Loc.fix(ctx.packageName)
    val location = LocationFactory.build(fix, provider)
    @Suppress("UNCHECKED_CAST") val typed = consumer as Consumer<Location>
    val task = Runnable { runCatching { typed.accept(location) } }
    val handler = Loc.mainHandler()
    if (executor != null) {
      if (handler != null) {
        handler.post { runCatching { executor.execute(task) } }
      } else {
        runCatching { executor.execute(task) }
      }
    } else {
      if (handler != null) handler.post(task) else task.run()
    }
  }

  // -----------------------------------------------------------------------
  // 3a. LocationListenerTransport（首选路径：直接改回调参数）
  // -----------------------------------------------------------------------

  /**
   * `LocationManager` 把每个注册的 listener 包成内部类 `LocationManager$LocationListenerTransport`，
   * 系统的定位结果最终都从这个类的 `onLocationChanged` 回到 App。 它是隐藏内部类，编译期不能引用，所以按类名字符串查找 + 参数类型判断。
   */
  private fun installListenerTransport(ctx: HookContext): Boolean {
    val candidates =
        listOf(
            "android.location.LocationManager\$LocationListenerTransport",
            "android.location.LocationListenerTransport",
        )
    for (className in candidates) {
      val clazz = ctx.clazz(className)
      if (clazz == null) {
        ctx.debug("skip transport: $className not found")
        continue
      }
      var installed = 0
      for ((index, method) in ctx.anyMethod(clazz, "onLocationChanged").withIndex()) {
        val params = method.parameterTypes
        if (params.size != 1) continue
        val single = Location::class.java.isAssignableFrom(params[0])
        val batch = List::class.java.isAssignableFrom(params[0])
        if (!single && !batch) continue
        val ok =
            ctx.hook(
                method,
                "li.loc.transport#$index",
                hooker =
                    hookerOf { chain ->
                      if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                      val original = Loc.arg(chain, 0)
                      // 用真实定位的 provider 命名合成值（gps/network/fused），更贴近真实回调
                      val provider = (original as? Location)?.provider.orEmpty()
                      val fake = LocationFactory.build(Loc.fix(ctx.packageName), provider)
                      if (batch) {
                        chain.proceed(arrayOf<Any>(java.util.Collections.singletonList(fake)))
                      } else {
                        chain.proceed(arrayOf<Any>(fake))
                      }
                    },
            )
        if (ok) installed++
      }
      if (installed > 0) {
        ctx.log("LocationListenerTransport 已接管 ($className, methods=$installed)")
        return true
      }
    }
    ctx.warn("LocationListenerTransport 不可用，requestLocationUpdates 走定时兜底投递")
    return false
  }

  // -----------------------------------------------------------------------
  // 3b. requestLocationUpdates（永不阻止真实注册）
  // -----------------------------------------------------------------------

  private fun installRequestLocationUpdates(ctx: HookContext, transportHooked: Boolean) {
    val methods = ctx.anyMethod(LocationManager::class.java, "requestLocationUpdates")
    if (methods.isEmpty()) {
      ctx.debug("skip requestLocationUpdates: method not found")
      return
    }
    var installed = 0
    for ((index, method) in methods.withIndex()) {
      val params = method.parameterTypes
      val listenerIndex = params.indexOfFirst { LocationListener::class.java.isAssignableFrom(it) }
      val executorIndex = params.indexOfFirst { Executor::class.java.isAssignableFrom(it) }
      val handlerIndex = params.indexOfFirst { Handler::class.java.isAssignableFrom(it) }
      val providerIndex = params.indexOfFirst { String::class.java.isAssignableFrom(it) }
      val minTimeIndex = params.indexOfFirst { it == Long::class.javaPrimitiveType }
      val ok =
          ctx.hook(
              method,
              "li.loc.request#$index",
              hooker =
                  hookerOf { chain ->
                    if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                    ctx.debug("requestLocationUpdates(${Loc.arg(chain, providerIndex)}) 命中")
                    val listener = Loc.arg(chain, listenerIndex) as? LocationListener
                    if (!transportHooked && listener != null) {
                      // transport 不可用：**不再向系统真实注册**。
                      // 之前是「真实注册 + 我们额外投递合成值」，结果真实定位和合成值交替到达，
                      // 应用取最后一次就变成「一会儿对一会儿不对」。这里改为只投递合成值：
                      // 注册进兜底表（1 Hz 投递），并立即补一次 + 合成 onProviderEnabled，
                      // 让依赖该回调的 SDK 认为 provider 可用。
                      runCatching {
                        val provider =
                            (Loc.arg(chain, providerIndex) as? String).orEmpty().ifBlank {
                              LocationManager.GPS_PROVIDER
                            }
                        val registration =
                            registerFallback(
                                listener = listener,
                                executor = Loc.arg(chain, executorIndex) as? Executor,
                                handler = Loc.arg(chain, handlerIndex) as? Handler,
                                provider = provider,
                                minTimeMs =
                                    (Loc.arg(chain, minTimeIndex) as? Number)?.toLong() ?: 0L,
                            )
                        startFallbackTicker(ctx)
                        runCatching { listener.onProviderEnabled(provider) }
                        deliverToRegistration(ctx, registration)
                      }
                      return@hookerOf null
                    }
                    // transport 可用（或 PendingIntent 形态）：照旧交给真实实现
                    chain.proceed()
                  },
          )
      if (ok) installed++
    }
    ctx.debug("requestLocationUpdates hooks=$installed transport=$transportHooked")
  }

  /**
   * `requestSingleUpdate(...)`（已废弃但仍在被大量 SDK 使用：微信、腾讯/高德定位封装里常见）。
   *
   * 这类请求只会回调一次，系统侧表现为「一次性 GPS 注册」——不 Hook 的话， 应用拿到的就是真实的最后一次定位（室内 GPS 拿不到就退回网络定位）。
   * 这里直接投递合成定位并返回，不再向系统注册。
   */
  private fun installRequestSingleUpdate(ctx: HookContext) {
    var installed = 0
    for ((index, method) in
        ctx.anyMethod(LocationManager::class.java, "requestSingleUpdate").withIndex()) {
      val params = method.parameterTypes
      val listenerIndex = params.indexOfFirst { LocationListener::class.java.isAssignableFrom(it) }
      val looperIndex = params.indexOfFirst { Looper::class.java.isAssignableFrom(it) }
      val providerIndex = params.indexOfFirst { String::class.java.isAssignableFrom(it) }
      if (listenerIndex < 0) continue
      val ok =
          ctx.hook(
              method,
              "li.loc.single#$index",
              hooker =
                  hookerOf { chain ->
                    if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                    ctx.debug("requestSingleUpdate 命中")
                    runCatching {
                      val listener = Loc.arg(chain, listenerIndex) as? LocationListener
                      if (listener != null) {
                        val looper = Loc.arg(chain, looperIndex) as? Looper
                        val provider =
                            (Loc.arg(chain, providerIndex) as? String).orEmpty().ifBlank {
                              LocationManager.GPS_PROVIDER
                            }
                        deliverOnce(ctx, listener, looper, provider)
                      }
                    }
                    null
                  },
          )
      if (ok) installed++
    }
    ctx.debug("requestSingleUpdate hooks=$installed")
  }

  /** 一次性投递合成定位（一次性请求不会再被系统回调覆盖）。 */
  private fun deliverOnce(
      ctx: HookContext,
      listener: LocationListener,
      looper: Looper?,
      provider: String,
  ) {
    val location = LocationFactory.build(Loc.fix(ctx.packageName), provider)
    val handler = looper?.let { Handler(it) } ?: Loc.mainHandler()
    val task = Runnable { runCatching { listener.onLocationChanged(location) } }
    if (handler != null) handler.post(task) else task.run()
  }

  /**
   * `registerLocationListener(...)`（API 1 起就有的老接口，小程序 / 老 SDK 还在用）。 与 `requestLocationUpdates`
   * 一样：不再真实注册，只投递合成定位。
   */
  private fun installRegisterLocationListener(ctx: HookContext) {
    var installed = 0
    for ((index, method) in
        ctx.anyMethod(LocationManager::class.java, "registerLocationListener").withIndex()) {
      val params = method.parameterTypes
      val listenerIndex = params.indexOfFirst { LocationListener::class.java.isAssignableFrom(it) }
      if (listenerIndex < 0) continue
      val ok =
          ctx.hook(
              method,
              "li.loc.legacyRegister#$index",
              hooker =
                  hookerOf { chain ->
                    if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                    val listener =
                        Loc.arg(chain, listenerIndex) as? LocationListener
                            ?: return@hookerOf chain.proceed()
                    ctx.debug("registerLocationListener 命中")
                    runCatching {
                      val provider =
                          (Loc.arg(chain, 0) as? String).orEmpty().ifBlank {
                            LocationManager.GPS_PROVIDER
                          }
                      val registration = registerFallback(listener, null, null, provider, 0L)
                      startFallbackTicker(ctx)
                      runCatching { listener.onProviderEnabled(provider) }
                      deliverToRegistration(ctx, registration)
                    }
                    null
                  },
          )
      if (ok) installed++
    }
    if (installed > 0) ctx.debug("registerLocationListener hooks=$installed")
  }

  private fun installRemoveUpdates(ctx: HookContext) {
    for (name in listOf("removeUpdates", "removeLocationUpdates")) {
      for ((index, method) in ctx.anyMethod(LocationManager::class.java, name).withIndex()) {
        val params = method.parameterTypes
        val listenerIndex =
            params.indexOfFirst { LocationListener::class.java.isAssignableFrom(it) }
        if (listenerIndex < 0) continue
        ctx.hook(
            method,
            "li.loc.$name#$index",
            hooker =
                hookerOf { chain ->
                  if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                  runCatching {
                    val listener = Loc.arg(chain, listenerIndex) as? LocationListener
                    if (listener != null) {
                      // 注意：不能用 removeAll { }（CopyOnWriteArrayList 的迭代器不支持 remove），
                      // 逐个 remove(element) 才是安全写法
                      for (registration in fallbackRegistrations.toList()) {
                        if (registration.listener === listener) {
                          fallbackRegistrations.remove(registration)
                        }
                      }
                    }
                  }
                  chain.proceed()
                },
        )
      }
    }
  }

  private class ListenerRegistration(
      val listener: LocationListener,
      val executor: Executor?,
      val handler: Handler?,
      val provider: String,
      val minTimeMs: Long,
  )

  private fun registerFallback(
      listener: LocationListener,
      executor: Executor?,
      handler: Handler?,
      provider: String,
      minTimeMs: Long,
  ): ListenerRegistration {
    val registration = ListenerRegistration(listener, executor, handler, provider, minTimeMs)
    fallbackRegistrations.add(registration)
    // 防御：App 可能反复注册（例如每次进页面都注册一次），限制表大小避免无限增长
    while (fallbackRegistrations.size > 64) {
      fallbackRegistrations.removeAt(0)
    }
    return registration
  }

  /**
   * 退化模式的定时投递：固定 1 Hz（不严格遵循 minTime / minDistance， 因为拿不到真实 provider 的“最近一次投递距离”状态，硬算反而更容易被识别）。
   * 真实回调无法在此路径下被吞掉，只能靠 transport Hook —— 两端都可用时才完全干净。
   */
  private fun startFallbackTicker(ctx: HookContext) {
    if (!fallbackTickerRunning.compareAndSet(false, true)) return
    val handler = Loc.mainHandler()
    if (handler == null) {
      fallbackTickerRunning.set(false)
      ctx.warn("主线程 Handler 不可用，requestLocationUpdates 兜底投递无法启动")
      return
    }
    val runnable =
        object : Runnable {
          override fun run() {
            val snapshot = fallbackRegistrations.toList()
            if (snapshot.isEmpty() || Loc.shouldSkip()) {
              fallbackTickerRunning.set(false)
              return
            }
            for (registration in snapshot) {
              runCatching { deliverToRegistration(ctx, registration) }
            }
            handler.postDelayed(this, 1000L)
          }
        }
    handler.postDelayed(runnable, 1000L)
  }

  private fun deliverToRegistration(ctx: HookContext, registration: ListenerRegistration) {
    val location = LocationFactory.build(Loc.fix(ctx.packageName), registration.provider)
    val listener = registration.listener
    val task = Runnable { runCatching { listener.onLocationChanged(location) } }
    val executor = registration.executor
    val handler = registration.handler ?: Loc.mainHandler()
    if (executor != null) {
      if (handler != null) handler.post { runCatching { executor.execute(task) } }
      else {
        runCatching { executor.execute(task) }
      }
    } else {
      if (handler != null) handler.post(task) else task.run()
    }
  }

  // -----------------------------------------------------------------------
  // 4. provider 查询
  // -----------------------------------------------------------------------

  private fun installProviderQueries(ctx: HookContext) {
    val manager = LocationManager::class.java

    // getProviders(boolean) / getProviders(Criteria, boolean)
    for ((index, method) in ctx.anyMethod(manager, "getProviders").withIndex()) {
      if (!List::class.java.isAssignableFrom(method.returnType)) continue
      ctx.hook(
          method,
          "li.loc.getProviders#$index",
          hooker =
              hookerOf { chain ->
                if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                val real = chain.proceed()
                val merged = ArrayList<String>()
                (real as? List<*>)?.forEach { value ->
                  val name = value as? String ?: return@forEach
                  if (!merged.contains(name)) merged.add(name)
                }
                for (provider in ALWAYS_PROVIDERS) {
                  if (!merged.contains(provider)) merged.add(provider)
                }
                merged
              },
      )
    }

    // isProviderEnabled(String) / hasProvider(String)
    for (name in listOf("isProviderEnabled", "hasProvider")) {
      for ((index, method) in ctx.anyMethod(manager, name).withIndex()) {
        val params = method.parameterTypes
        if (params.size != 1 || !String::class.java.isAssignableFrom(params[0])) continue
        ctx.hook(
            method,
            "li.loc.$name#$index",
            hooker =
                hookerOf { chain ->
                  if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                  val provider = Loc.arg(chain, 0) as? String
                  if (provider != null && isAlwaysEnabled(provider)) true else chain.proceed()
                },
        )
      }
    }

    // getBestProvider(Criteria, boolean)
    for ((index, method) in ctx.anyMethod(manager, "getBestProvider").withIndex()) {
      ctx.hook(
          method,
          "li.loc.getBestProvider#$index",
          hooker =
              hookerOf { chain ->
                if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                // 直接用 Criteria 判断太重且容易被“不允许 GPS”之类的参数带偏，
                // 统一回答 gps：请求 gps 的 App 会拿到合成值，请求 network 的也走同一套
                LocationManager.GPS_PROVIDER
              },
      )
    }

    // isLocationEnabled()
    for ((index, method) in ctx.anyMethod(manager, "isLocationEnabled").withIndex()) {
      if (method.parameterCount != 0) continue
      ctx.hook(
          method,
          "li.loc.isLocationEnabled#$index",
          hooker =
              hookerOf { chain ->
                if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                true
              },
      )
    }

    // 兼容：getProviders(Criteria, boolean) 为空时 App 会认为“没有任何 provider”
    ctx.debug("provider query hooks installed: ${ALWAYS_PROVIDERS.joinToString()}")
  }

  private fun isAlwaysEnabled(provider: String): Boolean {
    val name = provider.lowercase()
    return ALWAYS_PROVIDERS.any { it.equals(name, ignoreCase = true) } ||
        name == LocationManager.PASSIVE_PROVIDER ||
        name == LocationManager.FUSED_PROVIDER
  }

  // -----------------------------------------------------------------------
  // 5. Location 上的 mock 标记
  // -----------------------------------------------------------------------

  private fun installLocationFlags(ctx: HookContext) {
    val locationClass = Location::class.java

    // isMock() （API 31+）
    for ((index, method) in ctx.anyMethod(locationClass, "isMock").withIndex()) {
      if (method.parameterCount != 0) continue
      ctx.hook(
          method,
          "li.loc.isMock#$index",
          hooker =
              hookerOf { chain ->
                if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                false
              },
      )
    }

    // isFromMockProvider()（API 18 起，31 废弃但仍在用）
    for ((index, method) in ctx.anyMethod(locationClass, "isFromMockProvider").withIndex()) {
      if (method.parameterCount != 0) continue
      ctx.hook(
          method,
          "li.loc.isFromMock#$index",
          hooker =
              hookerOf { chain ->
                if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                false
              },
      )
    }

    // getExtras()：剥掉 mock 相关 key（clone 一份，避免把真实对象的 extras 改坏）
    for ((index, method) in ctx.anyMethod(locationClass, "getExtras").withIndex()) {
      if (method.parameterCount != 0) continue
      ctx.hook(
          method,
          "li.loc.getExtras#$index",
          hooker =
              hookerOf { chain ->
                if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                val result = chain.proceed()
                val extras = result as? Bundle ?: return@hookerOf result
                val cleaned = runCatching { stripMockExtras(extras) }.getOrNull()
                cleaned ?: extras
              },
      )
    }

    // 部分 ROM 的 Criteria 会读这个字段判断是否允许 mock，这里不再处理，记录一句便于排查
    ctx.debug("location flag hooks installed")
  }

  private fun stripMockExtras(extras: Bundle): Bundle? {
    var found = false
    val copy = Bundle(extras)
    for (key in MOCK_EXTRA_KEYS_LOCAL) {
      if (copy.containsKey(key)) {
        copy.remove(key)
        found = true
      }
    }
    return if (found) copy else null
  }

  private val MOCK_EXTRA_KEYS_LOCAL =
      arrayOf(
          "mockLocation",
          "mock_location",
          "isMock",
          "is_mock",
          "mock",
          "MOCK_LOCATION",
          "android.location.extra.IS_MOCK",
      )
}
