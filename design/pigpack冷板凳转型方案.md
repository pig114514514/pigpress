# 冷板凳三件套 → pigpack 转型方案（2026-10-05 猪老板钦定）

> 原则：不往内置堆体积。想用的自己装 .pigpack，App 本体保持轻。

## 三件套判定

| 格式 | 转型结论 | 理由 |
|------|---------|------|
| **PAQ8** | ✅ cli 型 .pigpack（源码待骇爪带回） | 开源(paq8px)，NDK 可编 arm64；cli 型为实验性——OPPO 私有目录禁 exec（PJH110 实测），带 root 的虚拟机/部分机型可跑 |
| **PEA** | ❌ 转不了，永久冷板凳 | pea 是完整 Java 桌面程序（需 JVM+Swing），pigpack 三型（native/java/cli）都装不下；java 型要求实现 PigAlgorithm 接口，不是套壳 |
| **ZIPX** | ❌ 转不了，永久冷板凳 | 专有闭源格式，无任何开源实现/逆向文档，法律与技术双不可行 |

## PAQ8 pigpack 施工单（源码到手后执行）

1. 骇爪带回 paq8px 源码包（GitHub 被墙，镜像全 405，2026-10-05 实测）
2. NDK 27 arm64 编译：`aarch64-linux-android*-clang++ -O3 -static`（static 以绕 exec 限制不成立，仍需私有目录 exec 权限，如实标注）
3. 打包结构（照 rle-native-demo 的 zip 布局）：

```
paq8-pigpack/
├── manifest.json
├── README.md          ← 需内存警告：-8 级要 2GB+ RAM，老设备别碰
└── payload/bin/arm64-v8a/paq8px
```

manifest.json（已按 PigpackManager 校验规则备好）：

```json
{
  "packFormat": 1,
  "interfaceVersion": 1,
  "id": "paq8-cli",
  "name": "PAQ8 极限压缩 (cli 插件)",
  "version": "1.0.0",
  "type": "cli",
  "extension": ".paq8",
  "entry": "paq8px",
  "description": "PAQ8px 极限压缩（实验性：需要系统允许 App 私有目录执行二进制；OPPO/部分 ColorOS 不可用）。内存需求极高。",
  "author": "PigPress"
}
```

4. 安装器已有校验：type=cli 会提示"受 ROM 限制，实验性"——不用改代码
5. 验收清单：装包→算法中心出现→.paq8 点击→压缩/解压各一次→OPPO 上确认报错文案友好

## 附注
- cli 型运行时 ExternalAlgoHandler 已写明"OPPO exec 限制不可运行"的兜底文案，装机实测失败也算正常降级，不算 bug
- 若哪天 Android 放开 W^X 或用 execveat trick，再升级为 native 型
