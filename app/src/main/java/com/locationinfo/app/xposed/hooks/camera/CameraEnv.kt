package com.locationinfo.app.xposed.hooks.camera

import android.content.Context
import com.locationinfo.app.xposed.util.XLog

/**
 * 注入进程里拿一个可用的 `Context`。
 *
 * 相机 Hook 需要它做两件事：`contentResolver` 打开素材的 PFD（跨进程读不到模块私有目录）、 以及 `MediaPlayer` 的数据源解析。Hook 安装发生在
 * `onPackageLoaded`（应用代码还没跑），所以**不能**在安装期取， 只能在真正调用相机时惰性取一次 —— 那时
 * `ActivityThread.currentApplication()` 一定已经就绪。
 */
internal object CameraEnv {

  private const val TAG = "CamEnv"

  @Volatile private var cached: Context? = null

  fun context(): Context? {
    cached?.let {
      return it
    }
    val resolved =
        runCatching {
              val clazz = Class.forName("android.app.ActivityThread")
              val method = clazz.getDeclaredMethod("currentApplication")
              method.isAccessible = true
              method.invoke(null) as? Context
            }
            .onFailure { XLog.w(TAG, "获取 Application 失败", it) }
            .getOrNull()
    if (resolved != null) cached = resolved
    return resolved
  }
}
