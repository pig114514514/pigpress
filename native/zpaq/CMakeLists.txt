cmake_minimum_required(VERSION 3.10)
project(pigpress_zpaq CXX)

# ZPAQ 源码
set(ZPAQ_SRC
    zpaq/libzpaq.cpp
    zpaq/zpaq_jni.cpp
)

# 编译选项: -DNOJIT (禁用 x86 JIT, 用解释器), -Dunix
add_definitions(-DNOJIT -Dunix)

# 包含路径
include_directories(${CMAKE_SOURCE_DIR}/zpaq)

# 创建 libpigpress_zpaq.so
add_library(pigpress_zpaq SHARED ${ZPAQ_SRC})

# 链接: log (Android logging), m (数学库)
target_link_libraries(pigpress_zpaq
    log
    m
)
