package com.locationinfo.app.xposed.hooks.stealth

import com.locationinfo.app.xposed.engine.HookPlan
import io.github.libxposed.api.XposedInterface
import java.util.ArrayList

/**
 * 栈帧清洗：把 `Throwable`/ `Thread` 调用栈里的框架与模块帧删掉。
 *
 * 为什么这是第一优先级：目标应用判定「本进程被 hook」最常用的写法就是 `new Exception().stackTrace`/
 * `Thread.currentThread().stackTrace` 后按类名匹配， 只要栈里出现 `de.robv.android.xposed.
 * `、`io.github.libxposed. `、`org.lsposed. ` 或者我们自己的 `com.locationinfo.app.xposed. `（每个被 Hook
 * 的方法都会多出这几帧），就直接判定为注入环境。
 *
 * 覆盖点：
 * - `Throwable.getStackTrace()` —— 显式取栈；
 * - `Throwable.getInternalStackTrace()` —— `printStackTrace`/ `getOurStackTrace` 的底层实现，
 *   在它上面过滤可以顺带覆盖 `printStackTrace(PrintWriter)`（把栈打到字符串里再匹配的写法）；
 * - `Thread.getStackTrace()` —— 另一种常见取栈入口。
 *
 * 只删「我们和框架」的帧，其余帧（包括行号）原样保留，避免破坏目标应用自己的异常分析逻辑。 匹配走 [Matches] 的纯 Java 实现（原因见 CONTRACTS「环境隐藏」第 1 条
 * 注释：栈可能在类加载期被取，不能碰 stdlib）。
 */
internal object StackCleaner {

  /** 按类名前缀判定：这些包下的帧一律不出现在调用栈里。 */
  private val CLASS_PREFIXES =
      arrayOf(
          "de.robv.android.xposed.",
          "io.github.libxposed.",
          "org.lsposed.",
          // 本模块注入侧的类（Hook 处理器的帧永远夹在目标方法与框架之间）
          "com.locationinfo.app.",
          // 其它常见框架（同一台设备上可能还有别的模块，一起抹掉更一致）
          "com.elderdrivers.riru.",
          "me.weishu.exposed.",
          "top.canyie.pine.",
          "com.saurik.substrate.",
          "org.meowcat.edxposed.",
      )

  /** 类名里带这些关键字的帧同样抹掉：不同分支 / 版本生成的类名不完全一致。 */
  private val CLASS_KEYWORDS =
      arrayOf(
          "XposedBridge",
          "XposedHelpers",
          "XC_MethodHook",
          "XC_MethodReplacement",
          "LSPHooker",
          "HookBridge",
      )

  private val FRAME_TEMPLATE: Array<StackTraceElement> =
      java.lang.reflect.Array.newInstance(StackTraceElement::class.java, 0)
          as Array<StackTraceElement>

  fun declare(plan: HookPlan) {
    plan.on("java.lang.Throwable", "getStackTrace", "trace.get") { chain -> filter(chain) }
    plan.on("java.lang.Throwable", "getInternalStackTrace", "trace.internal") { chain ->
      filter(chain)
    }
    plan.on("java.lang.Thread", "getStackTrace", "trace.thread") { chain -> filter(chain) }
  }

  /** 预热：安装 Hook 前先跑一遍过滤逻辑，把 `ArrayList` 等类初始化掉。 */
  fun warm() {
    isInternal("de.robv.android.xposed.XposedBridge")
    isInternal("com.locationinfo.app.xposed.LocationInfoEntry")
    isInternal("android.app.Activity")
    sanitize(arrayOfNulls(0))
  }

  private fun filter(chain: XposedInterface.Chain): Any? {
    if (!Stealth.trace()) return chain.proceed()
    val raw = chain.proceed()
    @Suppress("UNCHECKED_CAST") val frames = raw as? Array<StackTraceElement?> ?: return raw
    return sanitize(frames) ?: raw
  }

  /** 返回过滤后的新数组；`null` 表示「没有需要删的帧」，调用方直接返回原值。 */
  private fun sanitize(frames: Array<StackTraceElement?>): Array<StackTraceElement>? {
    if (frames.size == 0) return null
    var hits = 0
    for (i in frames.indices) {
      val frame = frames[i]
      if (frame != null && isInternal(frame.className)) hits++
    }
    if (hits == 0) return null
    val kept = ArrayList<StackTraceElement>(frames.size - hits)
    for (i in frames.indices) {
      val frame = frames[i] ?: continue
      if (!isInternal(frame.className)) kept.add(frame)
    }
    // 整条栈都是内部帧时返回空数组会让调用方 `stack[0]` 直接越界 —— 退回原数组更安全
    if (kept.isEmpty()) return null
    return kept.toArray(FRAME_TEMPLATE)
  }

  /**
   * 该类的帧是否属于「框架 / 模块自己」。
   *
   * 结果按类名缓存：`getStackTrace` 是高频 API，一次 50 帧的栈要跑 50 × 15 次字符比较； 类名种类有限（一个进程几百个），缓存后命中率接近 100%。缓存超过
   * [CACHE_LIMIT] 时整体清空， 避免长跑进程无限增长。
   */
  fun isInternal(className: String?): Boolean {
    if (className == null || className.isEmpty()) return false
    cache[className]?.let {
      return it
    }
    val result =
        Matches.anyPrefix(className, CLASS_PREFIXES) ||
            Matches.anyContainsIgnoreCase(className, CLASS_KEYWORDS)
    if (cache.size > CACHE_LIMIT) cache.clear()
    cache[className] = result
    return result
  }

  private const val CACHE_LIMIT = 2048

  /** 类名 → 是否内部帧；`ConcurrentHashMap` 读不加锁，写只在首次出现时发生。 */
  private val cache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
}
