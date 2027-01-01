# BUILD.md — PigPress 可复现构建指南（草稿 v0.1）

> 目标：拿到仓库的人在 Linux x86_64 机器上一条命令编出 APK；blobs 交叉编译路径全部文档化。

## 环境要求

- JDK 17（Temurin 17.0.9+ 实测 17.0.21 通过）
- Android SDK（compileSdk 35，build-tools 35，NDK r26+）
- Gradle 8.5+（仓库自带 wrapper，`./gradlew` 即可）
- NDK 交叉编译链 aarch64-linux-android（blobs 二进制预编译进 jniLibs/assets，**普通构建不需要重编 blobs**）

## 快速构建（默认：用仓库内预编译 blobs）

```bash
# 1. 签名配置（本地文件不入库）
cat > keystore.properties <<EOF
storeFile=/path/to/your.jks
storePassword=***
keyAlias=***
keyPassword=***
EOF

# 2. 一键构建
./gradlew assembleRelease
# 产物: app/build/outputs/apk/release/
```

## blobs 从源码重编（进阶：39 个二进制的交叉编译）

- `vendor/` 下已收录上游源码包（7-Zip-zstd-26.05、xz-5.8.1、brotli-1.1.0、unrarsrc-7.1.6、wimlib-1.14.5、par2cmdline-1.4.0、woff2-1.0.2 等）
- 编译脚本与参数：`design/` 下各算法编译记录 [TODO核：逐个补链接]
- 已知坑（重编必读）：
  1. 16KB 页对齐：NDK r27+ 默认 `-Wl,-z,max-page-size=16384`，低版本需手动加
  2. TLS 保留段：Android 15 对 ELF `.tdata` 段校验，报错时加 `-Wl,-z,norelro` 试探 [TODO核: 精确开关]
  3. libpigpress_7zz.so 用 7-Zip ZS fork（26.05/ZS 1.5.7）非官方 7-Zip，源码在 vendor/7-Zip-zstd-*.tar.gz
  4. wasm/自研引擎（libpig_*）的 JNI 接口定义在 native/pigpress_jni.c

## 引擎架构速览（给贡献者）

- 压缩引擎 = 内嵌 CLI 二进制（jniLibs + assets/blobs），Java 层 `SevenZzRunner` 统一调度，子进程 stdin/stdout 协议
- 格式路由 = `FormatRegistry`（单一注册表，所有后缀判定走它）
- 插件 = `.pigpack` 容器（manifest 校验 + 独立子进程）
