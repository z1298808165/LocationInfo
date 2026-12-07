package com.locationinfo.app.xposed.hooks.stealth

import android.app.AppOpsManager
import android.os.Build
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.engine.HookPlan
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * 零散的「环境信号」拦截。
 *
 * 前面几个子模块处理的是「有没有 hook / 有没有 root」，这里处理的是「这个环境本身像不像 被改过」的零散信号，检测库通常一次性全查，缺任何一条都会让结论变成「疑似异常」：
 * - `Settings.Secure.mock_location`：非 0 表示设备上设置了模拟位置应用；
 * - `AppOpsManager` 的 `android:mock_location`：按 uid 查「这个应用是不是模拟位置应用」；
 * - `Debug.isDebuggerConnected()` / `waitingForDebugger()`：调试器 / 反调试；
 * - `Settings.Global.adb_enabled` / `development_settings_enabled`：开发者选项；
 * - `SystemProperties.get` / `Build.*`：`test-keys`、`ro.debuggable`、模拟器型号（[EnvFingerprint]）。
 */
internal object HiddenSignals {

  private const val SECURE = "android.provider.Settings\$Secure"
  private const val GLOBAL = "android.provider.Settings\$Global"

  /**
   * 取第 [index] 个入参：用 `List.get` 而不是 Kotlin 的 `getOrNull`（同样的 stdlib 类加载风险，原因见 CONTRACTS「环境隐藏」第 1
   * 条）。
   */
  private fun arg(chain: XposedInterface.Chain, index: Int): Any? {
    val args = chain.args
    return if (index >= 0 && index < args.size) args.get(index) else null
  }

  /** 预热：安装 Hook 前把匹配与取参逻辑跑一遍。 */
  fun warm() {
    Matches.contains("android:mock_location", "mock_location")
    EnvFingerprint.propOverride("ro.build.tags")
  }

  /** 内置策略：三组全部安装（没有开关）。 */
  fun declare(plan: HookPlan) {
    declareMockOnly(plan)
    declareDebugger(plan)
    declareEnv(plan)
  }

  /** 调试器 * 开发者选项（`Debug.isDebuggerConnected`、`Settings.Global.adb_enabled`…）。 */
  fun declareDebugger(plan: HookPlan) {
    plan.on(GLOBAL, "getInt", "signals.globalInt") { chain -> onGlobalInt(chain) }
    plan.on("android.os.Debug", "isDebuggerConnected", "signals.debugger") { chain ->
      onDebugQuery(chain)
    }
    plan.on("android.os.Debug", "waitingForDebugger", "signals.waitingForDebugger") { chain ->
      onDebugQuery(chain)
    }
  }

  /** 构建指纹：`SystemProperties.get` 的键值替换（`Build.*` 是静态字段，在 applyStatic 里改）。 */
  fun declareEnv(plan: HookPlan) {
    plan.on("android.os.SystemProperties", "get", "signals.prop") { chain -> onProp(chain) }
  }

  /**
   * 只装「模拟位置标记」相关的几条（轻量模式用）。
   *
   * 共 6 条 Hook：`Settings$Secure.getString*getStringForUser*getInt` + AppOps 的 `checkOp` *
   * `checkOpNoThrow` / `unsafeCheckOpNoThrow`。加固壳对「被改过的框架方法」很敏感，能少一条是一条。
   */
  fun declareMockOnly(plan: HookPlan) {
    plan.on(SECURE, "getString", "signals.secureString") { chain -> onSecureString(chain) }
    plan.on(SECURE, "getStringForUser", "signals.secureStringForUser") { chain ->
      onSecureString(chain)
    }
    plan.on(SECURE, "getInt", "signals.secureInt") { chain -> onSecureInt(chain) }

    plan.on("android.app.AppOpsManager", "checkOp", "signals.checkOp") { chain -> onAppOp(chain) }
    plan.on("android.app.AppOpsManager", "checkOpNoThrow", "signals.checkOpNoThrow") { chain ->
      onAppOp(chain)
    }
    plan.on("android.app.AppOpsManager", "unsafeCheckOpNoThrow", "signals.unsafeCheckOp") { chain ->
      onAppOp(chain)
    }
  }

  // -------------------------------------------------------------------------
  // 模拟位置标记
  // -------------------------------------------------------------------------

