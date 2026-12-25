# Kafka 死信处置手册

消费者处理不了的消息（解不出、字段非法、数据库确定性拒收）先原样写进死信主题，写成了才提交位点、越过它。死信只存着，不会自己回去：
修好原因之后由人放回原主题。权威手册是 C++/Go 仓 `docs/ops/kafka-bound-consumer-runbook.md`，本文只写 Java 版的名字、告警与差别。

## 1. 主题与消费组

`<ns>` 是部署命名空间（缺省 `game`）；消费组名可以被配置覆盖，以实际生效的为准。死信主题一律是「消费组名 + `-dlq`」，1 个分区，保留 90 天。

| 消费组 | 原主题 | 死信主题 | 放回原主题之后 |
|---|---|---|---|
| `<ns>-data-transaction-log` | `<ns>-transaction-log-g<代次>` | `<ns>-data-transaction-log-dlq` | 按 `tx_id` 去重，重复无害 |
| `<ns>-data-player-snapshot` | `<ns>-player-snapshot-g<代次>` | `<ns>-data-player-snapshot-dlq` | 按 `snapshot_id` 去重，重复无害 |

别的消费者接入死信时用同一组消息头（`KafkaAuditPublisher.deadLetter`、`KafkaNames.deadLetterTopic`、`AuditTopics.deadLetter`），本手册照样适用。
放回去的原件会被原主题的**全部**消费组再收到一次，接入前先确认它们都幂等。

## 2. 告警怎么读

| 告警 | 意思 | 先做什么 |
|---|---|---|
| `GameAuditRecordsSkipped` | 有消息进了死信（`outcome` = 解不出 / 字段非法 / 数据库拒收） | 第 3 节 |
| `DataAuditDeadLetterWriteFailing` | 死信写不进去；消费者停在原地重试，不会丢，但积压在涨 | 第 4 节 |
| `DataAuditConsumerStalled` | 有积压的分区 15 分钟没提交过位点，消费者却在跑 | 看 game-data 日志：死信写不进、数据库一直报错、broker 不可读，三选一 |
| `DataAuditPartitionHeld` / `DataAuditRetentionGap` | 提交过的位点已不在日志里，原件被保留期删了，**数据已丢** | 第 5 节 |
| `GameGuildBattleResultQuarantined`、`KafkaConsumerGroupRetentionGap{consumer="guild_trial"}` | 帮会战报处理不了进了隔离表、或位点已不在日志里 | 第 7 节 |
| `KafkaConsumerGroupRetentionGap{consumer="match_rating"}` | 评分还没消费的对局结果被保留期删了，那个分区停着 | 第 8 节 |

## 3. 查看与放回

直接用 C++/Go 仓的死信工具，它认组名、不认是哪个版本写的（消息头逐字相同，`KafkaAuditPublisherTest` 钉住）。在 `xuanming-server-mmo-cpp/go/shared` 下：

```bash
go run ./cmd/kafka_dlq list   -brokers <broker:port> -group game-data-transaction-log
go run ./cmd/kafka_dlq replay -brokers <broker:port> -group game-data-transaction-log -from 12 -to 15 -allow-unprocessable
go run ./cmd/kafka_dlq replay -brokers <broker:port> -group game-data-transaction-log -from 12 -to 15 -allow-unprocessable -execute
```

机器上没有 Go 或连不到 broker（K8s 里 broker 只在集群内可达）时，编成单个静态文件带进 broker 的 Pod 里跑：

```bash
CGO_ENABLED=0 GOOS=linux go build -o kafka_dlq ./cmd/kafka_dlq
kubectl -n <命名空间> cp kafka_dlq kafka-0:/tmp/kafka_dlq
kubectl -n <命名空间> exec kafka-0 -- /tmp/kafka_dlq list -brokers localhost:19092 -group game-data-transaction-log
```

步骤：

1. `list` 只读。看 `reason`、`original=<主题>[<分区>]@<位点>`、`dead_lettered_at`；同一原位置出现两次是写成之后、提交之前重启过，正常。
2. **先修原因再放回**。Java 版写的死信 `cause` 全是 `unprocessable`：生产端的格式 / 大小不对，或表结构不对。没修就放回只会再进一次死信。
3. 不带 `-execute` 的 `replay` 是演练，逐条打印会写什么；`-allow-unprocessable` 表示「原因已经修好了」。
4. 加 `-execute` 真写：原键、原值、原消息头去掉 `dlq.*` 后写回**原主题原分区**，同一原位置只写一次。中途失败会打印从哪个位点重跑。
5. 核对：告警恢复；流水用 `GET /admin/transaction-log`、快照用 `GET /admin/player-snapshots` 查得到那几条。
6. 死信主题只追加，放回过的还在里面。**把放回的位点区间写进事故记录**，否则下一个人会再放一遍（去重挡得住，白费一次）。

## 4. 死信写不进

消费者每次写失败都打 `dead letter write failed, offsets stay uncommitted`，按 `game.data.db-retry` 退避重试，不跳过那一条。常见原因：

- 死信主题不存在或契约不对：game-data 启动时按 `AuditTopics.deadLetter` 建并核对，日志里有核对结果；
- 同步副本不足（`min.insync.replicas`）、broker 不可达：修 broker，消费者自己接上；
- 原件大于死信主题的 `max.message.bytes`：上限按「原主题上限 + 64 KiB」建，只可能是有人手工改过主题配置，改回去。

