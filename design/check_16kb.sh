#!/bin/bash
# check_16kb.sh — 16KB Page Size 对齐验证（v1.36.0 起构建后必跑）
# 用法: bash design/check_16kb.sh [jniLibs目录]
# Android 15+ 16KB 页设备要求: PT_LOAD p_align >= 16384 且 p_offset ≡ p_vaddr (mod 16384)
DIR=${1:-$(dirname "$0")/../app/src/main/jniLibs/arm64-v8a}
python3 - "$DIR" << 'EOF'
import struct, glob, sys, os
d = sys.argv[1]
fail = []
for f in sorted(glob.glob(os.path.join(d, '*.so'))):
    name = os.path.basename(f)
    data = open(f, 'rb').read()
    if data[:4] != b'\x7fELF':
        fail.append((name, 'not ELF')); continue
    phoff = struct.unpack_from('<Q', data, 0x20)[0]
    phentsize = struct.unpack_from('<H', data, 0x36)[0]
    phnum = struct.unpack_from('<H', data, 0x38)[0]
    bad = None
    for i in range(phnum):
        off = phoff + i*phentsize
        p_type, = struct.unpack_from('<I', data, off)
        if p_type != 1: continue
        p_offset, p_vaddr = struct.unpack_from('<QQ', data, off+8)
        p_align, = struct.unpack_from('<Q', data, off+48)
        if p_align < 0x4000:
            bad = f'align={p_align:#x}'; break
        if (p_offset % 0x4000) != (p_vaddr % 0x4000):
            bad = f'congruence: off={p_offset:#x} vaddr={p_vaddr:#x}'; break
    if bad:
        fail.append((name, bad))
for n, why in fail:
    print(f'❌ {n}  {why}')
print('━━━━━━━━━━━━━━━━━━━━━━━━')
total = len(glob.glob(os.path.join(d, '*.so')))
print(f'16KB 验证: ✅ {total-len(fail)} 通过 / ❌ {len(fail)} 不合规')
if fail:
    sys.exit(1)
print('ALL 16KB-COMPATIBLE')
EOF
