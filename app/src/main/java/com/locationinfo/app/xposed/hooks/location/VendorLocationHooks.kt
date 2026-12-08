package com.locationinfo.app.xposed.hooks.location

import android.location.Location
import com.locationinfo.app.core.geo.CoordSys
import com.locationinfo.app.core.model.LocationFix
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.util.Reflect
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 厂商定位 SDK 的“结果对象 getter”Hook。
 *
 * 为什么 Hook getter 而不是 Hook SDK 内部方法：
 * - 高德 / 百度 / 腾讯 / 华为 / GMS 内部实现类名、混淆情况、版本差异都非常大， Hook 内部方法（如
 *   `AMapLocationClient.startLocation`）极易随版本失效；
 * - 但**结果对象**的 getter 名（`getLatitude` / `getLongitude` / `getLocType` …）是 SDK 的公开契约， 多年稳定，而且 App
 *   无论怎么拿定位，最终都要读这些 getter；
 * - getter 是纯读取，替换返回值不会破坏 SDK 内部状态机。
 *
 * 所有厂商类都可能不存在（用户的 App 没集成、或 R8 把它摇掉了）， 一律静默跳过 + `ctx.debug("skip ...")`。
 */
object VendorLocationHooks {

  // 高德 AMapLocation（GCJ-02）
  private val AMAP_GETTERS =
      listOf(
          "getLatitude",
          "getLongitude",
          "getAltitude",
          "getAccuracy",
          "getSpeed",
          "getBearing",
          "getErrorCode",
          "getErrorInfo",
          "getLocationType",
          "getAddress",
          "getCountry",
          "getProvince",
          "getCity",
          "getDistrict",
          "getStreet",
          "getStreetNumber",
          "getPoiName",
          "getAdCode",
          "getCityCode",
          "getCoordType",
          "getSatellites",
          "getTime",
      )

  // 百度 BDLocation（BD-09），getLocType()==61 表示 GPS 定位成功
  private val BAIDU_GETTERS =
      listOf(
          "getLatitude",
          "getLongitude",
          "getAltitude",
          "getRadius",
          "getSpeed",
          "getBearing",
          "getLocType",
          "getAddr",
          "getCity",
          "getProvince",
          "getDistrict",
          "getStreet",
          "getPoiList",
          "getAdCode",
          "getCityCode",
          "getTime",
          "getSatelliteCount",
      )

  // 腾讯 TencentLocation（接口，GCJ-02）
  private val TENCENT_GETTERS =
      listOf(
          "getLatitude",
          "getLongitude",
          "getAltitude",
          "getAccuracy",
          "getSpeed",
          "getBearing",
          "getName",
          "getAddress",
      )

  // 腾讯定位可能的实现类（不同 SDK 版本 / 混淆策略下名字不同，全部尽力尝试）
  private val TENCENT_IMPL_CLASSES =
      listOf(
          "com.tencent.map.geolocation.internal.TencentLocationImpl",
          "com.tencent.map.geolocation.TencentLocationImpl",
          "com.tencent.map.geolocation.internal.TencentLocationImpl\$TencentLocationData",
          "com.tencent.map.geolocation.TencentLocationManager\$1",
      )

  // 腾讯定位里可能“暴露”实现类的持有者（用返回类型 / 参数类型 / 字段类型 / 内部类反查）
  private val TENCENT_OWNERS =
      listOf(
          "com.tencent.map.geolocation.TencentLocationManager",
          "com.tencent.map.geolocation.TencentLocationListener",
          "com.tencent.map.geolocation.TencentLocationRequest",
          "com.tencent.map.geolocation.internal.TencentExtraKeys",
      )

  fun install(ctx: HookContext) {
    guard(ctx, "amap") { installAMap(ctx) }
    guard(ctx, "baidu") { installBaidu(ctx) }
    guard(ctx, "tencent") { installTencent(ctx) }
    guard(ctx, "huawei") { installHuawei(ctx) }
    guard(ctx, "gms") { installGms(ctx) }
  }

  private inline fun guard(ctx: HookContext, name: String, block: () -> Unit) {
    try {
      block()
    } catch (t: Throwable) {
      ctx.warn("vendor installer $name failed", t)
    }
  }

  // -----------------------------------------------------------------------
  // 高德
  // -----------------------------------------------------------------------

