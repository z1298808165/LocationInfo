// 扫描进程内存里的 dex 魔数并落盘（脱壳用：加固壳把真 dex 解密到匿名内存里）。
// 输出到 /data/local/tmp/dex_<addr>_<size>.dex，由 frida_run.py 之后 pull 下来分析。

const PATTERN = "64 65 78 0a 30 33 35 00"; // "dex\n035\0"
const MIN_SIZE = 4096;
const MAX_SIZE = 256 * 1024 * 1024;

function dumpDex(address, size) {
  const path = "/data/local/tmp/dex_" + address.toString(16) + "_" + size + ".dex";
  try {
    const bytes = Memory.readByteArray(address, size);
    const f = new File(path, "wb");
    f.write(bytes);
    f.flush();
    f.close();
    send({ kind: "dex", text: path, size: size });
  } catch (e) {
    send({ kind: "dex-error", text: path + " " + e });
  }
}

function scanAll() {
  const ranges = Process.enumerateRanges("r--");
  let count = 0;
  ranges.forEach(function (range) {
    if (range.size < MIN_SIZE) return;
    let matches = [];
    try {
      matches = Memory.scanSync(range.base, range.size, PATTERN);
    } catch (e) {
      return;
    }
    matches.forEach(function (m) {
      let size = 0;
      try {
        size = m.address.add(0x20).readU32();
      } catch (e) {
        return;
      }
      if (size < MIN_SIZE || size > MAX_SIZE) return;
      count++;
      dumpDex(m.address, size);
    });
  });
  send({ kind: "dex-done", text: "dumped " + count });
}

// 给目标进程一点时间跑完壳的解密，再扫
setTimeout(scanAll, 3000);
