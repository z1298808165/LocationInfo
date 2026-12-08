package com.locationinfo.probe;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Debug;
import android.provider.Settings;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.function.Consumer;

/**
 * 环境检测自测：把目标应用最常用的「反注入 / 反 root / 反模拟位置」检查逐项跑一遍。
 *
 * <p>输出格式固定为 {@code DETECT <key>=<value>}，值只有三类：
 *
 * <ul>
 *   <li>{@code clean} / {@code absent} / 干净的真实值 —— 不会被判定为异常环境（期望值）；
 *   <li>以 {@code !} 开头 —— 命中，真实应用会认为「设备被改过 / 被 hook」；
 *   <li>{@code ERR:xxx} —— 检查本身失败（环境问题，不算通过）。
 * </ul>
 *
 * <p>这份输出就是 docs/E2E-TESTING.md「环境隐藏」一节的验收证据：开/关模块的环境隐藏各跑一次， 除 {@code buildTags} 这类「本机统计信息」外，命中数应当从
 * N 降到 0。
 */
final class DetectionProbe {

  private static final String MODULE_PKG = "com.locationinfo.app";

  private DetectionProbe() {}

  static void run(Context context, Consumer<String> out) {
    int dirty = 0;
    dirty += report(out, "stack", stackCheck(), true);
    dirty += report(out, "forName", forNameCheck(), true);
    // 下面 5 项在「未注入」的普通设备上也恒为 clean（release 版本来就是 release-keys / 无 su / 无 XposedBridge.jar），
    // 不具备区分度，只作参考、不计入 verdict —— 否则 dirty 数字会被读成「藏住了 N 项」。
    report(out, "resource", resourceCheck(), false);
    report(out, "suPaths", suPathsCheck(), false);
    report(out, "shellWhichSu", shellCheck("which su", null), false);
    report(out, "shellGetpropTags", shellCheck("getprop ro.build.tags", "release-keys"), false);
    report(out, "shellGetpropDebuggable", shellCheck("getprop ro.debuggable", "0"), false);
    dirty += report(out, "shellPmList", pmListCheck(false), true);
    dirty += report(out, "shellPmListGrep", pmListCheck(true), true);
    dirty += report(out, "pmGetPackageInfo", packageInfoCheck(context), true);
    dirty += report(out, "pmInstalledPackages", installedPackagesCheck(context), true);
    dirty += report(out, "pmGetPackageUid", packageUidCheck(context), true);
    dirty += report(out, "maps", mapsCheck(), true);
    dirty += report(out, "mounts", mountsCheck(), true);
    dirty += report(out, "shellMounts", shellMountCheck(), true);
    dirty += report(out, "procStatus", statusCheck(), true);
    dirty += report(out, "mockSetting", mockSettingCheck(context), true);
    dirty += report(out, "appOpsMock", appOpsCheck(context), true);
    dirty += report(out, "debugger", debuggerCheck(), true);
    dirty += report(out, "buildTags", buildFieldCheck("TAGS", "release-keys"), true);
    dirty += report(out, "buildType", buildFieldCheck("TYPE", "user"), true);
    out.accept("DETECT device=model:" + Build.MODEL + ",hardware:" + Build.HARDWARE);
    out.accept(
        "DETECT verdict="
            + (dirty == 0 ? "clean" : "dirty(" + dirty + ")")
            + " counted="
            + COUNTED_CHECKS);
  }

  /** 计入 verdict 的检查项数（informational 项不计）。 */
  private static final int COUNTED_CHECKS = 15;

  private static int report(Consumer<String> out, String key, String value, boolean counted) {
    out.accept("DETECT " + key + "=" + value);
    return counted && value.startsWith("!") ? 1 : 0;
  }

  private static String dirty(String detail) {
    return "!" + detail;
  }

  // ------------------------------------------------------------------ 栈 / 类

