# .pigpack 插件协议 v1

> 状态：**冻结（frozen）** — 本文档即接口权威。样件（`pigpack_demo/`、`PAQ8-插件包.pigpack`）以本文档为准；样件与文档冲突时，以文档为准。
> 制定：2027-01-01（协议号独立于 App 版本号）

## 1. 容器

`.pigpack` = **标准 ZIP**（deflate 或 store），扩展名改为 `.pigpack`。

```
mypack.pigpack
├── manifest.json      # 必需，见 §2
└── payload/           # 必需，载荷根
    └── bin/arm64-v8a/<entry>   # CLI 型插件的入口二进制
```

## 2. manifest.json（必需字段，缺一拒装）

| 字段 | 类型 | 说明 |
|---|---|---|
| `packFormat` | int | 容器格式版本，当前 `1` |
| `interfaceVersion` | int | 协议版本，当前 `1` |
| `id` | string | 插件唯一标识（`[a-z0-9-]+`） |
| `name` | string | 显示名 |
| `version` | string | 插件版本 |
| `type` | string | `cli`（当前唯一支持） |
| `extension` | string | 关联扩展名，如 `.paq8` |
| `entry` | string | 入口文件名（相对 `payload/bin/<abi>/`） |
| `description` | string | 展示给用户的说明 |
| `author` | string | 作者与上游许可声明 |

## 3. CLI 型插件接口红线（R1）

入口二进制必须遵守：

1. **参数只走 argv**（execve 参数数组，禁止 shell 拼接）
2. **stdout/stderr** 为唯一输出通道；**退出码 0 = 成功**，非 0 = 失败
3. 不假设工作目录；所有路径由调用方以绝对路径传入

## 4. 接口冻结（R2）

interfaceVersion=1 的字段与语义**发布即冻结**。新增能力必须升 interfaceVersion，宿主按版本协商；宿主遇到更高版本时拒绝加载并提示升级 App，**不得猜测字段**。

## 5. 安全三防（R3，宿主义务）

1. **防注入**：execve 参数数组直传，永不经 shell
2. **manifest 校验**：加载前全字段校验 + 二进制架构检查（ELF machine 字段）
3. **风险明示**：安装非官方签名插件前弹窗确认

## 6. 信任分级

| 级 | 含义 | 安装策略 |
|---|---|---|
| A | 官方签名（PigPress 发布渠道） | 直接安装 |
| B | 社区自造 | 弹风险确认后安装 |

（签名校验机制属 interfaceVersion 1 预留项，启用时随 App 版本公告，不改变本协议字段。）

## 7. 兼容性声明

- 本协议下发的插件运行于 App 私有目录，**依赖系统允许私有目录执行二进制**（部分 ROM 不可用，见样件 description）
- 插件二进制的许可由插件作者负责声明；宿主与插件为独立进程聚合，不构成链接
