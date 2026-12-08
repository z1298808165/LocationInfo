package com.locationinfo.app.xposed.hooks.stealth

import com.locationinfo.app.xposed.engine.HookPlan
import com.locationinfo.app.xposed.util.Reflect
import io.github.libxposed.api.XposedInterface
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap

/**
 * `/proc` 内容清洗。
 *
 * 两个最常被读的伪文件：
 * - `/proc/self/maps` —— 里面能直接看到 `liblspd.so`、`liblsposed`、`/data/adb/...`、 模块 APK 的
 *   dex（`com.locationinfo.app`）被映射进来，是「注入/ root」的硬证据；
 * - `/proc/self/status` —— `TracerPid` 非 0 表示被 ptrace（调试器 / 反调试对抗）。
 *
 * 实现思路：Hook `FileInputStream` 的读取方法，按流的私有 `path` 字段判断是不是这两个文件； 命中时 自己把文件读一遍、清洗后供给调用方 （用
 * IdentityHashMap 记住每个流读到哪了）， 而不是逐块过滤——伪文件只有几十 KB，整体读一次比分块拼接可靠得多。
 *
 * 实现约束（真机踩过，见 CONTRACTS「环境隐藏」第 1 条）：Hook 体内只用 `java.lang.String`/ `java.util`/ `java.io` 的成员方法，不碰
 * Kotlin stdlib（`readBytes`/ `lineSequence`/ `toByteArray` 都会触发类加载）。
 */
internal object ProcFilter {

  /** Android libcore 的 `FileInputStream` 里有 `private final String path`。 */
  private val pathField = Reflect.field(FileInputStream::class.java, "path")

  /** 读位置表：一律 `synchronized(cursors)` 访问；用 LinkedHashMap 才能只淘汰最旧的一条。 */
  private val cursors = LinkedHashMap<FileInputStream, Cursor>()

  /** 我们自己的读取（清洗数据源）走这条标记，Hook 里直接放行。 */
  private val internalRead = ThreadLocal<Boolean>()

  /** 单个伪文件的上限：maps 一般 100~300 KB，超过这个值说明不是我们要的内容，直接放弃接管。 */
  private const val MAX_BYTES = 4 * 1024 * 1024

  private const val MAX_STREAMS = 128

  private const val NEWLINE_CHAR = '\n'

  /** maps 里出现这些片段的映射行一律删掉。 */
  private val SUSPICIOUS_MAPS =
      arrayOf(
          "lspd",
          "lsposed",
          "xposed",
          "riru",
          "zygisk",
          "magisk",
          "shamiko",
          "frida",
          "gum-js-loop",
          "gadget",
          "linjector",
          "/data/adb",
          "locationinfo",
      )

  /** 挂载表里出现这些片段就删行：Magisk 模块/ LSPosed/ 本模块/ Frida。 */
  private val SUSPICIOUS_MOUNTS =
      arrayOf(
          "magisk",
          "lspd",
          "lsposed",
          "riru",
          "zygisk",
          "shamiko",
          "frida",
          "/data/adb",
          "locationinfo",
          "kernelsu",
      )

  fun declare(plan: HookPlan) {
    plan.on("java.io.FileInputStream", "read", "proc.read") { chain -> onRead(chain) }
    plan.on("java.io.FileInputStream", "available", "proc.available") { chain ->
      onAvailable(chain)
    }
    plan.on("java.io.FileInputStream", "skip", "proc.skip") { chain -> onSkip(chain) }
    plan.on("java.io.FileInputStream", "close", "proc.close") { chain -> onClose(chain) }
  }

  /** 预热：安装 Hook 前把「读/proc + 清洗」整条路径跑一遍，避免运行时首次触发类加载。 */
  fun warm() {
    isSensitive("/proc/self/maps")
    isSensitive("/storage/emulated/0/a.txt")
    sanitize("/proc/self/status", "Name:\tprobe\nTracerPid:\t0\n")
    sanitize("/proc/self/maps", "7f00-7f10 r-xp/system/lib64/libc.so\n")
    sanitize("/proc/self/mountinfo", "1 0 0:1// rw - ext4/dev/block/a\n")
    Cursor(ByteArray(0)).remaining()
  }

  // -------------------------------------------------------------------------
  // Hook 体
  // -------------------------------------------------------------------------

