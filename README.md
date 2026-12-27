# Nacht·零 (NachtZero)

[![Release](https://img.shields.io/badge/Release-v1.5.0-4C6DF7?style=flat-square)](https://github.com/941550/NachtZero/releases)
[![AstraIsland SDK](https://img.shields.io/badge/AstraIsland%20SDK-0.2.0%20(v8)-0EA5E9?style=flat-square)](https://github.com/MuYuanXing/AstraIsland-Developers)
[![LSPosed](https://img.shields.io/badge/LSPosed-API%20102-7C3AED?style=flat-square)](#安装与使用)
[![Android](https://img.shields.io/badge/Android-10%2B-0284C7?style=flat-square)](#安装与使用)

> **封号风险提示（请勿上大号）**  
> 本模块需要 Hook QQ / TIM 进程并调用客户端内部消息接口来实现后台静默回复与消未读。任何对客户端的非官方注入都可能触发腾讯风控，导致冻结甚至永久封号。模块无联网、不申请安卓系统隐私权限，但这**不等于防封**——请勿在主力大号或绑定重要信息的账号上启用，仅限小号自测，风险自负。

基于 `libxposed API 102` 与官方 **星河岛 SDK `0.2.0`（协议 `v8`）** 编写的 QQ / TIM 消息上岛与快捷回复模块，无需将 `SystemUI` 加入作用域。

- **QQ 进程在线时**：通过 `astraisland-sdk-0.2.0.aar` 的 `IslandClient` + `MessageCard` 直接向星河岛投送原生消息卡片（带联系人头像、相对时间、单行「回复 + 标为已读」操作栏与 `Outro` 收尾提示），并通过 `setOwnNotification` 自动抑制重复通知上岛与系统横幅；内置 3 槽位 LRU 会话管理，超出星河岛单应用 3 条并发上限时自动淘汰最旧卡片，保留通知栏记录。
- **杀后台离线推送或旧版宿主时**：自动回退标准 Android `RemoteInput` 通知增强链路，点击回复时由 `system_server` 按需拉起 QQ 主进程与 `:MSF` 完成发包，无需给 QQ 开系统自启动。

## 主要功能

- **官方 SDK `0.2.0` 消息卡片**：接入 `MessageCard`、`Capsule`、`TextButton` 与 `IslandCallback.onReply` / `onAction`，连收多条消息按 `postedAt` 原地刷新不闪烁；发送失败时自动恢复卡片输入态，避免卡在等待提示。
- **免读取应用列表与免 `SystemUI` 作用域**：由 `system_server` 仅为 QQ / TIM 按需放行 `PUBLISH_ACTIVITY` 投送权限与星流宿主协议检测，兼容 Android 11~16 包可见性限制与隐藏应用列表（HMA）。
- **免自启动离线回复**：杀后台走厂商通道（OriginOS / ColorOS / HyperOS）代发推送时，点击回复由 `system_server` 临时解冻并拉起后台发包，发完自动解绑（兼容 NPatch 改包环境，开机未打开过 QQ 时首条冷启动回复约需 3~8 秒）。
- **多端已读自动收岛**：监听会话未读数归零，在手机 QQ 内点开会话或在电脑 / 平板端已读后，同步结束星河岛上的 `MessageCard` 活动并清理通知栏残留卡片。
- **防发错与双开隔离**：清理复用 `Notification.Builder` 残留字段，支持备注与昵称多别名同桶消歧（同名多会话同时未读时拦截防错），发包前校验会话类型与 `peerUid` 格式；兼容 `User 666 / 999` 系统应用分身。
- **纯本地运行**：仅声明星河岛 SDK 投送权限 `com.astraflow.tool.island.permission.PUBLISH_ACTIVITY`，申请 0 项安卓系统隐私与联网权限（面板内的「快捷重启」为可选辅助功能，不给 Root 也不影响消息上岛与回复）。

## 安装与使用

### 环境要求

- Android 10 及以上（已在 Android 15 / 16 的 ColorOS 16 与 OriginOS 6 实机测试；Android 13+ 控制面板启用 AGSL 玻璃渲染）
- 支持 `libxposed API 102` 的新版 LSPosed（如 2.0+ / 2.2+）
- 已安装 **星流（AstraFlow）**（使用 SDK `0.2.0` 原生 `MessageCard` 需支持协议 `v8` 的星流版本；旧版星流自动走通知直回兼容模式）与 **QQ** 或 **TIM**

### 配对步骤

1. 从 [Releases](https://github.com/941550/NachtZero/releases) 下载安装 APK（务必先用测试小号）。
2. 在 **LSPosed 管理器** 中启用 **Nacht·零**，勾选以下两个作用域：
   - **QQ**（或 TIM；双开用户请在对应分身页签一并勾选）
   - **系统框架**（`system`，首次勾选需重启一次手机；免解临时 Root 设备可使用模块内「快捷重启 → 软重启用户空间」）
3. 打开 **星流 → 星河岛**，为 **QQ** 开启外部应用接入与「通知上岛」（双开需同步开启分身开关，建议开启「屏蔽系统横幅」），最后在模块内点击「同时重启系统界面与 QQ」即可。

## 编译

`app/libs/` 已附带 `astraisland-sdk-0.2.0.aar` 与 `libxposed 102.0.0` 依赖，使用 Android Studio 打开工程或通过本地 Gradle（JDK 17）直接构建：

```bash
gradle assembleRelease
# 产物位于 app/build/outputs/apk/release/
```

## 更新日志

- **v1.5.0**
  - 正式接入星河岛 SDK `0.2.0`（`astraisland-sdk-0.2.0.aar`，协议 `v8`），在线状态下改用原生 `MessageCard` + `Capsule` 投送消息卡片并联动 `setOwnNotification` 与 `Outro` 状态反馈。
  - 新增 3 槽位 LRU 会话队列与重连 `listMine()` 状态对齐，避免多会话并发触发 `QUOTA_EXCEEDED`。
  - 在 `system_server` 内仅为 QQ / TIM 定向放行 `PUBLISH_ACTIVITY` 校验并提供宿主协议查询兜底，无需挂载 `SystemUI` 或开放读取应用列表权限，兼容 HMA。
  - 保留离线厂商推送 `RemoteInput` 兜底链路，对齐星河岛规范精简输入框提示与双按钮单行操作栏，补充在途回复防误清保护与多别名索引。
- **v1.4.6**
  - 修复 iQOO / OriginOS 免自启动杀后台离线回复与 `com.vivo.pushservice` 代发权限报错；支持开机未打开过 QQ 时的后台按需拉起，兼容 NPatch。
  - 离线连收多条推送支持 95ms 延迟清旧卡；快捷重启新增「软重启用户空间」（免解设备重载系统框架不掉临时 Root）。
  - 去掉 `:MSF` 等全部子进程挂载，工作线程闲置自动退出，面板静止 4.2 秒后停帧。
  - 剥离 `SystemServerHook` 通知锁内跨服务调用，跨进程回复广播升级为 256 位随机密钥 HMAC-SHA256 校验。
- **v1.4.5**
  - 区分说明 0 项安卓系统权限与可选快捷重启的 Root 权限，调整文案排版。
- **v1.4.4**
  - 修复冷启动早期空壳单例提前放行问题，新增离线代发推送独立旋转 ID。
  - 新增卡片序号与不可变 `Data Uri` 校验，支持发包后立即收起胶囊与多端已读联动清通知。
  - 重写控制面板 AGSL 渲染与动态帧率调度。

## 版权与免责声明

本项目仅供 Android 通知交互学习与技术交流，与腾讯公司及星流官方无任何隶属或合作关系，严禁用于商业或违规用途。工程内集成的 `astraisland-sdk-0.2.0.aar` 遵守 [PolyForm Noncommercial License 1.0.0](NOTICE.md)（Copyright 2026 MuYuanXing / AstraIsland）。因使用本模块产生的一切账号封禁或系统问题均由使用者自行承担。

## 作者

- **歪包喵**
