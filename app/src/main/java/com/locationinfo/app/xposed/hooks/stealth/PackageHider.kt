package com.locationinfo.app.xposed.hooks.stealth

import android.app.ActivityManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import com.locationinfo.app.BuildConfig
import com.locationinfo.app.xposed.engine.HookPlan
import io.github.libxposed.api.XposedInterface

/**
 * 包列表 / 运行进程隐藏。
 *
 * 模块本身是一个「正常安装的应用」，管理端能查到、桌面能看到，目标应用只要枚举一遍包就知道 设备上装了 `com.locationinfo.app`，再配合注入进程的痕迹就能判定「被这个模块
 * hook 了」。 同理，`com.topjohnwu.magisk` / `org.lsposed.manager` 在包列表里出现也是 root / LSPosed 指纹。
 *
 * 覆盖点（都挂在具体实现类 `ApplicationPackageManager` 上——抽象类 `PackageManager` 的方法会被 实现类覆盖，挂抽象类拦不到）：
 * - `getPackageInfo` / `getApplicationInfo` / `getPackageUid` / `getPackageGids` /
 *   `getApplicationEnabledSetting` → 隐藏包换成一个不存在的包名，让**框架**抛 `NameNotFoundException` （自己抛会被某些
 *   LSPosed 分支吞掉，见 [onQuery]）；
 * - `resolveActivity` / `resolveService` / `getLaunchIntentForPackage` /
 *   `getLeanbackLaunchIntentForPackage` → 直接返回 null（这些接口「解析不到」本来就返回 null，连异常消息都不留痕迹）；
 * - `getInstalledPackages` / `getInstalledApplications` / `queryIntentActivities` → 从结果里摘掉隐藏包；
 * - `ActivityManager.getRunningAppProcesses` / `getRunningServices` → 摘掉本模块自己的进程。
 */
internal object PackageHider {

  /** 需要隐藏的包：本模块 + 常见的 root / Xposed 管理端。 */
  private val HIDDEN_PACKAGES =
      arrayOf(
          BuildConfig.APPLICATION_ID,
          "org.lsposed.manager",
          "de.robv.android.xposed.installer",
          "com.topjohnwu.magisk",
          "io.github.vvb2060.magisk",
          "me.weishu.kernelsu",
          "com.rifsxd.ksunext",
          "com.saurik.substrate",
          "com.elderdrivers.riru.edxp.manager",
          "org.meowcat.edxposed.manager",
      )

  fun declare(plan: HookPlan) {
    val pm = "android.app.ApplicationPackageManager"
    plan.on(pm, "getPackageInfo", "pkg.info") { chain -> onQuery(chain) }
    plan.on(pm, "getApplicationInfo", "pkg.appInfo") { chain -> onQuery(chain) }
    // 同一个检测面的其它单包入口：`getPackageUid` / `getPackageGids` 不藏的话，
    // 「查包名 → NameNotFound，但查 uid → 有值」本身就是矛盾，反过来就暴露了。
    plan.on(pm, "getPackageUid", "pkg.uid") { chain -> onQuery(chain) }
    plan.on(pm, "getPackageGids", "pkg.gids") { chain -> onQuery(chain) }
    // 「这个包被我禁用了吗」也是常见探测口：不藏的话，应用拿到默认值就能确认包在设备上
    plan.on(pm, "getApplicationEnabledSetting", "pkg.appEnabled") { chain -> onQuery(chain) }
    plan.on(pm, "getInstalledPackages", "pkg.installedPackages") { chain -> onList(chain) }
    plan.on(pm, "getInstalledApplications", "pkg.installedApplications") { chain -> onList(chain) }
    // 四个 query* 是同一检测面的不同入口（只拦 activities 会被 services / receivers 绕过）
    plan.on(pm, "queryIntentActivities", "pkg.queryActivities") { chain -> onList(chain) }
    plan.on(pm, "queryIntentServices", "pkg.queryServices") { chain -> onList(chain) }
    plan.on(pm, "queryBroadcastReceivers", "pkg.queryReceivers") { chain -> onList(chain) }
    plan.on(pm, "queryIntentContentProviders", "pkg.queryProviders") { chain -> onList(chain) }
    // 按 Intent / 按名取启动入口：这类接口「解析不到」时本来就返回 null，不需要抛异常，
    // 因此连异常消息都不会带痕迹（比改包名抛 NameNotFound 更干净）。
    plan.on(pm, "resolveActivity", "pkg.resolveActivity") { chain -> onResolve(chain) }
    plan.on(pm, "resolveService", "pkg.resolveService") { chain -> onResolve(chain) }
    plan.on(pm, "getLaunchIntentForPackage", "pkg.launchIntent") { chain -> onNameNull(chain) }
    plan.on(pm, "getLeanbackLaunchIntentForPackage", "pkg.leanbackIntent") { chain ->
      onNameNull(chain)
    }

    val am = "android.app.ActivityManager"
    plan.on(am, "getRunningAppProcesses", "pkg.runningProcesses") { chain -> onList(chain) }
    plan.on(am, "getRunningServices", "pkg.runningServices") { chain -> onList(chain) }
  }

