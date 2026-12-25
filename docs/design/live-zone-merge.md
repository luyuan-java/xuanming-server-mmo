# 不停服合服（写侧、操作步骤、撤销）

对照 mmorpg `docs/ops/merge-zone-runbook.md`、`tools/merge_zone/`、`go/shared/placement/merged_zone.go`。
读侧（解析器、缓存、各服务怎么接）写在 [architecture.md](architecture.md) §7「不停服合服的读侧」，这里不重复。

> 状态（2026-12-25）：代码和用例写完，**没有编译、没有跑过测试，也没有在真库上合过一次**。§8 是待验证的内容。

## 1. 结论

合服只写一行：`zone_merged_into`（源区 → 目标区）。角色、帮会、上架、票、队伍一行都不改，各服务读的时候把记录里的原始区解析成最终区。
不停服、不踢人、不解散队伍，提交那一刻归属就合并完了；撤销就是删掉这一行。

| 表 | 内容 | 谁写 |
|---|---|---|
| `zone_merged_into` | 当前映射，主键源区 | 只有 `com.game.data.tools.MergeZone` |
| `zone_merge_history` | 每次改动一行（`run_id`、合 / 撤、两个区、库账号、库时刻），只增不改 | 同上，与映射同一个事务 |

## 2. 为什么删掉原来那套

原来的 Java 合服（批次 7.3）是停服改写式：全局冻结写闸 → 生成清单 → 审批 → 分批改写 `player.zone_id`、`guild.zone_id`、`trade_listing.market_zone` → 终核 → 解冻，之后再把源区的 Redis 热状态永久退役。
权威在 2026-10-30 已经整套换掉，原因同样适用于 Java：

| 问题 | 只写映射之后 |
|---|---|
| 要全服停写，合一次服所有区一起停 | 不停服 |
| 改了几万行，改到一半失败要续跑或反向改写；撤销要求没人进过游戏 | 提交点只有一个事务；撤销删一行，随时可以 |
| 「搬到哪一步了」要靠冻结、清单、审批、终核四套状态保证 | 没有搬动，就没有中间状态 |
| 已经并走的区被当成封锁，源区节点必须先停干净 | 源区照常开着，节点什么时候下线是另一件事（§6） |

两套并存会让 `zone_merged_into` 有两种含义：一种是「数据已经搬走，禁止再进」，一种是「数据没动，读时解析」，撤销的做法也相反。所以旧流程整套删除，没有留开关。
删掉的是：`ZoneMergeStore` 的清单、审批、改写、终核、解冻，`RetireZoneHotState` 与 `merge/retire/`，`InitializeRouteAuthority` 里只给合服用的维护会话，`zone_merge_run`、`zone_merge_item` 两张表，以及它们的用例和测试夹具。
按区的写入围栏 `zone_merge_fence` 也一起删了：没有流程会去关它，留着只让同一个区的写事务一笔一笔排队（TiDB 没有共享的行锁）。写玩家的事务现在先核全局写闸 `route_meta.writable`，再锁涉及的玩家行，见 `PlayerRouteAuthority`。

代价：所有按区比较、按区查询的地方都必须解析，漏一处就会分错组。这靠共用的解析器和各服务的用例钉住，见 architecture.md。

## 3. 写侧的规则

- **串行**：所有改映射的事务先锁 `route_meta(id=1)` 那一行，判定和写都在锁里，锁外读到的不算数。每条语句限时 3 秒，拿不到锁按「没做成」退出，重跑即可。
- **判定次序**（同权威 `decideMerge`）：
  1. 同一对（源, 目标）已经在 → 成功，什么都不写；
  2. 源区已经合进别的区 → 拒绝；
  3. 目标区已经被合走 → 拒绝，并点名它的最终区。链虽然解析得通，但以后撤销中间那一跳，源区会被带回一个已经合走的区；
  4. 写完之后整张表要解析得通：成环、超过 16 跳、表里已有坏行都拒绝。
- **写闸关着时拒绝**：`route_meta.writable=0` 表示正在做冻结维护（恢复备份、改表）。
- **账号**：真写必须是 `MMORPG_SQL_OPERATOR_PRINCIPAL` 那个库账号，历史里的操作员取库里的 `CURRENT_USER()`，不用命令行自报的名字。试跑和审计只读，不核。
- **撤销**不要求按相反次序，也不要求映射解析得通：坏行就是靠它删掉的。没有这一行算成功；源区映射到别的区时什么都不删，输出里说明。
- **没有中间状态**：提交前断了什么都没写；提交时没收到回音是结局未知（退出码 2），重跑同一条命令，写过了就走「已经合过」。

退出码：0 完成（含本来就是这样）；1 拒绝，什么都没写；2 没做成或结局未知，重跑同一条命令是安全的。

## 4. 操作步骤

前置：各服务都是会读映射的版本；`game_merged_zone_refreshes_total{result="error"}` 没有在涨；目标区的 gate 与场景容量按合并后的在线算，合服之后的新登录都进目标区。

