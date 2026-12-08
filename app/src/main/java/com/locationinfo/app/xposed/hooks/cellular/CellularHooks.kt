package com.locationinfo.app.xposed.hooks.cellular

import android.os.Handler
import android.os.Looper
import android.telephony.CellInfo
import com.locationinfo.app.core.cellular.CellDatabase
import com.locationinfo.app.core.cellular.CellFactory
import com.locationinfo.app.core.cellular.TowerMatcher
import com.locationinfo.app.core.cellular.mccMncString
import com.locationinfo.app.core.cellular.networkTypeConstant
import com.locationinfo.app.core.cellular.operatorLabel
import com.locationinfo.app.core.model.CellTower
import com.locationinfo.app.core.model.CellularProfile
import com.locationinfo.app.core.model.RadioType
import com.locationinfo.app.core.model.SimFeature
import com.locationinfo.app.core.route.Jitter
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.ModuleState
import com.locationinfo.app.xposed.util.Reflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.Executor

/**
 * 基站（Cell Tower）模拟 Hook。
 *
 * 生效条件统一为：`cellular.enabled && isPlaying() && isTargetProcess()`， 每个 Hook 的第一行就判断，不生效时直接
 * `chain.proceed()` 放行走真实实现。
 *
 * 覆盖范围（除最后一项，全部挂在 `android.telephony.TelephonyManager` 上）：
 * - `getAllCellInfo()` → 合成 `List<CellInfo>`（服务小区 registered=true）
 * - `requestCellInfoUpdate(…)` → 主动用 `CellInfoCallback.onCellInfo(…)` 投递合成数据 （`getCellInfoUpdate`
 *   等历史 / 隐藏重载一并尝试，方法名存在才 hook）
 * - `getCellLocation()` → 合成 `GsmCellLocation`
 * - `getSignalStrength()` → 合成 `SignalStrength`（拿不到隐藏构造时退回真实对象）
 * - `SignalStrength.getLevel/getDbm/…` → getter 兜底，保证上面退回真实对象时数值仍是合成的
 * - `getNeighboringCellInfo()` → 空列表（Android 12 起该方法已从 SDK 移除）
 * - `getNetworkType()/getDataNetworkType()/getVoiceNetworkType()` → 模板对应常量
 * - `getNetworkOperator()/getSimOperator()` → `mcc+mnc`
 * - `getNetworkOperatorName()/getSimOperatorName()` → 模板运营商名称
 *
 * 数据来源（见 [currentProfile]）：
 * 1. `cellular.followLocation && cellular.useDatabase` 时，用基站数据库 + 当前位置动态匹配最近的小区，
 *    所以「沿路线走」时服务小区会跟着变、信号也会随距离变化；
 * 2. 否则用 `config.activeCellularProfile(ModuleState.packageName)` 这个固定模板（信号仍按到当前位置的距离修正）。
 */
object CellularHooks {

  private const val TELEPHONY_MANAGER = "android.telephony.TelephonyManager"

  /** 合成结果缓存时长：部分 SDK 一秒内会轮询很多次 getAllCellInfo，反射构造没必要重复做。 */
  private const val CACHE_TTL_MS = 500L

  private val jitter = Jitter(System.nanoTime())

  private val mainHandler: Handler? by lazy {
    try {
      Handler(Looper.getMainLooper())
    } catch (t: Throwable) {
      null
    }
  }

  // 单条缓存（Hook 可能被多个线程调用，整体加锁）
  private var cacheKey: String = ""
  private var cachedInfos: List<CellInfo> = emptyList()
  private var cachedAt: Long = 0L

  private val CELL_INFO_UPDATE_METHODS =
      listOf("requestCellInfoUpdate", "getCellInfoUpdate", "requestCellInfoUpdateWithWorkSource")

  private val NETWORK_TYPE_METHODS =
      listOf("getNetworkType", "getDataNetworkType", "getVoiceNetworkType")

  // -----------------------------------------------------------------------
  // 安装
  // -----------------------------------------------------------------------

