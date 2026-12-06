package com.locationinfo.app.xposed.util

import android.util.Log
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicReference

/**
 * Logging facade. Hook code must never blow up because of logging, so everything is guarded.
 * Messages are written to logcat and to the LSPosed log so that they can be inspected from the
 * manager UI (`应用日志`).
 */
object XLog {

  const val TAG = "LocationInfo"

  private val module = AtomicReference<XposedModule?>(null)

  @Volatile var minLevel: Int = Log.INFO

  fun attach(module: XposedModule) {
    this.module.set(module)
  }

  fun v(scope: String, message: String) = write(Log.VERBOSE, scope, message, null)

  fun d(scope: String, message: String) = write(Log.DEBUG, scope, message, null)

  fun i(scope: String, message: String) = write(Log.INFO, scope, message, null)

  fun w(scope: String, message: String, t: Throwable? = null) = write(Log.WARN, scope, message, t)

  fun e(scope: String, message: String, t: Throwable? = null) = write(Log.ERROR, scope, message, t)

  private fun write(level: Int, scope: String, message: String, t: Throwable?) {
    if (level < minLevel) return
    val line = "[$scope] $message"
    try {
      when (level) {
        Log.VERBOSE -> Log.v(TAG, line, t)
        Log.DEBUG -> Log.d(TAG, line, t)
        Log.WARN -> Log.w(TAG, line, t)
        Log.ERROR -> Log.e(TAG, line, t)
        else -> Log.i(TAG, line, t)
      }
    } catch (_: Throwable) {}
    val m = module.get() ?: return
    try {
      if (t != null) m.log(level, TAG, line, t) else m.log(level, TAG, line)
    } catch (_: Throwable) {}
  }
}