  private fun installAMap(ctx: HookContext) {
    val clazz = ctx.clazz("com.amap.api.location.AMapLocation")
    if (clazz == null) {
      ctx.debug("skip AMapLocation: 未集成高德定位 SDK")
      return
    }
    val count = hookGetters(ctx, clazz, "amap", CoordSys.GCJ02, AMAP_GETTERS)
    if (count > 0) ctx.log("高德 AMapLocation getter hooks=$count")
    else ctx.warn("AMapLocation 存在但没有 getter 被 hook")
  }

  // -----------------------------------------------------------------------
  // 百度
  // -----------------------------------------------------------------------

  private fun installBaidu(ctx: HookContext) {
    val clazz = ctx.clazz("com.baidu.location.BDLocation")
    if (clazz == null) {
      ctx.debug("skip BDLocation: 未集成百度定位 SDK")
      return
    }
    val count = hookGetters(ctx, clazz, "baidu", CoordSys.BD09, BAIDU_GETTERS)
    if (count > 0) ctx.log("百度 BDLocation getter hooks=$count")
    else ctx.warn("BDLocation 存在但没有 getter 被 hook")
  }

  // -----------------------------------------------------------------------
  // 腾讯
  // -----------------------------------------------------------------------

  private fun installTencent(ctx: HookContext) {
    val iface = ctx.clazz("com.tencent.map.geolocation.TencentLocation")
    if (iface == null) {
      ctx.debug("skip TencentLocation: 未集成腾讯定位 SDK")
      return
    }
    var count = 0

    // 1) 直接 Hook 接口方法：实现类若没覆写（或框架按接口解析）时可以直接命中。
    //    注意接口方法多是 abstract，ART 里没有可 hook 的代码，hookGetters 会跳过并 debug。
    count += hookGetters(ctx, iface, "tencent", CoordSys.GCJ02, TENCENT_GETTERS)

    // 2) 从 SDK 的公开 API 里“反查”实现类，再 Hook 实现类的 getter。
    val impls = discoverImplementations(ctx, iface, TENCENT_OWNERS + TENCENT_IMPL_CLASSES)
    for (impl in impls) {
      count += hookGetters(ctx, impl, "tencent", CoordSys.GCJ02, TENCENT_GETTERS)
    }

    // 3) 最后手段：在 TencentLocationManager 的返回位置上做“首次调用懒安装” ——
    //    很多版本里实现类是包内私有，install 阶段根本不可见，只能等第一次拿到真实实例。
    count += installTencentLazyProbe(ctx, iface)

    if (count > 0) {
      ctx.log("腾讯 TencentLocation hooks=$count impls=${impls.joinToString { it.name }}")
    } else {
      ctx.warn("TencentLocation 存在但找不到可 hook 的实现类，腾讯定位可能无法伪造")
    }
  }

  /**
   * 懒探测：Hook `TencentLocationManager#getLastKnownLocation()`， 第一次被调用时从真实返回值的 `javaClass` 拿到实现类并补装
   * getter Hook， 同时对当次返回对象做一次反射改写（尽力而为）。
   */
  private fun installTencentLazyProbe(ctx: HookContext, iface: Class<*>): Int {
    val manager = ctx.clazz("com.tencent.map.geolocation.TencentLocationManager") ?: return 0
    val probed = AtomicBoolean(false)
    var installed = 0
    for (method in Reflect.allMethods(manager)) {
      if (method.name != "getLastKnownLocation" && method.name != "getLastLocation") continue
      if (method.parameterCount != 0) continue
      if (!iface.isAssignableFrom(method.returnType) && method.returnType != iface) continue
      val ok =
          ctx.hook(
              method,
              "li.vendor.tencent#probe.${method.name}",
              hooker =
                  hookerOf { chain ->
                    if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                    val real = chain.proceed()
                    if (real == null) return@hookerOf null
                    if (probed.compareAndSet(false, true)) {
                      runCatching {
                            val impl = real.javaClass
                            if (impl != iface && !impl.isInterface) {
                              val n =
                                  hookGetters(ctx, impl, "tencent", CoordSys.GCJ02, TENCENT_GETTERS)
                              ctx.log("腾讯 TencentLocation 懒安装实现类 ${impl.name} getters=$n")
                            }
                          }
                          .onFailure { ctx.warn("tencent lazy probe failed", it) }
                    }
                    // 当次返回的对象还没被 Hook 到，先尝试反射改字段式 setter
                    quietly {
                      rewriteOpaque(
                          real,
                          LocationFactory.vendorFix(ctx.packageName, CoordSys.GCJ02),
                      )
                    }
                    real
                  },
          )
      if (ok) installed++
    }
    return installed
  }

