package com.locationinfo.app.xposed.hooks.stealth

import com.locationinfo.app.BuildConfig
import com.locationinfo.app.xposed.engine.HookPlan
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.util.ArrayList

/**
 * 文件路径探测拦截。
 *
 * 判定 root / Xposed 的第二大类手法是「文件是否存在」：`/system/xbin/su`、`/sbin/su`、
 * `/data/adb/magisk`、`/data/adb/modules`、`/system/framework/XposedBridge.jar`、
 * `/data/local/tmp/frida-server` …… 检测库（RootBeer 等）就是一条条 `File.exists()` 试过去。
 *
 * 覆盖点：`File.exists / isFile / isDirectory / canRead / canExecute / length / listFiles`。
 * 命中黑名单时直接返回「不存在 / 0 字节 / 空目录」，其余一律 `chain.proceed()`。
 *
 * 注意：`File.isDirectory` 在**类加载**时就会被调用（`DexPathList.makeDexElements`），所以这里必须 走 [Matches] 的纯 Java
 * 匹配——用 Kotlin 的 `contains` / `startsWith` 会触发 stdlib 类加载（Hook 体内首次调用即卡死， 撞成递归死锁（真机 ANR 现场就是这个）。
 */
internal object PathGuard {

  /** 常见 su / busybox / Magisk / Xposed / Frida 的固定路径前缀。 */
  private val BLOCKED_PREFIXES =
      arrayOf(
          // su / busybox / Superuser
          "/system/bin/su",
          "/system/xbin/su",
          "/system/sbin/su",
          "/sbin/su",
          "/su/bin/su",
          "/su/xbin/su",
          "/vendor/bin/su",
          "/system/xbin/busybox",
          "/system/bin/busybox",
          "/system/app/Superuser.apk",
          "/system/xbin/daemonsu",
          "/system/etc/init.d",
          "/data/local/su",
          "/data/local/bin/su",
          "/data/local/xbin/su",
          // Magisk / Zygisk / LSPosed 的全部家当都在 /data/adb 下
          "/data/adb",
          // Xposed 框架本体
          "/system/framework/XposedBridge.jar",
          "/system/lib/libxposed",
          "/system/lib64/libxposed",
          "/data/system/xposed",
          // Frida（注入工具，检测器习惯一起查）
          "/data/local/tmp/frida-server",
          // 本模块自己的数据目录（用 BuildConfig 取包名，`.dev` 调试包也能命中）
          "/data/data/" + BuildConfig.APPLICATION_ID,
          "/data/user/0/" + BuildConfig.APPLICATION_ID,
          "/data/user_de/0/" + BuildConfig.APPLICATION_ID,
      )

  /** 路径里带这些关键字同样视为命中（覆盖随机后缀 / 变体目录名）。 */
  private val BLOCKED_KEYWORDS =
      arrayOf(
          "magisk",
          "xposed",
          "lsposed",
          "lspd",
          "riru",
          "zygisk",
          "shamiko",
          "frida",
          "substrate",
          "superuser",
          "kernelsu",
          "ksud",
          BuildConfig.APPLICATION_ID,
      )

  fun declare(plan: HookPlan) {
    // 布尔型 getter：命中黑名单就是 false
    plan.on("java.io.File", "exists", "paths.exists") { chain ->
      if (hit(chain)) false else chain.proceed()
    }
    plan.on("java.io.File", "isFile", "paths.isFile") { chain ->
      if (hit(chain)) false else chain.proceed()
    }
    plan.on("java.io.File", "isDirectory", "paths.isDirectory") { chain ->
      if (hit(chain)) false else chain.proceed()
    }
    plan.on("java.io.File", "canRead", "paths.canRead") { chain ->
      if (hit(chain)) false else chain.proceed()
    }
    plan.on("java.io.File", "canExecute", "paths.canExecute") { chain ->
      if (hit(chain)) false else chain.proceed()
    }
    // 长度：命中黑名单就是 0
    plan.on("java.io.File", "length", "paths.length") { chain ->
      if (hit(chain)) 0L else chain.proceed()
    }
    // 目录列表：把黑名单条目摘掉（不在黑名单里的目录原样返回）
    // `listFiles()` 与 `list()` 是同一个检测面的两种写法，都要覆盖，否则 `File.list()` 直接绕过
    plan.on("java.io.File", "listFiles", "paths.listFiles") { chain -> onListFiles(chain) }
    plan.on("java.io.File", "list", "paths.list") { chain -> onListNames(chain) }
  }

