# THIRD_PARTY_NOTICES.md（v0.2 · 2027-01-01）

> 口径：随包原生二进制共 62 个（jniLibs 53 + assets/blobs 9），与 README 对齐。

> PigPress 开源发布前置产物。每条：组件+版本+许可+来源+随包方式。
> 标 `[TODO核]` 的为许可待最终确认项，发布前必须清零。
> 数量口径：jniLibs 37 + assets/blobs 9 + 打包 Java 库 = 与骇爪"39 blobs"口径对齐。

## 一、随包分发的二进制（jniLibs/arm64-v8a）

| 组件 | 版本 | 许可 | 来源 | 随包方式 |
|---|---|---|---|---|
| 7-Zip ZS（libpigpress_7zz.so） | 26.05 / ZS v1.5.7-R1 | LGPL-2.1 + unRAR 限制 | github.com/m-hilgendoraj？[TODO核 上游 fork 地址] | 内嵌 CLI |
| unrar（libpigpress_unrar.so） | 7.1.6 | unRAR license（freeware，非 OSI；仅解压用途可分发） | rarlab.com/rar_add.htm | 内嵌 CLI |
| lrzip（libpigpress_lrzip.so） | [TODO核] | GPL-2.0+ | github.com/ckolivas/lrzip | 内嵌 CLI（GPL：源码随仓库公开即满足） |
| lzip（libpigpress_lzip.so） | [TODO核] | GPL-2.0+ | nongnu.org/lzip | 内嵌 CLI |
| lziprecover（libpig_lziprecover.so） | [TODO核] | GPL-2.0+ | nongnu.org/lzip | 内嵌 CLI |
| zpaq（libpigpress_zpaq.so） | [TODO核] | MIT / 公共域声明 | github.com/zpaq/zpaq | 内嵌 CLI |
| lpaq1（libpigpress_lpaq1.so） | 0.05 | 公共域（Matt Mahoney 声明） | mattmahoney.net/dc/ | 内嵌 CLI |
| cmix（libpigpress_cmix.so） | [TODO核] | [TODO核：cmix 源码许可逐条看] | github.com/byronknoll/cmix | 内嵌 CLI |
| par2cmdline（libpigpress_par2.so） | 1.4.0 | GPL-2.0+ | github.com/Parchive/par2cmdline | 内嵌 CLI |
| wimlib（libpigpress_wim.so） | 1.14.5 | **GPL-3.0+** | wimlib.net | 内嵌 CLI（GPL-3：附源码获取声明） |
| erofs-utils（libpigpress_fsckerofs.so） | [TODO核] | GPL-2.0+ | github.com/erofs/erofs-utils | 内嵌 CLI |
| wavpack / wvunpack | [TODO核] | BSD-3-Clause | wavpack.com | 内嵌 CLI |
| flac | [TODO核] | BSD-3（含部分 GPL 工具；库本身 BSD） | xiph.org/flac | 内嵌 CLI |
| opus | [TODO核] | BSD-3 | xiph.org/opus | 内嵌库 |
| brotli | 1.1.0 | MIT | github.com/google/brotli | 内嵌 CLI |
| zstd（ZS 内核内含） | 1.5.7 | BSD-3 | github.com/facebook/zstd | 内嵌于 7zz |
| libdeflate（libpigpress_libdeflate.so） | [TODO核] | MIT | github.com/ebiggers/libdeflate | 内嵌 CLI |
| xz | 5.8.1 | 0BSD（公共域近似） | tukaani.org/xz | 内嵌 CLI |
| bzip2（libbz2.so） | [TODO核] | bzip2 license（BSD 类，非 OSI 但普遍接受） | sourceware.org/bzip2 | 内嵌库 |
| zlib（libz.so） | [TODO核] | zlib license | zlib.net | 内嵌库 |
| lz4（liblz4.so） | [TODO核] | BSD-2-Clause | github.com/lz4/lz4 | 内嵌库 |
| LZO（liblzo2.so） | [TODO核] | GPL-2.0+（另有限制性商业例外条款，逐条核） | oberhumer.com/opensource/lzo | 内嵌库 |
| lzop | [TODO核] | GPL-2.0+ | lzop.org | 内嵌 CLI |
| ncompress | [TODO核] | 公共域/LZC 混合声明 | github.com/vapier/ncompress | 内嵌 CLI |
| snzip | [TODO核] | BSD-2 [TODO核] | github.com/kubo/snzip | 内嵌 CLI |
| zopfli | [TODO核] | Apache-2.0 | github.com/google/zopfli | 内嵌 CLI |
| bsc | [TODO核] | Apache-2.0 | github.com/IlyaGrebnov/libbsc | 内嵌 CLI |
| kanzi（Java 源码随仓库） | [TODO核] | Apache-2.0 | github.com/flanglet/kanzi | Java 源码 |
| bzip3 | [TODO核] | LGPL-3.0 [TODO核] | github.com/kspalaiologos/bzip3 | 内嵌 CLI |
| lzfse | [TODO核] | BSD-3 | github.com/lzfse/lzfse | 内嵌 CLI |
| woff2 | 1.0.2 | MIT | github.com/google/woff2 | 内嵌 CLI |
| SILK 解码（libpig_silk.so） | [TODO核] | [TODO核：Skype SILK SDK 许可需逐条核，分发声明的关键项] | [TODO核] | 内嵌库 |
| arc（libpigpress_arc.so） | [TODO核] | [TODO核：确认上游身份] | [TODO核] | 内嵌 CLI |
| pcompress | [TODO核] | [TODO核] | [TODO核] | 内嵌 CLI |

