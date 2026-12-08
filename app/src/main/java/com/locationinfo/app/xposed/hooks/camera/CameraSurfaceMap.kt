package com.locationinfo.app.xposed.hooks.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import com.locationinfo.app.core.model.CameraMedia
import com.locationinfo.app.core.model.SimFeature
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.xposed.ModuleState
import com.locationinfo.app.xposed.util.XLog

/**
 * 注入进程里所有「相机 Surface」的登记处。
 *
 * 核心思路（与上游 CamSwap 一致，实现自己写）：**不代理 `CameraDevice`，只换 Surface**。
 * 1. 应用交给相机的每一个预览 Surface，我们交给相机一个同尺寸的「假 Surface」；
 * 2. 假 Surface 的帧由 [CameraGlRenderer.attachDrain] 持续读掉（否则相机 HAL 会在 dequeueBuffer 上阻塞，预览直接卡死）；
 * 3. 应用真正的 Surface 由 [CameraFeed] 用 GL 直接画上我们的素材画面。
 *
 * `ImageReader`（JPEG / YUV）的 Surface **不替换**：拍照要靠真实相机走完采集流程，只是最后把 JPEG 字节换掉 （见 [Camera2Hooks]）。
 */
internal object CameraSurfaceMap {

  private const val TAG = "CamSurface"

  /** 假预览面的默认尺寸：绝大多数设备都支持 1280×720 的预览流。 */
  const val PREVIEW_WIDTH = 1280
  const val PREVIEW_HEIGHT = 720

  /** 每个会话最多接管几个输出面：取景 + 快速预览 + 一路备用，再多就是 8 条链路拖垮相机。 */
  private const val MAX_HIJACKED_SURFACES = 3

  /** 预览链路启动重试次数与间隔（Surface 缓冲区尺寸设置晚于会话创建时用得上）。 */
  private const val MAX_START_ATTEMPTS = 6
  private const val START_RETRY_DELAY_MS = 250L

  private val retryHandler = android.os.Handler(android.os.Looper.getMainLooper())

  private class Entry(
      val original: Surface,
      /** true = Camera1 的预览输出面（没有假目标）；false = Camera2 的预览面（有假目标） */
      val fromCamera1: Boolean = false,
      var dummySurface: Surface? = null,
      var dummyTexture: SurfaceTexture? = null,
      var feed: CameraFeed? = null,
      var mediaId: String = "",
  )

  /** ImageReader 的 Surface 只登记元信息，不替换。 */
  internal class ReaderInfo(val format: Int, val width: Int, val height: Int)

  private val entries = ArrayList<Entry>(8)
  private val readers = ArrayList<Pair<Surface, ReaderInfo>>(4)

  private var camera1SurfaceTexture: SurfaceTexture? = null
  private var camera1TextureSurface: Surface? = null

  @Synchronized
  fun isEnabled(): Boolean =
      runCatching { ModuleState.featureEnabled(SimFeature.CAMERA) }.getOrDefault(false)

  /**
   * 当前进程该用哪个素材：**必须先过能力开关**。
   *
   * 这里踩过一次很严重的坑：只判断「有没有素材」会让 Camera2 在开关关闭时照样接管相机 （`dummyFor` 不经过
   * `shouldHijack`），结果是用户把「启用摄像头模拟」关掉、相机仍然黑屏/被替换 —— 表现为「模块装了就再也用不了相机」。所有取素材的入口都必须走这个函数。
   */
  private fun activeMedia(): CameraMedia? {
    if (!isEnabled()) return null
    return runCatching { ModuleState.config.activeCameraMedia(ModuleState.packageName) }.getOrNull()
  }

  /**
   * 本次相机设备是否已经「放弃接管」。
   *
   * 触发条件：我们改写会话后 HAL 拒绝了配置（MIUI 相机实测会走 onCameraException -> onCameraOpenedFail，应用直接判定相机打不开）。 置位后本次
   * CameraDevice.close() 之前一律放行真实相机 —— 宁可这次没替换，也不能让应用用不了相机。
   */
  @Volatile private var bypassed = false

