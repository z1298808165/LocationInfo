@file:Suppress("DEPRECATION") // Camera1 整个 API 都已废弃，但目标应用仍在用，Hook 必须按原签名来

package com.locationinfo.app.xposed.hooks.camera

import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.view.Surface
import android.view.SurfaceHolder
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.util.XLog
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.Executors

/**
 * Camera1（`android.hardware.Camera`）的画面的替换。
 *
 * 接管点（顺序就是应用真实调用顺序）：
 *
 * | 方法                                  | 处理                                                 |
 * |-------------------------------------|----------------------------------------------------|
 * | `setPreviewTexture(SurfaceTexture)` | 记住应用自己的纹理，把**交给 HAL 的**纹理换成一个只进不出的假纹理              |
 * | `setPreviewDisplay(SurfaceHolder)`  | 交给相机一个假 holder（`getSurface()` 返回假 Surface）         |
 * | `startPreview()`                    | holder 的 Surface 这时候才有效，在这里起「素材 → 应用 Surface」的播放链路 |
 * | `stopPreview()` / `release()`       | 拆掉播放链路与假 Surface                                   |
 * | `takePicture(...)`                  | 用素材当前画面压出的 JPEG 直接回调应用，不再让真实相机拍照                   |
 *
 * 注意：`Camera1` 的预览回调（`setPreviewCallback*` 拿 NV21）**本轮不替换** —— 帧被 HAL 写进了假纹理，回调不会触发。 需要这条的应用（老的视频通话
 * SDK）会看到「画面不动」，属于已知缺口。
 */
internal object Camera1Hooks {

  private const val TAG = "Cam1"

  /** 应用自己的预览纹理（TextureView 那条路）。 */
  private var appTexture: SurfaceTexture? = null

  /** 我们自己造的 `Surface(appTexture)`，渲染目标，停止时要释放。 */
  private var textureSurface: Surface? = null

  /** 应用自己的 SurfaceHolder（SurfaceView 那条路）。 */
  private var appHolder: SurfaceHolder? = null

  private var feed: CameraFeed? = null

