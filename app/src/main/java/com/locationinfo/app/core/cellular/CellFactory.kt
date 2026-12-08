@file:Suppress("DEPRECATION") // 要模拟的正是系统已废弃、但目标应用仍在读的那套 API

package com.locationinfo.app.core.cellular

import android.telephony.CellInfo
import android.telephony.CellLocation
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.CellTower
import com.locationinfo.app.core.model.CellularProfile
import com.locationinfo.app.core.model.RadioType
import com.locationinfo.app.core.route.Jitter
import com.locationinfo.app.xposed.util.Reflect
import com.locationinfo.app.xposed.util.XLog
import java.util.Collections

/**
 * 把模板（[CellularProfile] / [CellTower]）反射构造成框架对象。
 *
 * ## 为什么全部走反射
 * `CellIdentityLte(int, int, int, int, int)`、`CellSignalStrengthLte(int, int, int, int, int, int)`
 * 这些构造器在 SDK 里是 `@hide`，直接 `new` 会编译失败；而 `CellInfoLte()` 又是包私有。 唯一可行的办法是 `Class.forName` +
 * `declaredConstructors` + `setAccessible`， 这也是各类「基站模拟」模块的通用做法。
 *
 * ## 构造策略（按优先级）
 * 1. `CellInfoXxx`：先试**无参构造** + 反射写 `mCellIdentityXxx` / `mCellSignalStrengthXxx` （AOSP 从 Android 5
 *    到 16 都是这个字段结构，最稳）；失败再试 `(CellIdentity, CellSignalStrength)` 两参构造。
 * 2. `CellIdentityXxx`：把 `declaredConstructors` 按参数个数**从多到少**排序逐个试， 参数按类型顺序填充（int / long / String /
 *    int[]）。因为 AOSP 的构造签名是 「尾部不断追加字段」演进的，取能成功的最长签名就意味着拿到了最完整的信息。 构造完再读一次
 *    `getCi()/getCid()/getPci()` 校验，防止参数错位。
 * 3. `CellSignalStrengthXxx`：先试无参构造 + 写 `mRsrp` / `mRssi` / `mRscp` / `mSsRsrp` 等字段，失败再退回「按 int
 *    参数顺序」构造。
 *
 * ## 失败处理
 * 任何一步失败都只记一次日志并让该制式/该小区返回 null（调用方跳过），绝不抛异常。
 */
object CellFactory {

  private const val TAG = "CellFactory"

  /** 一个模板最多输出多少个邻区（多出来的直接忽略）。 */
  const val MAX_NEIGHBORS: Int = TowerMatcher.MAX_NEIGHBORS

  /** 反射得到的 Class 缓存：`Class.forName` 有锁竞争，Hook 高频调用时必须缓存。 */
  private val classCache = HashMap<String, Class<*>?>()

  /** 已经记录过的失败点，避免 1Hz 刷日志。 */
  private val warned: MutableSet<String> = Collections.synchronizedSet(HashSet<String>())

  // -----------------------------------------------------------------------
  // 公共 API
  // -----------------------------------------------------------------------

  /**
   * 把模板转成 `List<CellInfo>`：第一条是服务小区（`registered = true`），其余是邻区。
   *
   * @param fix 当前模拟位置，用来按距离重新计算信号（模板里的 dbm 只作为无坐标时的兜底）
   * @param jitterAmplitude 信号抖动幅度，0 表示不抖动（对应 `cellular.signalJitter = false`）
   */
  fun buildCellInfos(
      profile: CellularProfile,
      fix: GeoPoint,
      jitter: Jitter,
      jitterAmplitude: Int = 2,
  ): List<CellInfo> {
    val out = ArrayList<CellInfo>(1 + minOf(profile.neighbors.size, MAX_NEIGHBORS))
    buildCellInfo(profile.serving, fix, jitter, jitterAmplitude, registered = true)?.let {
      out += it
    }
    var neighbors = 0
    for (tower in profile.neighbors) {
      if (neighbors >= MAX_NEIGHBORS) break
      val info = buildCellInfo(tower, fix, jitter, jitterAmplitude, registered = false) ?: continue
      out += info
      neighbors++
    }
    return out
  }

