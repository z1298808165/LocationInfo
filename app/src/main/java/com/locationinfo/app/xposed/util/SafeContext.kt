package com.locationinfo.app.xposed.util

import android.content.Context
import java.lang.reflect.Method

/**
 * Obtains a usable [Context] inside an injected process.
 *
 * Application processes expose `ActivityThread.currentApplication()`; system_server does not, so we
 * fall back to the system context that ActivityThread always keeps around.
 */
object SafeContext {

  private val cache: MutableMap<String, Any?> = HashMap()

  fun appContext(): Context? {
    cache["app"]?.let {
      return it as? Context
    }
    val context =
        try {
          val activityThreadClass = Class.forName("android.app.ActivityThread")
          val currentActivityThread =
              activityThreadClass
                  .getDeclaredMethod("currentActivityThread")
                  .apply { isAccessible = true }
                  .invoke(null)
          if (currentActivityThread != null) {
            val application =
                activityThreadClass
                    .getDeclaredMethod("currentApplication")
                    .apply { isAccessible = true }
                    .invoke(null) as? Context
            application
                ?: runCatching {
                      activityThreadClass
                          .getDeclaredMethod("getSystemContext")
                          .apply { isAccessible = true }
                          .invoke(currentActivityThread) as? Context
                    }
                    .getOrNull()
          } else {
            null
          }
        } catch (t: Throwable) {
          null
        }
    cache["app"] = context
    return context
  }

  @Suppress("unused")
  private fun Method.safeInvoke(target: Any?): Any? = runCatching { invoke(target) }.getOrNull()
}
