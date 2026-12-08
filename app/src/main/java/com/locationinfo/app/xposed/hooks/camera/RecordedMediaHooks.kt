package com.locationinfo.app.xposed.hooks.camera

import android.content.Context
import com.locationinfo.app.core.model.CameraMedia
import com.locationinfo.app.core.model.CameraMediaKind
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.util.XLog
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.io.FileOutputStream
import java.util.WeakHashMap

/**
 * 录像成品替换：**录制结束后把文件换成素材视频**。
 *
 * 为什么不改会话：真机（MTK 平台）实测，只要相机会话里有编码器输出，我们替换任何一路 Surface， HAL
 * 都会拒绝配置，应用直接报「相机打开失败」。所以录像这条路改成「画面照常（真实预览 + 真实录制）， 录完把成品换掉」：
 * 1. 记录 `MediaRecorder.setOutputFile(...)` / `MediaMuxer(String, int)` 给出的成品路径；
 * 2. `MediaRecorder.stop()` / `MediaMuxer.stop()` 返回后，若当前素材是**视频**，用素材覆盖该文件。
 *
 * 代价：录像过程中屏幕上是真实画面（已知悉并接受），但**录下来的文件是素材**；应用不会因为会话被改而报错。 只处理「文件路径」形态的输出；`FileDescriptor` /
 * `OutputStream`（例如直接写 MediaStore URI）无法定位到 具体文件，保持原样并记日志。
 */
internal object RecordedMediaHooks {

  private const val TAG = "CamRecord"

  /** MediaRecorder / MediaMuxer 实例 → 成品文件路径（弱引用，应用释放后自动回收）。 */
  private val outputPaths = WeakHashMap<Any, String>()

  fun install(ctx: HookContext) {
    val recorder = hookRecorder(ctx)
    val muxer = hookMuxer(ctx)
    XLog.i(TAG, "录像成品替换已接管 MediaRecorder=$recorder MediaMuxer=$muxer（${ctx.packageName}）")
  }

  // ------------------------------------------------------------------

  private fun hookRecorder(ctx: HookContext): Int {
    val owner = ctx.clazz("android.media.MediaRecorder")
    if (owner == null) {
      XLog.d(TAG, "找不到 MediaRecorder，录像替换不可用")
      return 0
    }
    var count = 0
    // setOutputFile(String) / setOutputFile(File)：只有能落到具体路径的重载才有意义
    for (method in ctx.anyMethod(owner, "setOutputFile")) {
      val first = method.parameterTypes.firstOrNull() ?: continue
      if (first != String::class.java && first != File::class.java) continue
      if (
          ctx.hook(method, "camera.recorder.output") { chain: XposedInterface.Chain ->
            val result = chain.proceed()
            runCatching {
                  val path =
                      when (val target = chain.getArg(0)) {
                        is String -> target
                        is File -> target.absolutePath
                        else -> null
                      }
                  if (!path.isNullOrBlank()) remember(chain.thisObject, path)
                }
                .onFailure { XLog.w(TAG, "记录录像输出路径失败", it) }
            result
          }
      ) {
        count++
      }
    }
    val stop = ctx.method(owner, "stop")
    if (
        stop != null &&
            ctx.hook(stop, "camera.recorder.stop") { chain: XposedInterface.Chain ->
              // 先让应用真正停止编码，再覆盖文件（停之前写会被编码器继续覆盖掉）
              val result = chain.proceed()
              runCatching { replaceRecorded(chain.thisObject) }
                  .onFailure { XLog.w(TAG, "替换录像成品失败", it) }
              result
            }
    ) {
      count++
    }
    return count
  }

  private fun hookMuxer(ctx: HookContext): Int {
    val owner = ctx.clazz("android.media.MediaMuxer")
    if (owner == null) {
      XLog.d(TAG, "找不到 MediaMuxer，自建管线录像替换不可用")
      return 0
    }
    var count = 0
    // 构造函数 (String, int) / (String, int, int)：CameraX / 微信这类自建管线走 MediaMuxer
    for (ctor in owner.declaredConstructors) {
      val first = ctor.parameterTypes.firstOrNull() ?: continue
      if (first != String::class.java) continue
      runCatching { ctor.isAccessible = true }
      if (
          ctx.hook(ctor, "camera.muxer.output") { chain: XposedInterface.Chain ->
            val result = chain.proceed()
            runCatching {
                  val path = chain.getArg(0) as? String
                  if (!path.isNullOrBlank()) remember(chain.thisObject, path)
                }
                .onFailure { XLog.w(TAG, "记录 MediaMuxer 输出路径失败", it) }
            result
          }
      ) {
        count++
      }
    }
    for (name in listOf("stop", "release")) {
      val method = ctx.method(owner, name) ?: continue
      if (
          ctx.hook(method, "camera.muxer.$name") { chain: XposedInterface.Chain ->
            val result = chain.proceed()
            runCatching { replaceRecorded(chain.thisObject) }
                .onFailure { XLog.w(TAG, "替换录像成品失败（$name）", it) }
            result
          }
      ) {
        count++
      }
    }
    return count
  }

  // ------------------------------------------------------------------

  private fun remember(instance: Any?, path: String) {
    if (instance == null) return
    synchronized(outputPaths) { outputPaths[instance] = path }
    XLog.d(TAG, "记录录像输出：$path")
  }

  /**
   * 把 [instance] 记录下来的成品文件换成素材视频。
   *
   * 前置条件（任一不满足就原样返回）：摄像头模拟开着、素材存在且是视频、目标文件确实存在。
   */
  private fun replaceRecorded(instance: Any?) {
    if (instance == null) return
    val path = synchronized(outputPaths) { outputPaths[instance] } ?: return
    val media = CameraFeed.activeMedia()
    if (media == null) {
      XLog.d(TAG, "摄像头模拟未生效，录像保持原样")
      return
    }
    if (media.kind != CameraMediaKind.VIDEO) {
      XLog.d(TAG, "素材不是视频，录像保持原样（${media.name}）")
      return
    }
    val context: Context = CameraEnv.context() ?: return
    val target = File(path)
    if (!target.isFile) {
      XLog.d(TAG, "录像成品文件不存在，跳过替换：$path")
      return
    }
    val bytes = readAll(context, media)
    if (bytes == null || bytes.isEmpty()) {
      XLog.w(TAG, "读取素材失败，录像保持原样：${media.name}")
      return
    }
    val before = target.length()
    FileOutputStream(target, false).use { out -> out.write(bytes) }
    XLog.i(TAG, "录像成品已替换为素材：${media.name}（${before} -> ${target.length()} 字节）")
  }

  private fun readAll(context: Context, media: CameraMedia): ByteArray? {
    val descriptor = CameraFeed.openSource(context, media) ?: return null
    return runCatching {
          descriptor.use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).use { input -> input.readBytes() }
          }
        }
        .getOrNull()
  }
}