  fun install(ctx: HookContext) {
    try {
      ctx.ensureHiddenApi()
    } catch (t: Throwable) {
      ctx.warn("hidden api 豁免失败，CellInfo 反射构造可能被拦截", t)
    }
    installSafely(ctx, "getAllCellInfo") { installCellInfo(ctx) }
    installSafely(ctx, "requestCellInfoUpdate") { installCellInfoUpdate(ctx) }
    installSafely(ctx, "getCellLocation") { installCellLocation(ctx) }
    installSafely(ctx, "getSignalStrength") { installSignalStrength(ctx) }
    installSafely(ctx, "SignalStrength getters") { installSignalStrengthGetters(ctx) }
    installSafely(ctx, "getNeighboringCellInfo") { installNeighboringCellInfo(ctx) }
    installSafely(ctx, "networkType") { installNetworkType(ctx) }
    installSafely(ctx, "operator") { installOperator(ctx) }
    ctx.log(
        "CellularHooks 安装完成：pkg=${ctx.packageName} " +
            "enabled=${ModuleState.config.cellular.enabled} " +
            "profile=${ModuleState.config.activeCellularProfile(ModuleState.packageName)?.name ?: "无"}"
    )
  }

  private inline fun installSafely(ctx: HookContext, name: String, block: () -> Unit) {
    try {
      block()
    } catch (t: Throwable) {
      ctx.warn("安装 $name Hook 失败", t)
    }
  }

  // -----------------------------------------------------------------------
  // 生效条件 / 数据来源
  // -----------------------------------------------------------------------

  private fun active(): Boolean =
      try {
        ModuleState.featureEnabled(SimFeature.CELLULAR)
      } catch (t: Throwable) {
        // 状态读不到时选择「不介入」，让目标应用走真实逻辑
        false
      }

  /** 当前应该上报的模板。 数据库模式会按当前位置重新挑服务小区，所以每次都要重算（由 [syntheticCellInfos] 的缓存兜住频率）。 */
  private fun currentProfile(): CellularProfile? {
    val config = ModuleState.config
    val cellular = config.cellular
    if (!cellular.enabled) return null

    if (cellular.followLocation && cellular.useDatabase) {
      val towers = CellDatabase.databaseTowers(config.cellularProfiles, cellular.databaseId)
      if (towers.isNotEmpty()) {
        val amplitude = if (cellular.signalJitter) 2 else 0
        val dynamic =
            TowerMatcher.syntheticProfileFromDatabase(
                towers = towers,
                point = ModuleState.pointFor(),
                jitter = jitter,
                jitterAmplitude = amplitude,
            )
        if (dynamic != null) return dynamic
      }
    }
    return config.activeCellularProfile(ModuleState.packageName)
  }

  private fun servingTower(): CellTower? = currentProfile()?.serving

  // -----------------------------------------------------------------------
  // getAllCellInfo
  // -----------------------------------------------------------------------

  private fun installCellInfo(ctx: HookContext) {
    val installed =
        ctx.hookByName(TELEPHONY_MANAGER, "getAllCellInfo", "cell.getAllCellInfo") {
            chain: XposedInterface.Chain ->
          val infos = if (active()) syntheticCellInfos() else null
          if (infos == null) chain.proceed() else infos
        }
    if (!installed) ctx.warn("未找到 TelephonyManager.getAllCellInfo")
  }

  /** 合成 `List<CellInfo>`；模板缺失或构造失败返回 null（调用方放行真实值）。 */
  @Synchronized
  private fun syntheticCellInfos(): List<CellInfo>? {
    val profile = currentProfile() ?: return null
    val point = ModuleState.pointFor()
    val cellular = ModuleState.config.cellular
    val amplitude = if (cellular.signalJitter) 2 else 0

    val key = buildString {
      append(profile.id).append('|')
      append(profile.serving.key()).append('|')
      append(profile.neighbors.size).append('|')
      append(ModuleState.tick.timestamp).append('|')
      append(point.latitude).append(',').append(point.longitude).append('|')
      append(amplitude)
    }
    val now = elapsedRealtime()
    val age = now - cachedAt
    if (key == cacheKey && age in 0..CACHE_TTL_MS && cachedInfos.isNotEmpty()) {
      // 返回副本：调用方可能对列表做排序 / 删除
      return ArrayList(cachedInfos)
    }

    val built =
        try {
          CellFactory.buildCellInfos(profile, point, jitter, amplitude)
        } catch (t: Throwable) {
          null
        } ?: return null
    if (built.isEmpty()) return null

    cacheKey = key
    cachedInfos = built
    cachedAt = now
    return ArrayList(built)
  }

  // -----------------------------------------------------------------------
  // requestCellInfoUpdate / getCellInfoUpdate
  // -----------------------------------------------------------------------

  private fun installCellInfoUpdate(ctx: HookContext) {
    var installed = 0
    for (name in CELL_INFO_UPDATE_METHODS) {
      val ok =
          ctx.hookByName(TELEPHONY_MANAGER, name, "cell.$name") { chain: XposedInterface.Chain ->
            onCellInfoRequest(chain)
          }
      if (ok) installed++
    }
    if (installed == 0) ctx.debug("未找到 requestCellInfoUpdate / getCellInfoUpdate")
  }