  // -----------------------------------------------------------------------
  // 华为 HMS
  // -----------------------------------------------------------------------

  private fun installHuawei(ctx: HookContext) {
    val result = ctx.clazz("com.huawei.hms.location.LocationResult")
    if (result != null) {
      val n = hookLocationsList(ctx, result, "huawei", null)
      if (n > 0) ctx.log("华为 LocationResult.getLocations hooks=$n")
      else ctx.debug("华为 LocationResult 没有 getLocations 可 hook")
    } else {
      ctx.debug("skip huawei LocationResult: 未集成 HMS Location")
    }

    val location = ctx.clazz("com.huawei.hms.location.Location")
    if (location != null) {
      val n =
          hookGetters(
              ctx,
              location,
              "huawei",
              null, // HMS 坐标跟随模块配置（默认 WGS-84）
              listOf(
                  "getLatitude",
                  "getLongitude",
                  "getAltitude",
                  "getAccuracy",
                  "getSpeed",
                  "getBearing",
                  "getTime",
              ),
          )
      if (n > 0) ctx.log("华为 Location getter hooks=$n")
      else ctx.debug("华为 Location 没有 getter 被 hook")
    } else {
      ctx.debug("skip huawei Location: 未集成 HMS Location")
    }
  }

  // -----------------------------------------------------------------------
  // GMS
  // -----------------------------------------------------------------------

  private fun installGms(ctx: HookContext) {
    // 注意：本模块不依赖 GMS 库，全部按类名字符串查找，类不存在（非 GMS 设备）就跳过。
    val result = ctx.clazz("com.google.android.gms.location.LocationResult")
    if (result != null) {
      // GMS 的 provider 名固定是 "fused"
      val n = hookLocationsList(ctx, result, "gms", null, "fused")
      if (n > 0) ctx.log("GMS LocationResult hooks=$n")
      else ctx.debug("GMS LocationResult 没有可 hook 的方法")

      // getLastLocation() 直接返回 android.location.Location
      var last = 0
      for (method in Reflect.allMethods(result)) {
        if (method.name != "getLastLocation") continue
        if (method.parameterCount != 0) continue
        if (!Location::class.java.isAssignableFrom(method.returnType)) continue
        val ok =
            ctx.hook(
                method,
                "li.vendor.gms#getLastLocation",
                hooker =
                    hookerOf { chain ->
                      if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                      val fix = LocationFactory.vendorFix(ctx.packageName, null)
                      LocationFactory.build(fix, "fused")
                    },
            )
        if (ok) last++
      }
      if (last > 0) ctx.debug("GMS LocationResult.getLastLocation hooks=$last")
    } else {
      ctx.debug("skip GMS LocationResult: 未集成 Play Services Location")
    }
    // com.google.android.gms.location.LocationAvailability 只表达“可用性”，不含坐标，按契约忽略
  }

  // -----------------------------------------------------------------------
  // 通用 getter Hook 引擎
  // -----------------------------------------------------------------------

  /**
   * 对 [owner]（含父类）上名字命中 [names] 的无参 getter 装 Hook， 返回值由 [VendorValues] 按方法名合成；合成不出（未知
   * getter）就交回真实实现。
   */
  private fun hookGetters(
      ctx: HookContext,
      owner: Class<*>,
      vendor: String,
      crs: CoordSys?,
      names: List<String>,
  ): Int {
    val wanted = names.toHashSet()
    val candidates =
        runCatching {
              Reflect.allMethods(owner).filter {
                it.name in wanted && it.parameterCount == 0 && it.returnType.name != "void"
              }
            }
            .getOrDefault(emptyList())
    var installed = 0
    for ((index, method) in candidates.withIndex()) {
      if (Modifier.isAbstract(method.modifiers)) {
        // 抽象 / 接口方法在 ART 里没有可 hook 的代码体，跳过（先记一条便于排查）
        ctx.debug("skip abstract getter ${method.declaringClass.name}#${method.name}")
        continue
      }
      val returnType = method.returnType
      val ok =
          ctx.hook(
              method,
              "li.vendor.$vendor#${method.declaringClass.simpleName}.${method.name}#$index",
              hooker =
                  hookerOf { chain ->
                    if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                    val fix =
                        runCatching { LocationFactory.vendorFix(ctx.packageName, crs) }.getOrNull()
                            ?: return@hookerOf chain.proceed()
                    val synth =
                        runCatching {
                              VendorValues.coerce(VendorValues.synth(method.name, fix), returnType)
                            }
                            .getOrNull()
                    synth ?: chain.proceed()
                  },
          )
      if (ok) installed++
    }
    return installed
  }

