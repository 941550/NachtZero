# Nacht·零 (NachtZero)

[![Release](https://img.shields.io/badge/Release-v1.4.6-4C6DF7?style=flat-square)](https://github.com/941550/NachtZero/releases)
[![LSPosed](https://img.shields.io/badge/LSPosed-API%20102-7C3AED?style=flat-square)](#安装与使用)
[![Android](https://img.shields.io/badge/Android-10%2B-0284C7?style=flat-square)](#安装与使用)

> **封号风险提示（请勿上大号）**  
> 本模块需要 Hook QQ / TIM 进程并调用客户端内部消息接口来实现后台静默回复与消未读。任何对客户端的非官方注入都可能触发腾讯风控，导致冻结甚至永久封号。模块无联网、不申请安卓权限，但这**不等于防封**——请勿在主力大号或绑定重要信息的账号上启用，仅限小号自测，风险自负。

配合 **星流（AstraFlow）「通知上岛」** 使用的 QQ / TIM 通知增强模块，基于 `libxposed API 102` 编写，无需挂载 `SystemUI`。

主要解决原版 QQ 通知上岛的几个常见痛点：连收多条消息后直回框消失退回浮窗、新消息顶替旧消息时胶囊收起再重弹、杀后台走系统推送（OriginOS / ColorOS / HyperOS）无法直接回复，以及电脑或手机端读完消息后通知栏卡片残留的问题。

## 主要功能

- **连续消息不掉输入框**：通过旋转通知 ID 配合 95ms 延迟撤除旧通知，私聊或大群连发多条消息时始终保留原生直回输入框，胶囊切换不闪烁。
- **免自启动离线回复**：无需在系统管家中给 QQ 开自启动。收到厂商通道代发推送后点击回复，由 `system_server` 临时解冻并按需后台拉起 QQ 主进程与 `:MSF` 发包，发完自动解绑（兼容 NPatch 改包环境，开机未打开过 QQ 时首条冷启动回复约需 3~8 秒）。
- **多端已读自动清通知**：监听会话未读数归零，在手机 QQ 内点开会话或在电脑 / 平板端已读后，自动清掉状态栏与星河岛上的残留卡片。
- **防发错与双开隔离**：清理复用 `Notification.Builder` 残留字段，对同名会话按实时未读数消歧（多会话同时未读时拦截防错），发包前校验会话类型与 `peerUid` 格式；兼容 `User 666 / 999` 系统应用分身，主号与分身互不串号。
- **零安卓权限、纯本地运行**：`AndroidManifest.xml` 申请 0 项系统权限，无联网代码（仅面板内的「快捷重启」需要额外授权 Root，不给 Root 也不影响核心回复功能）。

## 安装与使用

### 环境要求

- Android 10 及以上（已在 Android 15 / 16 的 ColorOS 16 与 OriginOS 6 实机测试；Android 13+ 控制面板启用 AGSL 玻璃渲染）
- 支持 `libxposed API 102` 的新版 LSPosed（如 2.0+ / 2.2+）
- 已安装 **星流（AstraFlow）** 与 **QQ**（`com.tencent.mobileqq`）或 **TIM**（`com.tencent.tim`）

### 配对步骤

1. 从 [Releases](https://github.com/941550/NachtZero/releases) 下载安装 APK（务必先用测试小号）。
2. 在 **LSPosed 管理器** 中启用 **Nacht·零**，勾选以下两个作用域：
   - **QQ**（或 TIM；双开用户请在对应分身页签一并勾选）
   - **系统框架**（`system`，首次勾选需重启一次手机；免解临时 Root 设备可使用模块内「快捷重启 → 软重启用户空间」）
3. 打开 **星流 → 星河岛 → 通知上岛**，勾选 **QQ**（双开需同步开启分身开关，建议开启「首条通知自动展开」与「屏蔽系统横幅」），最后在模块内点击「同时重启系统界面与 QQ」即可。

## 编译

`app/libs/` 已附带 `libxposed 102.0.0` 编译依赖，使用 Android Studio 打开工程或通过本地 Gradle（JDK 17）直接构建：

```bash
gradle assembleRelease
# 产物位于 app/build/outputs/apk/release/
```

## 更新日志

- **v1.4.6**
  - 修复 iQOO / OriginOS 免自启动杀后台离线回复与 `com.vivo.pushservice` 代发权限报错；支持开机未打开过 QQ 时的后台按需拉起，兼容 NPatch。
  - 离线连收多条推送支持 95ms 延迟清旧卡；快捷重启新增「软重启用户空间」（免解设备重载系统框架不掉临时 Root）。
  - 去掉 `:MSF` 等全部子进程挂载，工作线程闲置自动退出，面板静止 4.2 秒后停帧，APK 体积压至 310KB。
  - 剥离 `SystemServerHook` 通知锁内跨服务调用，跨进程回复广播升级为 256 位随机密钥 HMAC-SHA256 校验。
- **v1.4.5**
  - 区分说明 0 项安卓系统权限与可选快捷重启的 Root 权限，调整文案排版。
- **v1.4.4**
  - 修复冷启动早期空壳单例提前放行问题，新增离线代发推送独立旋转 ID。
  - 新增卡片序号与不可变 `Data Uri` 校验，支持发包后立即收起胶囊与多端已读联动清通知。
  - 重写控制面板 AGSL 渲染与动态帧率调度。

## 免责声明

本项目仅供 Android 通知交互学习与技术交流，与腾讯公司及星流官方无任何关联，请勿用于商业或违规用途。因使用本模块产生的一切账号封禁或系统问题均由使用者自行承担。

## 作者

- **歪包喵**