  /**
   * 本进程里已经证明「这台机器/这个应用接管不了预览」的**摄像头 id**。
   *
   * 为什么按 id 记而不是一个布尔：一台手机前后摄能力不同，后置被拒不代表前置也不行；记成进程级布尔会让 前置白白失去接管机会。拿不到 id（Camera1 / 未知）时才退回
   * [hijackUnsupported] 这个进程级兜底。
   *
   * 为什么必须跨 `CameraDevice.close()` 保留：真机 MTK（HyperOS / Android 16 实测）上会话被改写后 `endConfigure` 返回
   * `Function not implemented (-38)`，而且**同一台相机关掉之前连「用原始 Surface 重试」 也会失败**。若 close
   * 时把标记清掉，应用每次开相机都会失败一次，用户看到的就是「开了实验开关后相机彻底打不开」。
   */
  private val unsupportedCameras = HashSet<String>(2)

  @Volatile private var hijackUnsupported = false

  /** 本次相机是否已放弃接管（`onConfigureFailed` 之后）。 */
  @Synchronized fun isBypassed(): Boolean = bypassed

  /** 这个摄像头是否已被证明接管不了（null = 不知道是哪个摄像头，退回进程级标记）。 */
  @Synchronized
  fun isUnsupported(cameraId: String?): Boolean =
      if (cameraId != null) unsupportedCameras.contains(cameraId) else hijackUnsupported

  /** 记录「这个摄像头接管不了」；[cameraId] 为 null 时记到进程级。 */
  @Synchronized
  fun noteUnsupported(cameraId: String?, reason: String) {
    if (cameraId != null) {
      if (!unsupportedCameras.add(cameraId)) return
      XLog.w(TAG, "摄像头 $cameraId 接管不了（$reason）：之后不再尝试，拍照/录像替换不受影响")
    } else {
      if (hijackUnsupported) return
      hijackUnsupported = true
      XLog.w(TAG, "接管不了且拿不到 camera id（$reason）：本进程内不再尝试")
    }
  }

  /** 能力开关 + 至少一个可用素材 + 没被证明不支持 + 本次会话没被放弃时才接管（否则一律放行真实相机）。 */
  @Synchronized
  fun shouldHijack(): Boolean =
      !bypassed &&
          !hijackUnsupported &&
          isEnabled() &&
          previewReplaceEnabled() &&
          activeMedia() != null

  /** 预览替换是实验性开关（默认关）：关了只替换拍照/录像的成品，不动相机会话。 */
  private fun previewReplaceEnabled(): Boolean =
      runCatching { ModuleState.config.camera.previewReplace }.getOrDefault(false)

  /**
   * 会话配置失败时调用：让本次相机设备不再接管，**但不拆已建立的假 Surface**。
   *
   * 为什么不一起拆：拆渲染链路会 `eglDestroySurface` 掉建在应用 Surface 上的窗口表面，紧接着用原始 Surface 重试创建会话时，框架会报
   * `IllegalArgumentException: Surface was abandoned`。 所以先只置标记并重试，重试也失败再调 [bypassCurrentDevice] 清理。
   */
  @Synchronized
  fun markBypassed(reason: String) {
    XLog.w(TAG, "会话配置失败，本次不再接管相机（$reason），回退真实相机")
    bypassed = true
  }

  /**
   * 会话配置失败且回退也失败时调用：清掉已建立的假 Surface（本次相机设备不再接管）。
   *
   * **不在这里记「这台机器接管不了」** —— 那是 [noteUnsupported] 的职责，它按摄像头 id 记； 这里若顺手把进程级 [hijackUnsupported]
   * 置上，后置失败就会连累前置（2026-12-08 审查发现的回归）。
   */
  @Synchronized
  fun bypassCurrentDevice(reason: String) {
    markBypassed(reason)
    for (entry in entries.toList()) stopEntry(entry)
    entries.clear()
  }

  /**
   * 回退成功（真实相机会话已经配置好）后调用：停掉我们的渲染链路并放掉假 Surface。
   *
   * 为什么要单独一个：`markBypassed` 阶段必须保留假 Surface 撑过「重试创建会话」（拆了会报 `Surface was
   * abandoned`）；但一旦真实会话配好了，还留着渲染链路就会和真实预览抢同一个应用 Surface， 画面上会出现素材与真实画面来回闪。
   */
  @Synchronized
  fun releaseHijack(reason: String) {
    if (entries.isEmpty()) return
    XLog.i(TAG, "已回退真实相机，停止素材渲染（$reason）")
    for (entry in entries.toList()) stopEntry(entry)
    entries.clear()
  }

  // ------------------------------------------------------------------
  // 录像（MediaRecorder / MediaCodec 输入面）登记
  // ------------------------------------------------------------------

