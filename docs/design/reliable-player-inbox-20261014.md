# 重要玩家消息：持久收件箱、接收端拉取与迁移窗口（2026-10-14 调研记录）

本文记录用户于 2026-10-14 提供的大厂公开资料调研、C++/Go 版对照及建议，并补充 Java 仓库的独立代码核对。本文只落文档，不实现新通道，不改变客户端契约。

**来源边界**：下文「共同做法」「迁移窗口」「与上一轮方案的差别」「C++/Go 版调研快照」保留用户提供的调研内容和研究意图；对本次已核对出的差异显式订正。原文称公开资料已逐条回源核对，但本次落档没有原始检索记录；未列核对来源的外部精确参数、默认值、版本状态及事故结论均按当时调研快照理解，采用前应按目标版本独立复核。原文中尚在补跑的游戏大厂资料（BigWorld、EVE、魔兽、国内中心服架构）没有结果，不作为已验证证据。

Java 的当前状态单列在文末，以本次查看的源码与既有设计文档为依据；不把 C++/Go 的目录、代码行号、待实现项或未编译状态套到 Java。本文没有新增编译、测试或线上运行证据。

## 1. 核心原则

> 重要消息存进按收件人身份组织的持久收件箱，接收方准备好之后按自己的进度去拉；推送只起提醒作用，丢了也不要紧。

寻址用稳定的 `player_id`，消息留在收件箱中；玩家从 A 迁到 B、再迁到 C，消息不跟着节点移动，也不依赖投递器追逐每次位置变化。C 完成接管后从持久进度恢复消费。

这里的「收件箱」是职责，可以由业务库、资产指令账本、战斗待结算记录承担，不要求再建设一套通用消息存储。推送、缓存和迁移期间的路由只能改善延迟，不能单独承担重要业务的可靠性。

这句话是本仓库采纳的架构建议，不是所有公司的唯一实现：Iris 推送实际更新，Temporal Signal 本身就是持久业务输入。两者支持的是「可靠性锚定稳定身份和持久进度」，不能据此断言它们的所有推送都只是提醒、所有接收方都只用拉取。

## 2. 大厂的共同做法（用户调研快照）

### 2.1 收件箱按人存，不按位置存

