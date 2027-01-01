#!/bin/bash
# rebuild_16kb.sh — 16KB Page Size 全量重编（v1.36.0 起）
# 原则: 所有 native 引擎统一加 -Wl,-z,max-page-size=16384（参数固化，防新引擎漏）
# 进度: [x]=已重编 [ ]=待编，每完成一个把方括号改 x 并在行尾追加日期
#
# jniLibs（24 个 4K 对齐，源码全部在本地）:
# [x] libpigpress_snzip.so    native/snappy（cmake，见 snzip 函数）        2026-09-30
# [x] libpigpress_xz.so       pigpress/vendor/xz-5.8.1（cmake/autotools）
# [x] libpigpress_7zz.so      pigpress/vendor/7zip-src（make -f makefile）
# [x] libpigpress_unrar.so    pigpress/vendor/unrar（make -f makefile）
# [x] libpigpress_arc.so/zc   vendor/vendor/libarchive（cmake）
# [x] libpigpress_cjxl/djxl   vendor/vendor/libjxl（cmake，highway/brotli 补丁见 TOOLS.md）
# [x] libpigpress_flac.so     vendor/vendor/flac（cmake）
# [x] libpigpress_brotli.so   vendor/vendor/brotli（裸 clang，见 TOOLS.md）  2026-09-30
# [x] libpigpress_lzfse.so    vendor/vendor/lzfse（cmake）
# [x] libpigpress_wavpack/wvunpack/fsckerofs  vendor/wavpack_erofs（cmake/autotools）
# [x] libpigpress_pcompress.so  native/pcompress（91 文件手写 build_pcompress.sh）
# [x] libbz2.so               源码待定位（vendor 搜 bzip2）  2026-09-30
# [x] liblz4.so               /home/z/my-project/lz4-1.10.0.tar.gz  2026-09-30
# [x] liblzo2.so              源码待定位（lzo2，vendor 搜 lzo）
# [x] libpigpress_ncompress.so 源码待定位  2026-09-30
# [x] libpigpress_zopfli.so   源码待定位（google/zopfli）  2026-09-30
#
# blobs（assets/blobs/*.so.xz，解压→patch 编译→重压）:
# [x] libpigpress_cmix.so.xz    TOOLS.md 有 clang 命令行
# [x] libpigpress_jni.so.xz     同上（JNI 桥接层）
# [x] libpigpress_zpaq.so.xz    同上
# [x] libaom/libavif/libdav1d/libSvtAv1Enc/libopus/librav1e  源码待定位（AV1 套件）
#
# 已合规（重编时间晚于 16KB 政策且带了参数，readelf 验证过 16K）:
# - libpigpress_lzop.so / libpigpress_lrzip.so（待复核）

set -e
NDK=/home/z/android-sdk/ndk/27.0.12077973
TOOLCHAIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64
CC=$TOOLCHAIN/bin/aarch64-linux-android24-clang
CXX=$TOOLCHAIN/bin/aarch64-linux-android24-clang++
JLIB=/home/z/my-project/pigpress/app/src/main/jniLibs/arm64-v8a
ALIGN="-Wl,-z,max-page-size=16384"
case "$1" in
  snzip)
    cd /home/z/my-project/native/snappy
    rm -rf build-arm64-16k
    cmake -S snzip-src -B build-arm64-16k -DCMAKE_BUILD_TYPE=Release \
      -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake \
      -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 \
      -DCMAKE_EXE_LINKER_FLAGS="$ALIGN" \
      -DSNAPPY_BUILD_TESTS=OFF -DSNAPPY_BUILD_BENCHMARKS=OFF \
      -DCMAKE_POLICY_VERSION_MINIMUM=3.5
    cmake --build build-arm64-16k -j8
    $TOOLCHAIN/bin/llvm-strip build-arm64-16k/snzip
    cp build-arm64-16k/snzip $JLIB/libpigpress_snzip.so
    echo "[OK] libpigpress_snzip.so"
    ;;
  *) echo "用法: $0 snzip   （其余引擎逐步实装，见顶部清单）"; exit 1 ;;
esac
echo "验证: bash design/check_16kb.sh"

