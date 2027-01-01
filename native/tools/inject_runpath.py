#!/usr/bin/env python3.13
"""给 ELF64 注入 DT_RUNPATH=$ORIGIN（无 patchelf 的替代方案）

原理：
1. 在 .dynstr 末尾（DT_STRSZ 边界处）追加 "$ORIGIN\0"
2. 把 PT_DYNAMIC 里的第一个 DT_NULL 替换为 DT_RUNPATH 指向新字符串
3. DT_STRSZ 同步 +8
前提：dynstr 尾后有余量（padding 全零），dynamic 数组 DT_NULL 后有槽位。
"""
import sys
from elftools.elf.elffile import ELFFile

DT_NULL = 0
DT_STRSZ = 10
DT_RUNPATH = 29


def inject(path):
    with open(path, 'r+b') as f:
        elf = ELFFile(f)
        if elf.elfclass != 64:
            print(f"{path}: 非 ELF64，跳过"); return False
        dyn = elf.get_section_by_name('.dynstr')
        strsz_off = dyn['sh_size']
        strtab_end = dyn['sh_offset'] + strsz_off
        # 保守检查：strsz 之后 8 字节是否全零
        f.seek(strtab_end)
        tail = f.read(8)
        if len(tail) < 8 or any(tail):
            print(f"{path}: dynstr 尾部无空位"); return False

        # 找 PT_DYNAMIC
        dyn_seg = next((s for s in elf.iter_segments()
                        if s['p_type'] == 'PT_DYNAMIC'), None)
        if dyn_seg is None:
            print(f"{path}: 无 PT_DYNAMIC"); return False

        entries = list(dyn_seg.iter_entries())
        if any(e['d_tag'] in ('DT_RUNPATH', 'DT_RPATH') for e in entries):
            print(f"{path}: 已有 RUNPATH，跳过"); return False

        null_idx = next(i for i, e in enumerate(entries) if e['d_tag'] == 'DT_NULL')
        entry_sz = 16  # ELF64
        dyn_off = dyn_seg['p_offset']
        used = (null_idx + 1) * entry_sz
        if used + entry_sz > dyn_seg['p_filesz']:
            print(f"{path}: dynamic 数组无空槽"); return False

        # 1) 写字符串
        f.seek(strtab_end)
        f.write(b'$ORIGIN\0')
        # 2) 原 DT_NULL 槽位 → DT_RUNPATH
        f.seek(dyn_off + null_idx * entry_sz)
        f.write(DT_RUNPATH.to_bytes(8, 'little'))
        f.write(strsz_off.to_bytes(8, 'little'))
        # 3) 紧随其后补 DT_NULL
        f.write(DT_NULL.to_bytes(8, 'little'))
        f.write((0).to_bytes(8, 'little'))
        # 4) 更新 DT_STRSZ
        for i, e in enumerate(entries):
            if e['d_tag'] == 'DT_STRSZ':
                f.seek(dyn_off + i * entry_sz + 8)
                f.write((strsz_off + 8).to_bytes(8, 'little'))
                break
    print(f"{path}: DT_RUNPATH=$ORIGIN 注入成功")
    return True


if __name__ == '__main__':
    ok = all(inject(p) for p in sys.argv[1:])
    sys.exit(0 if ok else 1)
