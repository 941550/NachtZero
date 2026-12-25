# Nacht·零 (NachtZero)

[![Release](https://img.shields.io/badge/Release-v1.4.6-4C6DF7?style=flat-square)](https://github.com/941550/NachtZero/releases)
[![LSPosed](https://img.shields.io/badge/LSPosed-API%20102-7C3AED?style=flat-square)](#安装与使用)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029--36)-0284C7?style=flat-square)](#安装与使用)
[![Offline](https://img.shields.io/badge/Android%20Permissions-0%20(零安卓系统权限%20·%20纯离线)-2E9E5B?style=flat-square)](#隐私安全与封号免责声明)

> **⛔ 必读高危封号风险警告（严禁用于主力大号）**  
> 本模块必须通过 LSPosed 框架注入（Hook）QQ / TIM 客户端进程并调用客户端内部非公开消息接口以实现星河岛后台静默直回与消未读。任何对客户端的非官方 Hook 注入均**随时可能触发腾讯安全风控体系（QSec 等），导致账号被强制下线、限制发言、短期或长期冻结（7～30 天以上），甚至永久封号（永封且不可申诉解封）**！  
> **「0 项安卓系统权限与纯离线」绝不等于「防封号」**——请绝对不要在主力大号、工作业务号、高价值等级号或绑定重要财产/实名信息的账号（含系统应用分身账号）上启用本模块！下载、安装或启用即代表您已知晓并自愿独自承担一切封号与系统后果。

**Nacht·零（NachtZero）** 是一款专为 **QQ / TIM** 与 **星流（AstraFlow）/ 星河岛（AstraIsland）「通知上岛」** 打造的纯现代 `libxposed API 102` 模块。它无需触碰或挂载 `SystemUI` 作用域，即可将 QQ / TIM 的普通私聊与群聊通知实时升级为携带 Android 原生 `RemoteInput` 直回输入框与「标为已读」动作的增强通知，彻底解决连续多条消息直回框消失降级、胶囊闪烁重弹、杀后台离线推送无法静默回复以及多端已读通知残留等痛点，并内置基于 Android 13–16 硬件级 `AGSL RuntimeShader` 的 **Apple iOS 26 无色黑曜水滴液态玻璃（Monochrome Obsidian Liquid Glass）** 原生控制面板。

## 核心特性

- **纯正现代 `libxposed` API 102 架构**：完全基于 `io.github.libxposed:api:102.0.0` 与 `service:102.0.0`（`META-INF/xposed/*`）构建，源码与字节码 **100% 零旧版 `de.robv.android.xposed` 废弃接口依赖**；内置可折叠「本机环境」实时检测卡，自动核验框架 `API ≥ 102` 与双作用域挂载状态，并支持一键发起作用域授权申请与 Root 快捷重载。
- **Apple iOS 26 无色黑曜水滴液态玻璃原生 UI**：采用 Android 13–16 硬件级 `AGSL RuntimeShader` 实时渲染圆角水滴弧面折射（`160%`）、水晶微色散（`120%`）、双对角纯白菲涅尔高光描边（`160%`）以及阅读区自适应烟熏黑曜吸光层（确保正文对比度达 `WCAG AAA ≥ 13.5:1`），配备分段水滴形变滑块与 **ProMotion 式动态帧率调度**（触摸滑动 `120Hz` 满帧响应，静止自动降频至 `15fps` 微功耗呼吸，退后台 `0%` 彻底休眠）。
- **无限连续消息无闪烁接力直回 & 多端已读自动收通知**：
  - **无闪烁接力不掉输入框**：采用进程熵种子旋转通知 ID（宿主侧 `710001..790000` + 系统离线侧 `810001..850000`）配合「先挂载新通知、待 `95ms` 视图绑定完成后再撤除旧通知」的无断层接力机制——无论好友或大群连续发来多少条消息，星河岛始终保持原生直回输入框，不降级为浮窗回复，也不出现胶囊收起再重弹的闪烁。
  - **多端已读自动消退**：监听 `RecentContactInfo` 未读数归零事件（带 `180ms` 批处理防抖与 `850ms` 新消息投递保护），在手机 QQ 内点开会话或在电脑 / 平板端已读后，手机状态栏与星河岛残留卡片自动精准消退，绝不误删其他联系人的未读通知。
- **免自启动强杀后台离线静默回包 & OriginOS / ColorOS / HyperOS 系统代发推送支持**：
  - 无需在手机管家中手动开启 QQ 自启动或关联启动：`SystemServerHook` 全程隔离清理跨进程代发推送（如 OriginOS `com.vivo.pushservice`、ColorOS / HyperOS 系统推送）的 Binder 调用身份，并在用户点击星河岛回复瞬间自动解除墓碑冻结、授予短时临时后台白名单静默唤醒 QQ。
  - 兼容 `LSPosed 2.2+` 全阶段入口与 NPatch / LSPatch 双层 `ClassLoader` 环境：纯后台冷广播拉起时自动点火 `NTKernel` 与 `:MSF` 网络子进程并等待长连接握手就绪后发包，离线连收多条推送依然全程无闪烁接力直回。
- **上架级「防多发 · 防发错 · 防漏发」五重安全锁 & 双开分身隔离**：
  - **防多发**：单卡唯一实例序号 `EXTRA_CARD_SEQ` 前置幂等门禁 + `2500ms` 同会话防抖锁 + 弱网 `inFlightEnqueued` 单次入队熔断（严禁跨通道二次重发），彻底杜绝弱网或手滑连点导致的重复发消息。
  - **防发错**：入口剥离复用 `Builder` 残留字段，剔除一切时间窗口盲猜与群发言人昵称干扰；内置重名会话实时 `unreadCnt > 0` 消歧与多未读冲突熔断拦截、群优先非对端键黑名单、发包前 `chatType ↔ peerUid` 类型格式互斥防火墙及自身 UID 防劫持校验。
  - **多开分身严格同用户隔离**：从 `SystemServerHook` 按 `UserHandle` 隔离派发，到 `IpcAuth` 校验内核 `PendingIntent` `creatorUid` 同用户归属，全面兼容 OriginOS（`User 666`）、ColorOS / HyperOS（`User 999`）等系统应用分身，主号与分身互不串号。
- **0 项安卓系统权限 · 100% 纯本地离线（快捷重启可选 Root）& 不可变 `Data Uri` 防篡改鉴权**：`AndroidManifest.xml` 申请 **`0` 项安卓系统权限**，无任何联网、云更新或遥测代码（仅在主动使用面板内置「快捷重启」一键重载宿主/系统界面时需额外授权 Root 权限，不授 Root 亦不影响核心通知直回功能）；跨进程直回广播由内核 `PendingIntent` 创建者 UID 白名单叠加 256 位 `SecureRandom` 随机密钥 `HMAC-SHA256` 不可变 `nachtzero://dispatch/...` `Data Uri` 常量时间双重校验，彻底阻断第三方应用伪造广播或利用 `FLAG_MUTABLE` `fillIn` 篡改发包目标。

## 安装与使用

### 环境要求

- **操作系统**：Android 10 及以上（API 29+，已在 Android 15 / Android 16 · ColorOS 16 与 OriginOS 6 实机完整适配验证；Android 13+ 开启硬件级 AGSL 液态玻璃折射）
- **框架要求**：已安装支持现代 **`libxposed API 102`** 的新版 **LSPosed** 框架（如 LSPosed `2.0+ / 2.2.0`）
- **目标应用**：已安装 **星流（AstraFlow）** 与 **QQ**（`com.tencent.mobileqq`）或 **TIM**（`com.tencent.tim`）

### 快速配对三步

1. 前往 [Releases 页面](https://github.com/941550/NachtZero/releases) 下载最新 `NachtZero-1.4.6.apk` 并安装（请务必先在**可承受封号风险的测试小号**上体验）。
2. 打开 **LSPosed 管理器**，启用 **Nacht·零**，勾选以下两个作用域：
   - **QQ**（`com.tencent.mobileqq`，或 **TIM** `com.tencent.tim`；应用分身用户请在对应分身页签一并勾选）
   - **系统框架**（`system`，首次勾选需重启一次手机生效；免解临时 Root 设备可使用模块内「快捷重启 → 软重启用户空间」）
3. 打开 **星流 App → 星河岛 → 通知上岛**，勾选 **QQ**（双开用户请同时确认分身开关，建议开启「首条通知自动展开」与「屏蔽系统横幅」），随后在 **Nacht·零** 内点击 **快捷重启 → 同时重启系统界面与 QQ** 即可生效。

## 隐私、安全与封号免责声明

1. **权限边界与纯离线承诺（0 项安卓系统权限 vs 快捷重启 Root 权限）**：本模块 `AndroidManifest.xml` 声明 **`0` 项安卓系统权限**，不包含任何网络通信代码，绝不读取、存储或上传任何聊天正文与账号凭证，亦绝不触碰、Hook 或篡改客户端安全组件（如 QSec / `libfekit.so`）。仅当您主动点击面板内的「快捷重启」功能一键强行停止宿主或重启系统界面时，才需向本应用额外授权 Root（`su`）权限（不授予 Root 权限不影响通知直回核心功能）。
2. **封号高危提示**：模块核心机制依赖注入 QQ / TIM 进程反射调用 NTQQ 内部消息服务接口，客观存在被客户端自身风控检测并处罚（冻结或永久封号）的风险。**严禁在主力大号、工作号或高价值账号上使用！**
3. **非官方与免责条款**：本项目仅供 Android 系统通知交互与个人技术研究学习交流，与腾讯公司（QQ / TIM）及星流（AstraFlow）/ 星河岛官方均无任何隶属、授权或合作关系，严禁用于任何商业、群发或违规用途。因使用本模块引发的一切账号封禁、消息异常或直接/间接损失均由使用者本人独自承担，开发者不提供任何防封承诺亦不承担任何连带责任。

## 工作原理与目录结构

| 路径 | 说明 |
| --- | --- |
| `app/src/main/resources/META-INF/xposed/*` | 现代 `libxposed API 102` 模块元数据声明（`module.prop`、`java_init.list`、`scope.list`） |
| `app/src/main/java/com/nacht/zero/XposedInit.java` | `XposedModule` 唯一挂载入口，按作用域分发 `system_server` 与 `QQ / TIM` 进程钩子 |
| `app/src/main/java/com/nacht/zero/HookCompat.java` | `libxposed API 102` 拦截链封装：过滤编译器合成桥接方法，按「方法名 + 参数签名」去重遍历继承链重载 |
| `app/src/main/java/com/nacht/zero/SystemServerHook.java` | 系统框架 `NotificationManagerService` 钩子：多用户 `UserHandle` 路由、进程内 `PendingIntentRecord` 直读与纯离线推送独立旋转 ID（`810001..850000`） |
| `app/src/main/java/com/nacht/zero/QqProcessHook.java` | 宿主通知与静默回包核心：熵种子旋转 ID（`710001..790000`）、`95ms` 无闪烁接力、单槽会话归属隔离、发包秒收胶囊及多端已读归零自动清通知 |
| `app/src/main/java/com/nacht/zero/NtKernelBridge.java` | 字段优先抗混淆 NTQQ 内核与 `QRoute` 桥接：真实 `WrapperSession` 冷唤醒等待、重名未读消歧、弱网防重入队与多签名消未读 |
| `app/src/main/java/com/nacht/zero/NotificationEnhancer.java` | 原生 `RemoteInput` 直回与「标为已读」动作注入、多条计数角标清洗、单聊专属 `contentIntent` 防篡改锁定与复用 `Builder` 脏字段剥离 |
| `app/src/main/java/com/nacht/zero/PeerCache.java` | 零盲猜多桶碰撞感知会话缓存：群优先非对端键黑名单、跨发言人群标题归并、群聊免落盘与同值零冗余磁盘 IO |
| `app/src/main/java/com/nacht/zero/IpcAuth.java` | 跨进程鉴权与防篡改校验：存活态校验内核 `PendingIntent` 凭据缓存、双开同用户 UID 强隔离与 256 位 `SecureRandom` 随机密钥 `HMAC-SHA256` 常量时间 `Data Uri` 鉴权锁定 |
| `app/src/main/java/com/nacht/zero/ReceiverResolver.java` | 多用户感知的宿主主进程零权限静态 `<receiver>` 扫描与优先级优选器 |
| `app/src/main/java/com/nacht/zero/ReplyProtocol.java` | 跨进程路由协议常量、非消息子进程（WebView / 小程序 / 视频等）豁免过滤与 `chatType ↔ peerUid` 类型互斥防火墙 |
| `app/src/main/java/com/nacht/zero/MainActivity.java` | 模块桌面控制面板：实时环境折叠卡、四重封号风险警示、`10s / 4s / 4s` 强制分项阅读弹窗、水滴分段切换栏与快捷重启面板 |
| `app/src/main/java/com/nacht/zero/LiquidGlassUi.java` | 原生硬件级 `AGSL RuntimeShader` 无色黑曜水滴液态玻璃渲染引擎与 `120Hz / 15fps / 0%` 动态帧率调度器 |
| `app/src/main/java/com/nacht/zero/ModuleStatus.java` / `RootRebootHelper.java` | `libxposed-service` 实时框架连接与作用域申请桥接、防进程误杀标准输入管道式多用户 Root 快捷重载与免解软重启工具 |
| `STORE_LISTING.md` | 星流插件商店第三方插件上架简介与置顶免责声明文案 |

## 从源码编译

工程采用标准 Gradle Kotlin DSL 构建，`app/libs/` 已内置 `libxposed` API 102 编译与服务依赖包，无需额外配置私有仓库即可直接构建：

```bash
./gradlew assembleRelease
# 编译产物位于 app/build/outputs/apk/release/
```

## 版本更新日志

- **v1.4.6**（最新正式版）：
  - 修复 iQOO / OriginOS 免自启动杀后台离线回复与 `com.vivo.pushservice` 跨进程代发权限问题；支持开机未打开过 QQ 时的按需后台双进程拉起（首条冷启动约 `3~8s`、发完即时解绑），兼容 NPatch 改包双层 `ClassLoader`。
  - 杀后台连收多条离线推送时，新卡上岛 `95ms` 后自动清理同会话旧卡；快捷重启新增「软重启用户空间」，免解临时 Root 设备重载系统框架不掉 Root（同时覆盖 `User 666 / 999` 分身）。
  - 运行减负与包体瘦身：去掉 `:MSF` 等全部子进程挂载（子进程 `0` Hook），工作线程闲置 `12s` 自动退出（平时 `0` 常驻线程），单条通知跨进程查询由 `2` 次合并为 `1` 次（`-50%`），聊天列表反射字段/方法全缓存，控制面板静止 `4.2s` 自动停帧（`0fps`），APK 体积由 `1.02MB` 压至 `310KB`（`-69%`）。
  - 系统框架与跨进程鉴权加固：`SystemServerHook` 改用懒加载后台 `Looper` 并剥离通知锁内跨服务调用；`IpcAuth` 升级为 `Binder.getCallingUid()` 强绑定的 256 位 `SecureRandom` 随机密钥 + `HMAC-SHA256` 常量时间广播校验。
  - 完善 `v5` 免责声明风险告知，修正界面文字孤字换行与胶囊截断。

- **v1.4.5**：
  - 规范 `AndroidManifest` 零系统权限与可选快捷重启 Root 权限的口径区分，并优化商店简介排版。

- **v1.4.4**：
  - **强杀后台冷唤醒与离线推送增强**：修复冷启动早期 `QRoute` 空壳单例提前放行问题，确保等待底层 C++ `WrapperSession` 与 `RecentContactService` 真正挂载并支持二次重试；`SystemServerHook` 新增纯离线代发推送独立旋转 ID（`810001..850000`）与 `PendingIntentRecord.key.requestIntent` 内存直读兜底，离线连收多条推送同样支持星河岛连续直回。
  - **跨进程防篡改与热更新无缝兼容**：新增单卡唯一实例序号 `EXTRA_CARD_SEQ` 并纳入 64 位 FNV-1a 十六进制不可变 `Data Uri` 指纹校验，彻底防死 `FLAG_MUTABLE` `fillIn` 参数篡改与同固定 ID 30 秒短语误拦；`IpcAuth` 缓存新增 `getCreatorUid() > 0` 存活自检与创建方自身包名绑定（免疫强行停止宿主导致的凭据注销），并兼容热更新过渡期旧卡片及前置拦截转圈自动复位。
  - **秒收岛、多端已读联动与零冗余 IO**：发包或标为已读成功后第一时间秒收星河岛胶囊，再执行非阻塞消未读；接入 `RecentContactInfo` 未读数归零监听，手机或电脑/平板已读后自动收起状态栏残留通知（兼容冷启动早期无 `peerUid` 通知的无歧义标题兜底与群聊跨发言人归并）；入口剥离复用 `Builder` 脏扩展字段，原始通知槽实施单会话归属锁，大群消息免落盘且同值映射零磁盘重写入。
  - **无色黑曜 AGSL 液态玻璃原生 UI**：全新硬件级无色黑曜水滴折射与自适应黑曜阅读吸光层（正文高对比清晰锐利），支持 ProMotion `120Hz / 15fps` 动态帧率、折叠与长短页切换首帧坐标/光场相位同步以及水滴分段栏快速连点令牌防错位。

## 作者

- **歪包喵**
