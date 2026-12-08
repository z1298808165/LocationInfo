package com.locationinfo.app.data

import com.locationinfo.app.core.util.quietly
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 一次检查更新的结果。 */
sealed interface UpdateCheck {
  /** 已经是最新版本。 */
  data class UpToDate(val current: String) : UpdateCheck

  /** 有新版本可用。 */
  data class Available(val info: UpdateInfo) : UpdateCheck

  /** 所有检查源都失败；[attempts] 逐个记录失败原因，方便定位是网络还是源的问题。 */
  data class Failed(val message: String, val attempts: List<String>) : UpdateCheck
}

/** 新版本信息。 */
data class UpdateInfo(
    val versionName: String,
    /** GitHub API 不返回 versionCode，按主源命中时为 0（此时只按版本名比较）。 */
    val versionCode: Int,
    val downloadUrl: String,
    val releaseUrl: String,
    val changelog: String,
    val publishedAt: String,
    /** 命中的检查源名称，用于排查"为什么这个源慢/旧"。 */
    val source: String,
)

/**
 * 检查更新：GitHub Releases API 为主源，`update.json` 的 CDN 镜像为备用源。
 *
 * **为什么要带时间戳参数**：三个源都有缓存 —— GitHub API 的响应经 CDN 缓存约 60 秒， jsDelivr 对 `@main` 分支文件默认缓存 12
 * 小时，`raw.githubusercontent.com` 约 5 分钟。 发版后立刻检查会拿到旧数据（表现为"更新检查延迟"），所以每个请求都拼一个毫秒时间戳， 并显式带上
 * `Cache-Control: no-cache` / `Pragma: no-cache`，保证拿到的是当下这一版。
 *
 * 镜像源与仓库里的 `update.json` 由 `.github/workflows/release.yml` 在每次发版后自动更新。
 */
object UpdateChecker {

  private const val OWNER = "z1298808165"
  private const val REPO = "LocationInfo"

  private const val GITHUB_API = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"
  private const val MIRROR_JSDELIVR = "https://cdn.jsdelivr.net/gh/$OWNER/$REPO@main/update.json"
  private const val MIRROR_RAW = "https://raw.githubusercontent.com/$OWNER/$REPO/main/update.json"

  private const val CONNECT_TIMEOUT_MS = 8_000
  private const val READ_TIMEOUT_MS = 8_000

  private const val TAG = "Update"

  private enum class Kind {
    GITHUB_API,
    UPDATE_JSON,
  }

  private class Source(val name: String, val url: String, val kind: Kind)

  /** 按顺序尝试：主源在前，镜像在后。 */
  private val sources =
      listOf(
          Source("GitHub API", GITHUB_API, Kind.GITHUB_API),
          Source("jsDelivr 镜像", MIRROR_JSDELIVR, Kind.UPDATE_JSON),
          Source("raw 镜像", MIRROR_RAW, Kind.UPDATE_JSON),
      )

  /**
   * 检查是否有新版本。第一个成功的源即为结果，全部失败返回 [UpdateCheck.Failed]。
   *
   * @param currentVersionName 当前安装包的 versionName（来自 `BuildConfig`）
   * @param currentVersionCode 当前安装包的 versionCode；`update.json` 源会用它做二次判断
   */
  suspend fun check(currentVersionName: String, currentVersionCode: Int): UpdateCheck =
      withContext(Dispatchers.IO) {
        val attempts = mutableListOf<String>()

        for (source in sources) {
          val info =
              try {
                source.fetch()
              } catch (t: Throwable) {
                val reason = "${source.name}：${t.message ?: t.javaClass.simpleName}"
                attempts += reason
                AppLog.add(TAG, reason)
                continue
              }

          if (info == null || info.versionName.isBlank()) {
            val reason = "${source.name}：返回内容无法解析"
            attempts += reason
            AppLog.add(TAG, reason)
            continue
          }

          AppLog.add(TAG, "${source.name} 返回 ${info.versionName}（当前 $currentVersionName）")
          val newer = isNewer(info, currentVersionName, currentVersionCode)
          return@withContext if (newer) UpdateCheck.Available(info)
          else UpdateCheck.UpToDate(currentVersionName)
        }

        UpdateCheck.Failed(
            message = "所有检查源都不可用，请检查网络后重试。",
            attempts = attempts,
        )
      }