  /**
   * 主动投递：`CellInfoCallback` 是抽象类，官方签名是 `onCellInfo(List<CellInfo>)` （部分文档写作 `onCellInfo(int,
   * List)`，两种都试着调，见 [invokeOnCellInfo]）。
   */
  private fun onCellInfoRequest(chain: XposedInterface.Chain): Any? {
    if (!active()) return chain.proceed()
    val infos = syntheticCellInfos() ?: return chain.proceed()

    val args: List<Any?> =
        try {
          chain.args.toList()
        } catch (t: Throwable) {
          return chain.proceed()
        }
    val callback = args.firstOrNull { isCellInfoCallback(it) } ?: return chain.proceed()
    deliverCellInfo(callback, infos, args)
    // void 方法：返回 null 表示「已处理完、不再走真实实现」，
    // 否则真实调制解调器稍后还会回调一次，应用会看到两次结果。
    return null
  }

  private fun isCellInfoCallback(value: Any?): Boolean {
    if (value == null) return false
    return try {
      val clazz = Class.forName("android.telephony.TelephonyManager\$CellInfoCallback")
      clazz.isInstance(value)
    } catch (t: Throwable) {
      value.javaClass.name.contains("CellInfoCallback")
    }
  }

  /** 按调用方给的 Executor 异步回调；没有 Executor 就走主线程，避免同步重入。 */
  private fun deliverCellInfo(callback: Any, infos: List<CellInfo>, args: List<Any?>) {
    val action = Runnable { invokeOnCellInfo(callback, infos) }
    val executor = args.firstOrNull { it is Executor } as? Executor
    if (executor != null) {
      val ok =
          try {
            executor.execute(action)
            true
          } catch (t: Throwable) {
            false
          }
      if (ok) return
    }
    val handler = mainHandler
    if (handler != null) {
      val posted =
          try {
            handler.post(action)
          } catch (t: Throwable) {
            false
          }
      if (posted) return
    }
    action.run()
  }

  private fun invokeOnCellInfo(callback: Any, infos: List<CellInfo>) {
    val methods: List<Method> =
        try {
          Reflect.allMethods(callback.javaClass)
        } catch (t: Throwable) {
          emptyList()
        }
    // 先按官方签名 onCellInfo(List) 调，再按 onCellInfo(int, List) 试
    for (method in methods.filter { it.name == "onCellInfo" }.sortedBy { it.parameterCount }) {
      val ok =
          try {
            method.isAccessible = true
            // 已知两个重载；其它参数个数的重载不调用（保持原来的行为），不写 `else -> null` 这种无用表达式
            val arity = method.parameterCount
            if (arity == 1) {
              method.invoke(callback, infos)
            } else if (arity == 2) {
              method.invoke(callback, 0, infos)
            }
            true
          } catch (t: Throwable) {
            false
          }
      if (ok) return
    }
  }

  // -----------------------------------------------------------------------
  // getCellLocation
  // -----------------------------------------------------------------------

  private fun installCellLocation(ctx: HookContext) {
    val installed =
        ctx.hookByName(TELEPHONY_MANAGER, "getCellLocation", "cell.getCellLocation") {
            chain: XposedInterface.Chain ->
          val tower = if (active()) servingTower() else null
          val location = if (tower == null) null else CellFactory.buildCellLocation(tower)
          if (location == null) chain.proceed() else location
        }
    if (!installed) ctx.warn("未找到 TelephonyManager.getCellLocation")
  }

  // -----------------------------------------------------------------------
  // getSignalStrength
  // -----------------------------------------------------------------------

  private fun installSignalStrength(ctx: HookContext) {
    val installed =
        ctx.hookByName(TELEPHONY_MANAGER, "getSignalStrength", "cell.getSignalStrength") {
            chain: XposedInterface.Chain ->
          val tower = if (active()) servingTower() else null
          val synthetic = if (tower == null) null else CellFactory.buildSignalStrengthValue(tower)
          if (synthetic == null) chain.proceed() else synthetic
        }
    if (!installed) ctx.warn("未找到 TelephonyManager.getSignalStrength")
  }

