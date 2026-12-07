package com.locationinfo.app.xposed.hooks.stealth

import com.locationinfo.app.xposed.engine.HookPlan
import io.github.libxposed.api.XposedInterface
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.HashMap
import java.util.concurrent.TimeUnit

/**
 * Shell 命令探测拦截。
 *
 * 检测 root 的经典写法（RootBeer/ 各类加固）都是起子进程读结果： `Runtime.exec(new String[]{"/system/xbin/which",
 * "su"})`、`getprop ro.build.tags`、 `pm list packages`、`settings get secure
 * mock_location`。子进程是真机环境，改不了它的输出， 所以只能在 发起端 接管：命中关键字就返回一个「内容是我们编的」的 [Process]。
 *
 * 覆盖点：`Runtime.exec` 的 6 个重载 + `ProcessBuilder.start()`。 命中规则：
 * - `which/ command -v/ type` 查 su、magisk、busybox、ksud → 空输出 + 退出码 1；
 * - 直接执行 su/ magisk/ busybox → 空输出 + 退出码 1；
 * - `getprop <键>` 命中已知的调试/ root 指纹 → 返回干净值；
 * - `settings get secure mock_location` → `0`；
 * - `pm list packages` → 跑真实命令后把隐藏包摘掉；管道给 grep 的写法没法过滤，命中关键字时整条判「没有」；
 * - `ls/ cat/ find` 指向 `/data/adb`、magisk 等路径 → 空输出 + 退出码 1。
 *
 * 不在规则里的命令一律 `chain.proceed()`（例如应用自己 `exec("logcat")` 的行为完全不变）。 Hook 体内只用 `java.lang`/
 * `java.util`/ `java.io` 的成员方法（见 CONTRACTS「环境隐藏」第 1 条：碰 stdlib 会死锁）。
 */
internal object ShellGuard {

  /** 常见 root 相关可执行文件名。 */
  private val ROOT_TARGETS =
      arrayOf("su", "magisk", "busybox", "ksud", "supersu", "daemonsu", "superuser")

  /** `getprop` 的干净值（调试/ root 指纹）。 */
  private val SAFE_PROPS = HashMap<String, String>(8)

  /** 只在「构建指纹清洗」打开时才改的属性（改错会让检测方发现前后矛盾）。 */
  private val ENV_PROPS = HashMap<String, String>(4)

  /** grep 模式里出现这些关键字时，说明它在找被隐藏的包。 */
  private val HIDDEN_PACKAGE_KEYWORDS =
      arrayOf("magisk", "lsposed", "xposed", "lspd", "locationinfo", "kernelsu", "substrate")

  /** 挂载表里的可疑片段（QQ 的 libfekit.so 就写着 `cat/proc/mounts | grep magisk`）。 */
  private val MOUNT_KEYWORDS =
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

  private const val MAX_LINES = 4000

  private const val NEWLINE_CHAR = '\n'

  init {
    SAFE_PROPS["ro.build.tags"] = "release-keys"
    SAFE_PROPS["ro.build.type"] = "user"
    SAFE_PROPS["ro.debuggable"] = "0"
    SAFE_PROPS["ro.secure"] = "1"
    SAFE_PROPS["ro.adb.secure"] = "1"
    SAFE_PROPS["ro.kernel.qemu"] = "0"
    ENV_PROPS["ro.boot.verifiedbootstate"] = "green"
  }

  fun declare(plan: HookPlan) {
    plan.on("java.lang.Runtime", "exec", "shell.exec") { chain -> onExec(chain) }
    plan.on("java.lang.ProcessBuilder", "start", "shell.processBuilder") { chain ->
      onProcessBuilder(chain)
    }
  }

  /** 预热：安装 Hook 前把规则与假进程都跑一遍，避免运行时首次触发类加载。 */
  fun warm() {
    fakeFor("which su")
    fakeFor("getprop ro.build.tags")
    fakeFor("pm list packages")
    isPackageListCommand("pm list packages")
    isMountQuery("cat/proc/mounts | grep magisk")
    unwrapChain("sh -c 'getprop ro.secure'")
    FakeProcess("", 1, "").let {
      it.exitValue()
      it.destroy()
    }
  }

