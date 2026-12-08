package com.locationinfo.app.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import com.locationinfo.app.core.util.quietly
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 已安装应用清单（作用应用页用）。
 *
 * 为什么不用 `getInstalledApplications(0)`：那会把系统里所有包都列出来，再对每个包调 `getApplicationLabel`
 * 解析名字，几百个应用要好几秒，页面白屏很久。 这里改成：
 * 1. 只查「有启动图标」的应用（`queryIntentActivities(MAIN/LAUNCHER)`），数量少一个数量级；
 * 2. 结果按 packageManager 的序列号缓存在 `cacheDir`，下次进页面先秒显缓存，再后台刷新；
 * 3. 标签用 `loadLabel(pm)`，内部有缓存，比逐个 getApplicationLabel 快。
 */
object AppInventory {

  data class Entry(val packageName: String, val label: String, val system: Boolean)

  private const val CACHE_FILE = "app_inventory.json"
  private const val CACHE_VERSION = 1

  /**
   * 全部系统应用（含没有启动图标的，例如 `com.android.systemui`、`com.android.phone`）。
   *
   * 默认列表只扫「有启动图标的应用」（`queryIntentActivities(MAIN/LAUNCHER)`）——这是系统给
   * 桌面用的那批，快且够用；「显示系统应用」打开时再补一份这里的结果，否则用户会以为 开关没用（桌面里能看到的系统应用只有设置/相机这类）。需要 `QUERY_ALL_PACKAGES` （已在
   * manifest 声明，安装即生效，不需要运行时授权）。
   */
  fun loadSystemPackages(context: Context): List<Entry> =
      runCatching {
            val pm = context.packageManager
            pm.getInstalledApplications(0)
                .asSequence()
                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 }
                .map { app ->
                  Entry(
                      packageName = app.packageName,
                      label =
                          runCatching { app.loadLabel(pm).toString() }
                              .getOrDefault(app.packageName),
                      system = true,
                  )
                }
                .sortedBy { it.label.lowercase() }
                .toList()
          }
          .getOrDefault(emptyList())

  /** 读磁盘缓存（可能为 null 或空）。 */
  fun loadCached(context: Context): List<Entry> =
      runCatching {
            val file = File(context.cacheDir, CACHE_FILE)
            if (!file.isFile) return emptyList()
            val json = JSONObject(file.readText())
            if (json.optInt("version") != CACHE_VERSION) return emptyList()
            val array = json.optJSONArray("apps") ?: return emptyList()
            (0 until array.length()).mapNotNull { index ->
              val item = array.optJSONObject(index) ?: return@mapNotNull null
              val pkg = item.optString("pkg").takeIf { it.isNotBlank() } ?: return@mapNotNull null
              Entry(
                  packageName = pkg,
                  label = item.optString("label").ifBlank { pkg },
                  system = item.optBoolean("system"),
              )
            }
          }
          .getOrDefault(emptyList())

  /** 重新扫描并写缓存；失败时退回缓存内容。 */
  suspend fun refresh(context: Context): List<Entry> =
      withContext(Dispatchers.IO) {
        val scanned = runCatching { scan(context) }.getOrDefault(emptyList())
        if (scanned.isEmpty()) return@withContext loadCached(context)
        quietly { write(context, scanned) }
        scanned
      }

  private fun scan(context: Context): List<Entry> {
    val pm = context.packageManager
    val self = context.packageName
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = pm.queryIntentActivities(intent, 0)
    val entries = LinkedHashMap<String, Entry>(resolved.size)
    resolved.forEach { info ->
      val appInfo = info.activityInfo?.applicationInfo ?: return@forEach
      val pkg = appInfo.packageName
      if (pkg == self || pkg in entries) return@forEach
      entries[pkg] =
          Entry(
              packageName = pkg,
              label = runCatching { appInfo.loadLabel(pm).toString() }.getOrDefault(pkg),
              system = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
          )
    }
    return entries.values.sortedBy { it.label.lowercase() }
  }

  private fun write(context: Context, apps: List<Entry>) {
    val array = JSONArray()
    apps.forEach { app ->
      array.put(
          JSONObject().put("pkg", app.packageName).put("label", app.label).put("system", app.system)
      )
    }
    val json =
        JSONObject()
            .put("version", CACHE_VERSION)
            .put("savedAt", System.currentTimeMillis())
            .put("apps", array)
    File(context.cacheDir, CACHE_FILE).writeText(json.toString())
  }
}