  /**
   * `SignalStrength` 的 getter 兜底。
   *
   * `getSignalStrength()` 在部分 ROM 上构造不出 `SignalStrength`（隐藏构造被拦）， 此时会返回真实对象；把 getter
   * 一起接管，应用读到的数值仍然是合成的。
   */
  private fun installSignalStrengthGetters(ctx: HookContext) {
    val clazz = ctx.clazz("android.telephony.SignalStrength")
    if (clazz == null) {
      ctx.debug("未找到 android.telephony.SignalStrength")
      return
    }
    val simpleGetters: List<Pair<String, (CellTower) -> Any?>> =
        listOf(
            "getLevel" to { tower -> tower.level },
            "getDbm" to { tower -> tower.dbm },
            "getGsmSignalStrength" to { tower -> tower.asu.coerceIn(0, 99) },
            "isGsm" to { tower -> tower.type == RadioType.GSM },
        )
    var hooked = 0
    for ((name, producer) in simpleGetters) {
      for (method in ctx.anyMethod(clazz, name)) {
        val ok =
            ctx.hook(method, "cell.signalStrength.$name") { chain: XposedInterface.Chain ->
              val tower = if (active()) servingTower() else null
              if (tower == null) chain.proceed() else producer(tower)
            }
        if (ok) hooked++
      }
    }
    // getCellSignalStrengths() / getCellSignalStrengths(Class<T>) 单独处理：
    // 带 Class 参数的版本要判断类型是否匹配，否则调用方的泛型强转会炸
    for (method in ctx.anyMethod(clazz, "getCellSignalStrengths")) {
      val withClassArg = method.parameterCount == 1
      val ok =
          ctx.hook(method, "cell.signalStrength.getCellSignalStrengths") {
              chain: XposedInterface.Chain ->
            val tower = if (active()) servingTower() else null
            val built = if (tower == null) null else CellFactory.buildSignalStrength(tower)
            when {
              built == null -> chain.proceed()
              !withClassArg -> listOf(built)
              else -> {
                val requested: Class<*>? =
                    try {
                      chain.args.getOrNull(0) as? Class<*>
                    } catch (t: Throwable) {
                      null
                    }
                if (requested == null || requested.isInstance(built)) listOf(built)
                else emptyList<Any>()
              }
            }
          }
      if (ok) hooked++
    }
    if (hooked > 0) ctx.log("SignalStrength getter 已接管 $hooked 个")
  }

  // -----------------------------------------------------------------------
  // getNeighboringCellInfo
  // -----------------------------------------------------------------------

  private fun installNeighboringCellInfo(ctx: HookContext) {
    // Android 12(API 31) 起已从 SDK 移除；存在才 hook（返回类型是 List，交给反射调用即可）
    val installed =
        ctx.hookByName(
            TELEPHONY_MANAGER,
            "getNeighboringCellInfo",
            "cell.getNeighboringCellInfo",
        ) { chain: XposedInterface.Chain ->
          if (!active()) chain.proceed() else emptyList<Any>()
        }
    if (!installed) ctx.debug("getNeighboringCellInfo 不存在（Android 12+ 已移除）")
  }

  // -----------------------------------------------------------------------
  // 网络制式 / 运营商
  // -----------------------------------------------------------------------

  private fun installNetworkType(ctx: HookContext) {
    for (name in NETWORK_TYPE_METHODS) {
      val installed =
          ctx.hookByName(TELEPHONY_MANAGER, name, "cell.$name") { chain: XposedInterface.Chain ->
            val profile = if (active()) currentProfile() else null
            if (profile == null) {
              chain.proceed()
            } else {
              networkTypeConstant(RadioType.fromName(profile.networkType))
            }
          }
      if (!installed) ctx.debug("未找到 TelephonyManager.$name")
    }
  }

  private fun installOperator(ctx: HookContext) {
    // 字符串 getter 统一处理：返回值随模板即时变化
    val getters: List<Pair<String, (CellularProfile) -> String>> =
        listOf(
            "getNetworkOperator" to
                { profile ->
                  mccMncString(profile.serving.mcc, profile.serving.mnc)
                },
            "getSimOperator" to
                { profile ->
                  profile.simOperator.ifBlank {
                    mccMncString(profile.serving.mcc, profile.serving.mnc)
                  }
                },
            "getNetworkOperatorName" to { profile -> operatorLabel(profile.serving) },
            "getSimOperatorName" to { profile -> operatorLabel(profile.serving) },
        )
    for ((name, producer) in getters) {
      val installed =
          ctx.hookByName(TELEPHONY_MANAGER, name, "cell.$name") { chain: XposedInterface.Chain ->
            val profile = if (active()) currentProfile() else null
            if (profile == null) chain.proceed() else producer(profile)
          }
      if (!installed) ctx.debug("未找到 TelephonyManager.$name")
    }
  }

  private fun elapsedRealtime(): Long =
      try {
        android.os.SystemClock.elapsedRealtime()
      } catch (t: Throwable) {
        System.currentTimeMillis()
      }
}
