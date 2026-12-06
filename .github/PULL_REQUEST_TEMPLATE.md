## 这个 PR 做了什么

<!-- 一句话说明意图；涉及能力的改动请说明影响哪个运行模式（应用 Hook / 系统 Hook / Mock Provider）。 -->

## 验证

- [ ] `./gradlew spotlessCheck` 通过
- [ ] `./gradlew :app:testDebugUnitTest` 通过
- [ ] 涉及能力的改动：附真机证据（logcat / `dumpsys location` / probe 输出）

## 契约同步

- [ ] 契约类改动（生效条件、优先级、默认值、数据格式）已同步 `docs/CONTRACTS.md`
- [ ] 结构类改动（分层、数据流、页面注册）已同步 `docs/ARCHITECTURE.md`
- [ ] 新增 / 升级依赖已同步 `gradle/libs.versions.toml` 与 `LICENSE` 的第三方组件清单

## 备注

<!-- 未验证的边界、需要别人跟进的地方。 -->
