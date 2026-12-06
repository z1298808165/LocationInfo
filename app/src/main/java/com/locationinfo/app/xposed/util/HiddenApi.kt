package com.locationinfo.app.xposed.util

import android.util.Log

/**
 * Best effort hidden API exemption.
 *
 * LSPosed normally exempts module code already, but vendor ROMs and some older builds do not, and
 * building [android.telephony.CellInfo] instances requires access to @hide constructors.
 */
object HiddenApi {

  @Volatile private var applied = false

  fun ensureExempt() {
    if (applied) return
    applied = true
    try {
      val forName = Class::class.java.getDeclaredMethod("forName", String::class.java)
      val classArrayClass = Class.forName("[Ljava.lang.Class;")
      val getDeclaredMethod =
          Class::class
              .java
              .getDeclaredMethod("getDeclaredMethod", String::class.java, classArrayClass)
      val vmRuntimeClass = forName.invoke(null, "dalvik.system.VMRuntime") as Class<*>
      val getRuntime =
          getDeclaredMethod.invoke(vmRuntimeClass, "getRuntime", null) as java.lang.reflect.Method
      val setHiddenApiExemptions =
          getDeclaredMethod.invoke(vmRuntimeClass, "setHiddenApiExemptions", classArrayClass)
              as java.lang.reflect.Method
      val vmRuntime = getRuntime.invoke(null)
      setHiddenApiExemptions.invoke(vmRuntime, arrayOf("L"))
      XLog.i("HiddenApi", "hidden api exemptions installed")
    } catch (t: Throwable) {
      XLog.w("HiddenApi", "unable to install hidden api exemptions: ${t.javaClass.simpleName}")
    }
  }

  /** Runs [block], retrying once after installing exemptions when it fails. */
  fun <T> withExemption(block: () -> T?): T? {
    val first = runCatching(block).getOrNull()
    if (first != null) return first
    ensureExempt()
    return runCatching(block).getOrNull()
  }

  fun logLevel(): Int = Log.INFO
}