  /** 版本比较：版本名（按段数值比较）优先，`update.json` 带 versionCode 时再比一次。 */
  private fun isNewer(info: UpdateInfo, currentName: String, currentCode: Int): Boolean {
    val byName = compareVersions(info.versionName, currentName)
    if (byName != 0) return byName > 0
    return info.versionCode > 0 && currentCode > 0 && info.versionCode > currentCode
  }

  /**
   * 比较两个版本名，返回 >0 表示 [a] 更新。
   *
   * 只比数字段（`1.2.10` > `1.2.9`）；`1.1.0-beta1` 这类预发布后缀按"比正式版旧"处理。
   */
  internal fun compareVersions(a: String, b: String): Int {
    fun core(v: String) = v.trim().removePrefix("v").removePrefix("V")
    val aCore = core(a)
    val bCore = core(b)
    val aPre = aCore.contains('-')
    val bPre = bCore.contains('-')

    val aParts = aCore.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    val bParts = bCore.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    val size = maxOf(aParts.size, bParts.size)
    for (i in 0 until size) {
      val diff = (aParts.getOrElse(i) { 0 }) - (bParts.getOrElse(i) { 0 })
      if (diff != 0) return diff
    }
    // 数字段相同：正式版 > 预发布版
    return when {
      aPre == bPre -> 0
      aPre -> -1
      else -> 1
    }
  }

  private fun Source.fetch(): UpdateInfo? {
    val body = get(withCacheBuster(url), acceptGithubJson = kind == Kind.GITHUB_API)
    return when (kind) {
      Kind.GITHUB_API -> parseGithubRelease(body, name)
      Kind.UPDATE_JSON -> parseUpdateJson(body, name)
    }
  }

  /** 拼时间戳参数，绕过各层 CDN 缓存。 */
  private fun withCacheBuster(url: String): String {
    val separator = if (url.contains('?')) '&' else '?'
    return "$url${separator}t=${System.currentTimeMillis()}"
  }

  private fun get(url: String, acceptGithubJson: Boolean): String {
    val connection =
        (URL(url).openConnection() as HttpURLConnection).apply {
          connectTimeout = CONNECT_TIMEOUT_MS
          readTimeout = READ_TIMEOUT_MS
          requestMethod = "GET"
          instanceFollowRedirects = true
          setRequestProperty("User-Agent", "LocationInfo-Android")
          setRequestProperty("Cache-Control", "no-cache")
          setRequestProperty("Pragma", "no-cache")
          if (acceptGithubJson) setRequestProperty("Accept", "application/vnd.github+json")
        }
    return try {
      val code = connection.responseCode
      if (code !in 200..299) throw IllegalStateException("HTTP $code")
      connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    } finally {
      quietly { connection.disconnect() }
    }
  }

  private fun parseGithubRelease(body: String, source: String): UpdateInfo {
    val json = JSONObject(body)
    val tag = json.optString("tag_name")
    val htmlUrl = json.optString("html_url")
    val assets = json.optJSONArray("assets")
    val apkUrl =
        (0 until (assets?.length() ?: 0))
            .mapNotNull { assets?.optJSONObject(it) }
            .firstOrNull { it.optString("name").endsWith(".apk", ignoreCase = true) }
            ?.optString("browser_download_url")
            .orEmpty()

    return UpdateInfo(
        versionName = tag.removePrefix("v").removePrefix("V"),
        versionCode = 0,
        downloadUrl = apkUrl.ifBlank { htmlUrl },
        releaseUrl = htmlUrl,
        changelog = json.optString("body").trim().take(1500),
        publishedAt = json.optString("published_at"),
        source = source,
    )
  }

  private fun parseUpdateJson(body: String, source: String): UpdateInfo {
    val json = JSONObject(body)
    return UpdateInfo(
        versionName = json.optString("versionName").removePrefix("v").removePrefix("V"),
        versionCode = json.optInt("versionCode", 0),
        downloadUrl = json.optString("downloadUrl"),
        releaseUrl = json.optString("releaseUrl"),
        changelog = json.optString("changelog").trim().take(1500),
        publishedAt = json.optString("publishedAt"),
        source = source,
    )
  }
}