  private fun onRead(chain: XposedInterface.Chain): Any? {
    if (internalRead.get() == true) return chain.proceed()
    val cursor = cursorOrNull(chain) ?: return chain.proceed()
    return try {
      val args = chain.args
      val result: Int? =
          when (args.size) {
            0 -> cursor.readByte()
            1 -> {
              val buffer = args[0] as? ByteArray
              if (buffer == null) null else cursor.read(buffer, 0, buffer.size)
            }
            else -> {
              val buffer = args[0] as? ByteArray
              val offset = args[1] as? Int
              val length = args[2] as? Int
              if (buffer == null || offset == null || length == null) null
              else cursor.read(buffer, offset, length)
            }
          }
      // 参数形态不认识时退回真实实现（每个 Hook 至多 proceed 一次）
      if (result == null) chain.proceed() else result
    } catch (t: Throwable) {
      // 任何异常都不能穿进目标进程的 read()
      chain.proceed()
    }
  }

  private fun onAvailable(chain: XposedInterface.Chain): Any? {
    if (internalRead.get() == true) return chain.proceed()
    val cursor = cursorOrNull(chain) ?: return chain.proceed()
    return try {
      cursor.remaining()
    } catch (t: Throwable) {
      chain.proceed()
    }
  }

  private fun onSkip(chain: XposedInterface.Chain): Any? {
    if (internalRead.get() == true) return chain.proceed()
    val cursor = cursorOrNull(chain) ?: return chain.proceed()
    return try {
      val args = chain.args
      val count = if (args.isEmpty()) null else args[0] as? Long
      if (count == null) chain.proceed() else cursor.skip(count)
    } catch (t: Throwable) {
      chain.proceed()
    }
  }

  private fun onClose(chain: XposedInterface.Chain): Any? {
    val stream = chain.thisObject as? FileInputStream
    if (stream != null) {
      try {
        synchronized(cursors) { cursors.remove(stream) }
      } catch (t: Throwable) {}
    }
    return chain.proceed()
  }

  /** `cursorOf` 的异常边界：解析路径 / 读文件 / 建游标任何一步炸了都退回真实实现。 */
  private fun cursorOrNull(chain: XposedInterface.Chain): Cursor? =
      try {
        cursorOf(chain)
      } catch (t: Throwable) {
        null
      }

  // -------------------------------------------------------------------------
  // 数据源
  // -------------------------------------------------------------------------

  /**
   * 拿到（必要时创建）这个流对应的「已清洗内容」游标；不是/proc 伪文件时返回 null。
   *
   * 顺序很关键：先读路径（纯反射，不加锁）再查表。反过来的话每个 `read()` 都要进同步表， 等于给目标应用的所有文件读取加了一把全局锁。
   */
  private fun cursorOf(chain: XposedInterface.Chain): Cursor? {
    val stream = chain.thisObject as? FileInputStream ?: return null
    val path = pathOf(stream) ?: return null
    if (!isSensitive(path)) return null
    // maps/ mounts 的删行清洗  内置常开  （见 StealthHooks）。若某 ROM 上加固壳因此拒绝加载类，
    // 把 Stealth.procMaps() 改成 false 即可 —— 那是唯一的开关点。
    if (isMapOrMount(path) && !Stealth.procMaps()) return null
    synchronized(cursors) { cursors[stream] }
        ?.let {
          return it
        }
    val bytes = loadSanitized(path) ?: return null
    val created = Cursor(bytes)
    synchronized(cursors) {
      // 两个线程抢同一个流时用先建好的那份，避免各读一遍
      cursors[stream]?.let {
        return it
      }
      cursors[stream] = created
      // 只淘汰最旧的一条：`clear()` 会让其它仍在读的流从 offset 0 重读，内容重复比漏删更可疑
      while (cursors.size > MAX_STREAMS) {
        // LinkedHashMap 的键遍历顺序就是插入顺序，删第一个键即淘汰最旧的流
        val oldestKey = cursors.keys.firstOrNull() ?: break
        cursors.remove(oldestKey)
      }
    }
    return created
  }

  /** maps/ smaps/ mounts/ mountinfo（删行式清洗，默认关）。 */
  private fun isMapOrMount(path: String): Boolean =
      Matches.endsWith(path, "/maps") ||
          Matches.endsWith(path, "/smaps") ||
          Matches.endsWith(path, "/mounts") ||
          Matches.endsWith(path, "/mountinfo")

  private fun pathOf(stream: FileInputStream): String? =
      try {
        pathField?.get(stream) as? String
      } catch (t: Throwable) {
        null
      }