  /** Hook 形如 `getLocations(): List<X>` 的方法（华为 / GMS）。 元素类型从泛型签名解析；解析不到就退化为“改写真实列表里的每个元素”。 */
  private fun hookLocationsList(
      ctx: HookContext,
      owner: Class<*>,
      vendor: String,
      crs: CoordSys?,
      provider: String = "",
  ): Int {
    var installed = 0
    for ((index, method) in
        runCatching {
              Reflect.allMethods(owner).filter {
                it.name == "getLocations" && it.parameterCount == 0
              }
            }
            .getOrDefault(emptyList())
            .withIndex()) {
      val elementType = genericElementType(method)
      val ok =
          ctx.hook(
              method,
              "li.vendor.$vendor#getLocations#$index",
              hooker =
                  hookerOf { chain ->
                    if (Loc.shouldSkip()) return@hookerOf chain.proceed()
                    val fix =
                        runCatching { LocationFactory.vendorFix(ctx.packageName, crs) }.getOrNull()
                            ?: return@hookerOf chain.proceed()
                    val real = chain.proceed()
                    runCatching { synthesizeList(real, elementType, fix, provider) }.getOrNull()
                        ?: real
                  },
          )
      if (ok) installed++
    }
    return installed
  }

  private fun synthesizeList(
      real: Any?,
      elementType: Class<*>?,
      fix: LocationFix,
      provider: String,
  ): Any? {
    val list = real as? List<*>
    if (elementType != null && Location::class.java.isAssignableFrom(elementType)) {
      // 标准 android.location.Location：直接造 1~N 条
      val count = list?.size?.coerceIn(1, 4) ?: 1
      return LocationFactory.buildList(fix, provider, count)
    }
    if (list != null && list.isNotEmpty()) {
      // 元素类型未知（HMS 自己的 Location 类等）：反射改写真实对象
      for (element in list) {
        if (element != null) rewriteOpaque(element, fix)
      }
      return list
    }
    if (elementType != null) {
      // 空列表 + 有元素类型：尝试反射构造一个再改写
      val created = Reflect.newReflectiveInstance(elementType) ?: return null
      rewriteOpaque(created, fix)
      return java.util.Collections.singletonList(created)
    }
    return null
  }

  private fun genericElementType(method: Method): Class<*>? =
      runCatching {
            val generic = method.genericReturnType
            if (generic is ParameterizedType) {
              val argument = generic.actualTypeArguments.firstOrNull()
              if (argument is Class<*>) argument else null
            } else {
              null
            }
          }
          .getOrNull()

  /** 对“不透明的”厂商位置对象做反射 setter 改写（华为 HMS / 腾讯内部实现类等）。 拿不到某个 setter 就跳过 —— 逐个 try，绝不整体失败。 */
  private fun rewriteOpaque(target: Any, fix: LocationFix) {
    if (!fix.latitude.isFinite() || !fix.longitude.isFinite()) return
    quietly { Reflect.callByName(target, "setLatitude", fix.latitude) }
    quietly { Reflect.callByName(target, "setLongitude", fix.longitude) }
    quietly { Reflect.callByName(target, "setAltitude", fix.altitude) }
    quietly { Reflect.callByName(target, "setAccuracy", fix.accuracy) }
    quietly { Reflect.callByName(target, "setSpeed", fix.speed) }
    quietly { Reflect.callByName(target, "setBearing", fix.bearing) }
    quietly { Reflect.callByName(target, "setTime", System.currentTimeMillis()) }
  }

  // -----------------------------------------------------------------------
  // 实现类反查
  // -----------------------------------------------------------------------

  private fun discoverImplementations(
      ctx: HookContext,
      iface: Class<*>,
      owners: List<String>,
  ): List<Class<*>> {
    val found = LinkedHashSet<Class<*>>()
    // 已知类名
    for (name in TENCENT_IMPL_CLASSES) {
      val clazz = ctx.clazz(name) ?: continue
      collect(iface, clazz, found)
    }
    for (ownerName in owners) {
      val owner = ctx.clazz(ownerName) ?: continue
      quietly {
        for (method in Reflect.allMethods(owner)) {
          collect(iface, method.returnType, found)
          for (parameter in method.parameterTypes) collect(iface, parameter, found)
        }
        for (field in owner.declaredFields) collect(iface, field.type, found)
        for (nested in owner.declaredClasses) collect(iface, nested, found)
      }
    }
    return found.toList()
  }