  /**
   * 构造一个 `CellSignalStrengthXxx`（`android.telephony.CellSignalStrength` 的子类实例）。 单独暴露是因为
   * `SignalStrength` 内部持有这些对象，`getSignalStrength()` Hook 需要它。
   */
  fun buildSignalStrength(tower: CellTower): Any? =
      when (tower.type) {
        RadioType.LTE -> buildLteSignalStrength(tower)
        RadioType.GSM -> buildGsmSignalStrength(tower)
        RadioType.WCDMA -> buildWcdmaSignalStrength(tower)
        RadioType.NR -> buildNrSignalStrength(tower)
      }

  /**
   * 构造 `android.telephony.SignalStrength`（`getSignalStrength()` 的返回类型）。
   *
   * `SignalStrength()` 在 SDK 里也是 `@hide`；拿不到构造时返回 null， 由调用方退回真实值 —— 此时 `SignalStrength` 的 getter
   * Hook 仍然会把数值改成合成的。
   */
  fun buildSignalStrengthValue(tower: CellTower): Any? {
    val inner = buildSignalStrength(tower) ?: return null
    val clazz = frameworkClass("android.telephony.SignalStrength") ?: return null
    val wrapper = Reflect.newReflectiveInstance(clazz)
    if (wrapper == null) {
      warnOnce(
          "SignalStrength#ctor",
          "SignalStrength 没有可用构造（隐藏 API），getSignalStrength() 退回真实对象，仅由 getter Hook 修正数值",
      )
      return null
    }
    val field = SIGNAL_STRENGTH_FIELDS[tower.type] ?: return null
    if (!Reflect.setField(wrapper, field, inner)) {
      warnOnce("SignalStrength#$field", "SignalStrength.$field 写入失败，getSignalStrength() 退回真实对象")
      return null
    }
    // 时间戳字段在 Android 12+ 才有，写不进去无所谓
    Reflect.setField(wrapper, "mTimestampMillis", System.currentTimeMillis())
    return wrapper
  }

  /**
   * 构造 `android.telephony.gsm.GsmCellLocation`（`getCellLocation()` 的返回类型）。
   *
   * `setLac(int)` / `setCid(int)` 是 `@hide`，Android 14 起才有公开的 `setLacAndCid`； 两种都试，写完用
   * `getLac()/getCid()` 校验，校验不通过就返回 null（宁可给真实值）。
   */
  fun buildCellLocation(tower: CellTower): CellLocation? {
    val clazz = frameworkClass("android.telephony.gsm.GsmCellLocation") ?: return null
    val location = Reflect.newReflectiveInstance(clazz) as? CellLocation ?: return null
    val lac = tower.area
    val cid = tower.cellId

    Reflect.callByName(location, "setLacAndCid", lac, cid)
    if (!locationMatches(location, lac, cid)) {
      Reflect.callByName(location, "setLac", lac)
      Reflect.callByName(location, "setCid", cid)
    }
    if (!locationMatches(location, lac, cid)) {
      warnOnce("GsmCellLocation#set", "GsmCellLocation 的 setLac/setCid 不可用，getCellLocation() 退回真实值")
      return null
    }
    // WCDMA 的 PSC 会填到 GsmCellLocation.psc 里（历史原因，两者共用一个类）
    if (tower.type == RadioType.WCDMA) {
      Reflect.callByName(location, "setPsc", tower.pci)
    }
    return location
  }

  // -----------------------------------------------------------------------
  // CellInfo
  // -----------------------------------------------------------------------

  private class ClassNames(
      val cellInfo: String,
      val identity: String,
      val signal: String,
      val identityField: String,
      val signalField: String,
  )

