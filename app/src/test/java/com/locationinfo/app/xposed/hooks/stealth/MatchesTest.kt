package com.locationinfo.app.xposed.hooks.stealth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 环境隐藏里的纯字符串逻辑。
 *
 * 为什么值得单独锁：这些函数是 Hook 体内的热路径，**不能**用 Kotlin stdlib 实现（首次调用触发 stdlib 类加载 → Hook 体内卡死），所以全是手写
 * `charAt` 循环；手写循环最容易在边界上出错，用单测把行为钉死。
 */
class MatchesTest {

  @Test
  fun `prefix and suffix matches`() {
    assertTrue(Matches.startsWith("/data/adb/magisk/x", "/data/adb"))
    // 纯字符串前缀（与 String.startsWith 一致）：不做路径分隔符边界判断，
    // 宁可多拦（不存在的路径多拦一次没有副作用），也不漏一个真实路径。
    assertTrue(Matches.startsWith("/data/adbx", "/data/adb"))
    assertFalse(Matches.startsWith("/data", "/data/adb"))

    assertTrue(Matches.endsWith("/proc/self/maps", "/maps"))
    assertFalse(Matches.endsWith("/proc/self/maps2", "/maps"))
    assertFalse(Matches.endsWith("maps", "/proc/self/maps"))
  }

  @Test
  fun `contains is case insensitive on demand`() {
    assertTrue(Matches.contains("de.robv.android.xposed.XposedBridge", "xposed"))
    assertFalse(Matches.contains("de.robv.android.xposed.XposedBridge", "XPOSED"))
    assertTrue(Matches.containsIgnoreCase("de.robv.android.xposed.XposedBridge", "XPOSED"))
    assertTrue(Matches.contains("abc", ""))
    assertFalse(Matches.contains("abc", "abcd"))
  }

  @Test
  fun `any helpers scan the whole table`() {
    val prefixes = arrayOf("/data/adb", "/system/xbin")
    assertTrue(Matches.anyPrefix("/data/adb/ksu", prefixes))
    assertFalse(Matches.anyPrefix("/data/data/x", prefixes))

    val needles = arrayOf("magisk", "lsposed")
    assertTrue(Matches.anyContainsIgnoreCase("/data/adb/Magisk", needles))
    assertFalse(Matches.anyContainsIgnoreCase("/data/adb/ksu", needles))
  }

  @Test
  fun `index of char from offset`() {
    val text = "package:com.locationinfo.app\n"
    assertEquals(7, Matches.indexOf(text, ':', 0))
    assertEquals(-1, Matches.indexOf(text, ':', 8))
    assertEquals(-1, Matches.indexOf("", ':', 0))
  }

  @Test
  fun `tokens splits on whitespace`() {
    // 与 `split("\\s+")` 等价：不处理引号（ShellGuard 自己按 needs 处理引号包裹）
    assertEquals(listOf("sh", "-c", "pm", "list"), Matches.tokens("  sh\t-c\npm list  "))
    assertEquals(0, Matches.tokens("   ").size)
    assertEquals(listOf("a", "b"), Matches.tokens("a b"))
  }

  @Test
  fun `trim matches java semantics for ascii whitespace`() {
    assertEquals("su", Matches.trim("  su \t\r\n"))
    assertEquals("", Matches.trim("   "))
    assertEquals("a b", Matches.trim("a b"))
  }

  @Test
  fun `first and last separator`() {
    assertEquals("com.tencent.mm", Matches.beforeFirst("com.tencent.mm:appbrand0", ':'))
    assertEquals("com.tencent.mm", Matches.beforeFirst("com.tencent.mm", ':'))
    assertEquals("su", Matches.afterLast("/system/xbin/su", '/'))
    assertEquals("su", Matches.afterLast("su", '/'))
  }

  @Test
  fun `utf8 encodes without kotlin stdlib`() {
    assertEquals(1, Matches.utf8("a").size)
    assertEquals(3, Matches.utf8("中").size)
    assertEquals(0, Matches.utf8("").size)
  }
}