# ── blobs 里 4K 的 4 个（重编后需重压 .xz）：libpigpress_cmix / libpigpress_jni / libpigpress_zpaq / librav1e
# ── 剩余 18 个 4K jniLibs：lzo2 7zz arc zc cjxl djxl flac fsckerofs lpaq1 lzfse pcompress unrar wavpack wvunpack woff2 xz bsc lrzip lzop
# ── 无源码需克隆：bsc(github.com/IlyaGrebnov/bsc) lrzip(github.com/ckolivas/lrzip) lzo+lzop(oberhumer)
# ── 验证命令: bash design/check_16kb.sh （构建后必跑）

# ═══════════════════════════════════════════════
# 2026-10-01 全量完成（v1.36.1, code 89）：30/30 jniLibs + 9/9 blobs 全部 16KB 合规
# 验证: bash design/check_16kb.sh → ALL 16KB-COMPATIBLE
# 重编配方速查（均已实战验证）:
# - xz: cmake -S vendor/xz-5.8.1 -B build-16k（NDK toolchain, BUILD_SHARED_LIBS=OFF,
#   XZ_TOOL_XZDEC/LZMADEC/LZMAINFO/XZ_DOC=OFF）+ CMAKE_EXE_LINKER_FLAGS 16K
#   多线程符号 lzma_stream_encoder_mt 已验证；产物比旧静态版小 13.6 倍(235KB vs 3.2MB)
# - arc/zc: vendor/vendor/libarchive/build 里 cmake . -DCMAKE_EXE_LINKER_FLAGS=... 增量
#   make archive_static；clang native/zc/{zc,arc}_main.c + libarchive.a + 16K
# - 7zz: vendor/CPP/7zip/Bundles/Alone2, make -f makefile.gcc -j2 CC/CXX=NDK clang
#   LIB2="-Wl,-z,max-page-size=16384"；_o 目录混有 x86 对象时必须 rm -rf _o 全量重编
# - unrar: make unrar CXX=android26-clang++ DEFINIES 含 -DSILENT；makefile 自带 STRIP=
#   宿主 strip 会 Error 1 但产物已生成，手动 llvm-strip 即可
# - cmake 系(flac/libjxl/libarchive/wavpack): cmake . -DCMAKE_EXE_LINKER_FLAGS=... 增量重链
#   ⚠️ 命令行 make LDFLAGS=... 对 CMake Makefile 无效，必须 cmake 重配置
#   ⚠️ wavpack CLI 目标名是 wavpackapp（flac 同理是 flacapp）—— wavpack 目标是共享库
#   wavpack -Os 复刻原版体积: -DCMAKE_C_FLAGS_RELEASE="-Os -DNDEBUG"
# - erofs/autotools: PATH=$TC:$PATH make LDFLAGS="原值+16K"（PATH 必须带 NDK bin，
#   config.status 的 CC 是裸命令名，Error 127 = PATH 缺工具链）
# - lzo2: clang -shared -fPIC -Iinclude src/*.c -Wl,-soname,liblzo2.so + 16K（免 configure）
# - lz4: clang -shared -fPIC -Ilib lib/{lz4,lz4hc,lz4frame,xxhash}.c -soname + 16K
# - bsc: 仓库是 IlyaGrebnov/libbsc（带 lib 前缀，bsc 会 404！）→ cmake NDK 交叉
#   BSC_ENABLE_NATIVE_COMPILATION/OPENMP/CUDA 全 OFF
# - woff2: sh build/build_woff2_libs.sh → clang++ build/woff2_main.cc + 两 .a + 16K
# - pcompress: /home/z/pcbuild/objs 91 对象缓存，.a 依赖在 native/pcompress/build/
#   （/tmp/pcdeps/lib 若丢失从这里拷回），链接命令见 build_pcompress.sh 尾部 + 16K
# - lpaq1/lzfse: 单命令直编 + 16K
# - blobs(zpaq/jni/rav1e桩/cmix): TOOLS.md 配方 + 16K；重编后 xz -9e 重压
#   assets/blobs + 同步 native/prebuilt/arm64-v8a 归档；AV1 系五件本就合规免动
# - cmix 32 文件 2 核约 15 分钟，nohup 后台跑
# - 符号闭环验证: 预编译 CLI(lrzip/lzop) 的 UND dynsym ⊆ 新编依赖库导出集（comm -23）
# - 第三方 AAR native 是另一战场: zstd-jni AAR 的 .so 直接进 APK lib/；
#   lz4-java 是 JAR 运行时解压加载——见 2026-10-01 日记的处理记录
