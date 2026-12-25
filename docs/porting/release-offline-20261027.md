# Java 发布原件（R1a 离线工具）：已被 `game-ops release` 取代

> 2026-12-25 作废。这里原来写的是 `game-data` 里的 `ReleaseArtifacts`（把 17 个服务的 jar、源码与配置原件封进一个目录）。
> 工具、测试和计划样例都已删除；旧文与旧代码用 `git show 9f1f91fa:docs/porting/release-offline-20261027.md`、
> `git show 9f1f91fa:game-data/src/main/java/com/game/data/tools/ReleaseArtifacts.java` 查。
> 现在的设计见 [ops-release-spec.md](ops-release-spec.md) §5.10，操作步骤见 [../ops/release-and-deploy.md](../ops/release-and-deploy.md)。

换掉的原因：部署用的是镜像，它封的却是 jar，封好的东西没有任何一步会去用；计划文件要人手填一遍每个服务的配置，
和真正生效的 values、Secret 对不上；它读 jar 里构建信息的路径也不对（`BOOT-INF/classes/META-INF/`，实际在 jar 根的 `META-INF/`），真 jar 过不了。

| 旧工具做的 | 现在 |
|---|---|
| 版本号格式、CHANGELOG 恰好一段且有正文 | 留下：`ReleaseRules` |
| 干净检出、拦 assume-unchanged / skip-worktree | 留下：`Release.cleanCommit` |
| 核对 jar 里的版本与提交 | 留下，读对了路径；镜像标签也要与它一致 |
| 制品目录恰好这几个文件、逐个 SHA-256 | 留下：`release verify` |
| 写死 17 个模块 | 从各模块的 pom 现算，多一个少一个都不用改代码 |
| 不碰镜像 | 出全部镜像、存成一个归档，记下每个镜像配置的摘要；推送之后拿仓库里的摘要再核一遍 |
| 计划文件：命名空间、选定配置、Secret 版本号、迁移计划编号 | 去掉。部署前检查拿真正渲染出来的配置与集群里的 Secret 过生产自检；库结构由 chart 的部署前钩子升级 |
| 自己维护的不可覆盖原件库（占号目录、符号链接与解压炸弹防护） | 去掉。制品存在 GitHub Actions 与镜像仓库；同名 tag 内容不同就拒绝推送 |
| 退出码 3 = 说不清能不能部署 | 去掉。只有 0 / 1 / 2 |