  private val CLASS_NAMES: Map<RadioType, ClassNames> =
      mapOf(
          RadioType.LTE to
              ClassNames(
                  "android.telephony.CellInfoLte",
                  "android.telephony.CellIdentityLte",
                  "android.telephony.CellSignalStrengthLte",
                  "mCellIdentityLte",
                  "mCellSignalStrengthLte",
              ),
          RadioType.GSM to
              ClassNames(
                  "android.telephony.CellInfoGsm",
                  "android.telephony.CellIdentityGsm",
                  "android.telephony.CellSignalStrengthGsm",
                  "mCellIdentityGsm",
                  "mCellSignalStrengthGsm",
              ),
          RadioType.WCDMA to
              ClassNames(
                  "android.telephony.CellInfoWcdma",
                  "android.telephony.CellIdentityWcdma",
                  "android.telephony.CellSignalStrengthWcdma",
                  "mCellIdentityWcdma",
                  "mCellSignalStrengthWcdma",
              ),
          RadioType.NR to
              ClassNames(
                  "android.telephony.CellInfoNr",
                  "android.telephony.CellIdentityNr",
                  "android.telephony.CellSignalStrengthNr",
                  "mCellIdentityNr",
                  "mCellSignalStrengthNr",
              ),
      )

  private val SIGNAL_STRENGTH_FIELDS: Map<RadioType, String> =
      mapOf(
          RadioType.LTE to "mLteSignalStrength",
          RadioType.GSM to "mGsmSignalStrength",
          RadioType.WCDMA to "mWcdmaSignalStrength",
          RadioType.NR to "mNrSignalStrength",
      )

  private fun buildCellInfo(
      tower: CellTower,
      fix: GeoPoint,
      jitter: Jitter,
      jitterAmplitude: Int,
      registered: Boolean,
  ): CellInfo? {
    val names = CLASS_NAMES[tower.type] ?: return null
    val snapshot = snapshotOf(tower, fix, jitter, jitterAmplitude, registered)

    val infoClass =
        frameworkClass(names.cellInfo) ?: return skip(tower.type, "找不到 ${names.cellInfo}")
    val identity =
        buildIdentity(snapshot, names) ?: return skip(tower.type, "${names.identity} 构造失败")
    val signal = buildSignalStrength(snapshot) ?: return skip(tower.type, "${names.signal} 构造失败")
    val info =
        instantiateCellInfo(infoClass, identity, signal, names)
            ?: run {
              skip(tower.type, "${names.cellInfo} 实例化失败")
              return null
            }

    // 父类 android.telephony.CellInfo 的私有字段
    Reflect.setField(info, "mRegistered", registered)
    Reflect.setField(info, "mTimeStamp", elapsedRealtimeNanos())
    // Android 12+ 的连接状态字段，写不进去不影响
    Reflect.setField(info, "mCellConnectionStatus", 0)
    return info
  }

  /** 计算当前时刻该小区的信号，得到一个「快照」副本。 */
  private fun snapshotOf(
      tower: CellTower,
      fix: GeoPoint,
      jitter: Jitter,
      jitterAmplitude: Int,
      registered: Boolean,
  ): CellTower {
    val dbm = TowerMatcher.signalFor(tower, fix, jitter, jitterAmplitude)
    return tower.copy(
        dbm = dbm,
        level = TowerMatcher.levelForDbm(dbm),
        asu = TowerMatcher.asuForDbm(dbm),
        registered = registered,
    )
  }

  /**
   * 实例化 `CellInfoXxx`：先无参构造 + 写字段，再退到两参构造。 两个字段必须都写成功才算成功，否则应用读 `getCellIdentity()` 会拿到 null 并 NPE。
   */
  private fun instantiateCellInfo(
      infoClass: Class<*>,
      identity: Any,
      signal: Any,
      names: ClassNames,
  ): CellInfo? {
    val byDefault = Reflect.newReflectiveInstance(infoClass) as? CellInfo
    if (byDefault != null) {
      val identityOk = Reflect.setField(byDefault, names.identityField, identity)
      val signalOk = Reflect.setField(byDefault, names.signalField, signal)
      if (identityOk && signalOk) return byDefault
    }
    val ctors =
        try {
          infoClass.declaredConstructors
        } catch (t: Throwable) {
          return null
        }
    for (ctor in ctors) {
      if (ctor.parameterCount != 2) continue
      val created =
          try {
            ctor.isAccessible = true
            ctor.newInstance(identity, signal)
          } catch (t: Throwable) {
            null
          }
      if (created is CellInfo) return created
    }
    return null
  }

