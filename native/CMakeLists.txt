cmake_minimum_required(VERSION 3.10)
project(pigpress_jni C)

# 源文件
set(SRC pigpress_jni.c)

# 头文件路径
include_directories(${CMAKE_SOURCE_DIR}/include)

# 创建 pigpress_jni.so
add_library(pigpress_jni SHARED ${SRC})

# v1.47.15: 链接预置库——必须用 --no-as-needed 生成真 DT_NEEDED！
# 事故复盘（2026-10-08）：按需池把 avif/opus 挪出 jniLibs 后 find_library 落空，
# 静默丢 NEEDED，运行时 dlopen 报 cannot locate symbol avifImageCreate。
# System.load 是 RTLD_LOCAL，Java 侧预加载的库符号对 jni 不可见，唯一正道=ELF 自带 NEEDED。
set(PREBUILT_DIR ${CMAKE_SOURCE_DIR}/prebuilt/${ANDROID_ABI})

target_link_libraries(pigpress_jni
    -Wl,-rpath,$ORIGIN
    -Wl,-z,max-page-size=16384
    -Wl,--no-as-needed
    ${PREBUILT_DIR}/libopus.so
    ${PREBUILT_DIR}/libaom.so
    ${PREBUILT_DIR}/libdav1d.so
    ${PREBUILT_DIR}/libSvtAv1Enc.so
    ${PREBUILT_DIR}/librav1e.so
    ${PREBUILT_DIR}/libavif.so
    -Wl,--as-needed
    log
    android
)
