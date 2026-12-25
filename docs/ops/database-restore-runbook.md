# 数据库整体恢复手册

库坏了、被误删，或者事故大到要把所有人退回某一刻时用。只退一个人或一个区走后台回档（[data-ops-spec.md](../porting/data-ops-spec.md) §6），不走这里。
C++/Go 仓的对应手册是 `docs/ops/mysql-backup-pitr-runbook.md` §4.0。

> 2026-12-25 写成，没有演练过。上线前在一套可以丢的环境里照着走一遍。

## 1. 结果是什么样

回到目标时刻 T 库里已经提交的状态，T 之后的写全部丢弃。Java 版所有服务共用一个库，恢复一次就全部回到同一刻，不会出现玩家回去了、帮会或邮件没回去。

**两条不能省的前提**

- **所有进程都停了再起新库**。归属纪元是库里的计数，跟着库一起退回去；还活着的旧进程手里可能正拿着一个新库会再发一次的号。
- **恢复到一套新的库实例，换地址起服**，旧实例留着核对、收回写权限。万一漏停一个进程，它连的也是旧库，写不进新的。

## 2. 步骤

1. **挑 T**。T 不能落在维护冻结里：恢复出来 `route_meta.writable` 是 0，全部写者都被挡住。
2. **停**。每个区 `game-ops deploy zone-close`（[发布手册](release-and-deploy.md) §5），再把剩下的全局服务整个卸载，确认没有 Pod：

   ```
   helm uninstall game-platform --kube-context prod --namespace game-java --cascade foreground --wait --timeout 15m
   kubectl --context prod -n game-java get pods -l app.kubernetes.io/part-of=game-java
   ```

   第二条要一个常驻服务都不剩。Kafka、Redis 不停。秘密不归 Helm 管，不会跟着删。
   不用 `kubectl scale --replicas=0`：缩到 0 之后自动扩缩就停用了，第 6 步的 `platform-up` 拉不回来。
3. **恢复**。用托管数据库的时间点恢复建一套新实例，时刻填 T。恢复不一定带上数据库账号和全局变量，照 [kubernetes.md](kubernetes.md) 3.1 节核对控制账号、单行上限这几样，缺的补上；各服务的账号由起服时的迁移任务自己建。
4. **核对**。在新实例上：

   ```sql
   SELECT writable, HEX(freeze_run_id) FROM route_meta;              -- 应为 1、空
   SELECT job_id, kind, status FROM ops_job WHERE status IN (1, 2);  -- T 时刻还在跑的运维作业，起服后会被判中断，记下来重做
   ```

   再跑一次合服映射核对（[不停服合服](../design/live-zone-merge.md) §4 的 `audit`），退出码应为 0。
5. **跳过 T 之后的对局结果**。两个消费组都重置到最新，先 `--dry-run` 再 `--execute`：

   ```
   kafka-consumer-groups.sh --bootstrap-server <broker:port> --group <ns>-match-rating --topic <对局结果主题> --reset-offsets --to-latest --dry-run
   kafka-consumer-groups.sh --bootstrap-server <broker:port> --group <ns>-guild-trial  --topic <对局结果主题> --reset-offsets --to-latest --dry-run
   ```

   留着积压的话，已经作废的对局会照样改段位；历练那一组找不到开局记录，每条要反复试 4 到 8 分钟才落进待处理表，后面的全堵着。
   审计那两组（`<ns>-data-transaction-log`、`<ns>-data-player-snapshot`）**不要动**，往回拨会把 T 之后的流水整段灌进新库。
6. **起服**。改环境文件里的库地址，`physicalAuthoritySha256` 也换一个新生成的值（[kubernetes.md](kubernetes.md) 3.2 节），`deploy secrets` → `platform-up` → 先开一个区 `zone-open`。从停下来算至少过 10 分钟：位置记录最长 5 分钟、对局的锁与墓碑最长 10 分钟自己过期。
7. **对外入口还关着的时候**用测试账号走一遍建角、进场、改名、领邮件、存盘重登，再看 `<ns>-data-transaction-log` 的积压在降。都对了再开其余的区和入口。

## 3. 这些不用管

| 东西 | 为什么 |
|---|---|
| 归属纪元、租约 | 旧进程都停了，T 时刻的租约早已过期，玩家下次进场照常夺权 |
| 写库槽位 | 库里记的在役进程是 T 那一刻的，等于它们全部崩溃过一次；新进程登记时自动把上一代收掉 |
| 发号 | 角色、流水、物品按时间发号，不随库退；邮件、排行的号段记在库里，跟着退回去，T 之后发过的那几段本来就一起作废了 |
| 位置、在线、战斗锁 | 都有过期时间；位置按（纪元，序号）只收更新的写，过期之后不再挡新的 |
| 资产通道 | 发起方的流水号与场景侧的账本在同一个库里，一起回到 T，仍然对得上 |
| 还没领的战斗结算 | 停服时打完了、玩家还没进场领的那几场，Redis 里留 7 天。T 的存档里没领过，下次进场发一次，不会重复；不值得为这几场去解码删键 |
| 死信 | 照 [Kafka 死信处置手册](kafka-dead-letter-runbook.md) 处理；T 之后的死信不要放回去 |

## 4. 之后要记得

- **停服时还压在 Kafka 里的流水会照样落进新库**，它们大多是 T 之后的，对应的存档已经不在了。批量回收的时间窗要避开 T 到起服这一段，否则会按已经作废的获得再扣一次；对账时同理。
- **T 前后几秒的边角**：T 之前发出、T 之后才落库的流水不在新库里（原件在 Kafka 留 30 天）；T 之前打完、T 之后才领走的战斗奖励找不回来（领走时记录就删了）。有玩家报上来按 Kafka 里的原件核对补发。
- 事故记录里写明 T、停服与起服时刻、两个消费组重置前的位点。

## 5. 为什么不逐个玩家抬高纪元

2026-10-18 写过一条「恢复专用夺权」：维护人员给出一份独立审核过的旧纪元上界，逐个玩家把纪元抬过去。2026-12-25 删掉了：

- 它从来没有入口能调，恢复手册也没写谁来调、清单从哪来；
- 它防的是恢复之后仍活着的旧写者。全部停掉、换新实例之后没有这种写者；反过来，漏停一个进程而沿用旧实例时，抬高纪元也挡不住恢复完成之前它已经写进去的东西；
- C++/Go 仓同一套逐人恢复工具 2026-10-30 已作废，现行做法同本手册。