  // -----------------------------------------------------------------------
  // CellIdentityXxx
  // -----------------------------------------------------------------------

  private fun buildIdentity(tower: CellTower, names: ClassNames): Any? {
    val clazz = frameworkClass(names.identity) ?: return null
    val ctors =
        try {
          clazz.declaredConstructors
        } catch (t: Throwable) {
          return null
        }
    // 从参数最多的签名开始试：AOSP 是「尾部追加字段」式演进，
    // 最长签名能同时带上 mcc/mnc 字符串、earfcn、band、nci。
    val candidates =
        ctors
            .filter { it.parameterCount > 0 && isFillable(it.parameterTypes) }
            .sortedByDescending { it.parameterCount }

    for (ctor in candidates) {
      val intCount = ctor.parameterTypes.count { it == Integer.TYPE }
      val args =
          fillArgs(
              types = ctor.parameterTypes,
              ints = intValues(tower, intCount),
              longs = longValues(tower),
              strings = stringValues(tower),
              bands = bandsOf(tower),
          ) ?: continue
      val instance =
          try {
            ctor.isAccessible = true
            ctor.newInstance(*args)
          } catch (t: Throwable) {
            null
          } ?: continue
      if (verifyIdentity(instance, tower)) return instance
    }
    return null
  }

  /** 参数类型只允许 int / long / String / int[]（Parcel 之类直接跳过）。 */
  private fun isFillable(types: Array<Class<*>>): Boolean =
      types.all {
        it == Integer.TYPE ||
            it == java.lang.Long.TYPE ||
            it == String::class.java ||
            it == IntArray::class.java
      }

  private fun fillArgs(
      types: Array<Class<*>>,
      ints: List<Int>,
      longs: List<Long>,
      strings: List<String>,
      bands: IntArray,
  ): Array<Any?>? {
    var intIndex = 0
    var longIndex = 0
    var stringIndex = 0
    val args = arrayOfNulls<Any?>(types.size)
    for (index in types.indices) {
      when (types[index]) {
        Integer.TYPE -> args[index] = ints.getOrElse(intIndex++) { 0 }
        java.lang.Long.TYPE -> args[index] = longs.getOrElse(longIndex++) { 0L }
        String::class.java -> args[index] = strings.getOrElse(stringIndex++) { "" }
        IntArray::class.java -> args[index] = bands
        else -> return null
      }
    }
    return args
  }

  /**
   * int 参数的语义顺序（来自 AOSP，各制式不同）：
   * - LTE：mcc, mnc, ci, pci, tac, earfcn, bandwidth, nci
   * - GSM：mcc, mnc, lac, cid, arfcn, bsic（老签名只有 lac, cid[, arfcn, bsic]）
   * - WCDMA：mcc, mnc, lac, cid, psc, uarfcn（老签名只有 lac, cid, psc, uarfcn）
   * - NR：pci, tac, nrArfcn（mcc/mnc 是 String，nci 是 long）
   */
  private fun intValues(tower: CellTower, intCount: Int): List<Int> =
      when (tower.type) {
        RadioType.LTE ->
            listOf(
                tower.mcc,
                tower.mnc,
                tower.cellId,
                tower.pci,
                tower.area,
                tower.arfcn,
                tower.band,
                tower.cellId,
            )

        RadioType.GSM ->
            if (intCount >= 6) {
              listOf(tower.mcc, tower.mnc, tower.area, tower.cellId, tower.arfcn, tower.pci)
            } else {
              listOf(tower.area, tower.cellId, tower.arfcn, tower.pci)
            }

        RadioType.WCDMA ->
            if (intCount >= 6) {
              listOf(tower.mcc, tower.mnc, tower.area, tower.cellId, tower.pci, tower.arfcn)
            } else {
              listOf(tower.area, tower.cellId, tower.pci, tower.arfcn)
            }

        RadioType.NR -> listOf(tower.pci, tower.area, tower.arfcn)
      }

