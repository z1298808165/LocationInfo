package com.locationinfo.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.locationinfo.app.core.camera.CameraRules
import com.locationinfo.app.core.model.CameraMedia
import com.locationinfo.app.core.model.CameraMediaKind
import com.locationinfo.app.core.util.quietly
import java.io.File

/**
 * 摄像头素材库（**只在管理端进程使用**）。
 *
 * 素材导入后复制进模块私有目录 `files/camera/`，而不是记住用户选的 `content://` 地址： SAF 的授权可以被用户在系统设置里撤销，一旦撤销， 注入进程里的
 * `MediaPlayer` 会在播放中途失败，表现为「画面突然黑掉」。 复制一份几百 KB ~ 几十 MB 的素材换来稳定，值。
 *
 * 注入进程拿不到这里创建的文件（不同 UID），靠 LSPosed 远程文件读取（`CameraLibrary.syncRemote` → `CameraFeed.openSource`）。
 */
object CameraLibrary {

  private const val TAG = "LocationInfo"

  /** 素材目录；回调里会先确保存在。 */
  fun dir(context: Context): File = File(context.filesDir, CameraRules.DIR_NAME).apply { mkdirs() }

  /** 某个素材对应的文件；文件名不合法（历史配置被改坏）时返回 null，绝不拼出目录外的路径。 */
  fun fileOf(context: Context, media: CameraMedia): File? {
    if (!CameraRules.isSafeFileName(media.fileName)) return null
    return File(dir(context), media.fileName)
  }

  fun exists(context: Context, media: CameraMedia): Boolean =
      fileOf(context, media)?.let { it.isFile && it.length() > 0 } ?: false

  /** 导入结果：失败时带一句**人能看懂**的原因（真机上「格式不支持」这种笼统文案没法排障）。 */
  sealed class ImportResult {
    data class Ok(val media: CameraMedia) : ImportResult()

    data class Failed(val reason: String) : ImportResult()
  }

  /**
   * 从 SAF 选中的地址导入素材。
   *
   * 失败原因会写进返回值 + logcat（tag `LocationInfo`）：真机上出现过「选了图就提示格式不支持」， 实际是 `openInputStream` 抛
   * `SecurityException` / 返回 null（云相册、某些图库 provider 的 URI 不能直接当流打开），用 `openFileDescriptor` 兜底就能读到。
   */
  fun import(context: Context, uri: Uri): ImportResult {
    val directory = dir(context)
    // 目录不可写是真实踩过的坑：目录被别的工具（root / 备份还原）建成 root 所有时，
    // 复制会抛 EACCES，而旧代码把它吞成「格式不支持」，完全没法排障。
    if (!directory.isDirectory || !directory.canWrite()) {
      android.util.Log.w(TAG, "import: 素材目录不可写 ${directory.absolutePath}")
      return ImportResult.Failed("素材目录不可写（权限异常），卸载重装模块即可恢复")
    }
    val originalName = queryDisplayName(context, uri)
    val kind = CameraRules.kindOf(originalName)
    val id = AppStore.newId()
    val extension =
        originalName.substringAfterLast('.', "").lowercase().let { ext ->
          // 扩展名也走白名单，避免把 `..` 之类拼进文件名
          if (ext.isNotEmpty() && ext.length <= 5 && ext.all { it in 'a'..'z' || it in '0'..'9' }) {
            ".$ext"
          } else {
            if (kind == CameraMediaKind.VIDEO) ".mp4" else ".jpg"
          }
        }
    val fileName = CameraRules.buildFileName(id, CameraRules.safeBaseName(originalName), extension)
    val target = File(dir(context), fileName)

    val copyFailure = runCatching { copyTo(context, uri, target) }.exceptionOrNull()
    if (copyFailure != null) {
      target.delete()
      android.util.Log.w(TAG, "import: copy failed uri=$uri kind=$kind", copyFailure)
      return ImportResult.Failed(describe(copyFailure))
    }
    if (!target.isFile || target.length() == 0L) {
      target.delete()
      return ImportResult.Failed("文件是空的")
    }
    val media =
        runCatching { probe(context, id, fileName, target, kind) }
            .getOrElse { error ->
              // 元数据读不出来不影响注入：尺寸留 0、类型按扩展名走
              android.util.Log.w(TAG, "import: probe failed, fallback to extension", error)
              CameraMedia(
                  id = id,
                  name = CameraRules.displayName(fileName),
                  fileName = fileName,
                  kind = kind,
                  sizeBytes = target.length(),
              )
            }
    return ImportResult.Ok(media)
  }

  /** 把 content URI 的内容复制到模块目录：先 `openInputStream`，失败再试 `openFileDescriptor`。 */
  private fun copyTo(context: Context, uri: Uri, target: File) {
    val resolver = context.contentResolver
    val stream = resolver.openInputStream(uri)
    if (stream != null) {
      stream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
      return
    }
    val descriptor =
        resolver.openFileDescriptor(uri, "r")
            ?: throw java.io.FileNotFoundException(
                "openInputStream/openFileDescriptor 都返回 null: $uri"
            )
    descriptor.use { pfd ->
      java.io.FileInputStream(pfd.fileDescriptor).use { input ->
        target.outputStream().use { output -> input.copyTo(output) }
      }
    }
  }

