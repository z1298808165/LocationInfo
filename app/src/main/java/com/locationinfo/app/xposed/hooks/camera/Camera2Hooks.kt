package com.locationinfo.app.xposed.hooks.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.view.Surface
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.ModuleState
import com.locationinfo.app.xposed.util.XLog
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field

/**
 * Camera2（`android.hardware.camera2`）的画面替换。
 *
 * 做法和上游 CamSwap 一致：**不代理 `CameraDevice`，只换 Surface**。
 * 1. 会话创建（`createCaptureSession` 的三种重载）时，把「非 ImageReader」的输出面换成同尺寸的假 Surface —— 假 Surface 由
 *    [CameraGlRenderer.attachDrain] 持续读掉，相机 HAL 不会在 dequeueBuffer 上阻塞；
 * 2. `CaptureRequest.Builder.addTarget(Surface)` 做同样的替换，保证请求的目标属于会话；
 * 3. 应用真正的 Surface 由 [CameraFeed] 用 GL 画上素材画面；
 * 4. `ImageReader` 的 Surface **保留真实的**：拍照要走完真实采集流程，最后一步才把 JPEG 字节换掉 （见
 *    [interceptAcquire]）。YUV_420_888 的 ImageReader 也保留真实 → 见文末缺口说明。
 *
 * **已知缺口**：走 `YUV_420_888` 取帧的应用（微信/WhatsApp/LINE 视频通话、部分扫码 SDK）本轮拿到的仍是真实画面。 需要「内部 ImageReader +
 * MediaCodec 解 YUV」那条更重的链路，属于下一轮。
 */
internal object Camera2Hooks {

  private const val TAG = "Cam2"

  /**
   * `OutputConfiguration` 里装 Surface 的字段。
   *
   * Android 11 起新增「共享输出」(shared surfaces)，实现里同时存在 `mSurface`（主 Surface）与 `mSurfaces`（List）。不同 ROM /
   * 版本可能只保留其中一个，所以两个都探测：找不到 `mSurface` 时退到 `mSurfaces`。否则会话改写会「静默跳过」——addTarget 换成假 Surface、会话输出没换，
   * HAL 直接拒绝配置，应用判定「相机打开失败」（真机 MIUI 相机就是这个表现）。
   */
  private val surfaceField: Field? by lazy { declaredField("mSurface") }

  private val surfacesField: Field? by lazy { declaredField("mSurfaces") }

  private fun declaredField(name: String): Field? =
      runCatching {
            OutputConfiguration::class.java.getDeclaredField(name).apply { isAccessible = true }
          }
          .getOrNull()

  /** 只打一次：把 `OutputConfiguration` 的字段名记进日志，换机型时一眼能核对。 */
  private val fieldsLogged = java.util.concurrent.atomic.AtomicBoolean(false)

  private val sessionOutputsField: Field? by lazy { sessionField("mOutputConfigurations") }

  /**
   * `SessionConfiguration` 自带的会话回调。
   *
   * MiUI 相机走的是**隐藏的** `createCaptureSession(SessionConfiguration)` 单参数内部方法， 回调不是参数而是塞在
   * `SessionConfiguration` 里；只按「参数里找 StateCallback」写会直接放行， 于是 addTarget 换了假 Surface、会话输出却没换 → HAL
   * 拒绝 → 应用报「相机打开失败」。
   */
  private val sessionCallbackField: Field? by lazy { sessionField("mStateCallback") }

  private fun sessionField(name: String): Field? =
      runCatching {
            SessionConfiguration::class.java.getDeclaredField(name).apply { isAccessible = true }
          }
          .getOrNull()

