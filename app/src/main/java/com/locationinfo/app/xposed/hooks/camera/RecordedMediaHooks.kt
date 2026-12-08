package com.locationinfo.app.xposed.hooks.camera

import android.content.Context
import com.locationinfo.app.core.model.CameraMedia
import com.locationinfo.app.core.model.CameraMediaKind
import com.locationinfo.app.core.util.quietly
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

  /** 复制素材用的缓冲区：64 KB（太小系统调用多，太大对目标进程堆也不友好）。 */
  private const val COPY_BUFFER_BYTES = 64 * 1024

  /** 临时文件后缀：和成品同目录，保证 `renameTo` 是同文件系统内的原子改名。**不要**带模块缩写（会自报家门）。 */
  private const val TEMP_SUFFIX = ".tmp"

  /** MediaRecorder / MediaMuxer 实例 → 成品文件路径（弱引用，应用释放后自动回收）。 */
  private val outputPaths = WeakHashMap<Any, String>()

  /**
   * 确认在「录视频」的实例：`MediaRecorder.getSurface()` 调过、或 `MediaMuxer.addTrack` 加过 `video/` 轨道。
   *
   * 为什么要这道闸：`MediaMuxer` / `MediaRecorder` 不止相机在用 —— 录屏、语音、导出音频都会走它们。 没有这道闸时，只要目标应用开了摄像头模拟，**任何**
   * muxer 的成品都会被素材视频覆盖（把应用的 音频/录屏文件写坏）。这不是隐身问题，是会真的弄坏用户数据的正确性问题。
   */
  private val videoOutputs = java.util.Collections.newSetFromMap(WeakHashMap<Any, Boolean>())

  private fun markVideo(instance: Any?) {
    if (instance == null) return
    synchronized(videoOutputs) { videoOutputs.add(instance) }
  }

  private fun isVideoOutput(instance: Any): Boolean =
      synchronized(videoOutputs) { videoOutputs.contains(instance) }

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
    // 只有「取过录像 Surface」的 recorder 才算在录视频：纯录音（setAudioSource + 不取 Surface）不能碰。
    // 顺手把 Surface 记进 CameraSurfaceMap：会话里出现编码器输出时整体放行真实相机（同一个框架方法只挂这一个 Hook）。
    val getSurface = ctx.method(owner, "getSurface")
    if (
        getSurface != null &&
            ctx.hook(getSurface, "camera.recorder.surface") { chain: XposedInterface.Chain ->
              val result = chain.proceed()
              runCatching {
                    markVideo(chain.thisObject)
                    CameraSurfaceMap.markEncoderSurface(result as? android.view.Surface)
                  }
                  .onFailure { XLog.w(TAG, "标记视频录制失败", it) }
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
      quietly { ctor.isAccessible = true }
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
    // 只有加过 video/ 轨道的 muxer 才算录像（纯音频 / 录屏导出不能碰）
    for (method in ctx.anyMethod(owner, "addTrack")) {
      if (
          ctx.hook(method, "camera.muxer.addTrack") { chain: XposedInterface.Chain ->
            val result = chain.proceed()
            runCatching {
                  val format = chain.getArg(0) as? android.media.MediaFormat ?: return@runCatching
                  val mime = format.getString(android.media.MediaFormat.KEY_MIME).orEmpty()
                  if (mime.startsWith("video/")) markVideo(chain.thisObject)
                }
                .onFailure { XLog.w(TAG, "判断 muxer 轨道失败", it) }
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
   * 前置条件（任一不满足就原样返回）：摄像头模拟开着、素材存在且是视频、**这个实例确实在录视频**、 目标文件确实存在。
   *
   * 写入方式：**流式复制到同目录临时文件，再改名覆盖**。不用「整段读进内存」是因为素材可能是几十上百 MB， 而这段代码跑在**目标应用**的进程里 ——
   * 撑爆它的堆等于让应用崩掉，违反「Hook 不能影响目标进程」。 临时文件也保证替换失败时原成品不会被写成半个文件。
   */
  private fun replaceRecorded(instance: Any?) {
    if (instance == null) return
    val path = synchronized(outputPaths) { outputPaths[instance] } ?: return
    if (!isVideoOutput(instance)) {
      // 录屏 / 语音 / 音频导出也会经过 MediaMuxer，绝不能拿素材视频去覆盖它们
      XLog.d(TAG, "不是视频录制，成品保持原样：$path")
      return
    }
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
    val before = target.length()
    val dir = target.parentFile
    if (dir == null) {
      XLog.w(TAG, "录像成品没有父目录，跳过替换：$path")
      return
    }
    val temp = File(dir, "${target.name}$TEMP_SUFFIX")
    val copied = copyMaterial(context, media, temp)
    if (!copied || temp.length() <= 0L) {
      temp.delete()
      XLog.w(TAG, "读取素材失败，录像保持原样：${media.name}")
      return
    }
    // 改名是原子的；个别目录（应用私有目录被 MediaStore 之类接管）不允许改名，退回用临时文件覆盖
    if (!runCatching { temp.renameTo(target) }.getOrDefault(false)) {
      val overwritten =
          runCatching {
                temp.inputStream().use { input ->
                  FileOutputStream(target, false).use { output ->
                    input.copyTo(output, COPY_BUFFER_BYTES)
                  }
                }
              }
              .onFailure { XLog.w(TAG, "覆盖录像成品失败，保留原文件", it) }
              .isSuccess
      temp.delete()
      if (!overwritten) return
    }
    XLog.i(TAG, "录像成品已替换为素材：${media.name}（${before} -> ${target.length()} 字节）")
  }

  /** 把素材流式写进 [target]；不读整块内存，异常只记日志。 */
  private fun copyMaterial(context: Context, media: CameraMedia, target: File): Boolean {
    val descriptor = CameraFeed.openSource(context, media) ?: return false
    return runCatching {
          descriptor.use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).use { input ->
              FileOutputStream(target, false).use { output ->
                input.copyTo(output, COPY_BUFFER_BYTES)
              }
            }
          }
          true
        }
        .onFailure { XLog.w(TAG, "写临时文件失败：${target.name}", it) }
        .getOrDefault(false)
  }
}
