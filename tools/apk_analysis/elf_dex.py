"""ELF 动态符号 / dex 类清单速查。

用法：
  python elf_dex.py elf <apk> <entry>        # 打印 .dynstr 全部导入符号 + DT_NEEDED
  python elf_dex.py dex <apk> <entry>        # 打印 dex 的类名、字符串数、方法数
"""
import struct
import sys
import zipfile


def cstr(buf, off):
    end = buf.find(b"\x00", off)
    return buf[off:end if end >= 0 else len(buf)].decode("utf-8", "replace")


def elf(apk, entry):
    with zipfile.ZipFile(apk) as z:
        d = z.read(entry)
    shoff = struct.unpack_from("<Q", d, 0x28)[0]
    shentsize, shnum, shstrndx = struct.unpack_from("<HHH", d, 0x3A)
    sections = []
    for i in range(shnum):
        p = shoff + i * shentsize
        name, typ = struct.unpack_from("<II", d, p)
        addr, off, size = struct.unpack_from("<QQQ", d, p + 0x10)
        link, info = struct.unpack_from("<II", d, p + 0x28)
        entsize = struct.unpack_from("<Q", d, p + 0x38)[0]
        sections.append((name, typ, addr, off, size, link, info, entsize))
    # section name table
    _, _, _, stoff, stsize, *_ = sections[shstrndx]
    shstr = d[stoff : stoff + stsize]
    names = [cstr(shstr, s[0]) for s in sections]

    def find(n):
        for i, nm in enumerate(names):
            if nm == n:
                return sections[i]
        return None

    dynstr = find(".dynstr")
    dynsym = find(".dynsym")
    print(f"### {entry}: sections={shnum}")
    if dynsym and dynstr:
        _, _, _, ds_off, ds_size, *_ = dynstr
        strtab = d[ds_off : ds_off + ds_size]
        _, _, _, sym_off, sym_size, link, *_ = dynsym
        _, _, _, ls_off, ls_size, *_ = find(".dynstr")
        count = sym_size // 24
        imports, exports, needed = [], [], []
        for i in range(count):
            p = sym_off + i * 24
            st_name, st_info, st_other, st_shndx = struct.unpack_from("<IBBH", d, p)
            st_value, st_size = struct.unpack_from("<QQ", d, p + 8)
            nm = cstr(strtab, st_name) if st_name else ""
            if not nm:
                continue
            undef = st_shndx == 0
            (imports if undef else exports).append(nm)
        print(f"   imports({len(imports)}): {sorted(set(imports))}")
        print(f"   exports({len(exports)}): {sorted(set(exports))[:40]}")
    dyn = find(".dynamic")
    if dyn:
        _, _, _, off, size, link, *_ = dyn
        tag_names = {
            1: "NEEDED",
            14: "SONAME",
            10: "STRTAB",
            6: "SYMTAB",
            0x6ffffffb: "FLAGS_1",
            0x1e: "FLAGS",
            0x6ffffef5: "GNU_HASH",
        }
        needed = []
        for p in range(off, off + size, 16):
            tag, val = struct.unpack_from("<QQ", d, p)
            if tag == 0:
                break
            if tag == 1:
                ds_off, ds_size, *_ = dynstr
                needed.append(cstr(d[ds_off : ds_off + ds_size], val))
            elif tag == 0x1E:
                print(f"   DT_FLAGS={val:#x}")
            elif tag == 0x6ffffffb:
                print(f"   DT_FLAGS_1={val:#x}")
        print(f"   NEEDED: {needed}")
    for nm in names:
        if nm:
            print(f"   sec {nm}")


def dex(apk, entry):
    with zipfile.ZipFile(apk) as z:
        d = z.read(entry)
    magic = d[:8]
    string_ids_size, string_ids_off = struct.unpack_from("<II", d, 0x38)
    type_ids_size, type_ids_off = struct.unpack_from("<II", d, 0x40)
    proto_ids_size = struct.unpack_from("<I", d, 0x48)[0]
    method_ids_size = struct.unpack_from("<I", d, 0x58)[0]
    class_defs_size, class_defs_off = struct.unpack_from("<II", d, 0x60)
    print(f"### {entry}: size={len(d)} magic={magic!r} strings={string_ids_size} types={type_ids_size} protos={proto_ids_size} methods={method_ids_size} classes={class_defs_size}")

    def s(off):
        p = off
        while d[p] & 0x80:
            p += 1
        p += 1
        end = d.find(b"\x00", p)
        return d[p:end].replace(b"\xc0\x80", b"\x00").decode("utf-8", "replace")

    for i in range(min(class_defs_size, 60)):
        p = class_defs_off + i * 32
        class_idx = struct.unpack_from("<I", d, p)[0]
        type_off = type_ids_off + class_idx * 4
        str_idx = struct.unpack_from("<I", d, type_off)[0]
        name = s(struct.unpack_from("<I", d, string_ids_off + 4 * str_idx)[0])
        print("   class", name)


if __name__ == "__main__":
    cmd, apk, entry = sys.argv[1], sys.argv[2], sys.argv[3]
    elf(apk, entry) if cmd == "elf" else dex(apk, entry)