  private static String stackCheck() {
    int frames = 0;
    for (StackTraceElement frame : new Exception().getStackTrace()) {
      if (internal(frame.getClassName())) frames++;
    }
    for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
      if (internal(frame.getClassName())) frames++;
    }
    return frames == 0 ? "clean" : dirty("frames=" + frames);
  }

  private static boolean internal(String className) {
    if (className == null) return false;
    String lower = className.toLowerCase();
    return lower.contains("xposed")
        || lower.contains("lsposed")
        || lower.contains("libxposed")
        || lower.startsWith("com.locationinfo.app");
  }

  private static String forNameCheck() {
    String[] names = {
      "de.robv.android.xposed.XposedBridge",
      "de.robv.android.xposed.XC_MethodHook",
      "io.github.libxposed.api.XposedModule"
    };
    StringBuilder found = new StringBuilder();
    for (String name : names) {
      try {
        Class.forName(name);
        found.append(name).append(',');
      } catch (Throwable ignored) {
        // 期望：ClassNotFoundException
      }
    }
    return found.length() == 0 ? "absent" : dirty("FOUND(" + found + ")");
  }

  private static String resourceCheck() {
    try {
      ClassLoader loader = DetectionProbe.class.getClassLoader();
      if (loader == null) return "ERR:no-loader";
      boolean hit =
          loader.getResource("XposedBridge.jar") != null
              || loader.getResource("META-INF/xposed/module.prop") != null;
      return hit ? dirty("FOUND") : "absent";
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  // ------------------------------------------------------------------ 文件

  private static String suPathsCheck() {
    String[] paths = {
      "/system/bin/su",
      "/system/xbin/su",
      "/sbin/su",
      "/data/adb/magisk",
      "/data/adb/modules",
      "/system/framework/XposedBridge.jar"
    };
    StringBuilder found = new StringBuilder();
    for (String path : paths) {
      if (new File(path).exists()) found.append(path).append(',');
    }
    return found.length() == 0 ? "absent" : dirty("FOUND(" + found + ")");
  }

  // ------------------------------------------------------------------ shell

  /**
   * 跑一条 shell 命令并给出摘要。
   *
   * @param expected 期望输出（getprop 这类有固定干净值的检查）；传 null 表示「输出为空 / 非 0 退出」才算干净。
   */
  private static String shellCheck(String command, String expected) {
    try {
      Process process = Runtime.getRuntime().exec(new String[] {"sh", "-c", command});
      String text = readAll(process, 12);
      int code = process.waitFor();
      if (expected != null) {
        return expected.equals(text)
            ? "clean(" + text + ")"
            : dirty("exit=" + code + " out=" + shorten(text));
      }
      boolean clean = code != 0 || text.isEmpty();
      return clean ? "clean(exit=" + code + ")" : dirty("exit=" + code + " out=" + shorten(text));
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  private static String pmListCheck(boolean withGrep) {
    String command =
        withGrep
            ? "pm list packages | grep -E 'magisk|lsposed|locationinfo|kernelsu'"
            : "pm list packages";
    try {
      Process process = Runtime.getRuntime().exec(new String[] {"sh", "-c", command});
      String text = readAll(process, 60);
      process.waitFor();
      boolean hit = false;
      for (String keyword :
          new String[] {"magisk", "lsposed", "locationinfo", "kernelsu", "xposed"}) {
        if (text.toLowerCase().contains(keyword)) hit = true;
      }
      return hit ? dirty("FOUND(" + shorten(text) + ")") : "clean(lines=" + lineCount(text) + ")";
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  // ------------------------------------------------------------------ 包管理

  private static String packageInfoCheck(Context context) {
    try {
      context.getPackageManager().getPackageInfo(MODULE_PKG, 0);
      return dirty("visible");
    } catch (PackageManager.NameNotFoundException e) {
      return "absent";
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  /** `getPackageUid`：单包入口的另一个常见用法。查包名说「没装」、查 uid 却有值，本身就是矛盾， 所以这条和 [packageInfoCheck] 必须同时干净。 */
  private static String packageUidCheck(Context context) {
    try {
      context.getPackageManager().getPackageUid(MODULE_PKG, 0);
      return dirty("uid");
    } catch (PackageManager.NameNotFoundException e) {
      return "absent";
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  private static String installedPackagesCheck(Context context) {
    try {
      boolean found = false;
      for (PackageInfo info : context.getPackageManager().getInstalledPackages(0)) {
        if (MODULE_PKG.equals(info.packageName)) found = true;
      }
      return found ? dirty("listed") : "absent";
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  // ------------------------------------------------------------------ /proc

  private static String mapsCheck() {
    StringBuilder found = new StringBuilder();
    try (BufferedReader reader = open("/proc/self/maps")) {
      if (reader == null) return "ERR:open";
      String line;
      int lines = 0;
      while ((line = reader.readLine()) != null && lines < 6000) {
        lines++;
        String lower = line.toLowerCase();
        if (lower.contains("lspd")
            || lower.contains("lsposed")
            || lower.contains("xposed")
            || lower.contains("magisk")
            || lower.contains("locationinfo")) {
          if (found.length() < 120) found.append(shorten(line)).append(" | ");
        }
      }
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
    return found.length() == 0 ? "clean" : dirty("FOUND(" + found + ")");
  }

  /**
   * 挂载表：Magisk / LSPosed 模块会以挂载点形式出现（QQ 的 libfekit.so 直接写 {@code cat /proc/mounts | grep
   * magisk}），Java 侧读 /proc/mounts 的检测也很常见。
   */
  private static String mountsCheck() {
    StringBuilder found = new StringBuilder();
    try (BufferedReader reader = open("/proc/self/mounts")) {
      if (reader == null) return "ERR:open";
      String line;
      int lines = 0;
      while ((line = reader.readLine()) != null && lines < 4000) {
        lines++;
        if (isSuspiciousMount(line) && found.length() < 120) {
          found.append(shorten(line)).append(" | ");
        }
      }
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
    return found.length() == 0 ? "clean" : dirty("FOUND(" + found + ")");
  }

  private static String shellMountCheck() {
    try {
      Process process =
          Runtime.getRuntime()
              .exec(
                  new String[] {
                    "sh", "-c", "cat /proc/mounts | grep -Ei 'magisk|lsposed|locationinfo|kernelsu'"
                  });
      String text = readAll(process, 30);
      process.waitFor();
      return text.isEmpty() ? "clean" : dirty("FOUND(" + shorten(text) + ")");
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  private static boolean isSuspiciousMount(String line) {
    String lower = line.toLowerCase();
    return lower.contains("magisk")
        || lower.contains("lspd")
        || lower.contains("lsposed")
        || lower.contains("kernelsu")
        || lower.contains("/data/adb")
        || lower.contains("locationinfo");
  }

  private static String statusCheck() {
    try (BufferedReader reader = open("/proc/self/status")) {
      if (reader == null) return "ERR:open";
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.startsWith("TracerPid:")) {
          String value = line.substring("TracerPid:".length()).trim();
          return "0".equals(value) ? "clean" : dirty("tracerPid=" + value);
        }
      }
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
    return "ERR:no-tracerpid";
  }

  // ------------------------------------------------------------------ 系统信号

  private static String mockSettingCheck(Context context) {
    try {
      int value = Settings.Secure.getInt(context.getContentResolver(), "mock_location", -1);
      String text = Settings.Secure.getString(context.getContentResolver(), "mock_location");
      boolean clean = value <= 0 && (text == null || !"1".equals(text));
      return clean ? "clean(value=" + value + ")" : dirty("value=" + value + " text=" + text);
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  private static String appOpsCheck(Context context) {
    try {
      AppOpsManager ops = context.getSystemService(AppOpsManager.class);
      if (ops == null) return "ERR:no-service";
      int mode =
          ops.checkOpNoThrow(
              "android:mock_location", android.os.Process.myUid(), context.getPackageName());
      return mode == AppOpsManager.MODE_ALLOWED
          ? dirty("mode=" + mode)
          : "clean(mode=" + mode + ")";
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  private static String debuggerCheck() {
    try {
      return Debug.isDebuggerConnected() ? dirty("connected") : "clean";
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  private static String buildFieldCheck(String field, String expected) {
    try {
      String value;
      if ("TAGS".equals(field)) value = Build.TAGS;
      else if ("TYPE".equals(field)) value = Build.TYPE;
      else return "ERR:unknown-field";
      if (value == null) return "ERR:null";
      return expected.equals(value) ? "clean(" + value + ")" : dirty(value);
    } catch (Throwable t) {
      return "ERR:" + t.getClass().getSimpleName();
    }
  }

  // ------------------------------------------------------------------ 工具

  private static BufferedReader open(String path) {
    try {
      return new BufferedReader(new InputStreamReader(new FileInputStream(path)));
    } catch (Throwable t) {
      return null;
    }
  }

  private static String readAll(Process process, int maxLines) {
    StringBuilder text = new StringBuilder();
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(process.getInputStream()))) {
      String line;
      int lines = 0;
      while ((line = reader.readLine()) != null && lines < maxLines) {
        text.append(line.trim()).append('\n');
        lines++;
      }
    } catch (Throwable ignored) {
      // 读流失败按「没有输出」处理
    }
    return text.toString().trim();
  }

  private static int lineCount(String text) {
    if (text.isEmpty()) return 0;
    int count = 1;
    for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') count++;
    return count;
  }

  private static String shorten(String text) {
    String single = text.replace('\n', ' ').trim();
    return single.length() <= 80 ? single : single.substring(0, 80) + "…";
  }
}