  /**
   * 已被应用当作「录像输入面」的 Surface（`MediaRecorder.getSurface()` / `MediaCodec.createInputSurface()`）。
   *
   * 为什么要单独记：MTK 平台（真机 Redmi/MIUI 实测）**只要会话里带编码器输出**，任何一路被换成我们自己的 SurfaceTexture 都会被 HAL
   * 拒绝（`onConfigureFailed` → 应用报「相机打开失败」）。 换预览面、换两路都试过，均失败。所以这类会话整体放行真实相机，只记日志。
   */
  private val encoderSurfaces = ArrayList<Surface>(2)

  @Synchronized
  fun markEncoderSurface(surface: Surface?) {
    if (surface == null) return
    if (encoderSurfaces.none { it === surface }) encoderSurfaces.add(surface)
  }

  @Synchronized
  fun isEncoderSurface(surface: Surface?): Boolean {
    if (surface == null) return false
    return encoderSurfaces.any { it === surface }
  }

  /** 会话里是否带录像输出（带则整体不接管，见上方说明）。 */
  @Synchronized
  fun hasEncoderSurface(candidates: List<Surface>): Boolean =
      candidates.any { isEncoderSurface(it) }

  // ------------------------------------------------------------------
  // ImageReader 登记（拍照 / YUV 流）
  // ------------------------------------------------------------------

  @Synchronized
  fun trackReader(surface: Surface?, format: Int, width: Int, height: Int) {
    if (surface == null) return
    readers.removeAll { it.first === surface }
    readers.add(surface to ReaderInfo(format, width, height))
    XLog.d(TAG, "登记 ImageReader：format=$format size=${width}x$height")
  }

  @Synchronized
  fun readerInfo(surface: Surface?): ReaderInfo? {
    if (surface == null) return null
    return readers.firstOrNull { it.first === surface }?.second
  }

  @Synchronized fun isReaderSurface(surface: Surface?): Boolean = readerInfo(surface) != null

  // ------------------------------------------------------------------
  // Camera2：预览面替换 + 喂帧
  // ------------------------------------------------------------------

  /**
   * 给应用的预览 Surface 造一个假目标；同一个原 Surface 复用同一个假目标。
   *
   * 返回 null 表示「这次不接管」（调用方必须原样放行）。
   */
  @Synchronized
  fun dummyFor(context: Context, original: Surface?, width: Int, height: Int): Surface? {
    if (!shouldHijack()) return null
    if (original == null || !original.isValid) return null
    val media = activeMedia() ?: return null
    val existing = entries.firstOrNull { it.original === original }
    if (existing != null) {
      // 素材换了就重启播放链路，否则应用会一直看到上一段素材
      if (existing.mediaId != media.id) startFeed(context, existing, media)
      return existing.dummySurface
    }
    val entry = Entry(original)
    entries.add(entry)
    val created = createDummy(entry, width, height)
    if (!created) {
      entries.remove(entry)
      return null
    }
    entry.mediaId = media.id
    startFeed(context, entry, media)
    return entry.dummySurface
  }

  /**
   * 接管多个输出面（原 Surface → 假 Surface），但**最多 [max] 个**。
   *
   * 为什么要限量而不是全换：应用一次会话可能开 8 个输出，全换等于 8 条渲染链路 + 8 个 MediaPlayer。 为什么要换不止一个：只换取景面时，其余真实输出仍会让 HAL
   * 按它们自己去配置流组合，部分平台 （MTK 实测）因此拒绝会话；把同一条流上的几个输出一起换掉，组合才稳定。
   *
   * 带编码器输出（`MediaRecorder` / `MediaCodec`）的会话**不会走到这里**：调用方先用 [hasEncoderSurface] 整条放行（见
   * `Camera2Hooks.rewriteSurfaceList`）。
   */
  @Synchronized
  fun hijackCandidates(
      context: Context,
      candidates: List<Surface>,
      max: Int = MAX_HIJACKED_SURFACES,
  ): Map<Surface, Surface> {
    if (!shouldHijack()) return emptyMap()
    val result = LinkedHashMap<Surface, Surface>()
    for (surface in candidates) {
      if (result.size >= max) break
      if (!surface.isValid) continue
      if (isReaderSurface(surface) || isDummy(surface)) {
        XLog.d(TAG, "跳过候选面：${surface}")
        continue
      }
      val dummy = dummyFor(context, surface, PREVIEW_WIDTH, PREVIEW_HEIGHT) ?: continue
      XLog.d(TAG, "接管候选面：$surface -> $dummy")
      result[surface] = dummy
    }
    return result
  }