  /** 只接管 `/proc` 下的 maps/ smaps/ status/ mounts/ mountinfo 这几个伪文件。 */
  private fun isSensitive(path: String): Boolean {
    if (!Matches.startsWith(path, "/proc/")) return false
    return Matches.endsWith(path, "/maps") ||
        Matches.endsWith(path, "/smaps") ||
        Matches.endsWith(path, "/status") ||
        Matches.endsWith(path, "/mounts") ||
        Matches.endsWith(path, "/mountinfo")
  }

  /** 自己把文件读一遍并清洗；失败返回 null（调用方退回真实实现）。 */
  private fun loadSanitized(path: String): ByteArray? {
    var stream: FileInputStream? = null
    try {
      internalRead.set(true)
      stream = FileInputStream(path)
      val raw = readFully(stream) ?: return null
      val text = String(raw, StandardCharsets.UTF_8)
      return Matches.utf8(sanitize(path, text))
    } catch (t: Throwable) {
      return null
    } finally {
      internalRead.remove()
      try {
        stream?.close()
      } catch (t: Throwable) {
        // 关不掉就算了，/proc 文件本身没有真实句柄泄漏风险
      }
    }
  }

  /** 有界读满一个流（不经过 `kotlin.io` 的 `readBytes`）。 */
  private fun readFully(stream: FileInputStream): ByteArray? {
    val out = ByteArrayOutputStream(64 * 1024)
    val buffer = ByteArray(16 * 1024)
    var total = 0
    while (true) {
      val read = stream.read(buffer, 0, buffer.size)
      if (read <= 0) break
      out.write(buffer, 0, read)
      total += read
      if (total > MAX_BYTES) return null
    }
    return out.toByteArray()
  }

  // -------------------------------------------------------------------------
  // 内容清洗
  // -------------------------------------------------------------------------

  fun sanitize(path: String, text: String): String {
    val maps = Matches.endsWith(path, "/maps") || Matches.endsWith(path, "/smaps")
    // /proc/mounts 与/proc/self/mountinfo：QQ 的 libfekit.so 里直接写着
    // `cat/proc/mounts | grep magisk`；Java 层读这两个文件的检测也常见（挂载点里能看到 Magisk 模块）。
    val mounts = Matches.endsWith(path, "/mounts") || Matches.endsWith(path, "/mountinfo")
    val out = StringBuilder(text.length + 16)
    var start = 0
    val length = text.length
    while (start < length) {
      // 用 java.lang.String 的 indexOf(int, int) 成员方法：Kotlin 的 indexOf(Char, Int) 是 stdlib 扩展
      var end = Matches.indexOf(text, NEWLINE_CHAR, start)
      if (end < 0) end = length
      val line = text.substring(start, end)
      when {
        maps -> if (!isSuspiciousMapsLine(line)) out.append(line).append('\n')
        mounts -> if (!isSuspiciousMountLine(line)) out.append(line).append('\n')
        else ->
            out.append(if (Matches.startsWith(line, "TracerPid:")) "TracerPid:\t0" else line)
                .append('\n')
      }
      if (end >= length) break
      start = end + 1
    }
    return out.toString()
  }

  private fun isSuspiciousMapsLine(line: String): Boolean {
    if (line.isEmpty()) return false
    return Matches.anyContainsIgnoreCase(line, SUSPICIOUS_MAPS)
  }

  /** 挂载行里出现这些片段说明是 Magisk/ LSPosed 模块挂载，删掉。 */
  private fun isSuspiciousMountLine(line: String): Boolean {
    if (line.isEmpty()) return false
    return Matches.anyContainsIgnoreCase(line, SUSPICIOUS_MOUNTS)
  }

  /** 已清洗内容 + 读位置。 */
  private class Cursor(private val data: ByteArray) {

    private var position = 0

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
      if (length == 0) return 0
      if (offset < 0 || length < 0 || offset + length > buffer.size) {
        throw IndexOutOfBoundsException("offset=$offset length=$length size=${buffer.size}")
      }
      if (position >= data.size) return -1
      val available = data.size - position
      val count = if (length < available) length else available
      System.arraycopy(data, position, buffer, offset, count)
      position += count
      return count
    }

    fun readByte(): Int = if (position >= data.size) -1 else data[position++].toInt() and 0xFF

    fun remaining(): Int {
      val left = data.size - position
      return if (left > 0) left else 0
    }

    fun skip(count: Long): Long {
      if (count <= 0L) return 0L
      val left = remaining()
      val skipped = if (count < left.toLong()) count else left.toLong()
      position += skipped.toInt()
      return skipped
    }
  }
}