  /** 拍照回调要离开相机调用的调用栈：应用可能在同一线程里等回调，同步回调容易死锁。 */
  private val photoExecutor =
      Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "CameraPhoto").apply { isDaemon = true }
      }

  fun install(ctx: HookContext) {
    val cameraClass = ctx.clazz("android.hardware.Camera") ?: return
    hookSetPreviewTexture(ctx, cameraClass)
    hookSetPreviewDisplay(ctx, cameraClass)
    hookStartPreview(ctx, cameraClass)
    hookStopAndRelease(ctx, cameraClass)
    hookTakePicture(ctx, cameraClass, threeArg = true)
    hookTakePicture(ctx, cameraClass, threeArg = false)
    hookSetDisplayOrientation(ctx, cameraClass)
  }

  // -------------------------------------------------------------------------

  private fun hookSetPreviewTexture(ctx: HookContext, cameraClass: Class<*>) {
    val method = ctx.method(cameraClass, "setPreviewTexture", SurfaceTexture::class.java) ?: return
    ctx.hook(method, "camera1.setPreviewTexture") { chain: XposedInterface.Chain ->
      try {
        if (!CameraSurfaceMap.shouldHijack()) {
          chain.proceed()
        } else {
          val incoming = chain.getArg(0) as? SurfaceTexture
          val camera = chain.thisObject as? Camera
          if (incoming == null || camera == null) {
            chain.proceed()
          } else {
            val size = previewSizeOf(camera)
            appTexture = incoming
            appHolder = null
            // 应用的 SurfaceTexture 尺寸必须和相机预览一致，否则 GL 输出会被拉伸
            quietly { incoming.setDefaultBufferSize(size.first, size.second) }
            val output = Surface(incoming)
            textureSurface?.let { quietly { it.release() } }
            textureSurface = output
            stopFeed()
            val started =
                CameraSurfaceMap.startCamera1(appContext(), output, size.first, size.second)
            val hijack = CameraSurfaceMap.camera1HijackTexture(size.first, size.second)
            if (started == null || hijack == null) {
              // 链路起不来就原样放行（chain.proceed() 用的还是应用自己的纹理 = 真实相机预览）
              stopFeed()
              chain.proceed()
            } else {
              feed = started
              CameraSurfaceMap.camera1DrainInto(started)
              XLog.i(TAG, "Camera1 预览已接管（TextureView，${size.first}×${size.second}）")
              chain.proceed(arrayOf<Any>(hijack))
            }
          }
        }
      } catch (t: Throwable) {
        XLog.w(TAG, "setPreviewTexture 处理失败，放行真实相机", t)
        chain.proceed()
      }
    }
  }

  private fun hookSetPreviewDisplay(ctx: HookContext, cameraClass: Class<*>) {
    val method = ctx.method(cameraClass, "setPreviewDisplay", SurfaceHolder::class.java) ?: return
    ctx.hook(method, "camera1.setPreviewDisplay") { chain: XposedInterface.Chain ->
      try {
        if (!CameraSurfaceMap.shouldHijack()) {
          chain.proceed()
        } else {
          val holder = chain.getArg(0) as? SurfaceHolder
          val camera = chain.thisObject as? Camera
          if (holder == null || camera == null) {
            chain.proceed()
          } else {
            val size = previewSizeOf(camera)
            appHolder = holder
            appTexture = null
            releaseTextureSurface()
            stopFeed()
            val hijack = CameraSurfaceMap.camera1HijackTexture(size.first, size.second)
            if (hijack == null) {
              chain.proceed()
            } else {
              // 交给相机一个假 holder：SurfaceView 的 Surface 此刻可能还没建好，
              // 真正的播放链路留到 startPreview 再起（见 hookStartPreview）
              val fakeHolder = FakeSurfaceHolder(Surface(hijack), size.first, size.second)
              XLog.i(TAG, "Camera1 预览已接管（SurfaceView，${size.first}×${size.second}）")
              chain.proceed(arrayOf<Any>(fakeHolder))
            }
          }
        }
      } catch (t: Throwable) {
        XLog.w(TAG, "setPreviewDisplay 处理失败，放行真实相机", t)
        chain.proceed()
      }
    }
  }

  private fun hookStartPreview(ctx: HookContext, cameraClass: Class<*>) {
    val method = ctx.method(cameraClass, "startPreview") ?: return
    ctx.hook(method, "camera1.startPreview") { chain: XposedInterface.Chain ->
      val result = chain.proceed()
      try {
        val holder = appHolder
        val camera = chain.thisObject as? Camera
        if (holder != null && camera != null && CameraSurfaceMap.shouldHijack() && feed == null) {
          val surface = runCatching { holder.surface }.getOrNull()
          val size = previewSizeOf(camera)
          if (surface != null && surface.isValid) {
            CameraSurfaceMap.startCamera1(appContext(), surface, size.first, size.second)?.let {
              feed = it
              CameraSurfaceMap.camera1DrainInto(it)
              XLog.i(TAG, "SurfaceView 预览链路已启动（${size.first}×${size.second}）")
            }
          }
        }
      } catch (t: Throwable) {
        XLog.w(TAG, "startPreview 后处理失败", t)
      }
      result
    }
  }

  private fun hookStopAndRelease(ctx: HookContext, cameraClass: Class<*>) {
    val stop = ctx.method(cameraClass, "stopPreview")
    if (stop != null) {
      ctx.hook(stop, "camera1.stopPreview") { chain: XposedInterface.Chain ->
        stopFeed()
        chain.proceed()
      }
    }
    val release = ctx.method(cameraClass, "release")
    if (release != null) {
      ctx.hook(release, "camera1.release") { chain: XposedInterface.Chain ->
        stopFeed()
        releaseTextureSurface()
        appTexture = null
        appHolder = null
        CameraSurfaceMap.stopCamera1()
        chain.proceed()
      }
    }
  }

  private fun hookSetDisplayOrientation(ctx: HookContext, cameraClass: Class<*>) {
    // 只记录，方便排查「画面方向不对」；真正的旋转由素材配置控制
    val method =
        ctx.method(cameraClass, "setDisplayOrientation", Int::class.javaPrimitiveType!!) ?: return
    ctx.hook(method, "camera1.setDisplayOrientation") { chain: XposedInterface.Chain ->
      quietly {
        val degrees = chain.getArg(0) as? Int ?: 0
        XLog.d(TAG, "setDisplayOrientation=$degrees")
      }
      chain.proceed()
    }
  }

  /**
   * 拍照替换。
   *
   * 应用拿到的是我们自己压的 JPEG，**不会**调用原始 `takePicture` —— 否则真实相机会把当前真实场景拍下来 写进回调，虚拟摄像头就漏了。
   */
  private fun hookTakePicture(ctx: HookContext, cameraClass: Class<*>, threeArg: Boolean) {
    val types =
        if (threeArg) {
          arrayOf<Class<*>>(
              Camera.ShutterCallback::class.java,
              Camera.PictureCallback::class.java,
              Camera.PictureCallback::class.java,
          )
        } else {
          arrayOf<Class<*>>(
              Camera.ShutterCallback::class.java,
              Camera.PictureCallback::class.java,
              Camera.PictureCallback::class.java,
              Camera.PictureCallback::class.java,
          )
        }
    val method = ctx.method(cameraClass, "takePicture", *types) ?: return
    ctx.hook(method, "camera1.takePicture${if (threeArg) "3" else "4"}") {
        chain: XposedInterface.Chain ->
      val media = CameraFeed.activeMedia()
      val camera = chain.thisObject as? Camera
      val fakePhoto =
          runCatching { com.locationinfo.app.xposed.ModuleState.config.camera.fakePhoto }
              .getOrDefault(true)
      // 拍照替换不需要动相机会话（只回调我们压的 JPEG），所以**不能**用 shouldHijack()：
      // 它包含实验性的「预览也替换」开关，关着（默认）时会把拍照替换一起挡掉。
      if (!CameraSurfaceMap.isEnabled() || media == null || camera == null || !fakePhoto) {
        chain.proceed()
      } else {
        val shutter = chain.getArg(0) as? Camera.ShutterCallback
        val jpeg = chain.getArg(if (threeArg) 2 else 3) as? Camera.PictureCallback
        val size = previewSizeOf(camera)
        // 先回调快门（应用要靠它播快门音），再在后台线程压图并回调 JPEG
        quietly { shutter?.onShutter() }
        photoExecutor.execute {
          val bytes =
              CameraPhotos.jpeg(
                  context = appContext(),
                  media = media,
                  width = size.first,
                  height = size.second,
                  positionMs = feed?.positionMs() ?: 0L,
              )
          if (bytes == null) {
            XLog.w(TAG, "拍照替换失败：素材解码不出来（本次拍照被丢弃）")
          } else {
            runCatching { jpeg?.onPictureTaken(bytes, camera) }
                .onFailure { XLog.w(TAG, "回调应用的 PictureCallback 失败", it) }
            XLog.i(TAG, "已用素材画面替换拍照结果：${bytes.size} 字节")
          }
        }
        null
      }
    }
  }

  // -------------------------------------------------------------------------

  private fun stopFeed() {
    quietly { feed?.stop() }
    feed = null
  }

  private fun releaseTextureSurface() {
    textureSurface?.let { quietly { it.release() } }
    textureSurface = null
  }

  /** 起不来链路时把应用纹理原样还给相机（不能让它停在「我们改过但没接管」的状态）。 */
  /** 相机预览尺寸（取不到时用 1280×720，几乎所有设备都支持）。 */
  private fun previewSizeOf(camera: Camera): Pair<Int, Int> {
    return runCatching {
          val size = camera.parameters.previewSize
          if (size != null && size.width > 0 && size.height > 0) size.width to size.height
          else CameraSurfaceMap.PREVIEW_WIDTH to CameraSurfaceMap.PREVIEW_HEIGHT
        }
        .getOrDefault(CameraSurfaceMap.PREVIEW_WIDTH to CameraSurfaceMap.PREVIEW_HEIGHT)
  }

  private fun appContext(): android.content.Context =
      CameraEnv.context() ?: error("Application context unavailable")

  /** 假 SurfaceHolder：只提供 Surface，回调用不到（Camera 内部只会读 `getSurface()`）。 */
  private class FakeSurfaceHolder(
      private val surface: Surface,
      private val width: Int,
      private val height: Int,
  ) : SurfaceHolder {
    override fun addCallback(callback: SurfaceHolder.Callback?) = Unit

    override fun removeCallback(callback: SurfaceHolder.Callback?) = Unit

    override fun isCreating(): Boolean = true

    @Deprecated("Deprecated in Java") override fun setType(type: Int) = Unit

    @Deprecated("Deprecated in Java") override fun setFixedSize(width: Int, height: Int) = Unit

    @Deprecated("Deprecated in Java") override fun setSizeFromLayout() = Unit

    override fun setFormat(format: Int) = Unit

    override fun setKeepScreenOn(screenOn: Boolean) = Unit

    override fun lockCanvas(): Canvas? = null

    override fun lockCanvas(dirty: Rect?): Canvas? = null

    override fun unlockCanvasAndPost(canvas: Canvas?) = Unit

    override fun getSurface(): Surface = surface

    override fun getSurfaceFrame(): Rect = Rect(0, 0, width, height)
  }
}
