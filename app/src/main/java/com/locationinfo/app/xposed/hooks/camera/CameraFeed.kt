package com.locationinfo.app.xposed.hooks.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.view.Surface
import com.locationinfo.app.core.camera.CameraRules
import com.locationinfo.app.core.model.CameraMedia
import com.locationinfo.app.core.model.CameraMediaKind
import com.locationinfo.app.core.util.quietly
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
  /** 内存数据源（优先）：播放期间不持有任何指向远程文件的 fd。 */
  private var dataSource: android.media.MediaDataSource? = null
  /** 大素材的临时副本（次选）：中性文件名、放在目标应用自己的 cacheDir，播完即删。 */
  private var cacheFile: java.io.File? = null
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
    quietly { player?.setOnPreparedListener(null) }
    quietly { player?.setSurface(null) }
    playerHandler?.post {
      quietly { player?.stop() }
      quietly { player?.release() }
    }
    player = null
    quietly { playerThread?.quitSafely() }
    playerThread = null
    playerHandler = null
    quietly { dataSource?.close() }
    dataSource = null
    cacheFile?.let { file -> quietly { file.delete() } }
    cacheFile = null
    quietly { pfd?.close() }
    pfd = null
    bitmap?.let { quietly { it.recycle() } }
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
    // 同 CameraGlRenderer：线程名保持中性，别让目标应用从 /proc/self/task 看出来
    val thread = HandlerThread("CameraBackground")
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
        quietly { mp.start() }
        positionMs = 0L
        XLog.i(TAG, "[$label] 视频素材开始播放：${media.name}")
      }
      handler.post {
        val source = openVideoSource(context, media)
        if (source == null) {
          XLog.w(TAG, "[$label] 拿不到素材的数据源")
          stop()
          return@post
        }
        dataSource = source.dataSource
        cacheFile = source.cacheFile
        pfd = source.descriptor
        runCatching {
              source.attachTo(mediaPlayer)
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
                quietly {
                  if (mediaPlayer.isPlaying) positionMs = mediaPlayer.currentPosition.toLong()
                }
                if (started) handler.postDelayed(this, 200L)
              }
            }
        )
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
            quietly { descriptor.close() }
          }
        }
        .onFailure { XLog.w(TAG, "[$label] 图片素材解码失败", it) }
        .getOrNull()
  }

  /**
   * 视频素材的数据源，按「痕迹从小到大」三选一。
   *
   * 为什么要分三种：`MediaPlayer` 直接吃远程 fd（`/data/adb/lspd/…`）时，播放期间 `/proc/self/fd` 里的 `readlink`
   * 会把这路径露给目标应用 —— 这是 1.2.0 起就存在的隐身缺口。
   */
  private class VideoSource(
      val dataSource: android.media.MediaDataSource? = null,
      val cacheFile: java.io.File? = null,
      val descriptor: ParcelFileDescriptor? = null,
  ) {
    fun attachTo(mp: MediaPlayer) {
      val memory = dataSource
      val file = cacheFile
      val remote = descriptor
      when {
        memory != null -> mp.setDataSource(memory)
        file != null -> mp.setDataSource(file.absolutePath)
        remote != null -> mp.setDataSource(remote.fileDescriptor)
        else -> error("no video source")
      }
    }
  }

  /** 从内存喂 `MediaPlayer`：不占 fd、不落文件。 */
  private class MaterialDataSource(private val bytes: ByteArray) : android.media.MediaDataSource() {
    override fun getSize(): Long = bytes.size.toLong()

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
      if (position < 0L || position >= bytes.size) return -1
      val count = minOf(size.toLong(), bytes.size - position).toInt()
      System.arraycopy(bytes, position.toInt(), buffer, offset, count)
      return count
    }

    override fun close() = Unit
  }

  /**
   * 打开视频素材：内存数据源 → 目标应用 cache 里的临时副本 → 直接读远程 fd（最后兜底）。
   *
   * 前两种都会**立刻关掉**远程 fd，所以播放期间 `/proc/self/fd` 里没有 lspd 路径。
   */
  private fun openVideoSource(context: Context, media: CameraMedia): VideoSource? {
    val bytes = readMaterialBytes(context, media)
    if (bytes != null) return VideoSource(dataSource = MaterialDataSource(bytes))
    val cached = copyMaterialToCache(context, media)
    if (cached != null) return VideoSource(cacheFile = cached)
    val descriptor = openSource(context, media) ?: return null
    XLog.w(TAG, "[$label] 素材过大且写不了 cache：退回直接读远程文件（/proc/self/fd 会看到 lspd 路径）")
    return VideoSource(descriptor = descriptor)
  }

  /**
   * 整块读出素材；超过 [MAX_IN_MEMORY_BYTES] 或实际大小超出声明时返回 null（不在目标进程里堆几十 MB）。
   *
   * 同一素材的**多路输出共用一份字节**：一次会话最多接管 3 个输出面，每路一条 [CameraFeed]，各自读一份 12 MB 视频就是 36 MB —— 这里做单槽缓存（按素材 id
   * 判定），相机全部关闭时由 [CameraSurfaceMap.stopAll] 调 [clearSharedBytes] 释放。
   */
  private fun readMaterialBytes(context: Context, media: CameraMedia): ByteArray? {
    if (media.sizeBytes <= 0L || media.sizeBytes > MAX_IN_MEMORY_BYTES) return null
    synchronized(sharedLock) {
      val cached = sharedBytes
      if (cached != null && sharedMediaId == media.id) {
        XLog.i(TAG, "[$label] 复用已缓存的素材字节：${cached.size / 1024} KB")
        return cached
      }
    }
    val descriptor = openSource(context, media) ?: return null
    val bytes =
        runCatching {
              descriptor.use { pfd ->
                java.io.FileInputStream(pfd.fileDescriptor).use { input ->
                  val out = java.io.ByteArrayOutputStream(media.sizeBytes.toInt())
                  val chunk = ByteArray(COPY_BUFFER_BYTES)
                  var total = 0L
                  while (total <= MAX_IN_MEMORY_BYTES) {
                    val read = input.read(chunk)
                    if (read <= 0) break
                    total += read
                    out.write(chunk, 0, read)
                  }
                  if (total > MAX_IN_MEMORY_BYTES) null else out.toByteArray()
                }
              }
            }
            .getOrNull()
    if (bytes != null) {
      synchronized(sharedLock) {
        sharedMediaId = media.id
        sharedBytes = bytes
      }
    }
    return bytes
  }

  /** 流式复制到目标应用自己的 `cacheDir`（中性文件名），失败返回 null。 */
  private fun copyMaterialToCache(context: Context, media: CameraMedia): java.io.File? {
    // cacheDir 在极少数被裁剪的 ROM 上可能取不到：拿不到就退回「直接读远程 fd」那条兜底
    val cacheDir = runCatching { context.cacheDir }.getOrNull() ?: return null
    val extension = media.fileName.substringAfterLast('.', "bin").take(5)
    val name = "media_" + Integer.toHexString(media.id.hashCode()) + "." + extension
    val file = java.io.File(cacheDir, name)
    val descriptor = openSource(context, media) ?: return null
    val copied =
        runCatching {
              descriptor.use { pfd ->
                java.io.FileInputStream(pfd.fileDescriptor).use { input ->
                  java.io.FileOutputStream(file, false).use { output ->
                    input.copyTo(output, COPY_BUFFER_BYTES)
                  }
                }
              }
              true
            }
            .getOrDefault(false)
    if (!copied || file.length() <= 0L) {
      file.delete()
      return null
    }
    return file
  }

  companion object {
    private const val TAG = "CamFeed"
    private const val STILL_INTERVAL_MS = 250L

    /** 静止图最长边上限：再大对预览没有意义，只会爆 GL 纹理内存。 */
    private const val MAX_STILL_PX = 1920

    /** 复制素材用的缓冲区。 */
    private const val COPY_BUFFER_BYTES = 64 * 1024

    /**
     * 视频素材走「内存数据源」的上限。
     *
     * 超了就不进内存：目标进程里堆几十 MB 会把应用拖进 GC/OOM（和录像覆盖那边同理），改走 cacheDir 临时副本。 12 MB 覆盖了绝大多数「用来做虚拟摄像头的短视频」。
     */
    private const val MAX_IN_MEMORY_BYTES = 12L * 1024 * 1024

    /** 单槽共享缓存：同一素材的多路输出共用一份字节（见 [readMaterialBytes]）。 */
    private val sharedLock = Any()
    private var sharedMediaId: String? = null
    private var sharedBytes: ByteArray? = null

    /** 相机全部关闭时释放共享字节（[CameraSurfaceMap.stopAll] 调用）。 */
    fun clearSharedBytes() {
      synchronized(sharedLock) {
        sharedMediaId = null
        sharedBytes = null
      }
    }

    /**
     * 打开素材：只走 LSPosed 远程文件（`openRemoteFile`），同进程再兜底本地文件。
     *
     * 为什么不再用导出的 `ContentProvider`：它是**对外可见的组件**，任何应用都能通过
     * `resolveContentProvider("com.locationinfo.app.camera")` 探到模块的存在，与本模块
     * 「不留可探测痕迹」的目标冲突（仓库之前也移除过同类导出接口）。远程文件目录只有模块与 LSPosed 能读， 既不暴露组件、也不依赖目标应用的 provider
     * 解析（真机上系统相机/部分应用压根解析不到）。
     */
    fun openSource(context: Context, media: CameraMedia): ParcelFileDescriptor? {
      val remoteName = CameraRules.remoteFileName(media.fileName)
      val remote = runCatching {
        com.locationinfo.app.xposed.ModuleRef.get()?.openRemoteFile(remoteName)
      }
      remote.getOrNull()?.let {
        return it
      }
      XLog.w(
          TAG,
          "openSource：远程文件不可用（${media.fileName}）：" +
              "${remote.exceptionOrNull()?.javaClass?.simpleName ?: "null"}",
      )
      return runCatching {
            val direct = java.io.File(context.filesDir, CameraRules.DIR_NAME + "/${media.fileName}")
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