  /** 只有 NR 的 nci 是 long（36 bit，CellTower.cellId 是 Int，由 UI 侧截断）。 */
  private fun longValues(tower: CellTower): List<Long> =
      if (tower.type == RadioType.NR) listOf(tower.cellId.toLong()) else emptyList()

  /** 字符串参数：mccStr, mncStr, alphaLong, alphaShort。 */
  private fun stringValues(tower: CellTower): List<String> =
      listOf(
          tower.mcc.coerceAtLeast(0).toString().padStart(3, '0'),
          tower.mnc.coerceAtLeast(0).toString().padStart(2, '0'),
          tower.operatorName,
          "",
      )

  private fun bandsOf(tower: CellTower): IntArray =
      if (tower.band > 0) intArrayOf(tower.band) else IntArray(0)

  /** 构造完成后校验一次，防止「参数顺序猜错」导致 ci/pci 对不上。 拿不到 getter 时一律放行（老版本可能没有对应字段）。 */
  private fun verifyIdentity(instance: Any, tower: CellTower): Boolean {
    val getter =
        when (tower.type) {
          RadioType.LTE -> "getCi"
          RadioType.GSM,
          RadioType.WCDMA -> "getCid"
          RadioType.NR -> "getPci"
        }
    val expected = if (tower.type == RadioType.NR) tower.pci else tower.cellId
    if (expected == 0) return true
    val actual = Reflect.callByName(instance, getter) as? Int ?: return true
    return actual == expected || actual == 0
  }

  // -----------------------------------------------------------------------
  // CellSignalStrengthXxx
  // -----------------------------------------------------------------------

  private fun buildLteSignalStrength(tower: CellTower): Any? {
    val clazz = frameworkClass("android.telephony.CellSignalStrengthLte") ?: return null
    val rssi = (tower.dbm + 25).coerceIn(-113, -51)
    val instance = Reflect.newReflectiveInstance(clazz)
    if (instance != null) {
      val dbmOk = setAnyField(instance, arrayOf("mRsrp"), tower.dbm)
      Reflect.setField(instance, "mRssi", rssi)
      Reflect.setField(instance, "mRsrq", -10)
      Reflect.setField(instance, "mRssnr", 15)
      Reflect.setField(instance, "mCqi", 12)
      Reflect.setField(instance, "mTimingAdvance", tower.timingAdvance)
      Reflect.setField(instance, "mLevel", tower.level)
      if (dbmOk) return instance
    }
    // 退路：(rssi, rsrp, rsrq, rssnr, cqi, timingAdvance[, level[, parametersUseForLevel]])
    return constructSignalByInts(
        clazz,
        listOf(rssi, tower.dbm, -10, 15, 12, tower.timingAdvance, tower.level, 0),
    )
  }

  private fun buildGsmSignalStrength(tower: CellTower): Any? {
    val clazz = frameworkClass("android.telephony.CellSignalStrengthGsm") ?: return null
    val instance = Reflect.newReflectiveInstance(clazz)
    if (instance != null) {
      val dbmOk = setAnyField(instance, arrayOf("mRssi"), tower.dbm)
      Reflect.setField(instance, "mBitErrorRate", 0)
      Reflect.setField(instance, "mTimingAdvance", tower.timingAdvance)
      Reflect.setField(instance, "mLevel", tower.level)
      if (dbmOk) return instance
    }
    // 退路：(rssi, bitErrorRate[, timingAdvance[, level]])
    return constructSignalByInts(clazz, listOf(tower.dbm, 0, tower.timingAdvance, tower.level))
  }

