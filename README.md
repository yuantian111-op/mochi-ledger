# Mochi 记账 · Mochi Ledger

> 本地优先的 Android 自动记账应用 —— 让每一笔支付通知，安静地落进本地账本。

[![Platform](https://img.shields.io/badge/Android-8.0%2B%20%28API%2026%2B%29-3DDC84?logo=android&logoColor=white)](#平台与模块)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0.21-7F52FF?logo=kotlin&logoColor=white)](#技术栈)
[![Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)](#技术栈)
[![No Internet Permission](https://img.shields.io/badge/permissions-no%20INTERNET-E63E1C)](#隐私与权限边界)
[![Release](https://img.shields.io/badge/release-v0.8.1-E63E1C)](../../releases/latest)
[![License](https://img.shields.io/badge/license-MIT-15803D)](LICENSE)

**Mochi 记账**是一款**不联网、无账号**的 Android 自动记账应用。授权系统的「通知使用权」后，支付类交易通知会在本机被过滤和解析，自动提取金额与商户并计入账本；对于没有通知的付款，可以在本机用离线 OCR 识别支付截图，或导入官方账单 CSV / ZIP，先预览再确认入账。

应用不申请 `INTERNET` 或 `ACCESS_NETWORK_STATE` 权限，无需注册，账本与配置全部保存在本机 Room 数据库中。基础自动记账不需要 Root、无障碍、电脑、无线调试或任何外部辅助工具。

---

## 界面截图

截图来自隔离 Android 模拟器的实际运行画面（首页与自动入账取自 v0.8.0；状态诊断取自 v0.8.1）：

| 首页 · 自动记账入口 | 自动入账后的流水 | v0.8.1 状态已接通 | v0.8.1 故障诊断态 |
| --- | --- | --- | --- |
| ![首页](docs/screenshots/01-home.png) | ![自动入账](docs/screenshots/02-auto-ledger.png) | ![状态已接通](docs/screenshots/03-status-connected.png) | ![连接诊断](docs/screenshots/04-status-diagnose.png) |

---

## 功能亮点

- **通知监听自动记账**：基于 `NotificationListenerService` 读取系统通知使用权下的支付类通知，在本机按来源包名与交易规则过滤、解析金额与商户，自动写入账本。
- **多来源合并与去重**：同一笔交易同时收到银行与支付平台通知时，尝试合并为一笔并补全商户、卡尾号；重复通知不产生重复流水。
- **v0.8.1 分步连接诊断与自愈**：首页分步显示「通知使用权 / 系统监听」两项状态；8 秒未接通显示连接超时提示；重连按钮点击后立即发起重连；监听组件被停用时提供一键恢复，并在主授权入口受阻时给出系统授权列表备用入口。
- **离线截图 OCR**：主动选取支付截图，在本机使用 ML Kit 离线中文 OCR 新建「待确认」流水，不后台翻查相册或下载目录。
- **官方账单导入**：支持导入微信、支付宝官方 CSV / ZIP 账单，先预览再确认入账。
- **本地加密备份**：在「我的 → 本地加密备份」导出受口令保护的本地备份，换机或升级前可先备份账本。
- **零联网与最小权限**：移除合并清单中 ML Kit 自带的联网权限；v0.8.0 起不再接收短信、不请求所有文件访问，也不依赖 Shizuku。

---

## 隐私与权限边界

| 项目 | 说明 |
| --- | --- |
| 网络权限 | **不申请** `INTERNET`、`ACCESS_NETWORK_STATE`（`AndroidManifest.xml` 中通过 `tools:node="remove"` 强制移除） |
| 账号 | 无登录、无云端同步、无统计 SDK |
| 主要系统权限 | `POST_NOTIFICATIONS`（入账轻提醒，可选）、`RECEIVE_BOOT_COMPLETED`（仅尝试恢复用户已授权的通知监听） |
| 通知使用权 | 核心能力。授权后可读取通知；应用仅在本机按来源与交易特征过滤，命中的交易通知标题、正文及关联信息会保存在本地账本 |
| 无障碍服务 | 旧版遗留的「支付页辅助」能力；v0.8.0 起基础自动记账**不需要**无障碍，若曾开启可手动关闭 |
| 存储与相册 | 不请求所有文件访问；仅在用户主动选择时读取单张截图或账单文件 |
| 数据存放 | 本机 Room / SQLite 数据库与本地备份文件；卸载或清除数据前请先导出备份 |

> **诚实说明**：真实支付应用当前版本的通知格式、不同厂商系统的锁屏 / 强后台限制尚未逐一验证；自动化结果不代表零漏记承诺，无通知的付款不能保证自动记录。

---

## 怎么判断自动记账已接通？

v0.8.1 起首页会明确显示所处步骤：

| 检查项 | 成功时的状态 |
| --- | --- |
| ① 通知使用权 | 已开启 |
| ② 系统监听 | 已连接 |
| 首页状态 | 自动记账中 |

如果停留在「第 1 步 · 开启通知使用权」或「第 2 步 · 连接超时」，按页面提供的入口操作（打开通知使用权授权页 / 打开系统授权列表 / 恢复监听组件并打开授权页 / 立即重连），直到两项状态均正常。

---

## 技术栈

- **语言**：Kotlin 2.0.21
- **UI**：Jetpack Compose（BOM 2024.12.01）+ Material 3
- **架构**：单 Activity + Compose Navigation + ViewModel + Repository
- **本地存储**：Room 2.6.1 / SQLite、DataStore Preferences
- **离线 OCR**：ML Kit `text-recognition-chinese:16.0.1`（模型随包，不联网）
- **构建**：Gradle 8.11.1、Android Gradle Plugin 8.9.1、KSP、`compileSdk 35` / `targetSdk 35` / `minSdk 26`、JVM target 17
- **测试**：JUnit 5、MockK、coroutines-test、JSON 测试实现；12 份测试报告、83 项单元测试通过

### 工程结构

```text
app/src/main/java/com/mochi/ledger/
├─ MainActivity.kt / MochiApp.kt
├─ capture/          通知监听服务（TxNotificationListenerService）、
│                    监听状态与连接诊断、通知提示、重连与开机恢复
├─ parser/           通知解析、交易特征、支付页 / 截图 OCR 解析、
│                    CSV / ZIP 账单解析与解密、脱敏工具
├─ domain/           去重与合并引擎（DedupEngine）、分类、预算、周期、统计
├─ data/             Room 实体 / DAO / 转换器、LedgerRepository、
│                    本地加密备份、OCR 引擎
└─ ui/               Compose 屏幕：首页、自动记账设置、统计、预算、设置、
                     快捷分类、通用组件与主题
app/src/test/        去重、通知可靠性、解析 Golden、截图/ZIP、备份加密等单测
design/              图标、吉祥物、横幅等美术资产与生成脚本
docs/screenshots/    真实运行截图
```

### 自动记账数据链路

1. **通知捕获**：`TxNotificationListenerService` 接收系统通知使用权下的通知，按来源包名（微信、支付宝、银行等）与规则过滤。
2. **解析与去重**：提取金额、商户、卡尾号等特征；同一交易多来源合并，重复通知去重，来源事件与交易分开留痕。
3. **连接诊断与恢复**：`ListenerStatus` / `ListenerPanel` 持续检查通知使用权与系统监听连接状态，区分未授权、组件停用、连接超时，提供重连、组件恢复与授权页跳转回退。
4. **本地账本**：交易、来源事件、预算、分类保存在本机 Room 数据库；统计、预算与分类引擎全部在本机计算。
5. **补录与备份**：手选截图 → 离线 OCR → 待确认流水；或 CSV / ZIP 账单先预览再确认；本地备份口令加密导出。

---

## 下载与安装

- 推荐从本仓库的 [Releases](../../releases/latest) 下载最新签名 APK：`mochi-ledger-v0.8.1-release.apk`。
- 支持架构：`arm64-v8a`、`x86_64`；最低 Android 8.0（API 26）。
- **已有旧版请直接覆盖安装，不要先卸载**，原有账本会保留（v0.7.0 → v0.8.0 → v0.8.1 使用同一签名证书）。
- 安装后按首页提示授权「通知使用权」；如显示未接通，按页面给出的诊断入口处理。

### 校验值（v0.8.1）

```text
文件: mochi-ledger-v0.8.1-release.apk
大小: 28,025,139 字节
SHA-256: 67c9421502613bfac406a8231c60aac0039a1782910d54b1b145ce04a06210e6
包名: com.mochi.ledger    版本: 0.8.1 (versionCode 10)
签名证书 SHA-256: ef41ea5ac80f4f09871a05622c86263ec89055a0b01474b5804a7913e56a0c87
```

---

## 从源码构建

### 环境要求

- JDK 17+（本工程在 JDK 21 下验证）
- Android SDK（`compileSdk 35`、Build-Tools）
- Node 不需要；工程为纯 Gradle 构建

### 步骤

```powershell
# 1. 配置 Android SDK 路径（不要提交此文件）
#    在项目根目录创建 local.properties：
#    sdk.dir=C\:\\Users\\<你的用户名>\\AppData\\Local\\Android\\Sdk

# 2. 运行单元测试与构建 Debug 包
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleDebug
#    产物：app\build\outputs\apk\debug\app-debug.apk
```

Release 构建需要在项目根目录放置 **不纳入版本控制** 的 `keystore.properties`（`.gitignore` 已忽略）：

```properties
storeFile=release-keystore.jks
storePassword=<你的口令>
keyAlias=<你的别名>
keyPassword=<你的口令>
```

然后执行：

```powershell
.\gradlew.bat :app:assembleRelease
# 产物：app\build\outputs\apk\release\app-release.apk
```

> `gradle.properties` 中的 `org.gradle.java.home` 是原开发机上的 JDK 21 路径；换机构建时请删除该行或改为本机 JDK 路径。`gradle-wrapper.properties` 使用腾讯云镜像下载 Gradle 8.11.1，可按需改回 `services.gradle.org`。

---

## 版本记录

### v0.8.1 — 2026-12-26（连接诊断与授权修复）

- 首页分步显示「通知使用权 / 系统监听」状态，明确卡在哪一步；8 秒未接通显示连接超时与解决指引。
- 修复重连按钮点击无响应；修复系统授权页跳转失败场景，并增加系统授权列表备用入口。
- 检测监听组件被停用，提供一键恢复组件后打开授权页；不代替用户授予权限。
- 12 份测试报告共 **83 项**单元测试通过（失败 0 / 错误 0 / 跳过 0）；模拟器实测：恢复授权后自动刷新状态、模拟付款 ¥18.42 自动入账且重复补扫不重记。
- 与 v0.8.0 同签名；`versionCode 10`。

### v0.8.0 — 2026-12-26

- 通知监听自动记账：本机解析支付通知的金额、商户、卡尾号；多来源合并、重复通知去重。
- 主动选取支付截图 → 本机离线中文 OCR → 新建待确认流水；官方 CSV / ZIP 账单先预览再确认。
- 移除短信与所有文件访问权限，不再依赖 Shizuku；新增 v0.8.0 模拟器回归：11 份报告 **79 项**测试通过，覆盖旧版原地升级、重新授权补记、重启后补记、多来源合并与退款关联等场景。

### v0.7.0

- 自动记账初版与模拟器验收；已有旧版可通过 `我的 → 本地加密备份` 导出备份后原地升级。

---

## 已知限制

- 尚未在真实手机上逐一验证各支付应用当前版本的通知格式，也未验证各家厂商系统的锁屏 / 强后台限制与长时间连续运行。
- 若通知已被清除、被新通知覆盖、仅提示「收到消息」或不含可识别金额，可能无法自动补回；无通知的付款不能保证自动记录。
- 离线 OCR 存在误读、黑屏与浮层干扰的可能，识别结果一律先进入「待确认」。
- 本仓库是应用源码仓库，不包含用户数据、签名密钥或证书私有材料。

---

## 许可证

[MIT](LICENSE) © 2026 Mochi Ledger contributors
