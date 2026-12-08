package com.locationinfo.app.xposed.hooks.camera

import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.util.XLog

/**
 * 虚拟摄像头（Camera1 + Camera2 画面替换）的安装入口。
 *
 * 约定与其它能力一致：安装期只声明 Hook，是否真的接管由每个回调在调用时判断 （`CameraSurfaceMap.shouldHijack()` = 能力开关 + 至少一个可用素材）。因此：
 * - 关掉开关或没有素材时，相机行为与未安装本模块完全一样；
 * - 目标应用里改素材不需要重启进程，下一次打开相机就生效。
 */
object CameraHooks {

  private const val TAG = "Camera"

  fun install(ctx: HookContext) {
    installSafely(ctx, "camera1") { Camera1Hooks.install(ctx) }
    installSafely(ctx, "camera2") { Camera2Hooks.install(ctx) }
    // 录像：不改会话，改「成品文件」（见 RecordedMediaHooks 的说明）
    installSafely(ctx, "recorded-media") { RecordedMediaHooks.install(ctx) }
  }

  /** 相机 Hook 装不上不应该影响其它能力，也不应该影响目标应用。 */
  private inline fun installSafely(ctx: HookContext, name: String, block: () -> Unit) {
    try {
      block()
      XLog.d(TAG, "$name hooks declared for ${ctx.packageName}")
    } catch (t: Throwable) {
      XLog.w(TAG, "$name hook install failed (${ctx.packageName})", t)
    }
  }
}