  private fun collect(iface: Class<*>, candidate: Class<*>?, out: MutableSet<Class<*>>) {
    if (candidate == null || candidate == iface || candidate.isInterface) return
    if (iface.isAssignableFrom(candidate)) out.add(candidate)
  }
}

/**
 * 厂商 getter 的合成值表。
 *
 * 设计：先按方法名推导“语义”，再按返回类型做一次强制转换； 推导不出来（未知 getter）返回 null，由调用方交回真实实现 —— 宁可不改，也不要返回 0 值污染数据。
 */
private object VendorValues {

  fun synth(name: String, fix: LocationFix): Any? {
    val bare = name.removePrefix("get").removePrefix("is").lowercase()
    return when (bare) {
      "latitude",
      "lat" -> fix.latitude
      "longitude",
      "lon",
      "lng" -> fix.longitude
      "altitude",
      "alt" -> fix.altitude
      "accuracy",
      "acc",
      "radius" -> fix.accuracy
      "verticalaccuracy",
      "altitudeaccuracy" -> fix.accuracy
      "speed",
      "velocity" -> fix.speed
      "speedaccuracy" -> fix.speed
      "bearing",
      "direction",
      "course" -> fix.bearing
      "bearingaccuracy" -> fix.bearing
      "time",
      "timestamp",
      "localtime" -> System.currentTimeMillis()
      "errorcode",
      "errcode",
      "status" -> 0
      "errorinfo",
      "errordescription",
      "locationdetail",
      "description" -> ""
      // 高德：1 = GPS 定位结果；百度：61 = GPS 定位成功
      "locationtype",
      "locatiotype",
      "loctype" -> if (bare == "loctype") 61 else 1
      "satellites",
      "satellitecount",
      "satellite" -> Loc.satelliteCount()
      // 字符串类地址：给出通用占位，避免空串被某些 SDK 当成“解析失败”
      "address",
      "addr",
      "name",
      "poiname" -> "模拟位置"
      "country" -> "中国"
      // 省市区/街道/编码留空：伪造地名容易和坐标矛盾，留空更安全（契约允许返回空串）
      "province",
      "city",
      "district",
      "street",
      "streetnumber",
      "adcode",
      "citycode",
      "town" -> ""
      "coordtype" -> "GCJ02"
      "poilist",
      "pois" -> emptyList<Any>()
      else -> null
    }
  }

  /** 按返回类型做数值 / 字符串转换；类型对不上就返回 null（交回真实实现）。 */
  fun coerce(value: Any?, type: Class<*>): Any? {
    if (value == null) return null
    if (type.name == "void") return null
    val boxed = box(type)
    if (boxed.isInstance(value)) return value
    return when (boxed) {
      Double::class.javaObjectType -> (value as? Number)?.toDouble()
      Float::class.javaObjectType -> (value as? Number)?.toFloat()
      Int::class.javaObjectType -> (value as? Number)?.toInt()
      Long::class.javaObjectType -> (value as? Number)?.toLong()
      Short::class.javaObjectType -> (value as? Number)?.toShort()
      Byte::class.javaObjectType -> (value as? Number)?.toByte()
      Boolean::class.javaObjectType -> value as? Boolean
      String::class.java -> if (value is Number || value is Boolean) value.toString() else null
      else -> if (List::class.java.isAssignableFrom(boxed)) value as? List<*> else null
    }
  }

  private fun box(type: Class<*>): Class<*> =
      when (type) {
        Boolean::class.javaPrimitiveType -> Boolean::class.javaObjectType
        Byte::class.javaPrimitiveType -> Byte::class.javaObjectType
        Short::class.javaPrimitiveType -> Short::class.javaObjectType
        Int::class.javaPrimitiveType -> Int::class.javaObjectType
        Long::class.javaPrimitiveType -> Long::class.javaObjectType
        Float::class.javaPrimitiveType -> Float::class.javaObjectType
        Double::class.javaPrimitiveType -> Double::class.javaObjectType
        Char::class.javaPrimitiveType -> Char::class.javaObjectType
        else -> type
      }
}