  /** 当前所有假 Surface（用于把请求里残留的假目标换回去）。 */
  @Synchronized fun dummySurfaces(): List<Surface> = entries.mapNotNull { it.dummySurface }

  /**
   * 当前预览播放到第几毫秒（视频素材）。
   *
   * 拍照要用它：**按下快门那一刻画面上的那一帧**才是应用该拿到的照片。 之前在 Camera2 的拍照路径里写死 0，等于永远截视频第一帧。
   */
  @Synchronized
  fun currentPositionMs(): Long {
    val entry = entries.firstOrNull { it.feed != null } ?: return 0L
    return runCatching { entry.feed?.positionMs() ?: 0L }.getOrDefault(0L)
  }

  /**
   * 已经接管过的原 Surface → 它的假 Surface（**不新建**）。
   *
   * `addTarget` 用这个查表：只有「会话里被我们换掉的那个输出」才改成假 Surface， 其余输出（录像 / 其它
   * ImageReader）保持应用原本的目标，避免「请求目标不在会话里」被 HAL 拒绝。
   */
  @Synchronized
  fun existingDummyFor(original: Surface?): Surface? {
    if (original == null || !shouldHijack()) return null
    return entries.firstOrNull { it.original === original }?.dummySurface
  }

  /** 假目标 → 原 Surface（重写会话输出时用来回填映射）。 */
  @Synchronized
  fun originalOf(dummy: Surface?): Surface? {
    if (dummy == null) return null
    return entries.firstOrNull { it.dummySurface === dummy }?.original
  }

  @Synchronized
  fun isDummy(dummy: Surface?): Boolean {
    if (dummy == null) return false
    return entries.any { it.dummySurface === dummy }
  }

  /** 确保这条原 Surface 上有一条活着的播放链路（会话配置成功后调用）。 */
  @Synchronized
  fun ensureFeed(context: Context, original: Surface?) {
    if (original == null) return
    val media = activeMedia() ?: return
    val entry = entries.firstOrNull { it.original === original } ?: return
    if (entry.feed == null || entry.mediaId != media.id) startFeed(context, entry, media)
  }

  @Synchronized
  fun releaseSurface(original: Surface?) {
    if (original == null) return
    val entry = entries.firstOrNull { it.original === original } ?: return
    stopEntry(entry)
    entries.remove(entry)
  }

  private fun createDummy(entry: Entry, width: Int, height: Int): Boolean {
    val safeWidth = if (width > 0) width else PREVIEW_WIDTH
    val safeHeight = if (height > 0) height else PREVIEW_HEIGHT
    return runCatching {
          val texture = SurfaceTexture(false)
          texture.setDefaultBufferSize(safeWidth, safeHeight)
          val surface = Surface(texture)
          entry.dummyTexture = texture
          entry.dummySurface = surface
          true
        }
        .getOrElse {
          XLog.w(TAG, "创建假预览 Surface 失败", it)
          false
        }
  }

  /**
   * 起一条播放链路；失败时按 [MAX_START_ATTEMPTS] 次重试。
   *
   * 为什么需要重试：应用通常在「会话创建」那一刻才刚把 Surface 的缓冲区尺寸设好，过早 `eglCreateWindowSurface` 会拿到宽高为 0 的表面而失败（真机日志里是
   * `eglError=0x3003`）。 假 Surface 一旦建好就**不再重建**（HAL 已经在往里写，换掉会让相机流水线断）， 换的只是「往应用 Surface 画谁」的那条链路。
   */
  private fun startFeed(context: Context, entry: Entry, media: CameraMedia, attempt: Int = 0) {
    if (entry.dummySurface == null && !createDummy(entry, PREVIEW_WIDTH, PREVIEW_HEIGHT)) return
    entry.feed?.let { old -> quietly { old.stop() } }
    entry.feed = null
    val feed = CameraFeed(context, media, entry.original, "c2")
    if (feed.start()) {
      entry.feed = feed
      entry.mediaId = media.id
      entry.dummyTexture?.let { feed.drain(it) }
      XLog.i(TAG, "预览已替换为素材：${media.name}")
      return
    }
    feed.stop()
    if (attempt < MAX_START_ATTEMPTS) {
      retryHandler.postDelayed(
          {
            synchronized(this) {
              val current = entries.firstOrNull { it.original === entry.original }
              // 期间应用可能已经关了相机 / 换了 Surface，那就别再起
              if (current != null && current.feed == null)
                  startFeed(context, current, media, attempt + 1)
            }
          },
          START_RETRY_DELAY_MS,
      )
      XLog.d(TAG, "预览链路第 ${attempt + 1} 次启动失败，${START_RETRY_DELAY_MS}ms 后重试")
    } else {
      XLog.w(TAG, "预览链路启动失败：${media.name}（保持黑画面，不打断目标应用）")
    }
  }

