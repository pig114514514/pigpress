# PigPress

硬核 Android 压缩软件——21 种可压缩格式 + 10 种只读格式 + 镜像容器 + 校验修复链路。

## 特性

- **压缩全家桶**：7z / zip / xz / tar / gz / bz2 / lz4 / zstd / wim / paq8 / bsc / bzip3 / lrzip / lzip / zpaq / zopfli …
- **只读支持**：rar / iso / cpio / squashfs / erofs 等 10 种
- **镜像与容器**：WIM / ISO 容器浏览
- **校验修复**：par2 校验与修复链路
- **场景便利件**：DB 编辑器、HexLab 十六进制编辑、OCR、SILK 语音转换（触发隔离，不点对应文件永不出现）
- **插件协议**：`.pigpack` 容器（协议 v1 已冻结，见 [docs/PIGPACK_PROTOCOL_v1.md](docs/PIGPACK_PROTOCOL_v1.md)）

## 内核

全部压缩/解压引擎以**独立子进程 CLI 或内嵌库** 方式调用（原生二进制共 62 个：jniLibs 53 + assets/blobs 9），第三方组件清单与许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

- 7-Zip ZS 26.05（内核 Zstd 1.5.7）——Android 第一梯队
- unrar 7.1.6（仅解压，unRAR 许可约束）
- SILK SDK（类 BSD，微信语音解码）

## 构建

见 [BUILD.md](BUILD.md)。

## 许可

本程序以 [Apache License 2.0](LICENSE) 开源。Copyright (c) 2027 PigPress Contributors

第三方组件各自保留其原始许可（详见 THIRD_PARTY_NOTICES.md）。

## 下载

- IzzyOnDroid 仓库（上架流程中）
- Releases 页面
