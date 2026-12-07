package com.locationinfo.app.xposed.hooks.stealth

import java.nio.charset.StandardCharsets
import java.util.ArrayList

/**
 * 纯 Java / 纯字符比较的字符串工具。
 *
 * **为什么不用 Kotlin 的 `startsWith` / `contains` / `lowercase` / `split` / `getOrNull` /
 * `toByteArray`**：这些函数编译成 `kotlin.text.StringsKt` 等 stdlib 类里的静态方法，**第一次调用会触发那个类的加载与初始化**。Hook 体（以及
 * `warm()` / `plan()` 阶段）里触发非 boot 类的类加载，真机上实测会卡死 —— 表现为启动 ANR，主线程停在 Hook 体内的首次调用处。
 *
 * 连 `String.regionMatches` 都不能用：Kotlin 会把它解析成 `CharSequence.regionMatches` 这个 **stdlib 扩展**（非
 * inline， 调用即触发 `StringsKt` 加载）。所以这里全部退化成 `charAt` 逐字符比较，只依赖 boot class 里的 `java.lang.String` 成员与
 * `java.util` 集合；UTF-8 编码走 `java.nio` 而不是 `toByteArray(Charsets.UTF_8)`。
 *
 * 另外两条语义差异是有意的（只服务命令行 / 路径 / 包名这类 ASCII 文本）：[trim] 与 [tokens] 的空白表只含空格、`\t`、`\n`、`\r`， 比
 * `String.trim()` / `\s+` 窄（不处理 `\u000B`、`\u000C` 与 Unicode 空格）；[containsIgnoreCase] 只做 ASCII
 * 大小写折叠。
 */
internal object Matches {

  fun startsWith(value: String, prefix: String): Boolean = matchesAt(value, 0, prefix, false)

  fun endsWith(value: String, suffix: String): Boolean =
      matchesAt(value, value.length - suffix.length, suffix, false)

  fun contains(value: String, needle: String): Boolean =
      indexOfIgnoreCase(value, needle, false) >= 0

  fun containsIgnoreCase(value: String, needle: String): Boolean =
      indexOfIgnoreCase(value, needle, true) >= 0

  fun anyPrefix(value: String, prefixes: Array<String>): Boolean {
    for (i in prefixes.indices) if (startsWith(value, prefixes[i])) return true
    return false
  }

  fun anyContainsIgnoreCase(value: String, needles: Array<String>): Boolean {
    for (i in needles.indices) if (containsIgnoreCase(value, needles[i])) return true
    return false
  }

  /**
   * UTF-8 编码：走 `java.nio.charset.Charset.encode`，**不用** Kotlin 的 `toByteArray(Charsets.UTF_8)` （后者是
   * stdlib 扩展，第一次调用会触发 `kotlin.text.StringsKt` 类加载 —— 就是死锁的根因）。
   */
  fun utf8(text: String): ByteArray {
    val buffer = StandardCharsets.UTF_8.encode(text)
    val out = ByteArray(buffer.remaining())
    buffer.get(out)
    return out
  }

  /** 从 [from] 开始找字符 [ch]（等价于 `String.indexOf`，但不走 Kotlin 的 CharSequence 扩展）。 */
  fun indexOf(value: String, ch: Char, from: Int): Int {
    var index = if (from > 0) from else 0
    while (index < value.length) {
      if (value[index] == ch) return index
      index++
    }
    return -1
  }

  /** ASCII 小写（只处理命令行 / 包名这类纯 ASCII 文本）。 */
  fun lowerAscii(value: String): String {
    val chars = CharArray(value.length)
    for (i in value.indices) chars[i] = lowerAscii(value[i])
    return String(chars)
  }

  /** 按空白切词（等价于 `split("\\s+")`，但不创建 Regex、不走 stdlib）。 */
  fun tokens(value: String): ArrayList<String> {
    val out = ArrayList<String>(8)
    var index = 0
    val length = value.length
    while (index < length) {
      while (index < length && isSpace(value[index])) index++
      if (index >= length) break
      val start = index
      while (index < length && !isSpace(value[index])) index++
      out.add(value.substring(start, index))
    }
    return out
  }

  /** 去掉首尾空白。 */
  fun trim(value: String): String {
    var start = 0
    var end = value.length
    while (start < end && isSpace(value[start])) start++
    while (end > start && isSpace(value[end - 1])) end--
    return if (start == 0 && end == value.length) value else value.substring(start, end)
  }

  /** 最后一个分隔符之后的部分（`a/b/su` → `su`）。 */
  fun afterLast(value: String, separator: Char): String {
    var index = value.length - 1
    while (index >= 0) {
      if (value[index] == separator) return value.substring(index + 1)
      index--
    }
    return value
  }

  /** 第一个分隔符之前的部分（`com.tencent.mm:appbrand0` → `com.tencent.mm`）。 */
  fun beforeFirst(value: String, separator: Char): String {
    var index = 0
    while (index < value.length) {
      if (value[index] == separator) return value.substring(0, index)
      index++
    }
    return value
  }

  // -------------------------------------------------------------------------
  // 逐字符比较
  // -------------------------------------------------------------------------

  private fun indexOfIgnoreCase(value: String, needle: String, ignoreCase: Boolean): Int {
    if (needle.length == 0) return 0
    val limit = value.length - needle.length
    var start = 0
    while (start <= limit) {
      if (matchesAt(value, start, needle, ignoreCase)) return start
      start++
    }
    return -1
  }

  private fun matchesAt(value: String, offset: Int, needle: String, ignoreCase: Boolean): Boolean {
    if (offset < 0 || offset + needle.length > value.length) return false
    var i = 0
    while (i < needle.length) {
      val left = value[offset + i]
      val right = needle[i]
      val same = if (ignoreCase) lowerAscii(left) == lowerAscii(right) else left == right
      if (!same) return false
      i++
    }
    return true
  }

  private fun lowerAscii(c: Char): Char = if (c >= 'A' && c <= 'Z') (c + 32) else c

  private fun isSpace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'
}