  // -------------------------------------------------------------------------
  // Hook 体
  // -------------------------------------------------------------------------

  private fun onExec(chain: XposedInterface.Chain): Any? {
    if (!Stealth.shell()) return chain.proceed()
    return try {
      val args = chain.args
      if (args.size == 0) return chain.proceed()
      val command = commandOf(args[0]) ?: return chain.proceed()
      intercept(chain, command)
    } catch (t: Throwable) {
      // 调用方通常只 catch IOException，任何 Throwable 穿出去就是目标应用 FATAL
      chain.proceed()
    }
  }

  private fun onProcessBuilder(chain: XposedInterface.Chain): Any? {
    if (!Stealth.shell()) return chain.proceed()
    return try {
      val builder = chain.thisObject as? ProcessBuilder ?: return chain.proceed()
      intercept(chain, join(builder.command()))
    } catch (t: Throwable) {
      chain.proceed()
    }
  }

  /** 统一入口：先剥掉 `sh -c "…"` 包装，再看能不能直接编答案，最后看要不要过滤真实输出。 */
  private fun intercept(chain: XposedInterface.Chain, command: String): Any? {
    val effective = unwrapChain(command)
    fakeFor(effective)?.let {
      return it.toProcess()
    }
    if (isPackageListCommand(effective)) {
      // 管道给 grep 的写法没法过滤：grep 已经在 shell 里跑完，我们拿不到完整列表。
      // 检测器 grep 的正是 root/ LSPosed/ 本模块这些关键字时，直接给「一行都没有」。
      if (
          Matches.containsIgnoreCase(effective, "grep") &&
              Matches.anyContainsIgnoreCase(effective, HIDDEN_PACKAGE_KEYWORDS)
      ) {
        return FakeProcess("", 1)
      }
      if (Matches.containsIgnoreCase(effective, "grep")) return chain.proceed()
      return filterPackageList(chain)
    }
    if (isMountQuery(effective)) return filterMountList(chain)
    return chain.proceed()
  }

  /** `cat/proc/mounts`、`cat/proc/self/mountinfo`、`mount | grep …` 这类挂载表查询。 */
  private fun isMountQuery(command: String): Boolean {
    if (Matches.containsIgnoreCase(command, "/proc/mounts")) return true
    if (Matches.containsIgnoreCase(command, "/proc/self/mountinfo")) return true
    if (Matches.containsIgnoreCase(command, "mountinfo")) return true
    return Matches.containsIgnoreCase(command, "mount") &&
        Matches.containsIgnoreCase(command, "grep")
  }

  /** `sh -c "…"`/ `bash -c "…"` 这类包装层最多剥 3 层（有的检测库会套两层）。 */
  private fun unwrapChain(command: String): String {
    var current = Matches.trim(command)
    var depth = 0
    while (depth < 3) {
      val next = unwrapShell(current) ?: return current
      current = next
      depth++
    }
    return current
  }

  private fun unwrapShell(command: String): String? {
    val tokens = Matches.tokens(command)
    if (tokens.size < 3) return null
    val head = Matches.lowerAscii(Matches.afterLast(tokens.get(0), '/'))
    if (head != "sh" && head != "bash" && head != "ash") return null
    var index = -1
    for (i in 1 until tokens.size) {
      val token = tokens.get(i)
      if (token == "-c" || Matches.startsWith(token, "-c")) {
        index = i
        break
      }
    }
    if (index < 0 || index + 1 >= tokens.size) return null
    val out = StringBuilder()
    for (i in index + 1 until tokens.size) {
      if (out.length > 0) out.append(' ')
      out.append(tokens.get(i))
    }
    return out.toString()
  }

  private fun isPackageListCommand(command: String): Boolean =
      Matches.containsIgnoreCase(command, "list packages")

  // -------------------------------------------------------------------------
  // 规则
  // -------------------------------------------------------------------------