  /**
   * 单包查询：命中隐藏包就是「没装」。
   *
   * **不要自己抛 `NameNotFoundException`**：某些 LSPosed 分支会把 hooker 抛出的异常吞掉（记一条日志然后照常
   * 执行原方法），结果是「我们以为抛了、应用照旧拿到 `PackageInfo`」—— 真机 probe 的 `pmGetPackageInfo=!visible`
   * 就是这么来的。改成把一个**一定不存在的包名**交给框架，让**框架自己**抛 `NameNotFoundException`：异常来源在 framework 内部，任何分支都拦不住。
   *
   * 假包名按被查询包名派生（`android.overlay.<hex>`）：看起来像系统内部包、不同包名不同， 也不会把「你查的名字被改过」这个信号暴露给检测方。
   */
  private fun onQuery(chain: XposedInterface.Chain): Any? {
    if (!Stealth.packages()) return chain.proceed()
    val args = chain.args
    val pkg = if (args.size > 0) args.get(0) as? String else null
    if (pkg == null || !isHidden(pkg)) return chain.proceed()
    val rewritten = args.toTypedArray()
    rewritten[0] = absentPackageFor(pkg)
    return chain.proceed(rewritten)
  }

  /**
   * 按 Intent 解析（`resolveActivity` / `resolveService`）：Intent 点名隐藏包时当作「解析不到」，返回 null。
   *
   * 返回 null 是这些接口**本来就允许**的结果，不需要伪造异常，也不会在消息里留下任何包名。
   */
  private fun onResolve(chain: XposedInterface.Chain): Any? {
    if (!Stealth.packages()) return chain.proceed()
    val intent = chain.args.getOrNull(0) as? android.content.Intent ?: return chain.proceed()
    val pkg = intent.`package` ?: return chain.proceed()
    if (!isHidden(pkg)) return chain.proceed()
    return null
  }

  /** 按包名取启动 Intent（`getLaunchIntentForPackage` 等）：隐藏包返回 null。 */
  private fun onNameNull(chain: XposedInterface.Chain): Any? {
    if (!Stealth.packages()) return chain.proceed()
    val pkg = chain.args.getOrNull(0) as? String ?: return chain.proceed()
    if (!isHidden(pkg)) return chain.proceed()
    return null
  }

  /**
   * 一定不存在的「假包名」：按被查询包名派生，稳定且不会撞上真实包。
   *
   * 故意用三段（`android.overlay.rro.<hex>`）：系统里确实存在 `android.overlay.*` 这类 RRO 包名，两段名有
   * 极小概率撞上真实包（那会把「不存在」变成「拿到另一个包的信息」，反而更可疑）；中间段用 `rro` （overlay 的常见形态），不要用 `nonexistent`
   * 这种一看就是被改过的词。
   *
   * 残留信号（已知）：framework 抛出的 `NameNotFoundException` 消息里会带这个假名，检测方若把异常消息里的 包名和它查询的名字对比，能看出不一致 ——
   * 大多数检测只 `catch` 不看消息，收益大于风险，记在这里备查。
   */
  private fun absentPackageFor(pkg: String): String =
      "android.overlay.rro." + Integer.toHexString(pkg.hashCode())

  /** 预热：安装 Hook 前把过滤逻辑、元素类型判断与假包名生成跑一遍。 */
  fun warm() {
    isHidden("com.locationinfo.app")
    isHidden("com.topjohnwu.magisk")
    isHidden("com.tencent.mm")
    absentPackageFor("com.locationinfo.app")
  }

  /**
   * 列表查询：过滤掉隐藏包；类型判断按元素实际类型走。
   *
   * 先扫一遍确认「真的有要隐藏的包」再建新列表：启动器 / 桌面每帧都会调 `queryIntentActivities`， 绝大多数调用一个都命不中，这一步省掉一次 `ArrayList`
   * 分配 + 全量拷贝（200 个元素约 1µs，但调用频率高）。
   */
  private fun onList(chain: XposedInterface.Chain): Any? {
    val raw = chain.proceed()
    if (!Stealth.packages()) return raw
    val list = raw as? List<*> ?: return raw
    val size = list.size
    if (size == 0) return raw
    var hits = false
    for (i in 0 until size) {
      val pkg = packageOf(list.get(i))
      if (pkg != null && isHidden(pkg)) {
        hits = true
        break
      }
    }
    if (!hits) return raw
    val kept = ArrayList<Any?>(size)
    for (i in 0 until size) {
      val item = list.get(i)
      val pkg = packageOf(item)
      if (pkg == null || !isHidden(pkg)) kept.add(item)
    }
    return kept
  }

  private fun packageOf(item: Any?): String? =
      when (item) {
        null -> null
        is PackageInfo -> item.packageName
        is ApplicationInfo -> item.packageName
        is ResolveInfo ->
            item.activityInfo?.packageName
                ?: item.serviceInfo?.packageName
                ?: item.providerInfo?.packageName
        is ActivityManager.RunningAppProcessInfo -> Matches.beforeFirst(item.processName, ':')
        is ActivityManager.RunningServiceInfo -> {
          val service = item.service
          if (service != null) service.packageName
          else {
            val process = item.process
            if (process != null) Matches.beforeFirst(process, ':') else null
          }
        }
        else -> null
      }

  /** [pkg] 是否属于要隐藏的包（含其子包，例如 `com.locationinfo.app:remote` 这种被剥掉后缀前的形态）。 */
  fun isHidden(pkg: String?): Boolean {
    if (pkg == null || pkg.isEmpty()) return false
    for (i in HIDDEN_PACKAGES.indices) {
      val hidden = HIDDEN_PACKAGES[i]
      if (pkg == hidden) return true
      if (
          Matches.startsWith(pkg, hidden) && pkg.length > hidden.length && pkg[hidden.length] == '.'
      ) {
        return true
      }
    }
    return false
  }
}