  /** `Settings.Secure.getString(cr, "mock_location")` → "0"。 */
  private fun onSecureString(chain: XposedInterface.Chain): Any? {
    if (!Stealth.mock()) return chain.proceed()
    val name = arg(chain, 1) as? String
    return if (name == "mock_location") "0" else chain.proceed()
  }

  private fun onSecureInt(chain: XposedInterface.Chain): Any? {
    if (!Stealth.mock()) return chain.proceed()
    val name = arg(chain, 1) as? String
    return if (name == "mock_location") 0 else chain.proceed()
  }

  /** 开发者选项 * ADB：只在「调试器与开发者选项」打开时改。 */
  private fun onGlobalInt(chain: XposedInterface.Chain): Any? {
    if (!Stealth.debugger()) return chain.proceed()
    val name = arg(chain, 1) as? String
    return when (name) {
      "adb_enabled",
      "development_settings_enabled" -> 0
      else -> chain.proceed()
    }
  }

  // -------------------------------------------------------------------------
  // AppOps
  // -------------------------------------------------------------------------

  /** `checkOp*("android:mock_location", uid, pkg)` → MODE_ERRORED（即「这个应用不是模拟位置应用」）。 */
  private fun onAppOp(chain: XposedInterface.Chain): Any? {
    if (!Stealth.mock()) return chain.proceed()
    val op = arg(chain, 0) as? String
    return if (op != null && Matches.contains(op, "mock_location")) {
      AppOpsManager.MODE_ERRORED
    } else {
      chain.proceed()
    }
  }

  // -------------------------------------------------------------------------
  // 调试器 / 系统属性
  // -------------------------------------------------------------------------

  private fun onDebugQuery(chain: XposedInterface.Chain): Any? {
    if (!Stealth.debugger()) return chain.proceed()
    return false
  }

  private fun onProp(chain: XposedInterface.Chain): Any? {
    if (!Stealth.env()) return chain.proceed()
    val key = arg(chain, 0) as? String ?: return chain.proceed()
    return EnvFingerprint.propOverride(key) ?: chain.proceed()
  }
}

/**
 * 构建指纹。
 *
 * `Build.*` 全是 `static final String`，没法 Hook 读取，只能在注入时反射改值。 只改「一看就是调试 / 模拟环境」的字段，真机上基本都是空操作：
 * - `TAGS` 含 `test-keys` / `dev-keys` → `release-keys`（360 加固与 RootBeer 都会查）；
 * - `TYPE` 不是 `user` → `user`；
 * - 模拟器（`goldfish` / `ranchu` / `sdk_gphone`）→ 换成一台普通真机型号，避免「型号 + 硬件」一眼假。
 *
 * 注意：改的是本进程里的 `android.os.Build` 静态字段，native 层读到的仍是真实值； 这类「Java 与 native 不一致」的检测只能靠 Shamiko 之类的内核 *
 * Zygisk 方案，见文档。
 */
internal object EnvFingerprint {

  /** 真机也会用到的干净值（只在 hideEnv 打开时替换）。 */
  private val SAFE_PROPS =
      mapOf(
          "ro.build.tags" to "release-keys",
          "ro.build.type" to "user",
          "ro.debuggable" to "0",
          "ro.secure" to "1",
          "ro.adb.secure" to "1",
          "ro.kernel.qemu" to "0",
          "ro.boot.verifiedbootstate" to "green",
      )

  /** 模拟器才替换的产品信息。 */
  private val EMULATOR_PROPS =
      mapOf(
          "ro.product.brand" to "Redmi",
          "ro.product.manufacturer" to "Xiaomi",
          "ro.product.model" to "23013RK75C",
          "ro.product.device" to "rubens",
          "ro.hardware" to "mt6895",
      )

  /** 是否像模拟器。只在 `apply()` 里算一次并缓存，`propOverride` 是 Hook 热路径，不能再算。 */
  @Volatile private var emulatorLike: Boolean = false

  /** Hook 热路径专用：只用 HashMap 查表（不做字符串比较、不碰 stdlib）。 */
  fun propOverride(key: String): String? {
    val safe = SAFE_PROPS[key]
    if (safe != null) return safe
    if (!emulatorLike) return null
    return EMULATOR_PROPS[key]
  }