  fun install(ctx: HookContext) {
    hookCreateSessionVariants(ctx)
    hookAddTarget(ctx)
    hookCloseDevice(ctx)
    hookImageReaderNewInstance(ctx)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) hookImageReaderBuilder(ctx)
    hookAcquire(ctx, "acquireNextImage")
    hookAcquire(ctx, "acquireLatestImage")
  }

  // -------------------------------------------------------------------------
  // 会话创建：把非 ImageReader 的输出面换成假 Surface
  // -------------------------------------------------------------------------

  private fun deviceImpl(ctx: HookContext): Class<*>? =
      ctx.clazz("android.hardware.camera2.impl.CameraDeviceImpl")

  /**
   * 拦截**所有**「创建会话」的重载。
   *
   * 为什么不能只 hook `(List, StateCallback, Handler)` 那个：Android 28 / 30 各加了一组 `Executor`
   * 重载（`createCaptureSession(List, Executor, StateCallback)`、
   * `createCaptureSession(SessionConfiguration, Executor, StateCallback)` …）。真机 MiUI 相机走的就是
   * Executor 重载 —— 只 hook Handler 版本的结果是：`addTarget` 被换成了假 Surface、会话输出却没换， HAL
   * 直接拒绝配置，应用判定「相机打开失败」（日志 `setup output configuration number: 8` → `onConfigureFailed` →
   * `onCameraException`）。
   *
   * 所以这里按**方法名**hook 全部重载，参数按类型定位：List / SessionConfiguration 是输出， `StateCallback`
   * 是回调。新增重载也不需要再改代码。
   */
  private fun hookCreateSessionVariants(ctx: HookContext) {
    val owner = deviceImpl(ctx) ?: return
    val methods =
        ctx.anyMethod(owner, "createCaptureSession") +
            ctx.anyMethod(owner, "createCaptureSessionByOutputConfigurations") +
            ctx.anyMethod(owner, "createCaptureSessionByOutputConfigurationsByTypes")
    var installed = 0
    val origins =
        HashMap<java.lang.reflect.Method, XposedInterface.Invoker<*, java.lang.reflect.Method>>()
    for (method in methods) {
      val origin = originInvoker(method)
      if (origin != null) origins[method] = origin
      val id = "camera2.session.${method.name}"
      if (ctx.hook(method, id) { chain -> interceptCreateSession(chain, origins[method]) }) {
        installed++
      }
    }
    XLog.d(TAG, "会话创建重载已接管 $installed 个")
  }

  private fun interceptCreateSession(
      chain: XposedInterface.Chain,
      origin: XposedInterface.Invoker<*, java.lang.reflect.Method>?,
  ): Any? {
    val args = chain.getArgs()
    // 排障用：真机上有过「会话创建根本没被拦到 / 被拦到但提前返回」的情况，先把现场记下来
    XLog.d(
        TAG,
        "会话创建拦截 method=${chain.executable?.name} hijack=${CameraSurfaceMap.shouldHijack()} " +
            "args=${args.joinToString { it?.javaClass?.simpleName ?: "null" }}",
    )
    if (!CameraSurfaceMap.shouldHijack()) return chain.proceed()
    val callbackIndex = args.indexOfFirst { it is CameraCaptureSession.StateCallback }
    val configurationIndex = args.indexOfFirst { it is SessionConfiguration }
    val listIndex = args.indexOfFirst { it is List<*> }

    // 单参数的隐藏重载（`createCaptureSession(SessionConfiguration)`）：回调在 SessionConfiguration 里
    if (callbackIndex < 0) {
      val configuration =
          args.getOrNull(configurationIndex) as? SessionConfiguration ?: return chain.proceed()
      return interceptSessionConfigurationWithoutCallback(chain, configuration, origin)
    }
    val callback = args[callbackIndex] as CameraCaptureSession.StateCallback

    // 取出「原始参数」的副本：回退真实相机时要用它重新调一次原方法
    val originalArgs = args.toTypedArray()

    val undo: (() -> Unit)?
    val outputsCount: Int
    val label: String
    when {
      listIndex >= 0 -> {
        val outputs = args[listIndex] as List<*>
        val first = outputs.firstOrNull()
        when (first) {
          is Surface -> {
            val rewritten = rewriteSurfaceList(outputs)
            if (rewritten == null) return chain.proceed()
            undo = { /* Surface 列表是局部副本，原对象本身没被改，不需要撤销 */ }
            outputsCount = outputs.size
            label = "list"
            originalArgs[listIndex] = rewritten
          }
          is OutputConfiguration -> {
            val revert = rewriteOutputConfigurations(outputs) ?: return chain.proceed()
            undo = revert
            outputsCount = outputs.size
            label = "outputConfigurations"
            originalArgs[listIndex] = outputs
          }
          else -> return chain.proceed()
        }
      }
      configurationIndex >= 0 -> {
        val configuration = args[configurationIndex] as SessionConfiguration
        val configs =
            runCatching { sessionOutputsField?.get(configuration) as? List<*> }.getOrNull()
                ?: return chain.proceed()
        val revert = rewriteOutputConfigurations(configs) ?: return chain.proceed()
        undo = revert
        outputsCount = configs.size
        label = "sessionConfiguration"
        originalArgs[configurationIndex] = configuration
      }
      else -> return chain.proceed()
    }

    if (origin == null) {
      // 没有「原始实现」入口就没法在失败时兜底：宁可不替换，也不能让应用开不了相机
      undo()
      XLog.w(TAG, "拿不到原始调用入口，跳过会话改写")
      return chain.proceed()
    }

    XLog.d(TAG, "会话输出已改写（$label）：$outputsCount 个输出")
    val wrapped =
        wrapSessionCallback(
            original = callback,
            undo = undo,
            retry = { origin.invoke(chain.thisObject, originalArgs) },
        )
    return proceedWithArgs(chain, callbackIndex, wrapped)
  }

  /**
   * 包一层应用的会话回调：**配置失败时把我们改写的东西撤回、退回真实相机再试一次**。
   *
   * 真机实测（MIUI 相机）：会话被改写后 HAL 拒绝 → 应用走 `onCameraException -> onCameraOpenedFail`，直接判定「相机打不开」，相机就废了。
   * 有了这层兜底，接管失败最多是「这次没替换成功」，不会再影响应用本身。
   */
  /**
   * 处理「回调塞在 `SessionConfiguration` 里」的隐藏重载。
   *
   * 做法：改写 `mOutputConfigurations` 里的输出面 + 把 `mStateCallback` 换成我们的包装（失败可回退）， 参数本身不用改，直接
   * `proceed()`。
   */
  private fun interceptSessionConfigurationWithoutCallback(
      chain: XposedInterface.Chain,
      configuration: SessionConfiguration,
      origin: XposedInterface.Invoker<*, java.lang.reflect.Method>?,
  ): Any? {
    val callbackField = sessionCallbackField ?: return chain.proceed()
    val inner =
        runCatching { callbackField.get(configuration) as? CameraCaptureSession.StateCallback }
            .getOrNull() ?: return chain.proceed()
    val configs =
        runCatching { sessionOutputsField?.get(configuration) as? List<*> }.getOrNull()
            ?: return chain.proceed()
    val revert = rewriteOutputConfigurations(configs) ?: return chain.proceed()
    if (origin == null) {
      revert()
      XLog.w(TAG, "拿不到原始调用入口，跳过会话改写")
      return chain.proceed()
    }
    val originalArgs = chain.getArgs().toTypedArray()
    val restoreCallback = { runCatching { callbackField.set(configuration, inner) } }
    val wrapped =
        wrapSessionCallback(
            original = inner,
            undo = {
              revert()
              restoreCallback()
            },
            retry = { origin.invoke(chain.thisObject, originalArgs) },
        )
    if (runCatching { callbackField.set(configuration, wrapped) }.isFailure) {
      revert()
      XLog.w(TAG, "写不回会话回调，跳过会话改写")
      return chain.proceed()
    }
    XLog.d(TAG, "会话输出已改写（内嵌回调）：${configs.size} 个输出")
    return chain.proceed()
  }

  private fun wrapSessionCallback(
      original: CameraCaptureSession.StateCallback,
      undo: () -> Unit,
      retry: () -> Unit,
  ): CameraCaptureSession.StateCallback =
      object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
          runCatching { original.onConfigured(session) }
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
          CameraSurfaceMap.bypassCurrentDevice("onConfigureFailed")
          runCatching { undo() }
          val retried = runCatching { retry() }
          if (retried.isFailure) {
            XLog.w(TAG, "回退真实相机失败，把失败交回应用", retried.exceptionOrNull())
            runCatching { original.onConfigureFailed(session) }
          }
        }

        override fun onReady(session: CameraCaptureSession) {
          runCatching { original.onReady(session) }
        }

        override fun onActive(session: CameraCaptureSession) {
          runCatching { original.onActive(session) }
        }

        override fun onClosed(session: CameraCaptureSession) {
          runCatching { original.onClosed(session) }
        }

        override fun onSurfacePrepared(session: CameraCaptureSession, surface: Surface) {
          runCatching { original.onSurfacePrepared(session, surface) }
        }
      }

  /** 取「原始实现」的调用入口（`Invoker`），拿不到就只能放弃改写。 */
  private fun originInvoker(
      method: java.lang.reflect.Method
  ): XposedInterface.Invoker<*, java.lang.reflect.Method>? =
      runCatching {
            val module = com.locationinfo.app.xposed.ModuleRef.get() ?: return null
            module.getInvoker(method).setType(XposedInterface.Invoker.Type.ORIGIN)
          }
          .getOrNull()

  private fun withArgs(chain: XposedInterface.Chain, index: Int, value: Any): Array<Any> {
    val args = chain.getArgs().toTypedArray()
    if (index < args.size) args[index] = value
    return args
  }

  /**
   * 只把**一个**输出面换成假 Surface（取景那一个），其余保持应用原本的输出。
   *
   * 见 `CameraSurfaceMap.hijackOne` 的说明：MIUI 相机会话有 8 个输出，全量替换会把相机拖垮。
   */
  private fun rewriteSurfaceList(outputs: List<*>): List<Surface>? {
    val context = CameraEnv.context() ?: return null
    val surfaces = outputs.map { it as? Surface ?: return null }
    val dummy = CameraSurfaceMap.hijackOne(context, surfaces) ?: return null
    val result = ArrayList<Surface>(surfaces.size)
    var replaced = false
    for (surface in surfaces) {
      if (!replaced && CameraSurfaceMap.existingDummyFor(surface) === dummy) {
        result.add(dummy)
        replaced = true
      } else {
        result.add(surface)
      }
    }
    return if (replaced) result else null
  }

  /**
   * `OutputConfiguration` 的 Surface 是隐藏字段，只能反射改写。
   *
   * 返回**撤销函数**（把每个 config 的 Surface 还原成应用原来的那个），改写失败返回 null。 撤销函数用于会话配置失败时的「回退真实相机」重试。
   *
   * 兼容两种实现：`mSurface`（单个主 Surface）与 `mSurfaces`（Android 11+ 共享输出的 List）。
   */
  private fun rewriteOutputConfigurations(configs: List<*>): (() -> Unit)? {
    val context = CameraEnv.context() ?: return null
    if (fieldsLogged.compareAndSet(false, true)) {
      XLog.d(
          TAG,
          "OutputConfiguration 字段：${
              OutputConfiguration::class.java.declaredFields.joinToString { it.name }
          }",
      )
    }
    val single = surfaceField
    val multi = surfacesField
    if (single == null && multi == null) {
      XLog.w(TAG, "OutputConfiguration 既没有 mSurface 也没有 mSurfaces，跳过会话改写")
      return null
    }

    // 先把所有候选输出面摊平，挑**一个**接管（见 CameraSurfaceMap.hijackOne）
    val holders = ArrayList<Triple<OutputConfiguration, Surface, List<Surface>?>>(configs.size)
    for (item in configs) {
      val configuration = item as? OutputConfiguration ?: continue
      if (single != null) {
        val surface = runCatching { single.get(configuration) as? Surface }.getOrNull() ?: continue
        holders.add(Triple(configuration, surface, null))
      } else if (multi != null) {
        val list = runCatching { multi.get(configuration) as? List<*> }.getOrNull() ?: continue
        for (element in list) {
          val surface = element as? Surface ?: continue
          holders.add(Triple(configuration, surface, list.filterIsInstance<Surface>()))
        }
      }
    }
    if (holders.isEmpty()) return null
    val dummy = CameraSurfaceMap.hijackOne(context, holders.map { it.second }) ?: return null

    // 找到「哪个 config 的哪一项」对应我们的假 Surface，只改那一个
    val target =
        holders.firstOrNull { CameraSurfaceMap.existingDummyFor(it.second) === dummy }
            ?: return null
    val (configuration, surface, listSnapshot) = target
    val applied =
        if (listSnapshot == null) {
          runCatching { single!!.set(configuration, dummy) }.isSuccess
        } else {
          val rewritten = listSnapshot.map { if (it === surface) dummy else it }
          runCatching { multi!!.set(configuration, rewritten) }.isSuccess
        }
    if (!applied) {
      XLog.w(TAG, "写回 OutputConfiguration 失败，跳过会话改写")
      return null
    }
    XLog.d(TAG, "会话输出已改写：接管 1 个预览面（共 ${holders.size} 个输出）")
    return {
      if (listSnapshot == null) {
        runCatching { single!!.set(configuration, surface) }
      } else {
        runCatching { multi!!.set(configuration, listSnapshot) }
      }
      Unit
    }
  }

  // -------------------------------------------------------------------------
  // 请求目标
  // -------------------------------------------------------------------------

  private fun hookAddTarget(ctx: HookContext) {
    val owner = ctx.clazz("android.hardware.camera2.CaptureRequest\$Builder") ?: return
    val method = ctx.method(owner, "addTarget", Surface::class.java) ?: return
    ctx.hook(method, "camera2.addTarget") { chain: XposedInterface.Chain ->
      try {
        val target = chain.getArg(0) as? Surface
        if (target == null || !CameraSurfaceMap.shouldHijack()) {
          chain.proceed()
        } else if (CameraSurfaceMap.isReaderSurface(target) || CameraSurfaceMap.isDummy(target)) {
          // ImageReader（拍照 / YUV）与已替换过的目标原样放行
          chain.proceed()
        } else {
          // 只重定向「会话里被我们换掉的那个输出」；其它输出保持应用原本的目标，
          // 否则请求目标不在会话里，HAL 会直接拒绝（相机就打不开了）
          val dummy = CameraSurfaceMap.existingDummyFor(target)
          if (dummy == null) {
            chain.proceed()
          } else {
            XLog.d(TAG, "请求目标已重定向：$target -> $dummy")
            proceedWithArgs(chain, 0, dummy)
          }
        }
      } catch (t: Throwable) {
        XLog.w(TAG, "addTarget 处理失败，放行真实目标", t)
        chain.proceed()
      }
    }
  }

  /**
   * 相机关闭时释放我们的渲染链路。
   *
   * 不释放的话，应用每开关一次相机就多留一条「往已经失效的 Surface 上画」的 GL 线程 + MediaPlayer —— 真机上是实打实的泄漏。
   */
  private fun hookCloseDevice(ctx: HookContext) {
    val owner = deviceImpl(ctx) ?: return
    val method = ctx.method(owner, "close") ?: return
    ctx.hook(method, "camera2.close") { chain: XposedInterface.Chain ->
      runCatching { CameraSurfaceMap.stopAll() }.onFailure { XLog.w(TAG, "释放相机 Surface 失败", it) }
      chain.proceed()
    }
  }

  // -------------------------------------------------------------------------
  // ImageReader 登记 + 拍照替换
  // -------------------------------------------------------------------------
  private fun hookImageReaderNewInstance(ctx: HookContext) {
    val owner = ctx.clazz("android.media.ImageReader") ?: return
    val types =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          arrayOf<Class<*>>(
              Int::class.javaPrimitiveType!!,
              Int::class.javaPrimitiveType!!,
              Int::class.javaPrimitiveType!!,
              Int::class.javaPrimitiveType!!,
              Long::class.javaPrimitiveType!!,
          )
        } else {
          arrayOf<Class<*>>(
              Int::class.javaPrimitiveType!!,
              Int::class.javaPrimitiveType!!,
              Int::class.javaPrimitiveType!!,
              Int::class.javaPrimitiveType!!,
          )
        }
    val method = ctx.method(owner, "newInstance", *types) ?: return
    ctx.hook(method, "camera2.imageReaderNewInstance") { chain: XposedInterface.Chain ->
      val result = chain.proceed()
      runCatching {
        val reader = result as? ImageReader ?: return@runCatching
        val width = chain.getArg(0) as? Int ?: 0
        val height = chain.getArg(1) as? Int ?: 0
        val format = chain.getArg(2) as? Int ?: 0
        CameraSurfaceMap.trackReader(reader.surface, format, width, height)
      }
      result
    }
  }

  private fun hookImageReaderBuilder(ctx: HookContext) {
    val owner = ctx.clazz("android.media.ImageReader\$Builder") ?: return
    val method = ctx.method(owner, "build") ?: return
    ctx.hook(method, "camera2.imageReaderBuilder") { chain: XposedInterface.Chain ->
      val result = chain.proceed()
      runCatching {
        val reader = result as? ImageReader ?: return@runCatching
        CameraSurfaceMap.trackReader(
            reader.surface,
            reader.imageFormat,
            reader.width,
            reader.height,
        )
      }
      result
    }
  }

  private fun hookAcquire(ctx: HookContext, name: String) {
    val owner = ctx.clazz("android.media.ImageReader") ?: return
    val method = ctx.method(owner, name) ?: return
    ctx.hook(method, "camera2.$name") { chain: XposedInterface.Chain ->
      val result = chain.proceed()
      try {
        maybeReplaceJpeg(chain.thisObject as? ImageReader, result as? Image)
      } catch (t: Throwable) {
        XLog.w(TAG, "$name 后处理失败（保留真实照片）", t)
      }
      result
    }
  }

  /**
   * 把真实 JPEG 的字节换成素材画面。
   *
   * 为什么这么绕：`Image` 没法凭我们自己 `new` 出来，唯一的可写入口就是它自己的 JPEG plane buffer。 因此保留真实 JPEG 输出、走完一次真实采集，然后把
   * buffer 里的字节整体覆盖 —— 应用读到的就是我们压的 JPEG， 真实照片不会留在应用手里。
   */
  private fun maybeReplaceJpeg(reader: ImageReader?, image: Image?) {
    if (reader == null || image == null) return
    if (!CameraSurfaceMap.shouldHijack()) return
    val fakePhoto = runCatching { ModuleState.config.camera.fakePhoto }.getOrDefault(true)
    if (!fakePhoto) return
    if (image.format != ImageFormat.JPEG) return
    val media = CameraFeed.activeMedia() ?: return
    val planes = runCatching { image.planes }.getOrNull() ?: return
    if (planes.isEmpty()) return
    val plane = planes[0]
    val buffer = runCatching { plane.buffer }.getOrNull() ?: return
    if (buffer.isReadOnly) {
      XLog.d(TAG, "JPEG plane 只读，跳过替换")
      return
    }
    val context = CameraEnv.context() ?: return
    val bytes =
        CameraPhotos.jpeg(
            context = context,
            media = media,
            width = image.width,
            height = image.height,
            positionMs = 0L,
            maxBytes = buffer.capacity(),
        )
    if (bytes == null) {
      XLog.w(TAG, "JPEG 超容量或素材解码失败，保留真实照片")
      return
    }
    buffer.clear()
    buffer.put(bytes)
    buffer.flip()
    XLog.i(TAG, "拍照结果已替换为素材画面：${bytes.size} 字节 / 容量 ${buffer.capacity()}")
  }

  /** 只替换一个位置的参数，其余原样透传（比手拼 `arrayOf(getArg(1)!!, …)` 稳：参数个数变了也不会崩）。 */
  private fun proceedWithArgs(chain: XposedInterface.Chain, index: Int, value: Any): Any? {
    val args = chain.getArgs().toTypedArray()
    if (index >= args.size) return chain.proceed()
    args[index] = value
    return chain.proceed(args)
  }
}
