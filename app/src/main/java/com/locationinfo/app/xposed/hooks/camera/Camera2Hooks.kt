package com.locationinfo.app.xposed.hooks.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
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

  /** 会话配置失败后，回退真实相机的延后时间（旧会话还在拆除时立刻重建会被拒）。 */
  private const val RETRY_FALLBACK_DELAY_MS = 150L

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
    hookRequestTargets(ctx)
    hookEncoderSurfaces(ctx)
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
      if (
          ctx.hook(method, id) { chain -> interceptCreateSession(chain, method, origins[method]) }
      ) {
        installed++
      }
    }
    XLog.d(TAG, "会话创建重载已接管 $installed 个")
  }

  private fun interceptCreateSession(
      chain: XposedInterface.Chain,
      method: java.lang.reflect.Method,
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
      return interceptSessionConfigurationWithoutCallback(chain, configuration, method, origin)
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
            retry = { retryOrigin(origin, method, chain.thisObject, originalArgs) },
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
      method: java.lang.reflect.Method,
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
            retry = { retryOrigin(origin, method, chain.thisObject, originalArgs) },
        )
    if (runCatching { callbackField.set(configuration, wrapped) }.isFailure) {
      revert()
      XLog.w(TAG, "写不回会话回调，跳过会话改写")
      return chain.proceed()
    }
    XLog.d(TAG, "会话输出已改写（内嵌回调）：${configs.size} 个输出")
    return chain.proceed()
  }

  /**
   * 用「原始实现」重放一次会话创建。
   *
   * 必须校验参数个数：`createCaptureSession` 有多个重载，隐藏的单参数版本拿到的 `Invoker` 可能对应另一个重载（真机见过 `Wrong number of
   * arguments; expected 3, got 1`）， 直接调用会抛异常、把本该能用的会话变成失败。
   */
  private fun retryOrigin(
      origin: XposedInterface.Invoker<*, java.lang.reflect.Method>?,
      method: java.lang.reflect.Method,
      receiver: Any?,
      args: Array<Any>,
  ) {
    if (origin == null) error("no origin invoker")
    if (args.size != method.parameterCount) {
      error("origin 参数个数不匹配：method=${method.name}/${method.parameterCount} args=${args.size}")
    }
    try {
      origin.invoke(receiver, *args)
    } catch (e: java.lang.reflect.InvocationTargetException) {
      // 把「原方法内部抛的异常」透出来，否则日志里只有 InvocationTargetException，看不到真因
      throw (e.targetException ?: e)
    }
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
          // 先只置「不再接管」标记 + 还原配置，**不要**拆渲染链路（拆了会让重试报 Surface was abandoned）
          CameraSurfaceMap.markBypassed("onConfigureFailed")
          runCatching { undo() }
          // 失败瞬间立刻重建会话会被框架拒绝（旧会话还在拆除）：延后一点再试
          val posted =
              runCatching {
                    android.os
                        .Handler(android.os.Looper.getMainLooper())
                        .postDelayed(
                            {
                              val retried = runCatching { retry() }
                              if (retried.isFailure) {
                                XLog.w(
                                    TAG,
                                    "回退真实相机失败，把失败交回应用",
                                    retried.exceptionOrNull(),
                                )
                                CameraSurfaceMap.bypassCurrentDevice("retry failed")
                                runCatching { original.onConfigureFailed(session) }
                              }
                            },
                            RETRY_FALLBACK_DELAY_MS,
                        )
                  }
                  .isSuccess
          if (!posted) runCatching { original.onConfigureFailed(session) }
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
   * 把最多 [CameraSurfaceMap.MAX_HIJACKED_SURFACES] 个输出面换成假 Surface，其余保持应用原本的输出。
   *
   * 见 `CameraSurfaceMap.hijackCandidates` 的说明：MIUI 相机会话有 8 个输出，全量替换会把相机拖垮。
   */
  private fun rewriteSurfaceList(outputs: List<*>): List<Surface>? {
    val context = CameraEnv.context() ?: return null
    val surfaces = outputs.map { it as? Surface ?: return null }
    if (CameraSurfaceMap.hasEncoderSurface(surfaces)) {
      XLog.i(TAG, "会话里有录像输出，本次不接管相机（HAL 不接受替换后的录像会话）")
      return null
    }
    val replaced = CameraSurfaceMap.hijackCandidates(context, surfaces)
    if (replaced.isEmpty()) return null
    return surfaces.map { replaced[it] ?: it }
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

    // 摊平所有候选输出面 → 挑最多 N 个接管（预览 + 录像 + 备用）
    val holders = ArrayList<Triple<OutputConfiguration, Surface, List<Surface>?>>(configs.size)
    for (item in configs) {
      val configuration = item as? OutputConfiguration ?: continue
      if (single != null) {
        val surface = runCatching { single.get(configuration) as? Surface }.getOrNull() ?: continue
        holders.add(Triple(configuration, surface, null))
      } else if (multi != null) {
        val list = runCatching { multi.get(configuration) as? List<*> }.getOrNull() ?: continue
        val surfaces = list.filterIsInstance<Surface>()
        for (surface in surfaces) {
          holders.add(Triple(configuration, surface, surfaces))
        }
      }
    }
    if (holders.isEmpty()) return null
    if (CameraSurfaceMap.hasEncoderSurface(holders.map { it.second })) {
      XLog.i(TAG, "会话里有录像输出，本次不接管相机（HAL 不接受替换后的录像会话）")
      return null
    }
    val replaced = CameraSurfaceMap.hijackCandidates(context, holders.map { it.second })
    if (replaced.isEmpty()) return null

    val restores = ArrayList<() -> Unit>(replaced.size)
    for ((configuration, surface, listSnapshot) in holders) {
      val dummy = replaced[surface] ?: continue
      val applied =
          if (listSnapshot == null) {
            runCatching { single!!.set(configuration, dummy) }.isSuccess
          } else {
            val rewritten = listSnapshot.map { if (it === surface) dummy else it }
            runCatching { multi!!.set(configuration, rewritten) }.isSuccess
          }
      if (!applied) continue
      restores.add {
        if (listSnapshot == null) {
          runCatching { single!!.set(configuration, surface) }
        } else {
          runCatching { multi!!.set(configuration, listSnapshot) }
        }
        Unit
      }
    }
    if (restores.isEmpty()) return null
    XLog.d(TAG, "会话输出已改写：接管 ${restores.size} 个输出面（共 ${holders.size} 个）")
    return { restores.forEach { it() } }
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

  /** `CaptureRequest.Builder(CaptureRequest)`：`CaptureRequest` 不可变，还原目标只能复制一份再改。 */
  private val requestBuilderCtor: java.lang.reflect.Constructor<*>? by lazy {
    runCatching {
          CaptureRequest.Builder::class
              .java
              .getDeclaredConstructor(CaptureRequest::class.java)
              .apply { isAccessible = true }
        }
        .getOrNull()
  }

  /**
   * 会话回退成真实相机后，把请求里残留的**假 Surface** 换回应用原本的目标。
   *
   * 场景：`addTarget` 在会话创建之前就把目标换成了我们的假 Surface；如果会话配置失败、我们回退成真实 会话，应用的 `CaptureRequest` 里仍然指向那个假
   * Surface，`setRepeatingRequest` 会抛 `IllegalArgumentException`（目标不在会话里）—— 应用照样用不了相机。
   *
   * 只在「本次相机已放弃接管」时还原：接管成功时请求里的假目标本来就是会话里的合法目标，改回去反而会让 HAL 拒绝。
   *
   * `CaptureRequest` 不可变，只能用隐藏的 `CaptureRequest.Builder(CaptureRequest)` 复制一份再改目标。
   */
  private fun hookRequestTargets(ctx: HookContext) {
    val owner = ctx.clazz("android.hardware.camera2.impl.CameraCaptureSessionImpl")
    if (owner == null) {
      XLog.w(TAG, "找不到 CameraCaptureSessionImpl，请求目标无法还原")
      return
    }
    XLog.d(
        TAG,
        "CameraCaptureSessionImpl 方法：" + owner.declaredMethods.joinToString { it.name },
    )
    for (name in listOf("setRepeatingRequest", "capture")) {
      for (method in ctx.anyMethod(owner, name)) {
        if (method.parameterTypes.firstOrNull() != CaptureRequest::class.java) continue
        ctx.hook(method, "camera2.request.$name") { chain: XposedInterface.Chain ->
          if (!CameraSurfaceMap.isBypassed()) return@hook chain.proceed()
          val request = chain.getArg(0) as? CaptureRequest
          val rewritten = rewriteRequestTargets(request)
          if (rewritten == null || rewritten === request) {
            chain.proceed()
          } else {
            XLog.i(TAG, "请求目标已还原为应用原本的 Surface（会话已回退真实相机）")
            proceedWithArgs(chain, 0, rewritten)
          }
        }
      }
    }
  }

  /**
   * 把请求里的假 Surface 换回原 Surface。
   *
   * **不读请求的 target 列表**（`CaptureRequest.getTargets()` 是隐藏 API，本机隐藏 API 豁免失败， 反射调用会被拒）：改为遍历我们自己发出去的假
   * Surface，逐个 `removeTarget` + `addTarget(原 Surface)`。 不在请求里的 target 调 `removeTarget`
   * 会抛，`runCatching` 忽略即可。
   */
  private fun rewriteRequestTargets(request: CaptureRequest?): CaptureRequest? {
    if (request == null) return null
    val dummies = CameraSurfaceMap.dummySurfaces()
    if (dummies.isEmpty()) return request
    val ctor =
        requestBuilderCtor
            ?: run {
              XLog.w(TAG, "拿不到 CaptureRequest.Builder(CaptureRequest) 构造器，无法还原请求目标")
              return null
            }
    return runCatching {
          @Suppress("UNCHECKED_CAST")
          val builder = ctor.newInstance(request) as CaptureRequest.Builder
          var changed = false
          for (dummy in dummies) {
            val original = CameraSurfaceMap.originalOf(dummy) ?: continue
            val removed = runCatching { builder.removeTarget(dummy) }.isSuccess
            val added = runCatching { builder.addTarget(original) }.isSuccess
            if (added) changed = true
            if (!removed) XLog.d(TAG, "请求里没有该假目标，忽略：$dummy")
          }
          if (changed) builder.build() else request
        }
        .onFailure { XLog.w(TAG, "还原请求目标失败", it) }
        .getOrNull()
  }

  /**
   * 记录「录像输入面」：`MediaRecorder.getSurface()` 与 `MediaCodec.createInputSurface()`。
   *
   * 用途只有一个：会话里出现这类输出时整体放行真实相机 —— MTK 平台实测，带编码器输出的会话只要有一路被 换成我们的 SurfaceTexture，HAL
   * 就拒绝配置，应用直接报「相机打开失败」。
   */
  private fun hookEncoderSurfaces(ctx: HookContext) {
    val recorderClass = ctx.clazz("android.media.MediaRecorder")
    val recorderGetSurface = recorderClass?.let { ctx.method(it, "getSurface") }
    if (recorderGetSurface != null) {
      ctx.hook(recorderGetSurface, "camera2.mediaRecorderSurface") { chain: XposedInterface.Chain ->
        val result = chain.proceed()
        runCatching { CameraSurfaceMap.markEncoderSurface(result as? Surface) }
        result
      }
    }
    val codecClass = ctx.clazz("android.media.MediaCodec")
    val codecCreateInput = codecClass?.let { ctx.method(it, "createInputSurface") }
    if (codecCreateInput != null) {
      ctx.hook(codecCreateInput, "camera2.mediaCodecInputSurface") { chain: XposedInterface.Chain ->
        val result = chain.proceed()
        runCatching { CameraSurfaceMap.markEncoderSurface(result as? Surface) }
        result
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
  /**
   * 登记 `ImageReader`（拍照 JPEG / YUV 流的输出面）。
   *
   * **必须 hook 全部 `newInstance` 重载**：真机 Android 16 上应用调的是 4 参数版本，之前只 hook 了 5 参数版本（以为 4 参数会转发过去）→
   * JPEG reader 没有被登记 → 被当成「预览面」一起换成假 Surface → 会话里没有 JPEG 流 → `onConfigureFailed`，应用报「拍照失败/相机打不开」。
   */
  private fun hookImageReaderNewInstance(ctx: HookContext) {
    val owner = ctx.clazz("android.media.ImageReader") ?: return
    var installed = 0
    for (method in ctx.anyMethod(owner, "newInstance")) {
      if (
          ctx.hook(method, "camera2.imageReaderNewInstance") { chain: XposedInterface.Chain ->
            val result = chain.proceed()
            runCatching {
                  val reader = result as? ImageReader ?: return@runCatching
                  val width = chain.getArg(0) as? Int ?: reader.width
                  val height = chain.getArg(1) as? Int ?: reader.height
                  val format = chain.getArg(2) as? Int ?: reader.imageFormat
                  CameraSurfaceMap.trackReader(reader.surface, format, width, height)
                }
                .onFailure { XLog.w(TAG, "登记 ImageReader 失败", it) }
            result
          }
      ) {
        installed++
      }
    }
    XLog.d(TAG, "ImageReader.newInstance 已接管 $installed 个重载")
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
    // 注意：这里**不能**用 shouldHijack() —— 会话回退真实相机后（bypassed），
    // JPEG 仍然要换成素材，否则「预览真、拍照也真」就完全没效果了。换 JPEG 字节不影响会话。
    if (!CameraSurfaceMap.isEnabled()) return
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
            // 取「按快门那一刻」的播放位置：写死 0 会永远截到视频第一帧
            positionMs = CameraSurfaceMap.currentPositionMs(),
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