```bash
export GAME_NAMESPACE=game
export GAME_ZONE_MERGE_JDBC='jdbc:mysql://127.0.0.1:14000/game'      # 不许带账号口令
export MMORPG_SQL_OPERATOR_USER='<维护账号>'
export MMORPG_SQL_OPERATOR_PASSWORD='<口令>'
export MMORPG_SQL_OPERATOR_PRINCIPAL='<维护账号>@%'                    # 这个账号 SELECT CURRENT_USER() 的结果
merge_zone() {
  java -cp game-data.jar -Dloader.main=com.game.data.tools.MergeZone org.springframework.boot.loader.launch.PropertiesLauncher "$@"
}
```

1. **看现状**：`merge_zone audit`。退出码 0，`route_meta.writable: true`，目标区不在左边那一列。
2. **试跑**：`merge_zone merge --source <源> --target <目标> --dry-run`，输出 `[DRY-RUN] would record zone <源> -> zone <目标>`。
3. **合服**：去掉 `--dry-run` 再跑，输出 `merged: zone <源> -> zone <目标>`。归属到这里就合并完了。
4. **确认生效**：等两个刷新周期（约 10 秒）再 `merge_zone audit`。源区的 final zone 是预期的区，历史最后多一行 merge，没有 `untracked mapping`；各服务的日志打过映射变化，刷新失败的指标不涨。
5. **业务核对**：源区玩家的角色列表显示最终区；两区能互相看到帮会和商品、能组队开战；源区在线的人全程没有被踢。

连着合服（5→6 之后再 6→7）可以直接做，5 区沿链解析到 7；5 不能再合进 6，报错会点名最终区。

## 5. 撤销和它的边界

`merge_zone unmerge --source <源> --target <目标> [--dry-run]`。之后滚动重启一次 game-guild，帮会榜按当前映射拆回去。

撤销只删映射，不写回任何东西，所以：

- 合服期间新建的帮会和商品留在目标区：它们记的就是当时读到的最终区。
- 合服期间跨原始区入帮的人还是成员。一致性核对 `zone.guild_member_home` 会把他们列成 WARN，要处理只能人工调整。
- 合服期间组成的跨区队伍不解散；已经在排、已经开局的走完，新开战按撤销后的映射判。

时间越长，跨区关系越多，所以撤销只适合发现问题后尽快用。

## 6. 源区节点下线

和合服解耦，不做也不影响合服结果：网关把源区标成维护 → 逐台排空 gate → 停场景（最终存盘落库才退出）→ 收掉这个区的部署。玩家重连后角色列表给的是最终区。
下线之后不能再撤销，除非先把源区的节点拉回来。源区留在 Redis 里的热状态不清：节点目录靠过期时间失效，剩下的只是垃圾键。

## 7. 出了问题看什么

| 现象 | 处置 |
|---|---|
| `game_merged_zone_refreshes_total{result="error"}` 持续增长 | 该副本读不到映射或映射写坏了，正在用旧的一份。先跑审计；**故障期间不要重启这个副本**，启动读不到映射会拒绝启动 |
| 审计退出码 1，`does not resolve` | 映射表写坏。用 `unmerge` 删掉坏的那一行，不止一处就逐行删 |
| 审计退出码 1，`untracked mapping` | 这一行不是本工具写的。查清来历，要保留就撤销再合一次，让它有历史 |
| 退出码 2 | 没做成或结局未知，重跑同一条命令 |

## 8. 与 C++/Go 版的差异和待验证

- **不发布 etcd 副本**：Go 版的目录分片和其它服务不在一个库，要靠 etcd 副本在第 0 片读不到时兜底；Java 各服务读的就是同一个权威库，这个库读不到时玩家数据也读不到，副本没有意义。
- **一致性核对**：角色、帮会、商品留在已合走的区是正常状态，不再报 `retired_zone_reference`、`listing_zone_retired`；帮会对成员、挂单对卖家按最终区比较。区榜按最终区建键，已合走的区还留着榜键仍算孤儿。
- **整区快照、整区回档按原始区**：运维填的是哪个原始区，就只动 `player.zone_id` 等于它的人，与 Go 版一致。合过服的最终区要整区操作时，对它的每个原始区各跑一次。
  整区回档要求区停着：合走的区要连它的最终区一起停，人都在那边玩。「全服」包括已经合走的区，源区那一行从区服目录里删掉了也算（`com.game.data.ops.ZoneScope`）。
- 待验证：`ZoneMergeStoreTest`、`MergeZoneTest`、`MaintenancePublicationContractTest`、`ConsistencyExtraSqlPlansTest`、`ConsistencySqlPlansTest`、`WriterTableGrantsTest`；真 TiDB 上 `ZoneMergeStoreTest`（`-Dgame.it.mysql=…`）；两个区的机器人各跑一遍合服前后（同帮、互见商品、组队、撤销后恢复）。
