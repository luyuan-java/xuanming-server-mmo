# 更新日志

本文件记录 Java 服务端各发布版本的变更，格式遵循 [Keep a Changelog 1.1.0](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本 2.0.0](https://semver.org/lang/zh-CN/)。

发版约定（发布流水线用 `game-ops release check` 按它检查，格式不对就不出版本）：

1. 发版前把 `## [Unreleased]` 改成 `## [X.Y.Z] - YYYY-MM-DD`（方括号里不带 `v`），再在它上方新开一个空的 `## [Unreleased]`。
2. 同一个版本号三处一致：这里的 `[X.Y.Z]` 段、镜像标签与 jar 里的 `vX.Y.Z`（流水线写）、git tag `vX.Y.Z`（负责人打，CI 不打）。
3. 每条写「改了什么，对部署与运维有什么影响」。过程流水账写 `docs/PROGRESS.md`，不写这里。

## [Unreleased]

### 新增

- 首个版本：20 个常驻服务，镜像由同一次构建产出。部署前检查、秘密注入、开区关区、逐台替换、回滚都用 `game-ops`，步骤见 `docs/ops/release-and-deploy.md`。
- 生产启动自检：秘密缺失或太弱、几处共用同一个秘密、内容审核或防沉迷没开、日志开到 DEBUG，进程直接拒绝启动并写明是哪一项。
- 库结构只由部署前的迁移任务升级，服务启动时只核对，对不上就拒绝启动。
- 容器日志一行一个 JSON，由 Alloy 采集到 Loki；看板在 `deploy/observability/grafana/dashboards/`。