  private fun fakeFor(command: String): Fake? {
    val trimmed = Matches.trim(command)
    if (trimmed.isEmpty()) return null
    val tokens = Matches.tokens(trimmed)
    if (tokens.isEmpty()) return null
    val headToken = tokens.get(0)
    val head = Matches.lowerAscii(Matches.afterLast(headToken, '/'))

    // which/ command -v/ type/ whereis + root 目标
    if (head == "which" || head == "type" || head == "whereis" || head == "command") {
      for (i in 1 until tokens.size) {
        if (isRootTarget(tokens.get(i))) return Fake("")
      }
    }
    // 直接跑 root 工具
    if (isRootTarget(headToken)) return Fake("")

    // getprop <键>
    if (head == "getprop" && tokens.size > 1) {
      val value = propValue(tokens.get(1))
      if (value != null) return Fake(value + "\n")
    }

    // settings get secure mock_location
    if (Matches.containsIgnoreCase(trimmed, "settings get secure mock_location")) {
      return Fake("0\n")
    }

    // ls/ cat/ find 指向 root 目录
    if (head == "ls" || head == "cat" || head == "find" || head == "stat") {
      for (i in 1 until tokens.size) {
        val token = tokens.get(i)
        if (
            Matches.startsWith(token, "/data/adb") ||
                Matches.containsIgnoreCase(token, "magisk") ||
                Matches.containsIgnoreCase(token, "supersu")
        ) {
          return Fake("")
        }
      }
    }
    return null
  }

  private fun propValue(key: String): String? {
    val safe = SAFE_PROPS[key]
    if (safe != null) return safe
    if (Stealth.env()) return ENV_PROPS[key]
    return null
  }

  private fun isRootTarget(token: String): Boolean {
    if (token.isEmpty()) return false
    val name = Matches.lowerAscii(Matches.afterLast(token, '/'))
    if (name.isEmpty()) return false
    for (i in ROOT_TARGETS.indices) {
      val target = ROOT_TARGETS[i]
      if (name == target) return true
      if (
          Matches.startsWith(name, target) &&
              name.length > target.length &&
              name[target.length] == '.'
      ) {
        return true
      }
    }
    return false
  }

  // -------------------------------------------------------------------------
  // 真实输出过滤
  // -------------------------------------------------------------------------

  /** 跑真实命令，把隐藏包（本模块/ Magisk/ LSPosed 管理端）从 `package:xxx` 行里摘掉。 */
  private fun filterPackageList(chain: XposedInterface.Chain): Any? {
    // 只有这里会调用 proceed：拿到真实进程后自己过滤输出，不再二次 proceed
    val raw = chain.proceed()
    val process = raw as? Process ?: return raw
    return try {
      val text = drain(process) ?: return process
      val out = StringBuilder(text.length + 16)
      var changed = false
      var start = 0
      val length = text.length
      while (start < length) {
        var end = Matches.indexOf(text, NEWLINE_CHAR, start)
        if (end < 0) end = length
        val line = text.substring(start, end)
        val hidden =
            Matches.startsWith(line, "package:") &&
                PackageHider.isHidden(Matches.trim(line.substring(8)))
        if (hidden) {
          changed = true
        } else {
          out.append(line).append('\n')
        }
        if (end >= length) break
        start = end + 1
      }
      if (changed) FakeProcess(out.toString(), exitCode(process)) else process
    } catch (t: Throwable) {
      process
    }
  }

  /** 跑真实命令后删掉含 Magisk/ LSPosed/ 本模块的挂载行（含 `cat/proc/mounts | grep magisk`）。 */
  private fun filterMountList(chain: XposedInterface.Chain): Any? {
    val raw = chain.proceed()
    val process = raw as? Process ?: return raw
    return try {
      val text = drain(process) ?: return process
      // 整段都没有关键字就不用重建输出，直接把真实进程还回去
      if (!Matches.anyContainsIgnoreCase(text, MOUNT_KEYWORDS)) return process
      val out = StringBuilder(text.length)
      var start = 0
      val length = text.length
      while (start < length) {
        var end = Matches.indexOf(text, NEWLINE_CHAR, start)
        if (end < 0) end = length
        val line = text.substring(start, end)
        if (!Matches.anyContainsIgnoreCase(line, MOUNT_KEYWORDS)) out.append(line).append('\n')
        if (end >= length) break
        start = end + 1
      }
      FakeProcess(out.toString(), exitCode(process))
    } catch (t: Throwable) {
      process
    }
  }

