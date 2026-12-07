// Java 层侦察：不依赖 native 架构（ARM 翻译下 libc Hook 看不到转译 syscall，Java 桥照常工作）。
// 1) 干掉 UMeng 崩溃 SDK（它在本机 ndk_translation 上会 abort，把整个进程带走）
// 2) 枚举已加载类里名字可疑的（mock/root/xposed/detect/...），用来定位检测代码
// 3) Hook 关键系统 API，记录来自哪个类（Java 栈）

function log(kind, text) {
  send({ kind: kind, text: text });
}

function javaStack() {
  try {
    const Log = Java.use("android.util.Log");
    const Throwable = Java.use("java.lang.Throwable");
    const s = Log.getStackTraceString(Throwable.$new());
    return s.split("\n").slice(1, 7).join(" | ");
  } catch (e) {
    return "";
  }
}

function hookMethod(cls, name, tag) {
  try {
    const C = Java.use(cls);
    const overloads = C[name].overloads;
    overloads.forEach(function (overload) {
      overload.implementation = function () {
        let detail = "";
        try {
          const args = Array.prototype.slice.call(arguments);
          detail = args
            .map(function (a) {
              if (a === null || a === undefined) return String(a);
              const s = String(a);
              return s.length > 60 ? s.slice(0, 60) : s;
            })
            .join(", ");
        } catch (e) {}
        log(tag, detail + "  <=  " + javaStack());
        return overload.apply(this, arguments);
      };
    });
  } catch (e) {
    log("hook-error", cls + "#" + name + " " + e);
  }
}

Java.perform(function () {
  // ---- 1) 关掉 UMeng 崩溃上报（本机翻译层上它自己会 abort）
  try {
    const UCrashJNI = Java.use("com.umeng.crash.UCrashJNI");
    UCrashJNI.registerNative.implementation = function () {
      log("skip", "UCrashJNI.registerNative");
    };
  } catch (e) {}
  try {
    const UCrash = Java.use("com.umeng.crash.UCrash");
    UCrash.init.overloads.forEach(function (o) {
      o.implementation = function () {
        log("skip", "UCrash.init");
      };
    });
  } catch (e) {}

  // ---- 2) 可疑类名
  try {
    const names = Java.enumerateLoadedClassesSync();
    const re = /(mock|root|xposed|lsposed|magisk|frida|detect|safe|sec|risk|envcheck|hook|emu|cheat|tamper|integrity|signature)/i;
    const hits = names.filter(function (n) {
      return re.test(n);
    });
    hits.slice(0, 400).forEach(function (n) {
      log("class", n);
    });
    log("class-total", String(hits.length) + " / " + String(names.length));
  } catch (e) {
    log("class-error", String(e));
  }

  // ---- 3) 关键系统 API
  hookMethod("android.location.Location", "isMock", "loc.isMock");
  hookMethod("android.location.Location", "isFromMockProvider", "loc.isFromMockProvider");
  hookMethod("android.location.Location", "getExtras", "loc.getExtras");
  hookMethod("android.location.LocationManager", "getLastKnownLocation", "loc.getLastKnown");
  hookMethod("android.provider.Settings$Secure", "getString", "settings.getString");
  hookMethod("android.provider.Settings$Secure", "getInt", "settings.getInt");
  hookMethod("android.app.AppOpsManager", "checkOpNoThrow", "appops.checkOpNoThrow");
  hookMethod("android.app.AppOpsManager", "checkOp", "appops.checkOp");
  hookMethod("android.app.ApplicationPackageManager", "getInstalledPackages", "pm.installed");
  hookMethod("android.app.ApplicationPackageManager", "getPackageInfo", "pm.getPackageInfo");
  hookMethod("java.lang.Runtime", "exec", "runtime.exec");
  hookMethod("java.io.File", "exists", "file.exists");
  hookMethod("android.os.Debug", "isDebuggerConnected", "debug.connected");
  hookMethod("android.os.SystemProperties", "get", "sysprop.get");

  log("ready", "java recon loaded");
});