  private fun stopEntry(entry: Entry) {
    quietly { entry.feed?.stop() }
    entry.feed = null
    entry.dummyTexture?.let { quietly { it.release() } }
    entry.dummyTexture = null
    entry.dummySurface?.let { quietly { it.release() } }
    entry.dummySurface = null
  }

  // ------------------------------------------------------------------
  // Camera1：预览 TEXTURE / SurfaceHolder
  // ------------------------------------------------------------------

  /** Camera1 的素材画面输出面（`new Surface(appTexture)` / `holder.surface`）。 */
  @Synchronized
  fun startCamera1(context: Context, output: Surface?, width: Int, height: Int): CameraFeed? {
    if (!shouldHijack()) return null
    val media = activeMedia() ?: return null
    if (output == null || !output.isValid) return null
    val old = entries.firstOrNull { it.original === output }
    if (old != null) {
      if (old.feed != null && old.mediaId == media.id) return old.feed
      quietly { old.feed?.stop() }
      entries.remove(old)
    }
    val entry = Entry(output, fromCamera1 = true)
    val feed = CameraFeed(context, media, output, "c1")
    if (!feed.start()) {
      feed.stop()
      XLog.w(TAG, "Camera1 预览链路启动失败：${media.name}")
      return null
    }
    entry.feed = feed
    entry.mediaId = media.id
    entries.add(entry)
    XLog.i(TAG, "Camera1 预览已替换为素材：${media.name}")
    return feed
  }

  /**
   * Camera1 的「假预览」纹理：交给相机 HAL 去写，帧由 [CameraFeed] 的渲染器读掉。
   *
   * Camera1 没有会话概念，`setPreviewTexture` 是唯一的接管点，所以这里返回一个新的 `SurfaceTexture`，调用方把它传给原方法即可（原方法的
   * `SurfaceTexture` 参数被替换）。
   */
  @Synchronized
  fun camera1HijackTexture(width: Int, height: Int): SurfaceTexture? {
    camera1SurfaceTexture?.let { quietly { it.release() } }
    camera1TextureSurface?.let { quietly { it.release() } }
    camera1SurfaceTexture = null
    camera1TextureSurface = null
    return runCatching {
          val texture = SurfaceTexture(false)
          texture.setDefaultBufferSize(
              if (width > 0) width else PREVIEW_WIDTH,
              if (height > 0) height else PREVIEW_HEIGHT,
          )
          camera1SurfaceTexture = texture
          camera1TextureSurface = Surface(texture)
          texture
        }
        .getOrElse {
          XLog.w(TAG, "Camera1 假纹理创建失败", it)
          null
        }
  }

  /** 让 Camera1 的假纹理也被持续读掉（否则 HAL 会堵在 dequeueBuffer）。 */
  fun camera1DrainInto(feed: CameraFeed?) {
    val texture = camera1SurfaceTexture ?: return
    feed?.drain(texture)
  }

  @Synchronized
  fun stopCamera1() {
    camera1SurfaceTexture?.let { quietly { it.release() } }
    camera1SurfaceTexture = null
    camera1TextureSurface?.let { quietly { it.release() } }
    camera1TextureSurface = null
    for (entry in entries.filter { it.fromCamera1 }) {
      quietly { entry.feed?.stop() }
      entries.remove(entry)
    }
  }

  /** 释放一切（相机 release / 配置变化 / 进程退出前调用）。 */
  @Synchronized
  fun stopAll() {
    bypassed = false
    for (entry in entries.toList()) stopEntry(entry)
    entries.clear()
    stopCamera1()
    readers.clear()
    // 相机全关了：把「共用的一份视频字节」也放掉（最多 12 MB，不该在关相机后继续占着目标应用的堆）
    CameraFeed.clearSharedBytes()
    XLog.d(TAG, "已释放全部相机 Surface")
  }
}
