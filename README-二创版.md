# AI 聚合网关 · Android 自用版（2.39.0）

基于 [`alarmedvine/Android-AI-gateway`](https://github.com/alarmedvine/Android-AI-gateway)（v2.38.9 / versionCode 239）源码修改构建的自用 APK，与 PC 端 `aigw-desktop` 1.10.0 保持同一套供应商与核心逻辑。

- 包名：`dev.aigw.selfuse`（独立包名，可与官方版 `dev.aigw.app` 并存安装，不覆盖/不清空官方版数据）
- 应用名：`AI 聚合网关·自用版`
- 版本：`2.39.0`（versionCode 240）
- 签名：自用签名 `aigw-selfuse.keystore`（`keystore.properties`）；后续自用迭代请保留同一签名，才能覆盖升级

## 相对 Android 原版的改动

| 改动 | 位置 |
| --- | --- |
| **内置供应商 8 家**：Trae、Loomy、WorkBuddy（codebuddy）、小浣熊（raccoon）、**Qoder（qoder）**、**Qoder 中国版（qodercn）**、**豆包（doubao）**、**Kiro（kiro）** | `core/.../gateway/ProviderBootstrap.kt`、`core/.../provider/{qoder,doubao,kiro}/` |
| **下线 Antigravity / ChatGPT**：不再登记进 `ProviderRegistry` 与 `ProviderUiRegistry`；启动时清理旧数据残留账号（`RetiredProviders.sweep`） | `core/.../gateway/PresetProviders.kt`（`RetiredProviders`）、`app/.../AiGatewayApp.kt`、`app/.../ui/providers/ProviderUiRegistry.kt` |
| **Qoder / Qoder 中国版**：浏览器设备码 PKCE 登录（通用 `DeviceCodeSupport` 流程）、客户端内嵌 WASM（Chicory 1.7.5）加密推理端点、每日签到领积分、额度包明细（套餐 / 资源包 / 专用包）、模型目录思考档位与 `reasoning_effort` 白名单 | `core/.../provider/qoder/*`、`core/build.gradle.kts`（Chicory）、`app/.../ui/providers/qoder/QoderUi.kt`、`resources/.../qoder-auth-wasm.wasm` |
| **豆包**：应用内 WebView 登录（`DoubaoLoginActivity`，打开 www.doubao.com 手机号/扫码登录，轮询 CookieManager 拿到 `sessionid` 后回传自动入池）；也支持粘贴 Cookie / 导入 JSON；对话走 `/samantha/chat/completion`，额度刷新为 Cookie 有效性检查 | `core/.../provider/doubao/DoubaoProvider.kt`、`app/.../DoubaoLoginActivity.kt`、`app/.../ui/providers/doubao/DoubaoUi.kt`、`AndroidManifest.xml` |
| **Kiro**：PKCE 浏览器授权（本地回环 3128 收回调）+ AWS Event Stream 推理端点 + List-Available-Models（8 模型，含思考档位 schema）+ getUsageLimits（额度包：套餐 / 生效中免费试用）；支持粘贴 `kiro-auth-token.json` 导入 | `core/.../provider/kiro/*`、`app/.../ui/providers/kiro/KiroUi.kt` |
| **WorkBuddy 11128 修复**：渠道校验（code=11128）等义改写表 + 系统/助手消息强制中性开头重试一次；改写无条件生效（不跟随「风控提示词替换」开关） | `core/.../provider/codebuddy/CodeBuddyProvider.kt` |
| **62 家「可反代」API 供应商预设**：首次启动（`PresetProviders.seed`）写入自定义供应商（`apiKeys` 为空，界面填 Key 即用）；删掉的预设记入 `dismissed` 不再复活；未填 Key 的预设不占模型目录；预设增删改/账号增删启停后模型目录快照立即失效 | `core/.../gateway/PresetProviders.kt`、`resources/.../preset-providers.json`、`core/.../provider/custom/CustomProvider.kt`、`core/.../gateway/GatewayEngine.kt`（`invalidateModelsSnapshot`）、`app/.../AiGatewayApp.kt`、`app/.../ui/AppViewModel.kt`（`removeCustomProvider` 标记 dismissed） |
| **移除 8MB 请求体 413 上限**：`/v1/chat/completions`、`/v1/images/generations`、`/v1/audio/transcriptions` 不再因请求体超过 8MB 返回 `413 payload_too_large`，Content-Length / chunked 完整读入，由上游判定大小 | `core/.../gateway/GatewayHttpServer.kt` |
| **移除更新检查**：不自动/手动检查新版本、不请求更新源、不弹更新窗；「我的」页移除「检查更新」入口与「自动检查更新」开关，改为「纯自用版 · 已移除更新检查」说明；关于文案更新为当前 8 家供应商 | `app/.../ui/AppViewModel.kt`（`checkUpdate`/`maybeAutoCheckUpdate`/`performUpdateCheck`）、`app/.../ui/MeScreen.kt` |
| **首页「上游配额池」组件不再写死 Antigravity**：改为展示所有声明 `CREDIT_REFRESH` 且有启用账号的供应商额度包 | `app/.../ui/HomeWidgets.kt`（`HomeQuotaWidget`） |
| 测试：移植 PC 版 Qoder / Kiro / 豆包 / PresetProviders / CodeBuddyChannelRetry 测试到 `core/src/test`；`:core:test` 全绿（1094+ 用例） | `core/src/test/kotlin/dev/aigw/core/provider/{qoder,kiro,doubao}/`、`gateway/PresetProvidersTest.kt`、`provider/codebuddy/CodeBuddyChannelRetryTest.kt` |

原版自带的其余能力保持不动：智能路由 / 同款模型 Failover / 路由组 / 客户端密钥 / 模型开放名单 / 调用记录与运行日志 / 清空日志 / 额度中心（额度包 + 积分流水）/ 安全防护 / 代理 / 后台保活 / 账号导入导出等。

## 构建

依赖：JDK 17、Android SDK（`platforms;android-37.0`、`build-tools;36.0.0`）、Gradle Wrapper 9.9.1（自动下载，首次需联网拉依赖）。

```powershell
# local.properties（本机示例）：sdk.dir=D:/AndroidSdk
cd android-aigw
.\gradlew.bat :core:test
.\gradlew.bat :app:assembleRelease
# 产物：app\build\outputs\apk\release\app-release.apk
```

- 工程路径含中文时 Gradle 可能异常：建议复制到纯英文路径（如 `D:\aigw-android`）构建，产物再拷回。
- 若需走代理拉依赖：`GRADLE_USER_HOME\gradle.properties` 里配 `systemProp.https.proxyHost/Port`。
- 签名读取根目录 `keystore.properties`（`storeFile=../aigw-selfuse.keystore`）；缺失时 release 包不签名。

## 产物

`..\dist\AI-Gateway-Android-2.39.0-selfuse.apk`
