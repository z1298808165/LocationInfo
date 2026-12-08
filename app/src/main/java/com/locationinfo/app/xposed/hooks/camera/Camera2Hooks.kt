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
import com.locationinfo.app.core.util.quietly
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
   * 接管会话首次配置失败后，**原样再试一次**的延后时间。
   *
   * 真机 MTK 上第一次带假面的 `endConfigure` 会被 HAL 拒（`-38`），隔一会儿同样参数就能过； 300ms 是实测能过、又不至于让用户明显感觉到「相机慢了一拍」的值。
   */
  private const val HIJACK_RETRY_DELAY_MS = 300L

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
    hookBuildTargets(ctx)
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
        "会话创建拦截 method=${chain.executable.name} hijack=${CameraSurfaceMap.shouldHijack()} " +
            "args=${args.joinToString { it?.javaClass?.simpleName ?: "null" }}",
    )
    if (!CameraSurfaceMap.shouldHijack()) return chain.proceed()
    // 这台摄像头此前被证明「接管不了」：直接放行，别让应用每次都失败一次（前后摄分开记，互不牵连）
    val cameraId =
        runCatching { (chain.thisObject as? android.hardware.camera2.CameraDevice)?.id }.getOrNull()
    if (CameraSurfaceMap.isUnsupported(cameraId)) {
      XLog.i(TAG, "摄像头 $cameraId 此前已证明接管不了，直接放行真实相机")
      return chain.proceed()
    }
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

    // 两套参数：`hijackedArgs` 是我们改写后交给原方法的（重试接管用），`realArgs` 是应用原本的
    // （回退真实相机用）。list 分支要分别指向「假 Surface 列表」和「应用原本的列表」。
    val realArgs = args.toTypedArray()
    val hijackedArgs = args.toTypedArray()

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
            hijackedArgs[listIndex] = rewritten
            realArgs[listIndex] = outputs
          }
          is OutputConfiguration -> {
            val revert = rewriteOutputConfigurations(outputs) ?: return chain.proceed()
            undo = revert
            outputsCount = outputs.size
            label = "outputConfigurations"
            // 这两个参数是同一批对象：改写是就地改字段，`undo()` 会把字段还原成真实 Surface
            hijackedArgs[listIndex] = outputs
            realArgs[listIndex] = outputs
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
        hijackedArgs[configurationIndex] = configuration
        realArgs[configurationIndex] = configuration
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
            cameraId = cameraId,
            retryHijacked = { retryOrigin(origin, method, chain.thisObject, hijackedArgs) },
            retryReal = { retryOrigin(origin, method, chain.thisObject, realArgs) },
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
    // 这个隐藏重载的参数本身没被改（改的是 SessionConfiguration 里的字段）：
    // 重试接管时字段仍是假面；回退时 `undo()` 会把字段还原成真实面，所以两套参数相同
    val args = chain.getArgs().toTypedArray()
    val restoreCallback = { quietly { callbackField.set(configuration, inner) } }
    val cameraId =
        runCatching { (chain.thisObject as? android.hardware.camera2.CameraDevice)?.id }.getOrNull()
    val wrapped =
        wrapSessionCallback(
            original = inner,
            undo = {
              revert()
              restoreCallback()
            },
            cameraId = cameraId,
            retryHijacked = { retryOrigin(origin, method, chain.thisObject, args) },
            retryReal = { retryOrigin(origin, method, chain.thisObject, args) },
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

  /**
   * 包一层应用的会话回调：接管失败时先**原样重试一次接管**，再退到真实相机。
   *
   * 真机 MTK（Redmi 13C / HyperOS / Android 16）实测：带假 Surface 的 `endConfigure` 第一次会被 HAL 拒 （`Function
   * not implemented (-38)`），隔一会儿用**同样的参数**再来一次就能成功 —— 所以第一版「失败就回退 真实相机」既浪费了可用的接管机会，又把应用坑了一次。
   *
   * 阶梯：接管会话 → （失败）重试接管 → （失败）回退真实相机 → （失败）把失败交回应用， 并把「这台机器接管不了」记到进程级，避免下次开相机再来一遍。
   */
  private fun wrapSessionCallback(
      original: CameraCaptureSession.StateCallback,
      undo: () -> Unit,
      cameraId: String?,
      retryHijacked: () -> Unit,
      retryReal: () -> Unit,
  ): CameraCaptureSession.StateCallback =
      object : CameraCaptureSession.StateCallback() {
        /** 0 = 首次接管会话，1 = 重试接管会话，2 = 回退真实相机。 */
        private var phase = 0

        override fun onConfigured(session: CameraCaptureSession) {
          // phase >= 2 说明这一发会话是「真实相机」：停掉素材渲染，别和真实预览抢同一个 Surface
          if (phase >= 2 || CameraSurfaceMap.isBypassed()) {
            quietly { CameraSurfaceMap.releaseHijack("onConfigured after bypass") }
          }
          phase = 0
          quietly { original.onConfigured(session) }
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
          if (phase == 0) {
            // 第一发接管会话失败：原样再来一次（不清标记、不拆假面，改回来的话 HAL 反而更难接受）
            phase = 1
            XLog.i(TAG, "接管会话首次配置失败，${HIJACK_RETRY_DELAY_MS}ms 后原样重试一次")
            postRetry(HIJACK_RETRY_DELAY_MS) {
              runCatching { retryHijacked() }
                  .onFailure {
                    XLog.w(TAG, "重试接管会话也失败，回退真实相机", it)
                    fallbackToReal(session)
                  }
            }
          } else {
            fallbackToReal(session)
          }
        }

        /** 退到真实相机：撤掉标记与改写，用应用原本的参数重调原方法。 */
        private fun fallbackToReal(session: CameraCaptureSession) {
          phase = 2
          // 先只置「不再接管」标记 + 还原配置，**不要**拆渲染链路（拆了会让重试报 Surface was abandoned）
          CameraSurfaceMap.markBypassed("onConfigureFailed")
          // 应用手里的 Builder 里可能已经有假目标（addTarget 发生在会话创建之前），回退后必须改回真实
          // Surface，否则它在 onConfigured 里 setRepeatingRequest 会抛 target not part of session
          revertAllRemembered("fallback")
          quietly { undo() }
          postRetry(RETRY_FALLBACK_DELAY_MS) {
            val retried = runCatching { retryReal() }
            if (retried.isFailure) {
              XLog.w(TAG, "回退真实相机失败，把失败交回应用", retried.exceptionOrNull())
              // 按摄像头记：后置被拒不影响前置，应用重开相机时不会再失败一次
              CameraSurfaceMap.noteUnsupported(cameraId, "retry failed")
              CameraSurfaceMap.bypassCurrentDevice("retry failed")
              quietly { original.onConfigureFailed(session) }
            }
          }
        }

        private fun postRetry(delayMs: Long, action: () -> Unit) {
          val posted =
              runCatching {
                    android.os
                        .Handler(android.os.Looper.getMainLooper())
                        .postDelayed(action, delayMs)
                  }
                  .isSuccess
          if (!posted) action()
        }

        override fun onReady(session: CameraCaptureSession) {
          quietly { original.onReady(session) }
        }

        override fun onActive(session: CameraCaptureSession) {
          quietly { original.onActive(session) }
        }

        override fun onClosed(session: CameraCaptureSession) {
          quietly { original.onClosed(session) }
        }

        override fun onSurfacePrepared(session: CameraCaptureSession, surface: Surface) {
          quietly { original.onSurfacePrepared(session, surface) }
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
   * 一个待改写的输出面。
   *
   * 把「用哪个反射字段写回」一起带上（而不是事后靠 `single!!` / `multi!!` 猜）：字段为 null 的分支 只会产出单面槽位、反之只会产出共享列表槽位，恢复闭包因此不需要
   * `!!` 也不会用错字段。
   */
  private class OutputSlot(
      val configuration: OutputConfiguration,
      val surface: Surface,
      val snapshot: List<Surface>?,
      val single: java.lang.reflect.Field?,
      val multi: java.lang.reflect.Field?,
  )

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
    val holders = ArrayList<OutputSlot>(configs.size)
    for (item in configs) {
      val configuration = item as? OutputConfiguration ?: continue
      if (single != null) {
        val surface = runCatching { single.get(configuration) as? Surface }.getOrNull() ?: continue
        holders.add(OutputSlot(configuration, surface, null, single, null))
      } else if (multi != null) {
        val list = runCatching { multi.get(configuration) as? List<*> }.getOrNull() ?: continue
        val surfaces = list.filterIsInstance<Surface>()
        for (surface in surfaces) {
          holders.add(OutputSlot(configuration, surface, surfaces, null, multi))
        }
      }
    }
    if (holders.isEmpty()) return null
    if (CameraSurfaceMap.hasEncoderSurface(holders.map { it.surface })) {
      XLog.i(TAG, "会话里有录像输出，本次不接管相机（HAL 不接受替换后的录像会话）")
      return null
    }
    val replaced = CameraSurfaceMap.hijackCandidates(context, holders.map { it.surface })
    if (replaced.isEmpty()) return null

    val restores = ArrayList<() -> Unit>(replaced.size)
    for (holder in holders) {
      val configuration = holder.configuration
      val surface = holder.surface
      val snapshot = holder.snapshot
      val singleField = holder.single
      val multiField = holder.multi
      val dummy = replaced[surface] ?: continue
      val applied =
          when {
            singleField != null -> runCatching { singleField.set(configuration, dummy) }.isSuccess
            multiField != null && snapshot != null -> {
              val rewritten = snapshot.map { if (it === surface) dummy else it }
              runCatching { multiField.set(configuration, rewritten) }.isSuccess
            }
            else -> false
          }
      if (!applied) continue
      restores.add {
        when {
          singleField != null -> quietly { singleField.set(configuration, surface) }
          multiField != null && snapshot != null ->
              quietly { multiField.set(configuration, snapshot) }
        }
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
          // 第一发会话里 `addTarget` 早于会话创建，这一刻假面还不存在 → 先原样放行并记下来，
          // 等 `CaptureRequest.Builder.build()`（会话已经配好）再把目标换成假面
          rememberTarget(chain.thisObject, target, dummy)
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

  /** 应用加进 `CaptureRequest.Builder` 的一个目标：原始 Surface + 它对应的假 Surface（还没换时为 null）。 */
  private class TargetPair(val original: Surface, var dummy: Surface?)

  /**
   * Builder → 它上面加过的目标。
   *
   * 为什么记 Builder 而不是请求：`addTarget` 发生在「创建会话」之前，那一刻我们还不知道会话会不会成功、 假 Surface 也还没建（假面是在
   * `createCaptureSession` 里才建的）。真机 Android 16 上 `CaptureRequest.Builder(CaptureRequest)`
   * 这个隐藏构造器拿不到，所以只能靠 Builder 这个把手， 用公开的 `removeTarget` / `addTarget` 把目标对齐到会话实际用的是谁。
   */
  private val pendingTargets = java.util.WeakHashMap<Any, MutableList<TargetPair>>()

  private fun rememberTarget(builder: Any?, surface: Surface, dummy: Surface?) {
    if (builder == null) return
    synchronized(pendingTargets) {
      val list = pendingTargets.getOrPut(builder) { ArrayList(2) }
      val existing = list.firstOrNull { it.original === surface }
      if (existing == null) {
        list.add(TargetPair(surface, dummy))
      } else if (existing.dummy == null && dummy != null) {
        existing.dummy = dummy
      }
    }
  }

  /**
   * 把某个 Builder 里的目标对齐到「本次会话实际用的是谁」： 接管成功时原 Surface → 假 Surface，已回退时假 Surface → 原 Surface。
   *
   * @param forceBypass 回退时用：不管当前 `shouldHijack()` 结果，一律改回真实 Surface。
   * @return 实际改动的处数（0 表示不用动）。
   */
  private fun alignBuilderTargets(builder: Any?, forceBypass: Boolean = false): Int {
    if (builder == null) return 0
    val bypassed = forceBypass || CameraSurfaceMap.isBypassed()
    if (!bypassed && !CameraSurfaceMap.shouldHijack()) return 0
    // 先在锁内判断「有没有活要干」：绝大多数 `build()` 调用都是空跑，不该为此复制一份列表（每次拍照/每次
    // 设置重复请求都会走到这里）。判定只看槽位自身状态，不碰 `CameraSurfaceMap` 的锁 —— 两把锁的获取顺序
    // 必须只有一种（`addTarget` 是「先表面锁、后本表锁」），否则会和这里反向死锁。
    val needsWork =
        synchronized(pendingTargets) {
          val pairs = pendingTargets[builder] ?: return 0
          pairs.any { if (bypassed) it.dummy != null else it.dummy == null }
        }
    if (!needsWork) return 0
    val pairs = synchronized(pendingTargets) { pendingTargets[builder]?.toList() } ?: return 0
    if (pairs.isEmpty()) return 0
    val target = builder as? CaptureRequest.Builder ?: return 0
    var changed = 0
    for (pair in pairs) {
      if (bypassed) {
        val dummy = pair.dummy ?: continue
        val removed = runCatching { target.removeTarget(dummy) }.isSuccess
        val added = runCatching { target.addTarget(pair.original) }.isSuccess
        if (removed && added) {
          pair.dummy = null
          changed++
        }
      } else {
        if (pair.dummy != null) continue
        val dummy = CameraSurfaceMap.existingDummyFor(pair.original) ?: continue
        val removed = runCatching { target.removeTarget(pair.original) }.isSuccess
        val added = runCatching { target.addTarget(dummy) }.isSuccess
        if (removed && added) {
          pair.dummy = dummy
          changed++
        }
      }
    }
    return changed
  }

  /** 会话已回退真实相机：把所有记过的 Builder 立刻改回真实 Surface（应用若已提前 build 过就靠这一步）。 */
  private fun revertAllRemembered(reason: String) {
    val builders = synchronized(pendingTargets) { pendingTargets.keys.toList() }
    if (builders.isEmpty()) return
    var reverted = 0
    for (builder in builders) reverted += alignBuilderTargets(builder, forceBypass = true)
    if (reverted > 0) XLog.i(TAG, "请求目标已还原为应用原本的 Surface（$reason，$reverted 处）")
  }

  /**
   * `CaptureRequest.Builder.build()` 之前对齐目标 —— 整个「请求目标」方案的**主路径**。
   *
   * 时序：`addTarget`（会话之前，此时没有假面）→ `createCaptureSession`（建假面、改会话） → `onConfigured` → 应用 `build()` →
   * `setRepeatingRequest`。到 `build()` 这一刻我们才知道这一次 到底接管成功还是回退了，所以对齐放在这里，而不是 `addTarget` 里。
   */
  private fun hookBuildTargets(ctx: HookContext) {
    val owner = ctx.clazz("android.hardware.camera2.CaptureRequest\$Builder") ?: return
    for (method in ctx.anyMethod(owner, "build")) {
      ctx.hook(method, "camera2.buildTargets") { chain: XposedInterface.Chain ->
        val changed = runCatching { alignBuilderTargets(chain.thisObject) }.getOrDefault(0)
        if (changed > 0) XLog.d(TAG, "请求目标已对齐（$changed 处）")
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
   * 最后的兜底：会话已回退真实相机时，把**已经 build 出去**的请求里的假目标换回应用原本的 Surface。
   *
   * 主路径是 `CaptureRequest.Builder.build()` 里的 [alignBuilderTargets] / [revertAllRemembered]（只用公开
   * API）；这里只覆盖「应用在会话失败前就 `build()` 了一份请求并留着」的情况。真机 Android 16 上
   * `CaptureRequest.Builder(CaptureRequest)` 这个隐藏构造器拿不到（`NoSuchMethod`/隐藏 API 拒绝），
   * 所以这条兜底在部分平台**必然失效**，不能当主路径用。
   *
   * **隐藏构造器拿不到时干脆不装这两个 Hook**：`CameraCaptureSessionImpl.setRepeatingRequest` / `capture`
   * 是最常被调用的框架方法之一，多挂一个只会多一份可探测面（隐身要求：少挂框架方法），收益却是 0。
   */
  private fun hookRequestTargets(ctx: HookContext) {
    if (requestBuilderCtor == null) {
      XLog.i(TAG, "隐藏构造器不可用：不装请求目标兜底 Hook（省掉 2 个框架方法拦截）")
      return
    }
    val owner = ctx.clazz("android.hardware.camera2.impl.CameraCaptureSessionImpl")
    if (owner == null) {
      XLog.w(TAG, "找不到 CameraCaptureSessionImpl，请求目标无法还原")
      return
    }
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
   *
   * 构造器为 null 时直接放弃 —— 这个 Hook 本身就在「构造器可用」时才装（见 [hookRequestTargets]）。
   */
  private fun rewriteRequestTargets(request: CaptureRequest?): CaptureRequest? {
    if (request == null) return null
    val ctor = requestBuilderCtor ?: return null
    val dummies = CameraSurfaceMap.dummySurfaces()
    if (dummies.isEmpty()) return request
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
   * 记录「录像输入面」：`MediaCodec.createInputSurface()`。
   *
   * `MediaRecorder.getSurface()` 由 `RecordedMediaHooks` 一并处理（它本来就要挂这个方法来判定「在录视频」）—— **同一个框架方法不挂两个
   * Hook**：每多一个拦截点就多一份可探测面，而且两处逻辑没有必须分开的理由。
   *
   * 用途：会话里出现这类输出时整体放行真实相机 —— MTK 平台实测，带编码器输出的会话只要有一路被 换成我们的 SurfaceTexture，HAL 就拒绝配置，应用直接报「相机打开失败」。
   */
  private fun hookEncoderSurfaces(ctx: HookContext) {
    val codecClass = ctx.clazz("android.media.MediaCodec")
    val codecCreateInput = codecClass?.let { ctx.method(it, "createInputSurface") }
    if (codecCreateInput != null) {
      ctx.hook(codecCreateInput, "camera2.mediaCodecInputSurface") { chain: XposedInterface.Chain ->
        val result = chain.proceed()
        quietly { CameraSurfaceMap.markEncoderSurface(result as? Surface) }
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
      quietly { CameraSurfaceMap.stopAll() }
      synchronized(pendingTargets) { pendingTargets.clear() }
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
      quietly {
        val reader = result as? ImageReader ?: return@quietly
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