  private fun describe(error: Throwable): String =
      when (error) {
        is SecurityException -> "没有读取这个文件的权限（云相册里的图请先下载到本地）"
        is java.io.FileNotFoundException -> "系统里找不到这个文件，换一张本地图片试试"
        is java.io.IOException -> "读取文件失败：${error.message ?: error.javaClass.simpleName}"
        else -> "${error.javaClass.simpleName}: ${error.message ?: "未知错误"}"
      }

  /** 读取素材元信息（尺寸 / 时长 / 视频自带旋转角）。 */
  fun probe(
      context: Context,
      id: String,
      fileName: String,
      file: File,
      kind: CameraMediaKind,
  ): CameraMedia {
    var width = 0
    var height = 0
    var duration = 0L
    var rotation = 0
    if (kind == CameraMediaKind.VIDEO) {
      val retriever = MediaMetadataRetriever()
      try {
        retriever.setDataSource(file.absolutePath)
        width =
            retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
        height =
            retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
        duration =
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: 0L
        // 视频自带的旋转角要由渲染器补回来：MediaPlayer 投到 Surface 上不会自动转。
        rotation =
            CameraRules.normalizeRotation(
                retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
            )
      } catch (t: Throwable) {
        // 元数据读不出来不影响播放（有些容器缺关键帧索引），尺寸留空即可
      } finally {
        quietly { retriever.release() }
      }
    } else {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      quietly { BitmapFactory.decodeFile(file.absolutePath, bounds) }
      width = bounds.outWidth.coerceAtLeast(0)
      height = bounds.outHeight.coerceAtLeast(0)
    }
    return CameraMedia(
        id = id,
        name = CameraRules.displayName(fileName),
        fileName = fileName,
        kind = kind,
        rotation = rotation,
        width = width,
        height = height,
        durationMs = duration,
        sizeBytes = file.length(),
    )
  }

  fun delete(context: Context, media: CameraMedia): Boolean {
    val file = fileOf(context, media) ?: return false
    return runCatching { file.delete() }.getOrDefault(false)
  }

  /**
   * 把素材同步到 LSPosed 的远程文件目录（注入进程靠它拿素材）。
   *
   * 只在「远程目录里没有这个名字、或大小对不上」时才写，所以每次配置发布都调也不会反复搬几百 KB。 服务没连接（LSPosed 没激活）时直接跳过：那种情况下 Hook 本来也不会被注入。
   */
  fun syncRemote(context: Context, media: List<CameraMedia>): Int {
    if (!RemoteBridge.canPushRemoteFiles()) return 0
    val existing = RemoteBridge.listRemoteFiles().toSet()
    var pushed = 0
    for (item in media) {
      val file = fileOf(context, item) ?: continue
      if (!file.isFile) continue
      val remoteName = CameraRules.remoteFileName(item.fileName)
      // 同名文件在远程目录里已经存在就当作已同步（远程目录不暴露大小，重写代价比漏同步更小）
      if (remoteName in existing) continue
      if (RemoteBridge.pushRemoteFile(remoteName, file)) pushed++
    }
    return pushed
  }

  /** 删除素材时把远程副本一起删掉（避免 LSPosed 目录里堆旧素材）。 */
  fun deleteRemote(media: CameraMedia) {
    RemoteBridge.deleteRemoteFile(CameraRules.remoteFileName(media.fileName))
  }

  /** 同步放到后台线程：素材几十 MB 时，在 UI 线程里搬会把界面卡住。 串行执行（单线程池）保证「先导入的那次先写、删除在后」的顺序不会乱。 */
  fun syncRemoteAsync(context: Context, media: List<CameraMedia>) {
    if (media.isEmpty()) return
    syncExecutor.execute { quietly { syncRemote(context, media) } }
  }

  private val syncExecutor: java.util.concurrent.ExecutorService =
      java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "CamMediaSync").apply { isDaemon = true }
      }

  /** 列表用的小缩略图（列表项高度有限，这里按 320px 长边解码，避免一张 4K 图把内存打爆）。 */
  fun thumbnail(context: Context, media: CameraMedia, maxPx: Int = 320): Bitmap? {
    val file = fileOf(context, media) ?: return null
    if (!file.isFile) return null
    return runCatching {
          if (media.kind == CameraMediaKind.VIDEO) {
            val retriever = MediaMetadataRetriever()
            try {
              retriever.setDataSource(file.absolutePath)
              retriever.getFrameAtTime(
                  0L,
                  MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
              )
            } finally {
              runCatching { retriever.release() }
            }
          } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val options =
                BitmapFactory.Options().apply {
                  inSampleSize = run {
                    var sample = 1
                    val longest = maxOf(bounds.outWidth, bounds.outHeight)
                    while (longest / sample > maxPx * 2) sample *= 2
                    sample
                  }
                }
            BitmapFactory.decodeFile(file.absolutePath, options)
          }
        }
        .getOrNull()
        ?.let { bitmap -> scaleTo(bitmap, maxPx) }
  }

  private fun scaleTo(bitmap: Bitmap, maxPx: Int): Bitmap {
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest <= maxPx) return bitmap
    val ratio = maxPx.toFloat() / longest
    val scaled =
        Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    if (scaled !== bitmap) bitmap.recycle()
    return scaled
  }

  private fun queryDisplayName(context: Context, uri: Uri): String {
    val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "media"
    return runCatching {
          context.contentResolver
              .query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
              ?.use { cursor ->
                if (cursor.moveToFirst()) {
                  cursor.getString(0)?.takeIf { it.isNotBlank() } ?: fallback
                } else {
                  fallback
                }
              } ?: fallback
        }
        .getOrDefault(fallback)
  }
}
