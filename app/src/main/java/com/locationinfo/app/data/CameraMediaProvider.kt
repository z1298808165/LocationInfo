package com.locationinfo.app.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.locationinfo.app.BuildConfig
import com.locationinfo.app.core.camera.CameraRules
import java.io.File
import java.io.FileNotFoundException

/**
 * 把「当前选中的摄像头素材」以只读文件描述符的形式交给注入进程。
 *
 * 为什么必须有它：注入代码运行在**目标应用**的进程里（不同 UID），读不到模块私有目录
 * `files/camera/…`。`ContentResolver.openFileDescriptor` 是唯一既不需要存储权限、也不需要把素材放到 sdcard（目标应用未必有读
 * sdcard 的权限）的通道。
 *
 * URI 形状：`content://<applicationId>.camera/media/<fileName>`，只允许单个安全文件名 —— 拒绝 `..` 与任何路径分隔符，因此读不到
 * `camera/` 以外的文件。
 *
 * 安全代价（需知悉）：provider 是导出的、且没加自定义权限；任何应用只要猜到文件名就能读到这份素材。 文件名里带随机 id，且这里只回放
 * **用户自己选择用来做虚拟摄像头**的素材，因此按「不泄露其它配置」处理； 如果将来要更严，可以改成由管理端 `grantUriPermission` 逐包授权。
 */
class CameraMediaProvider : ContentProvider() {

  override fun onCreate(): Boolean = true

  override fun getType(uri: Uri): String? =
      if (uri.pathSegments.firstOrNull() == SEGMENT_MEDIA) "application/octet-stream" else null

  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    // 只读：素材永远不该被目标应用改写（写权限会让它污染配置目录）
    if (mode != "r" && mode != "rt") throw FileNotFoundException("read-only provider: $mode")
    val file = resolve(uri) ?: throw FileNotFoundException(uri.toString())
    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
  }

  override fun query(
      uri: Uri,
      projection: Array<out String>?,
      selection: String?,
      selectionArgs: Array<out String>?,
      sortOrder: String?,
  ): Cursor? = null

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

  override fun update(
      uri: Uri,
      values: ContentValues?,
      selection: String?,
      selectionArgs: Array<out String>?,
  ): Int = 0

  /** URI → 文件；任何不合规的段都直接判 null（不抛异常，调用方统一按「不存在」处理）。 */
  private fun resolve(uri: Uri): File? {
    val segments = uri.pathSegments
    if (segments.size != 2 || segments[0] != SEGMENT_MEDIA) return null
    val name = segments[1]
    if (!CameraRules.isSafeFileName(name)) return null
    val context = context ?: return null
    val file = File(CameraLibrary.dir(context), name)
    return file.takeIf { it.isFile }
  }

  companion object {
    private const val SEGMENT_MEDIA = "media"

    /** provider authority 跟着 applicationId 走，debug / release 都能对上。 */
    val AUTHORITY: String = "${BuildConfig.APPLICATION_ID}.camera"

    /** 注入进程唯一会拼的 URI：按素材文件名取 PFD。 */
    fun uriFor(fileName: String): Uri = Uri.parse("content://$AUTHORITY/$SEGMENT_MEDIA/$fileName")
  }
}
