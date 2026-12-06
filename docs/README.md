# 文档索引

面向贡献者与维护者的文档。用户视角的功能说明与安装步骤在根目录 [README.md](../README.md)。

| 文档 | 讲什么 | 什么时候读 |
| --- | --- | --- |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 分层、数据流、配置生效链路 | 第一次读代码前 |
| [CONTRACTS.md](CONTRACTS.md) | **硬性契约**：依赖方向、UI 组件、Hook 写法、踩坑记录 | 动任何代码前（最高优先级） |
| [CODING-STANDARDS.md](CODING-STANDARDS.md) | 命名、分层、Compose、协程、Hook、日志、注释 | 写代码时 |
| [CODE-REVIEW.md](CODE-REVIEW.md) | 审查分级、四段格式、专项检查表、放行条件 | 提 PR / 审代码时 |
| [E2E-TESTING.md](E2E-TESTING.md) | probe + e2e 脚本的无人值守验证流程 | 要证明「Hook 真的生效」时 |

## 阅读顺序

1. [CONTRACTS.md](CONTRACTS.md) —— 红线先看清，避免返工
2. [ARCHITECTURE.md](ARCHITECTURE.md) —— 知道东西该放哪一层
3. [CODING-STANDARDS.md](CODING-STANDARDS.md) —— 写法对齐
4. [CODE-REVIEW.md](CODE-REVIEW.md) —— 知道会被怎么审

## 其它

- 构建、依赖变更、提交前自检：[CONTRIBUTING.md](../CONTRIBUTING.md)
- 版本变更记录：[CHANGELOG.md](../CHANGELOG.md)
- 协议：[LICENSE](../LICENSE)（声明与第三方清单）、[COPYING](../COPYING)（GPL-3.0 正文）
