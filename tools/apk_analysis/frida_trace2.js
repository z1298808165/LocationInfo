// 追踪 native 层「反注入 / 反 root」证据：文件、命令、属性、进程、加载的库。
// 真机（arm64）上 Hook 的是真实 libc，转译层那种「syscall 直发」也一并兜住。
//
// 输出：send({kind, text, bt}) —— kind 是 API 名，bt 是调用方模块+偏移链。

const PATHS = /(\/proc\/|\/sys\/|\/data\/adb|\/data\/local|\/system\/(bin|xbin|app|framework)|magisk|lspd|lsposed|xposed|frida|kernelsu|superuser|busybox|getprop|mountinfo|test-keys|debuggable|locationinfo|\.so$)/i;

function interesting(text) {
  return !!text && PATHS.test(text);
}

function backtrace(ctx) {
  try {
    return Thread.backtrace(ctx, BacktraceType.FULL)
      .slice(0, 8)
      .map(function (addr) {
        try {
          const s = DebugSymbol.fromAddress(addr);
          if (s.moduleName) {
            const mod = s.moduleName.split("/").pop();
            const base = Process.getModuleByName(s.moduleName).base;
            return mod + (s.name ? "!" + s.name : "+" + addr.sub(base));
          }
          return addr.toString();
        } catch (e) {
          return addr.toString();
        }
      })
      .join(" < ");
  } catch (e) {
    return "";
  }
}

function emit(kind, text, ctx) {
  send({ kind: kind, text: text, bt: backtrace(ctx) });
}

function hookStringApi(name, argIndex, always) {
  let addr = null;
  try {
    addr = Module.getExportByName("libc.so", name);
  } catch (e) {
    return;
  }
  if (!addr) return;
  Interceptor.attach(addr, {
    onEnter: function (args) {
      let text = null;
      try {
        text = args[argIndex].readUtf8String();
      } catch (e) {
        return;
      }
      if (text && (always || interesting(text))) emit(name, text, this.context);
    },
  });
}

// 文件 / 目录
[["fopen", 0], ["freopen", 0], ["open", 0], ["openat", 1], ["stat", 0], ["lstat", 0],
 ["access", 0], ["readlink", 0], ["readlinkat", 1], ["opendir", 0], ["realpath", 0]].forEach(function (p) {
  hookStringApi(p[0], p[1], false);
});

// 起进程 / 执行命令（这两类无论内容都记下来）
hookStringApi("popen", 0, true);
hookStringApi("system", 0, true);

// 属性
hookStringApi("__system_property_get", 0, false);

// execve / execveat：顺便把 argv 打出来
["execve", "execveat"].forEach(function (name) {
  let addr = null;
  try {
    addr = Module.getExportByName("libc.so", name);
  } catch (e) {
    return;
  }
  if (!addr) return;
  Interceptor.attach(addr, {
    onEnter: function (args) {
      try {
        const path = args[0].readUtf8String();
        const argv = args[1];
        const list = [];
        if (!argv.isNull()) {
          for (let i = 0; i < 8; i++) {
            const p = argv.add(i * Process.pointerSize).readPointer();
            if (p.isNull()) break;
            list.push(p.readUtf8String());
          }
        }
        emit(name, path + " " + list.join(" "), this.context);
      } catch (e) {}
    },
  });
});

// 直接 syscall（有些加固壳绕过 libc 直接用 svc）
// arm64 号：openat=56, newfstatat=79, readlinkat=78, faccessat=48, faccessat2=439
const SYS_PATHS = { 56: 2, 79: 2, 78: 2, 48: 2, 439: 2 };
try {
  const syscallAddr = Module.getExportByName("libc.so", "syscall");
  if (syscallAddr) {
    Interceptor.attach(syscallAddr, {
      onEnter: function (args) {
        try {
          const nr = args[0].toInt32();
          const idx = SYS_PATHS[nr];
          if (idx === undefined) return;
          const text = args[idx].readUtf8String();
          if (interesting(text)) emit("syscall#" + nr, text, this.context);
        } catch (e) {}
      },
    });
  }
} catch (e) {}

// ptrace / dl_iterate_phdr：只看是否被调用
["ptrace", "dl_iterate_phdr"].forEach(function (name) {
  let addr = null;
  try {
    addr = Module.getExportByName("libc.so", name);
  } catch (e) {
    return;
  }
  if (!addr) return;
  Interceptor.attach(addr, {
    onEnter: function (args) {
      let detail = "";
      if (name === "ptrace") {
        try {
          detail = "request=" + args[0].toInt32() + " pid=" + args[1].toInt32();
        } catch (e) {}
      }
      emit(name, detail, this.context);
    },
  });
});

// 加载的 so（libnesec / libfekit 这类）
try {
  const dlopen = Module.getExportByName("libc.so", "dlopen");
  Interceptor.attach(dlopen, {
    onEnter: function (args) {
      try {
        const p = args[0].readUtf8String();
        if (p) emit("dlopen", p, this.context);
      } catch (e) {}
    },
  });
} catch (e) {}

// 把当前已加载的可疑 so 先报一遍
try {
  Process.enumerateModules().forEach(function (m) {
    if (/(nesec|fekit|turing|qsec|shield|guard|secsdk|jiagu|shell)/i.test(m.name)) {
      send({ kind: "module", text: m.name + " " + m.base + " " + m.size, bt: "" });
    }
  });
} catch (e) {}

send({ kind: "ready", text: "trace2 loaded on " + Process.arch, bt: "" });