## 二、编解码媒体库（assets/blobs/*.so.xz，9 件）

| 组件 | 许可 | 来源 |
|---|---|---|
| libaom | BSD-2-Clause + Patent Grant | aomedia.org |
| libdav1d | BSD-2-Clause | code.videolan.org/videolan/dav1d |
| libavif | BSD-2-Clause | github.com/AOMediaCodec/libavif |
| librav1e | BSD-2-Clause | github.com/xiph/rav1e |
| SvtAv1Enc | BSD-3-Clause + Patent Grant | gitlab.com/AOMediaCodec/SVT-AV1 |
| libopus | BSD-3 | xiph.org |
| zpaq/cmix/jni（见上表） | 逐条同上 | — |

## 三、运行时/工具链

| 组件 | 许可 |
|---|---|
| libc++_shared.so | Apache-2.0 (LLVM, with exceptions) |
| libomp.so | Apache-2.0 (LLVM, with exceptions) |
| Android Gradle Plugin / AndroidX | Apache-2.0 |

## 四、unRAR 条款对分发的约束（发布声明要点）

1. unrar 二进制仅用于解压，不得用于重压缩 RAR 格式；
2. 不得用 unrar 源码重造 RAR 压缩器；
3. 该条款被 F-Droid 主仓认定为非自由许可 → PigPress 直接投 IzzyOnDroid，不申诉 F-Droid 主仓。

## 五、许可结论（2026-12-31 查证收口，详见 license_research.md）

1. **SILK**：类 BSD（Skype Limited 2006–2012），允许二进制分发，须复现版权+免责声明；明示无专利授权 → 合规，风险中低。随包附 SILK 原始许可文本。
2. **cmix**：**GPL-3.0**——本项目合规风险最高项。PigPress 以独立 CLI 子进程聚合调用（非库级链接），按 GPL 聚合规则合规；NOTICES 附源码链接声明。不得将 cmix 代码链接进主程序。
3. **lzo2**：GPL-2.0+ special exception 覆盖独立程序组合；经 lzop（GPL-2.0+）间接使用合规。保持现架构，Apache 主程序不得直链 liblzo2。
4. **bzip3**：LGPL-3.0-or-later（上游 iczelia/bzip3），随包附 LGPL 文本+来源声明。
5. **arc（libpigpress_arc.so）**：实测身份纠正——**基于 libarchive**（BSD-3-Clause，仓库内含 tar/cpio/iso 等容器支持），非 arc 压缩工具。许可干净，无需特殊处理。
6. **pcompress**：moinakg/pcompress（LGPL-3 + MPL-2 双许可，strings 实证），附来源声明。
7. **7-Zip ZS**：官方仓 github.com/7-Zip-ZS/7-Zip-zstd（原 mcmilk），Release "7-Zip ZS 26.05 - v1.5.7 - Release 1" 与实测版本吻合；LGPL-2.1+ / BSD / unRAR restriction 继承。
8. **unRAR 条款对分发的约束**（要点不变）：仅解压用途；不重造 RAR 压缩器；F-Droid 主仓受阻 → 直投 IzzyOnDroid。

## 六、发布前剩余 TODO

- [ ] 主程序许可证拍板（推荐 Apache-2.0）
- [ ] NOTICES 措辞按第五节终稿化 + 各上游许可全文进 NOTICES 目录
- [ ] GitHub 建仓 + 干净 init（123M .git 建议瘦身重建）

## 七、版本号实测（strings 提取，2026-12-31）

7zz ZS 1.5.7 · lrzip 21.0.0 · par2 1.4.0 · wimlib 1.14.5 · flac 1.5.0 · libdeflate 21.0.0 · xz 5.8.1 · bzip2 1.0.8 · lz4 1.10.0 · bsc 3.3.12 · bzip3 1.5.3 · woff2 1.0.2 · wavpack 5.9.0 · ncompress 5.x · snzip 1.0.5 · erofs-utils 1.10.0 · arc 3.9.0 · pcompress 1.0.8 · paq8 1.3.1（其余无内嵌版本串，以 vendor/ 源码包名为准：unrar 7.1.6、lzip 系 GPL-2.0+、zopfli 1.1.0、bro­tli 1.1.0、lzfse 1.0、opus 1.5、lpaq1 0.05）
