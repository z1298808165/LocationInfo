package com.locationinfo.app.core.camera

import com.locationinfo.app.core.model.CameraMediaKind

/**
 * 摄像头素材的纯字符串规则：**注入进程与 ContentProvider 都走这里**。
 *
 * 为什么单独抽出来：`CameraMediaProvider` 是导出组件，取文件名的路径必须做「只允许一个安全文件名」的校验， 否则
 * `content://…/media/../../shared_prefs/x` 这类请求就能读到模块私有目录里的任意文件。 这段逻辑在 app 进程和注入进程都会被用到，放 `core/`
 * 里才能补 JVM 单测。
 */
object CameraRules {

  /** 素材目录名（模块私有目录下）。 */
  const val DIR_NAME = "camera"

  private const val MAX_NAME_LENGTH = 64

  /** 允许的字符集：字母、数字、点、下划线、短横线。刻意不放 `..` 能拼出路径的字符。 */
  private fun isAllowedChar(c: Char): Boolean =
      c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '.' || c == '_' || c == '-'

  /** 文件名是否安全（可直接拼进模块私有目录）：非空、不超长、无 `/`、不含 `..`、字符集受限。 */
  fun isSafeFileName(name: String): Boolean {
    if (name.isEmpty() || name.length > MAX_NAME_LENGTH) return false
    if (name == "." || name == "..") return false
    if (name.contains("..")) return false
    for (c in name) {
      if (!isAllowedChar(c)) return false
    }
    return true
  }

  /**
   * 把用户看到的名字（原始文件名 / 素材名）压成一个安全后缀前的基名。
   *
   * 返回 null 表示无法产出可用名字（调用方应回落到 `media-<id>`）。
   */
  fun safeBaseName(raw: String): String? {
    val noPath = raw.substringAfterLast('/').substringAfterLast('\\')
    val stem = noPath.substringBeforeLast('.', noPath)
    val builder = StringBuilder(stem.length)
    for (c in stem) {
      builder.append(if (isAllowedChar(c) && c != '.') c else '_')
    }
    val cleaned = builder.toString().trim('_', '-').take(MAX_NAME_LENGTH - 8)
    return cleaned.ifEmpty { null }
  }

  /** 由 id + 基名 + 扩展名拼出安全文件名；任何一环异常都回落到 `media-<id><ext>`。 */
  fun buildFileName(id: String, base: String?, extension: String): String {
    val safeId = id.filter { it in 'a'..'z' || it in '0'..'9' || it in 'A'..'Z' }.take(24)
    val prefix = if (safeId.isEmpty()) "media" else safeId
    val stem = base?.let { safeBaseName(it) } ?: "media"
    return "$prefix-$stem$extension".let { if (isSafeFileName(it)) it else "$prefix$extension" }
  }

  /** 旋转角度收敛到 0 / 90 / 180 / 270（其它值按最近的 90 度取整）。 */
  fun normalizeRotation(degrees: Int): Int {
    val mod = ((degrees % 360) + 360) % 360
    return (Math.round(mod / 90f) * 90) % 360
  }

  /** 按文件扩展名推断素材类型；视频优先（`.mkv` 这类容器没法用 MediaPlayer 解，按视频处理由播放器兜底报错）。 */
  fun kindOf(fileName: String): CameraMediaKind {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return when (ext) {
      "mp4",
      "m4v",
      "webm",
      "mkv",
      "3gp",
      "mov",
      "ts",
      "avi" -> CameraMediaKind.VIDEO
      else -> CameraMediaKind.IMAGE
    }
  }

  /** 展示名：去掉扩展名，过长时截断。 */
  fun displayName(fileName: String): String = fileName.substringBeforeLast('.', fileName).take(40)

  /**
   * 素材在 LSPosed「远程文件」目录里的名字。
   *
   * 前缀 `cam_` 是命名空间：远程目录是所有远程文件共用的平铺目录，加前缀才不会和别的功能撞名。
   */
  fun remoteFileName(fileName: String): String = "cam_$fileName"
}
