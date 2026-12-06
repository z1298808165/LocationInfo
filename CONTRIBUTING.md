# 参与贡献

感谢你愿意帮 LocationInfo 变得更好。本文件只讲「怎么把改动跑起来、怎么提交」，代码层面的硬性约束在
[docs/CONTRACTS.md](docs/CONTRACTS.md)，风格细节在 [docs/CODING-STANDARDS.md](docs/CODING-STANDARDS.md)。

## 环境要求

| 项 | 版本 |
| --- | --- |
| JDK | 21（`gradle/libs.versions.toml` 的 `java`） |
| Android SDK | platform 37.2、build-tools 36 |
| Gradle | 用仓库自带 wrapper（9.9.1），不要用系统装的 |
| 真机（可选） | Android 11+，已 Root + LSPosed（libxposed API 102） |

## 首次准备

```powershell
git clone <repo>; cd LocationInfo

# 1) 指向本机 SDK（不要提交这个文件）
#    local.properties: sdk.dir=<你的 Android SDK 路径>

# 2) 放入高德检索 SDK —— 专有组件，不随仓库分发
#    下载后放到：app/libs/amap-search-9.7.1.jar
#    缺这个文件主源码集编译不过，这是刻意的（避免再分发闭源 SDK）

# 3) 自检
./gradlew spotlessCheck :app:assembleDebug
```

## 常用命令

```powershell
./gradlew spotlessApply              # 提交前必跑：自动格式化
./gradlew spotlessCheck              # CI 跑的就是这条
./gradlew :app:testDebugUnitTest     # 单元测试（core 层纯逻辑）
./gradlew :app:assembleDebug         # 模块 APK
./gradlew :probe:assembleDebug       # 端到端验证用的探针 App
```

真机验证流程见 [docs/E2E-TESTING.md](docs/E2E-TESTING.md)。

## 改什么、别改什么

- **可以提**：机型 / ROM 适配、新的 Hook 覆盖点、文档纠错、验证记录、UI 细节打磨
- **先讨论**：新增 Gradle 依赖（要同时改 [gradle/libs.versions.toml](gradle/libs.versions.toml)、
  [docs/CONTRACTS.md](docs/CONTRACTS.md) 与 [LICENSE](LICENSE) 的第三方组件清单）、新增权限、改配置格式
- **不要提**：引入 material / material3 组件（UI 只用 MIUIX）、把专有 SDK 或密钥提交进仓库、
  提交 `local.properties` / `app/libs/*.jar` / 构建产物

## 提交前自检清单

1. `./gradlew spotlessCheck` 通过
2. `./gradlew :app:testDebugUnitTest` 通过
3. 改动涉及能力的，附一次真机证据（logcat / `dumpsys location` / probe 输出）
4. 契约类改动同步了 `docs/CONTRACTS.md`，结构类改动同步了 `docs/ARCHITECTURE.md`
5. 提交信息用 `<type>: <一句话>`，type 取 `feat` / `fix` / `docs` / `chore` / `refactor`

## 发布流程（维护者）

构建与发版**只由版本 tag 触发**，日常推送不产出 APK（`ci.yml` 只跑格式检查）：

```powershell
git tag v1.0.1
git push origin v1.0.1   # → release.yml：格式检查 → 单测 → assembleRelease → 发 Release
```

- 版本号由 CI 注入：`versionName` = tag 去掉 `v`，`versionCode` = Actions 的 `run_number`，
  所以 tag 必须递增，不要复用旧 tag。
- 手动补发（tag 打错 / 想重跑）：Actions → Release → Run workflow，填 tag 即可。

### 需要的仓库 secrets

| Secret | 必需 | 用途 |
| --- | --- | --- |
| `AMAP_SDK_JAR_BASE64` | **是** | 高德检索 SDK（`app/libs/amap-search-9.7.1.jar`）的 base64，CI 构建前还原 |
| `RELEASE_KEYSTORE_BASE64` | 否 | 发布签名库 `release.jks` 的 base64；不配则回落到 debug 签名（仅供自测） |
| `RELEASE_KEYSTORE_PASSWORD` | 否 | 签名库口令 |
| `RELEASE_KEY_ALIAS` | 否 | key 别名 |
| `RELEASE_KEY_PASSWORD` | 否 | key 口令 |

生成 base64 并复制到剪贴板：

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("app/libs/amap-search-9.7.1.jar")) | Set-Clipboard
```

> 配了正式签名后，用户从旧 debug 签名包升级会失败（签名不一致），需要卸载重装 —— 发版前请确认签名策略。

## 协议

本项目以 **GPL-3.0-or-later** 发布（见 [LICENSE](LICENSE) 与 [COPYING](COPYING)）。
提交 PR 即表示你同意以同一协议授权你的贡献，并确认你有权这样做。
