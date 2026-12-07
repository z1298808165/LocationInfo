# 更新日志规范

本文件规定 `CHANGELOG.md` 怎么写。**写给装包的人看**，不是写给改代码的人看 —— 这一条决定了下面所有细节。

## 1. 谁在读

- 应用内「检查更新」弹窗（读 `update.json` 的 `changelog`，**纯文本、没有 markdown 渲染**）；
- Release 页面的「更新内容」一节（markdown，由 `tools/release/notes.py` 从本文件生成）；
- 想升级前先看看"这次改了什么、会不会影响我"的普通用户。

所以：**不出现类名、文件名、Hook 机制、日志片段、内部函数名**。那些属于 `docs/`、commit message 和 PR 描述。

## 2. 结构

```markdown
## [1.2.0] - 2026-12-08

### 新增

- 一句话说清「多了什么、对我有什么用」
- 每条最多占 2 行（第一行 ≤ 80 字符，续行缩进 2 个空格）

### 改进

### 修复

### 移除
```

规则：

| 项 | 规定 |
|---|---|
| 版本标题 | `## [x.y.z] - YYYY-MM-DD`（语义化版本；未发布时写 `## [未发布]`，发布时改成带日期的标题） |
| 小节 | 只用 `### 新增` / `### 改进` / `### 修复` / `### 移除` 四种，**没有内容就删掉整节**，不留空标题 |
| 小节顺序 | 固定按上表顺序 |
| 条目 | 每条以 `- ` 开头，**第一行 ≤ 80 字符**，整体 ≤ 2 行 |
| 条目上限 | 每个小节 ≤ 6 条；写不下说明这是大版本，拆成「一句话摘要 + 详见 Release 说明」 |
| 语气 | 面向用户的结果（「加固应用可以正常启动」），不写实现手段（「不再 Hook 类加载器」） |
| 链接 | 正文里不放链接；文件末尾统一放 `[x.y.z]: <release url>` 引用块 |
| 历史段落 | 已发布的段落不再改写 |

### 禁词（`tools/release/check_changelog.py` 会拦）

`Class.forName`、`ClassLoader`、`Hook`、`Xposed`、`LSPosed`、`methods=`、`.kt`、`.java`、`dirty(`、`DETECT`、
`pmGetPackageInfo`、`ConfigProvider`、`/proc`、`frida`、`SnapshotClient`、`BuildConfig`

判断标准不是"这个词能不能出现"，而是"用户看到它能不能更懂这次更新"。懂不了的词一律不进。

## 3. 写之前先分类

| 这条改动…… | 写在哪 |
|---|---|
| 用户能直接看到 / 用到的行为变了 | `CHANGELOG.md` 的 `新增` / `改进` / `修复` / `移除` |
| 只是内部重构、性能优化用户无感 | 不写，或压成一句用户视角的话（「启动更快」） |
| 测试、CI、依赖、构建脚本 | 不写（属于工程记录，在 commit / PR 里） |
| 踩坑过程、真机验证数据、检测面分析 | `docs/DETECTION-ANALYSIS.md`、`docs/E2E-TESTING.md` |

## 4. 生成链路（不要手改产物）

```
CHANGELOG.md ──tools/release/notes.py──┬─► dist/RELEASE_NOTES.md   （Release 正文，markdown）
                                       └─► dist/changelog.txt      （update.json 的 changelog，纯文本）
```

- `notes.py` 只取「最上面那个版本」的整段，剥掉 markdown（`**`、反引号、链接）后喂给 `update.json`；
- 想改 Release 说明或应用内文案，**改 `CHANGELOG.md` 再重新生成**，不要直接改 `update.json`；
- 已经发布过的版本若要修文案：改 `CHANGELOG.md` → 本地跑 `notes.py` → `gh release edit <tag> --notes-file …`
  → 同步 `update.json` → 提交（不需要重新打 tag，APK 没变）。

## 5. 发版前自检

```powershell
python tools/release/check_changelog.py          # 结构与禁词
python tools/release/notes.py --version <x.y.z> --tag v<x.y.z> --repo <owner/name> `
    --run-number <n> --out dist/RELEASE_NOTES.md --app-changelog dist/changelog.txt
```

两条命令都进 CI（`ci.yml` 跑 check，`release.yml` 两个都跑）。CI 不通过就不许发版。

## 6. 示例（好 vs 不好）

不好的写法（真实踩过）：

```markdown
- **环境隐藏（反检测，内置常开）**：注入进程里自动接管，**没有任何开关**（无总开关 / 分组 / 按应用）：
  栈帧清洗（Xposed / LSPosed / 本模块帧）、文件路径探测（su / Magisk / Xposed / Frida / 本模块目录）、
  `/proc`（maps / smaps / mounts / mountinfo 删行 + status 的 TracerPid）、Shell 命令（su / getprop …
```

问题：一条占 6 行、全是内部术语、用户在手机上看弹窗只会看到一屏乱码。

好的写法：

```markdown
### 新增

- 环境隐藏（默认开启）：自动抹掉"设备被改动过"的痕迹，不需要任何设置。
- 配套自检工具：一键查看 18 项常见检测的实测结果。

### 改进

- 有壳的应用（如酷安）现在可以正常启动，不再在启动阶段崩溃。
```