  /** 预热：安装 Hook 前先把匹配逻辑跑热 —— 首次调用的类初始化必须发生在 Hook 装上之前。 */
  fun warm() {
    joinPath("/data/adb", "magisk")
    isBlockedPath("/system/xbin/su")
    isBlockedPath("/data/user/0/com.locationinfo.app/files/x")
    isBlockedPath("/storage/emulated/0/DCIM")
  }

  /** 本次调用是否指向黑名单路径；任何异常都当成「没命中」，放行真实实现。 */
  private fun hit(chain: XposedInterface.Chain): Boolean =
      try {
        if (!Stealth.paths()) {
          false
        } else {
          val file = chain.thisObject as? File
          file != null && isBlockedPath(file.path)
        }
      } catch (t: Throwable) {
        false
      }

  private fun onListFiles(chain: XposedInterface.Chain): Any? {
    val raw = chain.proceed()
    if (!Stealth.paths()) return raw
    val entries = raw as? Array<*> ?: return raw
    val size = entries.size
    if (size == 0) return raw
    // 先扫后建：目录列举在相册 / 文件管理器里是高频操作，没命中就不分配
    var hits = false
    for (i in 0 until size) {
      val file = entries[i] as? File ?: continue
      if (isBlockedPath(file.path)) {
        hits = true
        break
      }
    }
    if (!hits) return raw
    val kept = ArrayList<File>(size)
    for (i in 0 until size) {
      val file = entries[i] as? File ?: continue
      if (!isBlockedPath(file.path)) kept.add(file)
    }
    return kept.toArray(EMPTY_FILES)
  }

  /** `File.list()`：返回 `String[]`，过滤规则与 [onListFiles] 一致（父目录 path + name）。 */
  private fun onListNames(chain: XposedInterface.Chain): Any? {
    val raw = chain.proceed()
    if (!Stealth.paths()) return raw
    val entries = raw as? Array<*> ?: return raw
    val size = entries.size
    if (size == 0) return raw
    val dir =
        try {
          (chain.thisObject as? File)?.path
        } catch (t: Throwable) {
          null
        }
    // 先扫后建：同 onListFiles，没命中就不分配
    var hits = false
    for (i in 0 until size) {
      val name = entries[i] as? String ?: continue
      val full = if (dir == null) name else joinPath(dir, name)
      if (isBlockedPath(full)) {
        hits = true
        break
      }
    }
    if (!hits) return raw
    val kept = ArrayList<String>(size)
    for (i in 0 until size) {
      val name = entries[i] as? String ?: continue
      val full = if (dir == null) name else joinPath(dir, name)
      if (!isBlockedPath(full)) kept.add(name)
    }
    return kept.toArray(EMPTY_NAMES)
  }

  private fun joinPath(dir: String, name: String): String =
      if (Matches.endsWith(dir, "/")) dir + name else dir + "/" + name

  /** [path] 是否属于「不该让目标应用看到」的路径。 */
  fun isBlockedPath(path: String?): Boolean {
    if (path == null || path.isEmpty()) return false
    var normalized = path
    if (normalized.length > 1 && normalized.endsWith("/")) {
      normalized = normalized.substring(0, normalized.length - 1)
    }
    if (Matches.anyPrefix(normalized, BLOCKED_PREFIXES)) return true
    // 用忽略大小写的子串匹配，避免每次调用都 lowercase() 产生临时字符串（File.exists 是热路径）
    return Matches.anyContainsIgnoreCase(normalized, BLOCKED_KEYWORDS)
  }

  private val EMPTY_FILES: Array<File> =
      java.lang.reflect.Array.newInstance(File::class.java, 0) as Array<File>

  private val EMPTY_NAMES: Array<String> =
      java.lang.reflect.Array.newInstance(String::class.java, 0) as Array<String>
}