不要靠重置位点跳过那一条：原件会连副本都不剩。

## 5. 位点不在日志里（数据已丢）

`auto.offset.reset=none`：位点越界时那个分区停拉等人，不会悄悄跳到最新或最旧。

1. 记下 `GET /admin/audit/consumer-probes` 里的已提交位点 A 与日志起点 B，丢的是 `[A, B)`，连同时间段写进事故记录。scene 侧的发件箱行已经删了，找不回来。
2. 停掉全部 game-data（消费组要没有活跃成员才能改位点）。
3. **只改越界的那几个分区**，先演练再执行：

```bash
kafka-consumer-groups.sh --bootstrap-server <broker:port> --group <消费组> --topic <原主题>:<分区> --reset-offsets --to-earliest --dry-run
kafka-consumer-groups.sh --bootstrap-server <broker:port> --group <消费组> --topic <原主题>:<分区> --reset-offsets --to-earliest --execute
```

4. 启动 game-data，看 `DataAuditPartitionHeld` 恢复、积压下降。
5. 查清为什么落后超过了保留期（库慢、长期停着、分区太少），否则还会再来一次。

主题被删了重建也会走到这里（探针报 `TOPIC_CHANGED`）：按主题换代处理，不要在原主题上接着用。

## 6. 为什么不另写一份 Java 工具（审计两组）

死信的主题名、分区数与消息头两版逐字相同，一份工具就够。再写一份等于同一套「原位置去重、拒绝 unprocessable、同步写回」要在两处各维护一遍，
而放回这一步错一次就是重复写或漏写。消息头改名时两边的用例都会红（Go `bound_consumer_dead_letter_test.go`，Java `KafkaAuditPublisherTest`）。

## 7. 帮会战报：隔离表与点名重来

帮会消费对局结果（组 `<ns>-guild-trial`，指标里的 `consumer` 是 `guild_trial`）不写死信主题：处理不了的原件进同库的 `guild_activity_result_poison`，
写成了才提交位点；写不进去就停在原地重试，`KafkaConsumerGroupStalled` 会响。死信工具管不到这张表，重来的办法是在表里点名。

### 7.1 `GameGuildBattleResultQuarantined`：有战报进了隔离表，这一局没有结算

1. 看 game-guild 日志 `battle result quarantined`（历练是 `trial result quarantined`）里的 `reason`、topic、分区、位点；`attempts used up` 的，前面还有带堆栈的 `battle result not finished`。
2. 修好原因。
3. 点名，10 秒左右会重新处理一遍：

```sql
UPDATE guild_activity_result_poison SET replay_requested_ms = UNIX_TIMESTAMP() * 1000
 WHERE topic = '<topic>' AND partition_id = <分区> AND offset_id = <位点>;
```

4. 行没了就是结算了。行还在、`replay_requested_ms` 回到 0，是还不行：看日志 `quarantined battle result still cannot be settled`，回到第 1 步。

结算幂等，同一条点两次无害。原件留 101 天；结束超过 100 天的战报不再受理。

### 7.2 `KafkaConsumerGroupRetentionGap{consumer="guild_trial"}`：位点已不在日志里，那个分区停着

照第 5 节重置位点：要停的是 game-guild 的全部稳定副本，组名换成 `<ns>-guild-trial`。然后补丢掉的那一段：

- 历练不用管：登记过的对局由巡检从 `match_battle_completion` 补结。
- 帮战与江湖战书没有登记，把那段时间的终局原件放进隔离表并点名。match 只留 30 天原件，要在这之前补：

```sql
INSERT IGNORE INTO guild_activity_result_poison (topic, partition_id, offset_id, payload, created_ms, replay_requested_ms)
SELECT 'match_battle_completion', 0, battle_id, original, UNIX_TIMESTAMP() * 1000, UNIX_TIMESTAMP() * 1000
  FROM match_battle_completion
 WHERE terminal_decision = 1 AND result_published = 1 AND retry_ms BETWEEN <起点毫秒> AND <终点毫秒>;
```

结过的、与帮会无关的会被认出来直接删掉，时间段放宽一些无害。表清空就是补完了。

## 8. 评分：位点已不在日志里，那个分区停着

`KafkaConsumerGroupRetentionGap{consumer="match_rating"}` 与 `GameMatchRatingConsumerPaused` 会一起响：那个分区后面的评分、论剑与投榜都不更新，别的分区照常。

1. 照第 5 节重置位点：要停的是 game-match 的全部稳定副本，组名是 `<ns>-match-rating`（配了 `game.match.rating.consumer-group` 以它为准）。
2. 启动 game-match，再让它从终局原件把那段时间的结果重投一遍。原件与入账标记都只留 30 天，要在这之前做：

```sql
UPDATE match_battle_completion SET result_published = 0
 WHERE terminal_decision = 1 AND result_published = 1 AND LENGTH(original) > 0
   AND retry_ms BETWEEN <起点毫秒> AND <终点毫秒>;
```

入账按对局去重，时间段放宽一些无害；帮会战报组会再收到一遍，同样幂等。`game_match_outcome_outbox_backlog_rows{kind="result"}` 回到 0 就是投完了。
只有全局匹配（`GLOBAL_MATCH_ENABLED=true`）有终局原件；本地匹配丢掉的那几局找不回来。