  fun apply(ctx: HookContext) {
    emulatorLike = looksLikeEmulator()
    // 1. TAGS / TYPE / FINGERPRINT：调试构建的三大指纹
    val tags = runCatching { Build.TAGS }.getOrNull()
    if (tags != null && (tags.contains("test-keys") || tags.contains("dev-keys"))) {
      report(ctx, "Build.TAGS", setStatic(Build::class.java, "TAGS", "release-keys"))
    }
    val type = runCatching { Build.TYPE }.getOrNull()
    if (type != null && type != "user") {
      report(ctx, "Build.TYPE", setStatic(Build::class.java, "TYPE", "user"))
    }
    val fingerprint = runCatching { Build.FINGERPRINT }.getOrNull()
    if (fingerprint != null && fingerprint.contains("test-keys")) {
      report(
          ctx,
          "Build.FINGERPRINT",
          setStatic(
              Build::class.java,
              "FINGERPRINT",
              fingerprint.replace("test-keys", "release-keys"),
          ),
      )
    }
    // 2. 模拟器：型号 / 硬件 / 厂商整套一起换，避免只换一半而互相矛盾
    if (emulatorLike) {
      for ((field, value) in EMULATOR_FIELDS) {
        report(ctx, "Build.$field", setStatic(Build::class.java, field, value))
      }
      ctx.log("EnvFingerprint: 检测到模拟器环境，已替换产品指纹")
    }
  }

  private fun report(ctx: HookContext, field: String, ok: Boolean) {
    if (ok) ctx.log("EnvFingerprint: $field 已改写")
    else ctx.warn("EnvFingerprint: $field 改写失败（ROM 不允许改 readonly 字段）")
  }

  /** `goldfish` * `ranchu` * `vbox` * `sdk_gphone` 这些是模拟器的固定特征。 */
  fun looksLikeEmulator(): Boolean {
    val hardware = buildValue("HARDWARE")
    val product = buildValue("PRODUCT")
    val model = buildValue("MODEL")
    if (
        Matches.containsIgnoreCase(hardware, "goldfish") ||
            Matches.containsIgnoreCase(hardware, "ranchu") ||
            Matches.containsIgnoreCase(hardware, "vbox")
    ) {
      return true
    }
    if (
        Matches.startsWith(product, "sdk") ||
            Matches.containsIgnoreCase(product, "emulator") ||
            Matches.containsIgnoreCase(product, "vbox")
    ) {
      return true
    }
    return Matches.containsIgnoreCase(model, "emulator") ||
        Matches.containsIgnoreCase(model, "android sdk")
  }

  /** 按字段名取 `Build` 的值；取不到（ROM 差异）就返回空串。 */
  private fun buildValue(field: String): String {
    val value =
        when (field) {
          "HARDWARE" -> runCatching { Build.HARDWARE }.getOrNull()
          "PRODUCT" -> runCatching { Build.PRODUCT }.getOrNull()
          "MODEL" -> runCatching { Build.MODEL }.getOrNull()
          else -> null
        }
    return value ?: ""
  }

  private val EMULATOR_FIELDS =
      mapOf(
          "BRAND" to "Redmi",
          "MANUFACTURER" to "Xiaomi",
          "MODEL" to "23013RK75C",
          "DEVICE" to "rubens",
          "PRODUCT" to "rubens",
          "HARDWARE" to "mt6895",
          "FINGERPRINT" to "Xiaomi/rubens/rubens:14/UKQ1.240116.001/OS1.0.6.0:user/release-keys",
      )

  /** 改静态字段：先直接 set，失败再清掉 FINAL 标记重试（ART 对 static final 的处理不一致）。 */
  private fun setStatic(clazz: Class<*>, name: String, value: String): Boolean =
      try {
        val field = clazz.getDeclaredField(name)
        field.isAccessible = true
        directSet(field, value) || forceSet(field, value)
      } catch (t: Throwable) {
        false
      }

  private fun directSet(field: Field, value: String): Boolean =
      try {
        field.set(null, value)
        true
      } catch (t: Throwable) {
        false
      }

  private fun forceSet(field: Field, value: String): Boolean =
      try {
        val flags = Field::class.java.getDeclaredField("accessFlags")
        flags.isAccessible = true
        flags.setInt(field, flags.getInt(field) and Modifier.FINAL.inv())
        field.set(null, value)
        true
      } catch (t: Throwable) {
        false
      }
}
