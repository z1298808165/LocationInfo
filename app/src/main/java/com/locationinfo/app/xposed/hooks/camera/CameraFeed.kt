package com.locationinfo.app.xposed.hooks.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.view.Surface
import com.locationinfo.app.core.model.CameraMedia
import com.locationinfo.app.core.model.CameraMediaKind
import com.locationinfo.app.data.CameraMediaProvider
import com.locationinfo.app.xposed.ModuleState
import com.locationinfo.app.xposed.util.XLog

/**
 * 一条「素材 → 应用 Surface」的播放链路。
 *
 * 结构是两层：
 * 1. [CameraGlRenderer] 把画面画进应用自己的 Surface；
 * 2. 视频用框架自带的 `MediaPlayer` 解到 renderer 的输入纹理上（本仓库不允许新增 ExoPlayer 依赖， `MediaPlayer` 已经覆盖了本地
 *    MP4/MKV/WebM 的解码、循环与时间轴），图片则直接画位图。
 *
 * 生命周期由 [CameraSurfaceMap] 管，本类只负责「开 / 关 / 换角度」。
 */
internal class CameraFeed(
    private val context: Context,
    private val media: CameraMedia,
    private val outputSurface: Surface,
    private val label: String,
) {

  private var renderer: CameraGlRenderer? = null
  private var player: MediaPlayer? = null
  private var playerThread: HandlerThread? = null
  private var playerHandler: Handler? = null
  private var pfd: ParcelFileDescriptor? = null
  private var bitmap: Bitmap? = null
  private var stillHandler: Handler? = null
  private var stillTask: Runnable? = null

  @Volatile private var positionMs: Long = 0L
  @Volatile private var started = false

  fun start(): Boolean {
    if (started) return true
    val gl = CameraGlRenderer(outputSurface, label)
    val glReady = gl.start()
    if (glReady) {
      gl.setTransform(media.rotation, media.mirror)
      renderer = gl
    } else {
      gl.release()
      // GL 起不来最常见的原因是应用那条 Surface 的缓冲区尺寸此刻还是 0 / 已被占用
      // （真机日志 `eglCreateWindowSurface failed (eglError=0x3003)`）。
      // 视频还有一条退路：让 MediaPlayer 直接往应用 Surface 上出图 —— 失去旋转 / 镜像，
      // 但画面是对的；图片没有退路（必须经过 GL），只能黑屏。
      if (media.kind != CameraMediaKind.VIDEO) {
        XLog.w(TAG, "[$label] GL 不可用，图片素材无法注入")
        return false
      }
      XLog.w(TAG, "[$label] GL 不可用，改用 MediaPlayer 直接输出（旋转 / 镜像不生效）")
    }
    val ok =
        if (media.kind == CameraMediaKind.VIDEO) {
          startVideo(if (glReady) gl else null)
        } else {
          startImage(gl)
        }
    if (!ok) {
      stop()
      return false
    }
    started = true
    return true
  }

  fun rotate(degrees: Int, mirror: Boolean) {
    renderer?.setTransform(degrees, mirror)
  }

  /** 把「交给相机 HAL 的假 SurfaceTexture」挂到渲染线程上持续读掉（见 [CameraGlRenderer.attachDrain]）。 */
  fun drain(texture: android.graphics.SurfaceTexture) {
    renderer?.attachDrain(texture)
  }

  /** 视频当前播放位置（毫秒）：拍照时按同一时刻截帧，照片和预览才对得上。 */
  fun positionMs(): Long = if (media.kind == CameraMediaKind.VIDEO) positionMs else 0L

  fun stop() {
    started = false
    stillTask?.let { task -> stillHandler?.removeCallbacks(task) }
    stillTask = null
    stillHandler = null
    runCatching { player?.setOnPreparedListener(null) }
    runCatching { player?.setSurface(null) }
    playerHandler?.post {
      runCatching { player?.stop() }
      runCatching { player?.release() }
    }
    player = null
    runCatching { playerThread?.quitSafely() }
    playerThread = null
    playerHandler = null
    runCatching { pfd?.close() }
    pfd = null
    bitmap?.let { runCatching { it.recycle() } }
    bitmap = null
    renderer?.release()
    renderer = null
  }

  private fun startVideo(gl: CameraGlRenderer?): Boolean {
    // GL 可用时先解码到中间纹理，才能做旋转 / 镜像；GL 不可用时直接投到应用 Surface
    val input = gl?.inputSurface ?: outputSurface
    if (!input.isValid) return false
    val mediaPlayer = MediaPlayer()
    player = mediaPlayer
    val thread = HandlerThread("CamPlayer-$label")
    runCatching { thread.start() }
        .onFailure {
          return false
        }
    playerThread = thread
    val handler = Handler(thread.looper)
    playerHandler = handler
    mediaPlayer.setOnErrorListener { _, what, extra ->
      // 消费掉错误：不能把异常抛回目标应用的线程；画面停在最后一帧比崩溃好得多
      XLog.w(TAG, "[$label] MediaPlayer 错误 what=$what extra=$extra（保持黑画面，不打断目标应用）")
      true
    }
    return try {
      mediaPlayer.setSurface(input)
      mediaPlayer.isLooping = media.loop
      // 静音：素材音轨默认不播放，避免和正在录音的目标应用互相干扰
      mediaPlayer.setVolume(0f, 0f)
      mediaPlayer.setOnPreparedListener { mp ->
        runCatching { mp.start() }
        positionMs = 0L
        XLog.i(TAG, "[$label] 视频素材开始播放：${media.name}")
      }
      handler.post {
        runCatching { openSource(context, media) }
            .getOrNull()
            ?.let { descriptor ->
              pfd = descriptor
              runCatching {
                    mediaPlayer.setDataSource(descriptor.fileDescriptor)
                    mediaPlayer.prepareAsync()
                  }
                  .onFailure {
                    XLog.w(TAG, "[$label] 视频数据源打开失败", it)
                    stop()
                  }
              // 播放位置每 200ms 采一次：拍照按当前时刻截帧，避免为了 getCurrentPosition 直接读跨线程对象
              handler.post(
                  object : Runnable {
                    override fun run() {
                      runCatching {
                        if (mediaPlayer.isPlaying) positionMs = mediaPlayer.currentPosition.toLong()
                      }
                      if (started) handler.postDelayed(this, 200L)
                    }
                  }
              )
            }
            ?: run {
              XLog.w(TAG, "[$label] 拿不到素材的文件描述符")
              stop()
            }
      }
      true
    } catch (t: Throwable) {
      XLog.w(TAG, "[$label] 启动视频素材失败", t)
      false
    }
  }

  private fun startImage(gl: CameraGlRenderer): Boolean {
    val source = decodeStill(context, media) ?: return false
    bitmap = source
    val handler = Handler(android.os.Looper.getMainLooper())
    stillHandler = handler
    val task =
        object : Runnable {
          override fun run() {
            val current = bitmap ?: return
            gl.drawBitmap(current)
            if (started) handler.postDelayed(this, STILL_INTERVAL_MS)
          }
        }
    stillTask = task
    handler.post(task)
    XLog.i(TAG, "[$label] 图片素材已注入：${media.name} (${source.width}×${source.height})")
    return true
  }

  private fun decodeStill(context: Context, media: CameraMedia): Bitmap? {
    return runCatching {
          val descriptor = openSource(context, media) ?: return null
          try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFileDescriptor(descriptor.fileDescriptor, null, options)
            val sample = run {
              var value = 1
              val longest = maxOf(options.outWidth, options.outHeight)
              while (longest / value > MAX_STILL_PX) value *= 2
              value
            }
            val decode =
                BitmapFactory.Options().apply {
                  inSampleSize = sample
                  inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            BitmapFactory.decodeFileDescriptor(descriptor.fileDescriptor, null, decode)
          } finally {
            runCatching { descriptor.close() }
          }
        }
        .onFailure { XLog.w(TAG, "[$label] 图片素材解码失败", it) }
        .getOrNull()
  }

  companion object {
    private const val TAG = "CamFeed"
    private const val STILL_INTERVAL_MS = 250L

    /** 静止图最长边上限：再大对预览没有意义，只会爆 GL 纹理内存。 */
    private const val MAX_STILL_PX = 1920

    /**
     * 打开素材。三条通道按优先级尝试：
     * 1. **LSPosed 远程文件**（`openRemoteFile`）：官方推荐的跨进程通道，目录只有模块和 LSPosed 能读， 与被注入的应用是谁无关 ——
     *    系统相机、加固应用也能读到；
     * 2. **模块的 ContentProvider**：兼容旧版本（远程文件没同步过去时）；
     * 3. 同进程直读本地文件（调试用）。
     */
    fun openSource(context: Context, media: CameraMedia): ParcelFileDescriptor? {
      val remoteName = com.locationinfo.app.core.camera.CameraRules.remoteFileName(media.fileName)
      val remoteFailure = runCatching {
        com.locationinfo.app.xposed.ModuleRef.get()?.openRemoteFile(remoteName)
      }
      remoteFailure.getOrNull()?.let {
        return it
      }
      val uri: Uri = CameraMediaProvider.uriFor(media.fileName)
      val provider = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }
      provider.getOrNull()?.let {
        return it
      }
      XLog.w(
          TAG,
          "openSource 失败（${media.fileName}）：remote=${remoteFailure.exceptionOrNull()?.javaClass?.simpleName} " +
              "provider=${provider.exceptionOrNull()?.javaClass?.simpleName}",
      )
      return runCatching {
            val direct = java.io.File(context.filesDir, "camera/${media.fileName}")
            if (direct.isFile)
                ParcelFileDescriptor.open(direct, ParcelFileDescriptor.MODE_READ_ONLY)
            else null
          }
          .getOrNull()
    }

    /** 当前进程该用哪个素材（按应用配置优先）；开关关闭或没有素材时返回 null。 */
    fun activeMedia(): CameraMedia? =
        if (!CameraSurfaceMap.isEnabled()) {
          null
        } else {
          runCatching { ModuleState.config.activeCameraMedia(ModuleState.packageName) }.getOrNull()
        }
  }
}
