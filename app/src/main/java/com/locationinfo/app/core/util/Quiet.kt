package com.locationinfo.app.core.util

/**
 * 「失败就算了」的唯一写法：执行 [block]，任何异常都被忽略。
 *
 * 为什么不用 `runCatching { … }` 当语句：Kotlin 会报 `Unused return value of 'runCatching'`，而这个仓库里绝大多数用法 就是「释放
 * / 清理 / 尽力而为」——结果本来就不需要。用这个函数把意图写清楚，也不再产生警告。
 *
 * **不要**用它代替需要分支处理的调用（那种地方用 `runCatching` 的返回值）。Hook 侧吞异常是硬性要求： 这里捕获 `Throwable` 就是为了保证异常不会穿进目标进程。
 *
 * @param onFailure 需要留痕时传入，异常对象就是 lambda 的 `it`。
 */
inline fun quietly(onFailure: (Throwable) -> Unit = {}, block: () -> Unit) {
  try {
    block()
  } catch (t: Throwable) {
    onFailure(t)
  }
}
