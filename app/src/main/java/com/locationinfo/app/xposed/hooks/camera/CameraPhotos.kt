package com.locationinfo.app.xposed.hooks.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import com.locationinfo.app.core.model.CameraMedia
import com.locationinfo.app.core.model.CameraMediaKind
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.xposed.util.XLog
import java.io.ByteArrayOutputStream

/**
 * 把素材当前画面压成一张 JPEG，用于替换目标应用「拍照」拿到的照片。
 *
 * 为什么不用 GL 回读：拍照要的是**当前时刻、完整分辨率**的一帧，而 GL 那条链路的分辨率是应用 Surface 的缓冲区尺寸（往往就是屏幕预览尺寸），回读既慢又会掉帧。这里直接用
 * `MediaMetadataRetriever` 按播放位置截帧（和 `Camera1Handler` 的做法一致），画质和尺寸都更可控， 而且和预览/播放器完全解耦 ——
 * 播放器卡住也能出照片。
 */
internal object CameraPhotos {

  private const val TAG = "CamPhoto"

  /** 生成 JPEG；任何环节失败返回 null（调用方应当放行真实拍照，而不是给应用一张空图）。 */
  fun jpeg(
      context: Context,
      media: CameraMedia,
      width: Int,
      height: Int,
      positionMs: Long,
      maxBytes: Int = Int.MAX_VALUE,
  ): ByteArray? {
    val target = if (width > 0 && height > 0) width to height else null
    val frame = decodeFrame(context, media, positionMs) ?: return null
    var bitmap = frame
    try {
      bitmap = applyTransform(bitmap, media)
      if (target != null) bitmap = fit(bitmap, target.first, target.second)
      val bytes = compress(bitmap, maxBytes)
      if (bytes == null) XLog.w(TAG, "JPEG 压缩失败：${media.name}")
      return bytes
    } finally {
      quietly { bitmap.recycle() }
      if (frame !== bitmap) quietly { frame.recycle() }
    }
  }

  private fun decodeFrame(context: Context, media: CameraMedia, positionMs: Long): Bitmap? {
    val descriptor = CameraFeed.openSource(context, media) ?: return null
    return try {
      if (media.kind == CameraMediaKind.VIDEO) {
        val retriever = MediaMetadataRetriever()
        try {
          retriever.setDataSource(descriptor.fileDescriptor)
          retriever.getFrameAtTime(
              (positionMs * 1000L).coerceAtLeast(0L),
              MediaMetadataRetriever.OPTION_CLOSEST,
          )
        } finally {
          quietly { retriever.release() }
        }
      } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFileDescriptor(descriptor.fileDescriptor, null, bounds)
        val options =
            BitmapFactory.Options().apply {
              inSampleSize = run {
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 4096) sample *= 2
                sample
              }
            }
        BitmapFactory.decodeFileDescriptor(descriptor.fileDescriptor, null, options)
      }
    } catch (t: Throwable) {
      XLog.w(TAG, "截取素材画面失败：${media.name}", t)
      null
    } finally {
      quietly { descriptor.close() }
    }
  }

  /** 素材自带旋转（视频元数据 / 用户手调）与镜像要烘进照片：照片没有 EXIF 会让应用拿到的方向不对。 */
  private fun applyTransform(source: Bitmap, media: CameraMedia): Bitmap {
    val degrees = ((media.rotation % 360) + 360) % 360
    if (degrees == 0 && !media.mirror) return source
    val matrix = Matrix()
    if (degrees != 0) matrix.postRotate(degrees.toFloat())
    if (media.mirror) matrix.postScale(-1f, 1f)
    val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    return if (rotated !== source) rotated else source
  }

  /** 按目标尺寸等比裁切再缩放：和相机输出一样「填满画面」，不出现黑边。 */
  private fun fit(source: Bitmap, width: Int, height: Int): Bitmap {
    val sourceRatio = source.width.toFloat() / source.height
    val targetRatio = width.toFloat() / height
    var cropW = source.width
    var cropH = source.height
    if (sourceRatio > targetRatio) {
      cropW = (source.height * targetRatio).toInt().coerceAtLeast(1)
    } else if (sourceRatio < targetRatio) {
      cropH = (source.width / targetRatio).toInt().coerceAtLeast(1)
    }
    val x = (source.width - cropW) / 2
    val y = (source.height - cropH) / 2
    if (source.width == width && source.height == height) return source
    return Bitmap.createScaledBitmap(
        if (cropW != source.width || cropH != source.height) {
          Bitmap.createBitmap(source, x, y, cropW, cropH)
        } else {
          source
        },
        width,
        height,
        true,
    )
  }

  /** 逐级降质量直到塞进 [maxBytes]（Camera2 要写进真实 JPEG buffer，超容量就写不进去）。 */
  private fun compress(bitmap: Bitmap, maxBytes: Int): ByteArray? {
    for (quality in intArrayOf(90, 80, 70, 60, 50, 40)) {
      val output = ByteArrayOutputStream()
      if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) continue
      val bytes = output.toByteArray()
      if (bytes.size <= maxBytes) return bytes
    }
    return null
  }
}