  private fun buildWcdmaSignalStrength(tower: CellTower): Any? {
    val clazz = frameworkClass("android.telephony.CellSignalStrengthWcdma") ?: return null
    val instance = Reflect.newReflectiveInstance(clazz)
    if (instance != null) {
      val dbmOk = setAnyField(instance, arrayOf("mRscp"), tower.dbm)
      setAnyField(instance, arrayOf("mEcno", "mEcNo"), -5)
      Reflect.setField(instance, "mLevel", tower.level)
      if (dbmOk) return instance
    }
    // 退路：(rscp, ecno[, level])
    return constructSignalByInts(clazz, listOf(tower.dbm, -5, tower.level))
  }

  private fun buildNrSignalStrength(tower: CellTower): Any? {
    val clazz = frameworkClass("android.telephony.CellSignalStrengthNr") ?: return null
    val instance = Reflect.newReflectiveInstance(clazz)
    if (instance != null) {
      val dbmOk = setAnyField(instance, arrayOf("mSsRsrp", "mCsiRsrp"), tower.dbm)
      setAnyField(instance, arrayOf("mSsRsrq", "mCsiRsrq"), -10)
      setAnyField(instance, arrayOf("mSsSinr", "mCsiSinr"), 15)
      Reflect.setField(instance, "mLevel", tower.level)
      if (dbmOk) return instance
    }
    // 退路：(csiRsrp, csiRsrq, csiSinr, ssRsrp, ssRsrq, ssSinr[, level])
    return constructSignalByInts(clazz, listOf(tower.dbm, -10, 15, tower.dbm, -10, 15, tower.level))
  }

  /** 尝试「全部是 int 参数」的构造器，按参数从多到少。 */
  private fun constructSignalByInts(clazz: Class<*>, ints: List<Int>): Any? {
    val ctors =
        try {
          clazz.declaredConstructors
        } catch (t: Throwable) {
          return null
        }
    for (ctor in ctors.sortedByDescending { it.parameterCount }) {
      if (ctor.parameterCount == 0) continue
      if (ctor.parameterCount > ints.size) continue
      if (!ctor.parameterTypes.all { it == Integer.TYPE }) continue
      val args = Array<Any>(ctor.parameterCount) { ints[it] }
      val instance =
          try {
            ctor.isAccessible = true
            ctor.newInstance(*args)
          } catch (t: Throwable) {
            null
          }
      if (instance != null) return instance
    }
    return null
  }

  // -----------------------------------------------------------------------
  // 小工具
  // -----------------------------------------------------------------------

  private fun setAnyField(instance: Any, names: Array<String>, value: Any?): Boolean {
    var ok = false
    for (name in names) {
      if (Reflect.setField(instance, name, value)) ok = true
    }
    return ok
  }

  private fun locationMatches(location: Any, lac: Int, cid: Int): Boolean {
    val actualLac = Reflect.callByName(location, "getLac") as? Int
    val actualCid = Reflect.callByName(location, "getCid") as? Int
    return actualLac == lac && actualCid == cid
  }

  /** 框架类缓存（`Class.forName` 带锁，1Hz Hook 里必须缓存）。 */
  private fun frameworkClass(name: String): Class<*>? =
      synchronized(classCache) {
        if (classCache.containsKey(name)) {
          classCache[name]
        } else {
          val clazz =
              try {
                Class.forName(name)
              } catch (t: Throwable) {
                null
              }
          classCache[name] = clazz
          clazz
        }
      }

  private fun elapsedRealtimeNanos(): Long =
      try {
        android.os.SystemClock.elapsedRealtimeNanos()
      } catch (t: Throwable) {
        // 单测环境（android.jar stub）里没有实现，退化成单调时钟
        System.nanoTime()
      }

  /** 某个制式构造失败：记一次日志并返回 null（调用方跳过这条记录）。 */
  private fun skip(radio: RadioType, reason: String): CellInfo? {
    warnOnce("${radio.name}:$reason", "$reason，跳过该${radio.label}小区")
    return null
  }

  private fun warnOnce(key: String, message: String) {
    if (warned.add(key)) XLog.w(TAG, message)
  }
}