  /** 有界读取：最多 [MAX_LINES] 行，读完就关流，避免 `pm` 卡住把目标应用拖死。 */
  private fun drain(process: Process): String? {
    var reader: BufferedReader? = null
    try {
      reader = BufferedReader(InputStreamReader(process.inputStream))
      val out = StringBuilder()
      var lines = 0
      while (lines < MAX_LINES) {
        val line = reader.readLine() ?: break
        out.append(line).append('\n')
        lines++
      }
      return out.toString()
    } catch (t: Throwable) {
      return null
    } finally {
      try {
        reader?.close()
      } catch (t: Throwable) {
        // 忽略关闭失败
      }
    }
  }

  /**
   * 取退出码： 有界等待 （300ms）。
   *
   * `pm list packages` 之类的命令正常几十毫秒就退出；如果它卡住（EPIPE 后不退出、或等 stdin）， 无限期的 `waitFor()` 会把调用线程一起拖死 ——
   * 检测器又常跑在主线程上。
   */
  private fun exitCode(process: Process): Int =
      try {
        if (process.waitFor(300, TimeUnit.MILLISECONDS)) process.exitValue() else -1
      } catch (t: Throwable) {
        -1
      } finally {
        try {
          process.destroy()
        } catch (t: Throwable) {
          // 销毁失败无所谓：我们只是不想留一个僵着的子进程
        }
      }

  // -------------------------------------------------------------------------
  // 工具
  // -------------------------------------------------------------------------

  private fun commandOf(arg: Any?): String? =
      when (arg) {
        is String -> arg
        is Array<*> -> joinArray(arg)
        else -> null
      }

  private fun joinArray(arg: Array<*>): String {
    val out = StringBuilder()
    for (i in arg.indices) {
      if (i > 0) out.append(' ')
      val value = arg[i]
      if (value != null) out.append(value.toString())
    }
    return out.toString()
  }

  private fun join(values: List<*>): String {
    val out = StringBuilder()
    for (i in values.indices) {
      if (i > 0) out.append(' ')
      val value = values.get(i)
      if (value != null) out.append(value.toString())
    }
    return out.toString()
  }

  /** 编好的答案：stdout + 退出码。 */
  private class Fake(private val stdout: String, private val code: Int = 1) {
    fun toProcess(): Process = FakeProcess(stdout, code)
  }

  /**
   * 「没有 root」的进程替身。
   *
   * 必须是 [Process] 的子类（检测代码普遍按 `Process` 用），并且把 `waitFor/exitValue/destroy` 都实现成不阻塞的行为——目标应用即使不读流直接
   * `waitFor()` 也不会卡住。
   */
  private class FakeProcess(
      stdout: String,
      private val code: Int = 1,
      stderr: String = "",
  ) : Process() {

    // `Matches.utf8` 走 java.nio：Kotlin 的 toByteArray(Charsets.UTF_8) 是 stdlib 扩展，
    // 第一次调用会触发 StringsKt 类加载（死锁根因），这里不能碰。
    private val out = ByteArrayInputStream(Matches.utf8(stdout))
    private val err = ByteArrayInputStream(Matches.utf8(stderr))
    private var finished = false

    override fun getOutputStream(): OutputStream = NULL_OUTPUT

    override fun getInputStream(): InputStream = out

    override fun getErrorStream(): InputStream = err

    override fun waitFor(): Int {
      finished = true
      return code
    }

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
      finished = true
      return true
    }

    override fun exitValue(): Int = code

    override fun destroy() {
      finished = true
    }

    override fun destroyForcibly(): Process {
      finished = true
      return this
    }

    override fun isAlive(): Boolean = !finished

    companion object {
      private val NULL_OUTPUT: OutputStream =
          object : OutputStream() {
            override fun write(b: Int) = Unit
          }
    }
  }
}