- Meta Messenger 的 Iris 是一条按用户全序排列的更新队列，每个消费者（手机端、存储层）各有一个指针，投递成功才前移。手机离线时指针停住，新消息照常入队。来源：[Meta 2014 Iris 设计](https://engineering.fb.com/2014/10/09/production-engineering/building-mobile-first-infrastructure-for-messenger/)。
- Telegram 给每个消息箱一个自增序号 `pts`。
- Temporal 按 Workflow Id 把 signal 写进持久历史，发送方不需要知道 worker 在哪台机器上。来源：[Temporal Workflow message passing](https://docs.temporal.io/develop/go/workflows/message-passing)。

### 2.2 推送只是提醒，准确数据靠接收方按进度拉

- Telegram 官方说明实时推送不是事实源。客户端在启动、发现序号断档、长时间没收到更新时，会主动调 `getDifference` 拉缺失的部分。
- Pusher 和 Roblox 官方都明说推送不保证送达。重要数据要应用自己存，重连后再拉。
- Riot Messaging Service 的消息本质上是通知，收到后再去业务服务拉最新状态。断线时消息只在内存里缓存几分钟，超时就让客户端全量重新同步。

### 2.3 去重靠序号或幂等键，确认要排在持久化之后

- Telegram 的判断规则：`local_pts + pts_count == pts` 才应用；`local_pts + pts_count > pts` 是已处理的重复，`local_pts + pts_count < pts` 表示缺口。
- 微信 seqsvr 给每个用户分配单调递增的序号，允许跳号，当作版本水位用。
- 发送方生成的幂等键要按具体服务核对保留规则。原文把 Telegram 的 `random_id` 和 Stripe 的 Idempotency-Key 一起归为「窗口有限」，此处订正：Telegram 当前官方文档明确服务端的 `random_id` 去重记录不会过期；有限窗口不能泛化到 Telegram。[Stripe API v1](https://docs.stripe.com/api/idempotent_requests) 的规则是至少 24 小时后可清理。来源：[Telegram Updates — Message ID generation](https://core.telegram.org/api/updates)。
- AWS 的 outbox 示例用 SQS FIFO 去重，[官方去重间隔](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/FIFO-key-terms.html)只有 5 分钟，所以接收端仍然要自己做持久去重。
- Cloudflare Durable Objects 的 output gate 在写入确认持久化前扣住对外消息（包括回包）。这一保证的边界是其存储与 output gate 语义。来源：[Durable Objects glossary — Output gates](https://developers.cloudflare.com/durable-objects/reference/glossary/)。

### 2.4 旧节点还能不能写，由存储在提交那一刻判断

- Orleans 默认的位置目录只保证最终一致，官方承认集群不稳定时偶尔会出现同一实体的两个实例。Akka 的单写者也依赖脑裂处理正确。所以不能把「同一时刻只有一个持有者」当作无需校验的前提。
- 真正起作用的是 fencing（围栏）：Kleppmann 提出的 fencing token、Google Chubby 的 sequencer。Kafka 的对应例子需限定为复用同一 `transactional.id` 的事务生产者：新实例初始化事务后，旧实例会被围栏拒绝；不能泛化为任意普通生产者一重启都能排斥旧实例。来源：[Kafka 4.3 KafkaProducer](https://kafka.apache.org/43/javadoc/org/apache/kafka/clients/producer/KafkaProducer.html)。
- 有些公司还加时间或流程约束：微信 seqsvr 旧节点 N 秒读不到配置就自己停止服务，新节点等 N 秒后才接管；Discord 在 2026 年 3 月语音故障之后加准入检查，交接没完成就不允许缩容（原文事故结论，待独立复核）。

围栏必须由存储在提交时执行；「请求里有 epoch」或应用层提前比过一次，不等于最终写入带围栏。交接、续租、排空和停机还需要各自的安全条件与失败恢复路径。

### 2.5 每条链路都有上限，超出后有明确退路

- 保留期限：原文记录 WhatsApp 未送达消息最多保存 30 天；Iris「大约一周」来自 [2014 年设计](https://engineering.fb.com/2014/10/09/production-engineering/building-mobile-first-infrastructure-for-messenger/)，而 [Meta 2018 年存储迁移文章](https://engineering.fb.com/2018/06/26/core-infra/migrating-messenger-storage-to-optimize-performance/) 描述为数周。后者说明参数随实现演进，不能把一周当作当前统一保证。
- 补发窗口：Ably 是 2 分钟，Discord 断线重连后的补发窗口是「几分钟」。
- 超窗后退回全量重建：[Discord Invalid Session](https://github.com/discord/discord-api-docs/blob/main/developers/events/gateway-events.mdx) 的 `d=false` 表示不可恢复，需要重新 Identify，`d=true` 则可能 Resume；Telegram 返回 `differenceTooLong` 后重新拉该消息箱状态；[FCM Android 非折叠待发消息](https://firebase.google.com/docs/cloud-messaging/customize-messages/collapsible-message-types)超过 100 条会全部丢弃，并通知应用全量同步；LINE 落后太多时全量同步，并定期交换摘要做对账。

上述时长和条数是各产品快照，不能直接成为本项目的参数。应用应明确保存多久、最大未决数、消费者最大落后、增量失效条件、全量恢复入口及异常告警。

### 2.6 按消息类型分级：瞬时消息和场景内事件不进可靠链路

- Slack 的「正在输入」不写库。
- Xbox 实时活动服务（RTA）是进场景订阅、离开退订，退订后迟到的更新直接丢掉。重连后靠「订阅时直接返回当前值」恢复，不补发历史。

资产变更、结算、邮件等重要业务走持久记录；社交列表通知以业务库和重拉兜底；技能伤害、场景内事件和短暂状态按生命周期处理，不因「可靠投递」引入离场后的历史重放。

## 3. 迁移窗口里的在途消息（用户调研快照）

原文归纳以下三种迁移路由路径，强调其中的转发 / 缓冲可能丢失。这里讨论的是路由层，不包括另外配置的持久队列；例如 Akka 启用 `DurableProducerQueue` 的可靠投递不能一并概括为「纯内存」。下列框架默认值和使用状态依赖版本，采用前应再次核对。

| 做法 | 代表 | 原文记录的关键参数 / 语义 |
|---|---|---|
| 拒收，让发送方刷新位置后重试 | Dapr、Service Fabric | Service Fabric 官方说明为尽力而为，会出现重复 |
| 旧节点有限次数转发 | Orleans | 默认最多转发 2 次，超出后退回调用方；来源：[SiloMessagingOptions 源码](https://github.com/dotnet/orleans/blob/main/src/Orleans.Runtime/Configuration/Options/SiloMessagingOptions.cs) |
| 路由层缓冲 | Akka Cluster Sharding | 默认缓冲上限 10 万条，作用域是每个 ShardRegion；满了直接丢弃，交接时还会主动丢掉一段缓冲，避免乱序；来源：[Cluster Sharding](https://doc.akka.io/libraries/akka-core/current/typed/cluster-sharding.html) |

这一层只负责让消息尽快到达，可靠性由持久收件箱及恢复消费提供。[Orleans 投递保证](https://learn.microsoft.com/en-us/dotnet/orleans/implementation/messaging-delivery-guarantees)说明默认最多投递一次（at-most-once），不提供应用层持久去重保证；显式重试还需考虑重复执行。原文还记录 Akka Reliable Delivery 模块官方写明「暂不建议在生产中使用」；本次核对的 [Akka Reliable Delivery 当前文档](https://doc.akka.io/libraries/akka-core/current/typed/reliable-delivery.html)（页面版本 2.10.24）仍有该提示。它是该版本状态，不能作为所有后续版本的长期结论。

## 4. 与上一轮方案的差别

上一轮的大方向是对的：按固定 `player_id` 寻址、持久待办、幂等去重、归属代际校验、按类型分级。主要差三点：

1. **重心偏向推。** 上一轮流程是投递器查位置、推送、被拒、刷新、再重试。本次调研更强调消息留在收件箱里不动，等 C 接管完成后按进度拉；提醒失败不要求投递器一路追踪玩家。
2. **缺少超窗退路和对账。** 必须说明保留期限到了怎么办、待办超限怎么办、增量同步错误如何发现、全量重建和人工补偿如何触发。
3. **只靠代际号不够。** 除提交时围栏，还要明确交接完成前的下线 / 缩容限制，以及新节点接管所需条件。流程条件要与释放、租约到期、故障接管语义一致，不能变成故障后永远不能接管。

## 5. C++/Go 版调研快照（保留原始比较对象）

本节中的路径属于 [C++/Go 版仓库](https://github.com/luyuan-cpp/xuanming-server-mmo)，不是本 Java 仓库的相对路径。代码行号只保存原文定位，后续代码变化可能使其失效。下列实现状态来自用户原文；原文按设计文档自述提醒其中多数改动尚未编译和测试，本次也未重新证明该版本构建或测试通过。

### 5.1 已有能力

- **资产通道**（`go/shared/assetop` + C++ `PlayerAssetOpSystem`）：业务变更和待发记录在同一事务写入；用 `(stream, epoch, seq)` 和有上限的滑动窗口去重；目标回「不在这里」「稍后重试」时退避重投；结果持久化后才算完成。
- **战斗结算发件箱**（`cpp/libs/services/battle/settlement/settlement_outbox.h`）：先写 Redis 再投递；每次重投前重新查玩家位置；场景按 `battle_id` 条件删除记录，删除即确认；进场钩子负责补发。
- **归属围栏**：`owner_epoch`、存盘 Lua 条件写和 `go/db` epoch 守卫三层承担 fencing。
- **分级**：社交推送只发一次，客户端再拉权威列表；技能伤害打到正在交接的目标直接丢弃。

### 5.2 六项缺口与原文优先级

| 序号 | 原文缺口 | 原文依据 / 影响 | 原文优先级 |
|---|---|---|---|
| 1 | 「推送提醒 + 落地后拉取」只做一半 | `docs/design/cross-zone-scene-travel.md:94` 说明跨 zone 期间最坏约 60 秒的全局服务推送会丢、不补发，兜底为客户端每次落地后主动拉一次；原文称 Unity 这部分尚未写 | 优先补齐 |
| 2 | MySQL 写入没有行内围栏 | `docs/design/db-write-fencing-mysql.md` 仍为待授权设计；原文的「持久确认」指 Redis 落盘，MySQL 仍可能被迟到旧数据覆盖 | 优先补齐 |
| 3 | 进场入口没有 epoch 校验 | `cpp/nodes/scene/handler/rpc/scene_handler.cpp:178` 注释指出缺失 | 优先补齐 |
| 4 | 通用玩家消息 RPC 会静默丢消息 | 同文件 `SendMessageToPlayer:290` 找不到人只写日志、不回「不在这里」；`MESSAGE_PRIORITY_IMPORTANT` 仅影响日志级别，重要消息不能靠它保证投递（2026-10-16 补：基线 `Scene.SendMessageToPlayer`（1）与 `IMPORTANT` 的载体 `RoutePlayerStringMsg`（81）已于 RpcChannel 批 7 从 proto 删除；结论不变） | 通道使用约束 |
| 5 | 邮件服务未实现 | 原文称 `go/mail` 不存在；既有设计中业务库本身作为收件箱，带幂等键，方向一致 | 按业务补齐 |
| 6 | 没有超窗退路和对账 | 原文称玩家长期离线时资产待办一直挂着，仅靠未决条数上限挡住新操作 | 完善恢复与运维 |

原文建议：**不再新建一个通用投递器**，避免和资产通道、结算发件箱形成第三份重复实现；先补第 1–3 项，再完善超窗恢复及对账。该排序属于原文对 C++/Go 版的建议，Java 应按下一节真实差异安排。

> 2026-10-15 收窄修订（两版同口径）：用户在 mmorpg 侧拍板新建独立的玩家收件箱服务（mmorpg `docs/design/player-inbox-service.md` v1.0，其 D1）。上一段结论收窄为：资产、结算、邮件保持原分工，不新建能投任意消息的通用投递器；只有「没有任何持久渠道、不是资产、改的是 scene 持有状态」的玩家待办按域进入收件箱。第一个域是 GM 处置（封锁 / 解封货币获取、挂补缴欠款）。Java 版按设计 §12 同切片实现（新模块 `game-inbox`，scene 侧 `InboxHooks`）；欠款是否改走收件箱、不再走离线编辑，是该设计的 D13 推荐，**尚待用户确认**。状态见 PARITY.md「玩家持久收件箱 v1」一行，目前 Java 待做。

## 6. Java 仓库落点与当前状态

本次核对基于 `e8b9e0d` 工作区，初始无本地改动；只查看代码和文档，不表示重新执行过其中测试。现有详细设计仍以 [architecture.md](architecture.md)、[zone-travel-spec.md](../porting/zone-travel-spec.md)、[guild-economy-spec.md](../porting/guild-economy-spec.md)、[scene-battle-spec.md](../porting/scene-battle-spec.md) 为准。

| 主题 | 本仓库证据 | 本次核对结论 |
|---|---|---|
| 资产业务变更与持久待办 | [JdbcEconomyStore](../../game-guild/src/main/java/com/game/guild/store/JdbcEconomyStore.java) 的 `reserveDonation` / `reserveShopOrder`；[JdbcGuildAssetStore](../../game-guild/src/main/java/com/game/guild/asset/JdbcGuildAssetStore.java) | 帮会预留事务同时变更业务账并插入 `guild_asset_op`；后者按玩家 / 流保存，后台领取、重排及终结有条件写守卫，无需另造通用投递器（2026-10-15：资产仍走此通道；非资产的 GM 处置改由收件箱承接，见 §5 末的收窄修订） |
| 资产幂等与持久确认 | [AssetOpService](../../game-scene/src/main/java/com/game/scene/asset/AssetOpService.java)、[AssetOpLedger](../../game-scene/src/main/java/com/game/scene/asset/AssetOpLedger.java)、[PersistedAssetLedger](../../game-player-store/src/main/java/com/game/player/store/asset/PersistedAssetLedger.java) | 按 stream / epoch / seq 分类并记录结局；`durable` 以最近确认的落库快照为准，调用方复查到 `durable=true` 后终结；Java 玩家存储路径是 MySQL，不能复用原文「仅 Redis 落盘」判断 |
| 战斗结算持久记录与进场恢复 | [SettlementOutbox](../../game-battle/src/main/java/com/game/battle/outbox/SettlementOutbox.java)、[SettlementRetryRules](../../game-battle/src/main/java/com/game/battle/outbox/SettlementRetryRules.java)、[BattleRedis](../../game-discovery/src/main/java/com/game/discovery/battle/BattleRedis.java)、[SceneWorld](../../game-scene/src/main/java/com/game/scene/world/SceneWorld.java) 的 `battle.onEntered` | 先尝试持久存储，再按玩家定位投递并有限重投；Redis 提供按玩家读取待结算，进场恢复已有入口。落 Redis 失败时，代码仍会投一次并报告 `NOT_DURABLE`，明确存在丢失可能，不能称为无条件可靠 |
| MySQL 提交时围栏 | [PlayerMapper](../../game-player-store/src/main/java/com/game/player/store/PlayerMapper.java)、[PlayerStore](../../game-player-store/src/main/java/com/game/player/store/PlayerStore.java) 的 `saveStateHeld` / `saveStateAndRelease` / `handOffOwnership` | 玩家行写回和交出 SQL 的 `WHERE` 带 `owner_epoch` 及释放状态；玩法状态与玩家行在同一事务写。C++/Go 快照缺口 2 不适用于这一 Java 路径 |
| 进场 epoch 校验 | [SceneWorld](../../game-scene/src/main/java/com/game/scene/world/SceneWorld.java) 的 `onPlayerLoaded` | 拒绝库中 `ownerEpoch` 与请求不一致的进场，也拒绝本地已有更高 epoch 的实例。C++/Go 快照缺口 3 不适用于这一入口 |
| 全局推送与跨 zone 窗口 | [architecture.md §4.3](architecture.md)、[PlayerPushes](../../game-discovery/src/main/java/com/game/discovery/presence/PlayerPushes.java) | Redis pub/sub 至多一次；跨 zone 两腿之间撤在线目录，按离线丢弃推送。文档要求业务以客户端拉取兜底；Unity 独立仓库不在本次核对范围，不能在 Java 文档中宣称落地重拉已验收 |
| 上限、清理及恢复边界 | [BattleRedis](../../game-discovery/src/main/java/com/game/discovery/battle/BattleRedis.java)、[GuildAssetStore](../../game-guild/src/main/java/com/game/guild/asset/GuildAssetStore.java)、[AssetOpCleanup](../../game-guild/src/main/java/com/game/guild/asset/AssetOpCleanup.java) | 已有结算 7 天 TTL、每 10 秒最多 12 轮重投，次数用尽把记录留给进场恢复 / rescue；资产终态保留清理和未决年龄 / 人工处理入口也已存在。但这些不等于所有重要消息都具备统一的超窗重建与周期对账 |
| 邮件 | [architecture.md](architecture.md) 的玩法服务与模块清单 | 当前无 `game-mail` 模块；未来邮件应以业务库和幂等键为收件箱，不能把现有推送当邮件落账 |

Java 后续优先级据此调整为：

1. 对接 Unity 仓库核实并补齐登录、重连、每次跨 zone 落地后的权威数据拉取；各业务说明拉取范围、游标或版本、重复应用规则及失败重试。服务端已有查询接口不等于客户端恢复闭环完成。
2. 保持 MySQL 提交围栏和进场 epoch 校验；涉及新表、新写路径、新接管入口时审查是否沿用同一事务和围栏，不把 Java 已有能力登记成尚待实现。
3. 为各重要业务单列保留期、堆积上限、增量失效、全量重建 / 补偿、对账及告警；对结算超 TTL、未决资产长期离线、Redis 持久写失败给出可执行退路。不能把重要资产简单丢弃来「清队列」。
4. 在交出、排空及停机流程中明确安全收敛条件，结合 [scene-handoff-spec.md](../porting/scene-handoff-spec.md)、[scene-drain-spec.md](../porting/scene-drain-spec.md) 核对在途写、待发帧及结局探测均已收口，继续复用现有资产与结算通道。

以上为设计待办与审查方向，不代表本次已经实现、编译或验收。

## 2026-10-21 全球合区维护与角色首锁补充（源码，未运行验收）

收件箱所有写路径统一按路由meta共享锁→完整zone围栏→角色P→流/条目/审计执行。入箱前的玩家存在预检仍用于快速拒绝，实际创建流、分配序号、Fetch、Ack、普通/强制作废、终态清理、通知CAS均在提交事务内重新锁P；角色不存在或trade_listing_id非零拒绝写。不能用原有通知autocommit更新跨过合区冻结。

AuthorityJdbc的非snapshot事务统一先持meta共享锁，涵盖不带客户端actor的后台写。显式维护Freeze获取meta排他锁并将writable置0后，新的业务写必须拒绝；只读快照保持读取能力。InboxTables启动校验正式route结构和已显式初始化的meta，不补种、不自动解冻。唯一DDL为game-common资源db/game-route-authority-schema.sql，home仍是player.zone_id，不新增第二份玩家home。

InboxRouteFenceTest覆盖通知CAS、全局冻结、任意片冻结/缺片、角色交易封存及删除后的写拒绝。默认H2仅为本地接口回归；正式真库必须显式传-Dinbox.it.tidb=127.0.0.1:4000 -Dinbox.it.require=1，并由本任务资源门禁先确认该TiDB归属。测试生成独占随机库、固定强读会话并验证TiDB版本，结束只删除自身库。缺真库配置不得把H2结果当真库通过。本轮尚未执行该测试或当前Java reactor构建。

## 2026-10-21 原归属、完整消费准入与永久收据补充（源码，未运行验收）

新入箱在同P事务第一次保存player_inbox_item.owner_account/owner_revision；同键重投只认永久原收据，判重优先于签发窗和当前玩家存在性。终态2/3/4/5均保留原唯一键、原归属和内容，不再物理删除；terminal-retention/sweep-interval仅保留配置兼容，清理不再调度。未知状态、无原owner的待办以及当前owner不等于原owner均拒绝继续；不从当前目录给旧命令补权。Native/导入/恢复/合区同P统一消费真实shard与相同完整终态集合。

Fetch/Ack必须带原RoleAdmissionIdentity，并按InboxCallContract的完整方法名与scene独立密钥HMAC绑定整份请求。密钥环境变量为MMORPG_INTERNAL_SECRET_SCENE，缺失或不足32字节拒启。所有请求包括空流、无流，都先持meta/zone/P，核当前SQL owner_revision/E、未释放、未交易封存，再核player_final_save的原source_instance、save_seq1、protocol1、精确OPEN与admission_proto确定性PB原字节。签名只证明调用方，SQL已登记的完整原件才证明该次入场。

Java复用既有loadForScene/player_final_save同代准入，不建第二张admission表或角色owner事实。首次正规load接收固定原PlayerEnter身份与SceneAdmissionSource，在同P原账号/revision/E核验后直接登记完整admission_proto；原行缺失raw或任一字段不同不能补填。generation采用Java原SQL E；scene/node/instance/zone/session/login_generation全部来自原请求及固定进程来源，不读当前目录重建旧caller。最终退出把OPEN变为PENDING/APPLIED后，旧场景不能继续Fetch/Ack；新持有代用自己的完整原件从持久账本恢复确认。

普通/强制作废均在同P核待办原owner；强制作废在锁住原条目之后同P读取真实player_state账本，不以事务外旧账本作为修改证明。保留期不再删终态，Fetch指标只记录有限查询实际读回的候选数，最多max_items+1，不为观测COUNT永久全历史，也不称为存储引擎物理扫描数。（2026-12-25 修订：这个指标已删。未决条目的读取钉在带状态的索引上，翻不到历史，没有要看的东西了；见文末「当前口径」。）

InboxOwnerAdmissionTest与InboxRouteFenceTest共用同一隔离TiDB/H2选择，覆盖跨主旧UUID与永久终态、签名整请求/方法绑定、完整admission各字段、空raw/退出/unknown拒绝、空流/无流验权、P等待换主零投递写、强制作废同P真实证明。AssetArrivalTiDbTest首次进场改走真实完整准入，测试传输同规范签名并在真实SQL核原件；其收件箱应答仍是受控夹具，不将它冒充真实Inbox RPC。RankMailChainTiDbTest实际没有Inbox或load调用，不为它增加无关消费路径。本补充及测试源尚未编译、执行或部署。

## 2026-12-25 当前口径（源码，未编译、未跑测试）

本节是现状，与上文旧段落不一致时以本节为准。

**域与类型**：GM 处置（封锁 / 解封货币与物品获取；挂欠款列进白名单即拒启）、战斗结算、好友赠礼（到账 / 退款 / 撤回）。白名单 `game.inbox.enqueue-types` 缺省与 mmorpg 相同，放开战斗结算与赠礼三种；赠礼到账必须连同退款与撤回一起放，否则拒启。能不能送礼看 scene 的开关（缺省关），不看白名单，所以关掉送礼之后付过灵石的礼仍然送得到、退得回、收得走。赠礼整条链见 [friend-gift.md](friend-gift.md)。

**一条待办的状态**

| 状态 | 怎么来 | 之后 |
|---|---|---|
| PENDING | 入箱；同一请求号同内容重投回原收据，内容不同报冲突 | scene 拉取、执行，存档落库后才确认 |
| APPLIED | scene 确认已生效 | 终态 |
| REJECTED | scene 确认永久不能执行（带提示码） | 终态；付过钱的赠礼同事务记一笔待退款 |
| VOIDED | 运维作废，或角色已删除时收尾 | 终态；战斗结算与赠礼域不许运维作废 |
| SETTLED_UNKNOWN | scene 账本已经越过它、环里又没有它的结局 | 终态，告警 `PlayerInboxSettledUnknown`，人工对账 |

终态行、请求号与摘要永久保留，重投永远按原收据回答。载荷在终结 14 天后置空（`terminal-payload-retention`，0 = 不置空），旧的 `terminal-retention` / `sweep-interval` 两个配置已删。

**每一步失败怎么收**

- 入箱时库不通、结果未知：调用方原请求重投，靠唯一键判重。
- 线上任一 scene 没开消费：入箱回 `Disabled`，一行不写；不会出现收了却没人执行的条目。
- 拉取、确认失败：条目留在 PENDING，scene 按退避再来；确认迟到或重复按 `(owner_epoch, seq)` 围栏判，旧节点写不进。
- 提醒推送丢了：30 秒起退避到 30 分钟重发。玩家离线就当场落定，等下次落地主动拉；位置记录指向的节点查不到时先留给补发，悬满 1 小时才落定并打 ERROR。
- 角色注销：登录侧在硬删 `player` 行之后调 `purgeRemovedRole`，每次一个事务一批：没终结的战斗结算与赠礼记 VOIDED（付过钱的赠礼记退款），再清掉条目里的个人内容；角色行还在就拒绝。清不完靠下一轮接着清，剩下的行就是进度。
- 退款、撤回要再投给另一位玩家：先写发件表，后台单独投递，投不出去按退避重试，收到终局才删行。
- 玩家存档或收件箱库回过档：下一段。

**两个方向的回档怎么发现**

存档和收件箱是两个库，任何一边恢复到旧时刻，另一边就多出一段。两种都在玩家换归属后头一次拉取时、在同一个事务里当场判出来：

| | 看出来的依据 | 系统自己做的 | 人要做的 |
|---|---|---|---|
| 收件箱库旧（CursorAhead） | 存档水位 ≥ 收件箱下一个条目号 | 把下一个条目号抬到水位之上，照常投递 | 恢复窗口里丢掉的条目核对后用新请求号重下 |
| 存档旧（CursorBehind） | 存档水位之上，有消费方早就确认过的条目 | 只报警：终态不翻转，也不重投 | 逐个对账、逐条核实后补发 |

- 核对只在围栏判 FIRST / ADVANCE 时做一次，按主键最多读 32 条；同一归属再拉不报。查到的条目号不随事务重试清空：提交结局未知时场景会重发，那次判 MATCH、不再查，清空就漏报了。
- 处理完下一条新条目之前，他每换一次归属都会再报一行，处理完就不报了。所以**告警停了不等于补过了**，名单以 ERROR 日志为准。
- 没上线的玩家看不到。整库回档时回到哪个时刻是知道的，在收件箱库上逐片（`shard` 0–63）圈人，再只对他们对账：

  ```sql
  SELECT player_id, domain, COUNT(*) FROM player_inbox_item
   WHERE shard = ? AND state IN (2, 3, 4, 5) AND finalized_by = 1 AND updated_ms >= ?
   GROUP BY player_id, domain;
  ```

  `updated_ms` 填回档时刻往前几分钟（Unix 毫秒），盖住机器之间的时钟差。名单只多不少。收件箱库一起回到同一时刻的不用圈。
- 原来每小时一轮的定时对账已经删掉。它要扫近期终结的全部行，扫不过来就截断，发现得也晚；同一件事在玩家拉取时一眼就看得出来，还跟着副本数一起扩。按玩家的手工对账保留：`GET /admin/inbox/players/{id}/reconcile`，读完他的全部条目才回答，读不完回错误，不回半份结论。

手工对账报 `FINAL_NOT_IN_LEDGER` 的行，是哪一种缺口看收件箱同一时刻的 ERROR 日志 `Reconcile mismatch` 的 `gap=`：

| `gap=` | 含义 | 处置 |
|---|---|---|
| `beyond_watermark` | 存档水位没到这一条 | 存档回退，按下面的补发办法 |
| `missing_in_ring` | 水位过了，最近结局里却没有它：丢掉之后他又处理过新条目 | 同上；查不到回档记录的按数据损坏上报 |
| `ring_mismatch` | 同一条目号记的是另一笔请求，或另一个结局 | 数据损坏，或有人冒充场景确认。保留现场，不要补发 |

补发办法：处置用新请求号重下；战斗结算与赠礼没有重投入口，能做成附件的（物品、货币）从后台发补偿信（一人发起、另一人批准），经验、外观这类逐条上报。任何时候都不改收件箱的行，也不用原请求号重放：原条目可能已在某个场景上执行过，重放会得到新条目号、再执行一次。

**未决条目的读取钉在带状态的索引上**：终态条目永久保留，老玩家的行会越来越多。按玩家读未决条目的语句都写明走 `idx_player_inbox_item_1`（协议同步后是 `shard, player_id, state, domain, seq`）；只加宽索引不够，主键也以同一名玩家打头、也给得出 `seq` 次序，优化器可能改走主键，从他的第一条历史翻起。用到的地方：拉取、确认与入箱都要跑的「未决条目归属核对」、角色注销、运维概况与封禁单、带状态的翻页。

**场景侧什么时候等、什么时候停**

- **延后**（条件解除就继续）：战斗中、冻结或交出、还没拿到归属代、收件箱不可达、执行器暂时做不了等。按退避重查；战斗解冻会立刻重查。**背包放不下**单列：背包或临时格一腾出位置，下一个 tick 就重试，不等退避；别的原因延后的域不受影响，失败次数也不清零。
- **停用**（这个域到实例重建之前不再拉）：不认识的类型、版本错位、回放对不上、确认结果异常等。停用那一刻打一行 ERROR，之后每 5 分钟补打一行带 `relog=1` 的 WARN，问题还在就一直搜得到；`game_scene_inbox_halted_player_domains{reason}` 是此刻停着的「玩家 × 域」数，实例离开就归零。
- **账本坏了**：全部域都不拉，按退避补打日志，`game_scene_inbox_ledger_invalid_players` 是此刻的人数。
- **离开本节点**：结局已定且已落盘的，尽力补发一次确认，不等回包。没确认成的不是故障，等他下次落地再确认；原因分布看 `game_scene_inbox_leave_ack_total{result}`。

**战斗掉落改投邮件**：人物背包和临时格都放不下这一局的掉落时，整批掉落写进玩家存档的待寄队列，随同一次存盘提交，落盘之后由场景寄成个人邮件。

- 先备好邮件（核余量、取请求号，不碰玩家），再发银两、扣道具、记账本。邮件收不下就整笔延后、零副作用，计 `deferred_bag_full`：发件没接上、待寄已满（每人 32 封）、请求号暂时取不到。
- 同一封信永远用同一个请求号、同样的内容重寄，邮件侧判重。请求不带过期时刻，有效期从邮件首次落库起算，攒久了也寄得出去。
- 只认带邮件号的成功回包；回「成功」却没有邮件号按结果未知处理，照样重寄。
- 失败分两类。会自己好的（邮箱满、邮件服务不可达、结果未知）1 秒起退避到 60 秒，只打日志。不会自己好的（没接上、签不了名、签名被拒、被判无效）计 `game_scene_mail_outbox_stuck_total{reason}` 并告警，30 秒起退避到 5 分钟。

**运维写要两个人**：处置、作废、赠礼撤回（非演练）都要带双人复核批准记录，发起人等于请求头里的操作人，批准人不能是同一个人；处置与撤回的批准号就是请求号。不合格一律 403，不碰库。

**线程**：续领导租约 1 条；后台循环 5 条，每个循环至多占一条（提醒补发、赠礼退款、赠礼撤回、载荷置空、容量巡检）；扫描型读数 1 条，单独放是因为与业务扫描共用时，一次慢扫描会让积压告警跟着停数。载荷置空按 64 片分给各副本，其余只在领导者上跑。

### 告警处置（`deploy/k8s/player-inbox-alerts.yaml`）

标签不带玩家号，找人看同一时刻的英文日志。连接池用满、后台循环停住由通用规则看，不在这份文件里。

| 告警 | 级别 | 先看什么 | 怎么处理 |
|---|---|---|---|
| `PlayerInboxCursorBehind` | critical | 收件箱日志 `CursorBehind`（玩家、水位、条目号） | 见上「两个方向的回档」。很多人一起报先查存档库回到了哪个时刻，再用上面的 SQL 圈全，不要等人一个个上线 |
| `PlayerInboxCursorAhead` | critical | 收件箱日志 `CursorAhead` | 记下恢复点与恢复完成时刻，这段时间入箱又丢掉的条目对照工单与场景日志，没生效的用新请求号重下 |
| `PlayerInboxFenceRegressed` | critical | 收件箱日志 `STALE classified fence_regressed` | 玩家表的 `owner_epoch` 被改小了，存盘围栏同样靠它。先停人工写库，再把号抬到高于收件箱概况里的 `max_fence_epoch` |
| `PlayerInboxAckAnomaly` | critical | 收件箱日志 `ack protocol anomaly` | `conflict` 永不翻转，保留现场，要补偿就另下一条；`mismatch` 多见于收件箱库恢复后的旧行，对账证实同一条目号是另一笔请求之后走强制作废；其余三种查场景版本与伪造 |
| `PlayerInboxGiftRefundConflict`、`PlayerInboxGiftRevokeManual`、`PlayerInboxGiftItemRejectedByScene` | critical | 收件箱日志 `gift refund / gift revoke needs attention` | 停在半路、不会自己好。见 [friend-gift.md](friend-gift.md)「告警处置」 |
| `PlayerInboxGiftRefundRejected`、`PlayerInboxGiftRevokeRejected` | warning | 同上，看 `tip=` | 白名单漏了类型，或时钟差超过 5 分钟；修好自己投出 |
| `PlayerInboxEnqueuedButNeverFetched` | warning | `game_inbox_fetch_total{fence="no_stream"}` 还涨不涨 | 在涨：只是那几个人没上线。不涨：场景拉不到收件箱，查地址、两边密钥、执行器自检 |
| `PlayerInboxDeliveredUnackedTooOld`、`PlayerInboxPoisonSuspect` | warning | `GET /admin/inbox/players/{id}/items` 投递次数高的行 | 对照场景日志：延后的等条件解除；存盘失败先修存盘；版本错位先升级场景；确是毒消息，处置域可按 QUARANTINED 作废，战斗结算与赠礼只能修场景 |
| `PlayerInboxNotifyBacklog` | warning | `game_inbox_notify_total` 各 `result` 的增速 | 提醒只是加速，不丢条目。`error` 查场景直连与 Redis；`node_*` 查场景节点登记 |
| `GameGaugeReadingStale`（`reading="inbox.scan_gauges"`） | warning | 有没有副本当选领导者、收件箱日志 `maintenance round failed loop=gauges` | 上面两行与提醒积压此刻不响，不代表没事 |
| `PlayerInboxSettledUnknown` | warning | 收件箱日志 `item settled as SETTLED_UNKNOWN` | 按玩家对账，没生效的用新请求号重下 |
| `PlayerInboxPayloadClearShardsUnowned` | warning | 成员表登记与副本健康 | 不影响玩家，恢复后自己补清 |
| `PlayerInboxTableOverBudget` | warning | 收件箱日志 `db_capacity_budget_exceeded` | 不自动删数据，由人定归档；退款发件表超行数说明退款循环卡住 |
| `PlayerInboxOpenItemsTrend`、`PlayerInboxDeliveredUnackedStale`、`PlayerInboxForceVoided` | info | — | 前两条看趋势；强制作废逐条对审计与工单 |
| `ScenePlayerInboxReplayMismatch` | critical | 场景日志 `metric=inbox_replay_mismatch` 两边的请求号 | 手工对账应看到这一条是 `PENDING_BUT_DECIDED`，再走强制作废；请求在他身上从未生效，仍要执行就重下 |
| `ScenePlayerInboxUnknownType` | warning | `metric=inbox_unknown_type` | 先把类型移出白名单或升级场景；不要了的条目普通作废，他下次登录时跳过 |
| `ScenePlayerInboxAckAnomaly` | warning | `metric=inbox_ack_anomaly` 的 `detail=` | 逐条异常的按上面 `PlayerInboxAckAnomaly`；整次参数错只会是场景缺陷 |
| `ScenePlayerInboxDomainHalted` | warning | `metric=inbox_halted` 的 `reason` 与 `detail=` | `version_skew` 升级场景后自愈，不要作废；其余按对应那一行 |
| `ScenePlayerInboxLedgerInvalid` | warning | `metric=inbox_ledger_invalid` | 不要清空账本：它是「哪些待办已经执行过」的唯一记录。留存原样，对照场景日志修正后写回，水位宁高勿低 |
| `ScenePlayerInboxRegistryBroken` | warning | `metric=inbox_registry_broken` 的 `detail=` | 构建缺陷，回滚或修好再发，不动账本 |
| `ScenePlayerInboxConsumerDisabled` | warning | `metric=inbox_consumer_disabled` | 有一台关着，全区入箱都被拒。打开 `game.scene.inbox.consumer-enabled` 并滚动场景 |
| `SceneMailOutboxStuck` | warning | `metric=mail_outbox_stuck` 的 `reason=` | `no_sender` 配 `game.dubbo.mail-url` 与 `MAIL_PRODUCER_SECRET_BATTLE`；`signature_rejected` 核两边密钥与时钟；`mail_rejected` 查附件配置。条目还在队列里，**不要**另外补发一封，寄到之后玩家会拿到两份 |
