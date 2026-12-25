# 上线后改不了的参数总表（Java 版）

> 状态：2026-12-25 第一版（Claude 整理）。静态守卫与新补的字面金样**都还没有编译、没有运行，待 Gemini**；守卫的登记已用 Python 照同样的规则对着源码、总表核过一遍，全部对得上。
> 读法：需求分析与判定口径 §0，总表 §1～§4，漏洞分析 §7，执行步骤 §9；步骤分析、设计分析、思想分析与没有采纳的做法在 §11～§14。
> 项目还没上线：表里的值现在都能改，改完清库即可；从上线那一刻起按本表执行。
> 编号沿用 C++ 版同名文档，同步来的 proto 注释按编号引用（例如 1.13）。Java 版没有的编号在 §10 说明，本表新加的往后编。
> 位置只写文件和符号名，不写行号：行号几小时就漂。文件和值由静态守卫核对。

## 0. 需求分析与判定口径

**为什么要这张表。** 这些值散在十几个模块里，各自的注释写着「上线后不能改」，但没有一处能回答三个问题：一共有哪些、各自有没有东西守着、真要改得付什么代价。整理这张表时就查出四处没人守着的（§7）。

**什么算单向门。** 一个值满足下面任意一条，上线后就不能随手改：

1. 它算出的结果写进了持久数据的主键、索引或行内容，读的时候又要按同一个公式再算一遍才找得到、对得上；
2. 它决定了已经发出去的号的取值，改了之后新号可能撞上老号；
3. 它在别人手里：已发布的客户端、第三方平台。

只在进程之间约定、不落盘的值不算，理由逐条写在 §6。

**「真要改得做什么」分四档。**

| 档 | 含义 |
|---|---|
| 永不 | 没有迁移路径，或者迁移等于重建整套数据 |
| 只加 | 只能加不能减；或只能加新值，已有的值不能动 |
| 重建 | 能改，但要停写重建表、排空队列，或丢一段可丢的数据 |
| 可改 | 不是单向门（§6） |

**「谁守着」一栏里的守卫种类。**

- 字面金样：单测的期望值写死字面量，不引用被测常量。用被测常量拼期望值的单测不算守卫，常量改了它照样通过。
- CHECK 约束：写在建表语句里，由数据库执行（TiDB 上要先开开关，见 4.7）。
- 启动核对：常驻进程启动时、或迁移命令执行时，核对库里的实际形状，不符就拒绝。
- 落库记录：库里记着建库时的值，启动时比对。
- 静态守卫：`LaunchIrreversibleParametersTest`，每一行都有，下面各行不再重复写（§9、§11）。

## 1. 分片常量与分片函数

| 参数 | 值与位置 | 为什么定死 | 谁守着 | 真要改得做什么 |
|---|---|---|---|---|
| **1.5 收件箱行分片** | 64 片，`mix64(player_id) % 64`，`mix64` 是 splitmix64 的终结函数。<br>`game-common/src/main/java/com/game/common/inbox/InboxShards.java` 的 `SHARD_COUNT`、`rowShard`、`mix64` | 片号是收件箱主键的第一列，也是按玩家读写的定位条件。片数或 `mix64` 一改，老行按玩家读不到，判重跟着失效：同一条资产指令可能入账两次。 | 字面金样 `InboxShardsTest`（期望值与 Go 版相同）。 | **永不**。箱里有没入账的资产指令，不能清表。 |
| **1.6 审计发件箱片号** | 与 1.5 同一个公式。<br>`game-player-store/src/main/java/com/game/player/store/audit/AuditOutboxEntry.java` 的 `shardOf` | 片号是主键第一列。但它是队列表：行按写入时的片号存，转发每轮扫全部片、按行键删，不回头按玩家重算。所以定死的只有「不能随手减片」。 | 字面金样 `AuditOutboxForwarderTest`。 | **重建**里最轻的：换算法、加片随时可以；减片之前先把发件箱排空。 |
| **1.7 流水与快照分桶** | 16 桶，`shard = 行号 % 16`（行号是打散过的永久号）。<br>`game-data/src/main/java/com/game/data/consume/AuditTopicScalingPolicy.java` 的 `SHARD_COUNT`、`shardOf` | 桶号写在 `transaction_log`、`player_snapshot` 的每一行里（流水留 180 天）。按时间的查询和按段清理都逐桶列出 0..15，减桶之后高桶号的老行查不到、清不掉。 | 字面金样 `AuditPipelineHorizontalScaleTest`。 | **永不**。减桶只能等最后一批老行过了保留期。 |
| **1.8 写者闸门槽** | 每个写者 64 个槽，TiDB 上按槽号哈希分 64 个分区，一槽一区。<br>建表语句：`game-common/src/main/resources/db/game-route-authority-schema.sql` 的 `writer_slot`<br>登记：`game-data/src/main/java/com/game/data/tools/SqlWriterSlotCatalog.java` 的 `FENCE_SHARDS`<br>核对：`game-common/src/main/java/com/game/common/sql/WriterAuthority.java`；写玩家的事务另核 `route_meta.fence_shards`：`game-common/src/main/java/com/game/common/player/PlayerRouteAuthority.java` 的 `FENCE_SHARDS` | CHECK 和分区子句写在建表语句里，`CREATE TABLE IF NOT EXISTS` 改不了已经建好的表。槽号轮转着取，不按玩家算，不牵涉玩家数据。 | CHECK `slot<64`。<br>启动核对：分区不是按槽号的 64 区、槽不是正好 64 行，都拒绝启动（`WriterSlotPartitionTest`）。 | **重建**：停写，重建这张几千行的表。已经取到上限（一槽一区），以后不用再调。 |
| **1.9 匹配投榜来源片** | 榜侧收 0..1023 号片：`game-rank/src/main/java/com/game/rank/RankStore.java` 的 `MAX_SOURCE_SHARDS`。<br>匹配侧发 64 片，`对局号 % 64`（无符号）；1v1、5v5 和论剑的每个赛季各是一个来源，每片一行：`game-match/src/main/java/com/game/match/global/RatingRankOutbox.java` 的 `SOURCE_SHARDS`、`sourceShard` | 片号在榜侧 `rank_board_shard`、`rank_input_receipt` 的主键里，每片各记一个连续游标，封榜时比对各片游标之和。减片：高片号的来源漏停、漏计。加片：封榜期间新出现的片会建成没停写的来源，停写之后的对局照样进榜。 | 字面金样 `MatchOutboxShardingAndLivenessTest`。 | **永不**。 |
| **1.10 聊天流键** | 世界频道 8 段：`world-v3:<发言人号 % 8>`；私聊：`private:v2:<小号>:<大号>`，两个号按无符号比较。<br>`game-chat/src/main/java/com/game/chat/ChatProperties.java` 的 `WORLD_STREAM_SHARDS`<br>`game-chat/src/main/java/com/game/chat/store/JdbcChatStore.java` 的 `WORLD_STREAMS`、`stream` | 流键写在每条消息行里，读历史时按全部流键各取一段再合并。减段或换键之后，旧键下的历史读不到。 | 字面金样 `ChatSafetyAndModerationTest`（`world-v3:3` 等，2026-12-25 补）。<br>落库记录：段数写进策略原件 `chat-sql-v3`，不一致拒绝启动（`game-chat/src/main/java/com/game/chat/store/ChatPolicy.java`）。 | **重建**：只在清聊天库时改。丢的是聊天历史。 |
| **1.11 主键聚簇属性** | 所有表的主键在 TiDB 上都是聚簇的。建表语句不写关键字，靠建表连接在会话上钉住 `tidb_enable_clustered_index=ON`，不看集群的全局默认。<br>`game-pbmysql/src/main/java/com/game/pbmysql/TidbLayout.java` 的 `CLUSTERED_SESSION_SQL`<br>两个建表入口：`game-pbmysql/src/main/java/com/game/pbmysql/SchemaSync.java`、`game-data/src/main/java/com/game/data/tools/InitializeRouteAuthority.java` | TiDB 不支持聚簇与非聚簇互转。非聚簇主键多一次回表，行按 `_tidb_rowid` 写在末尾，还得另配打散选项。 | 迁移末尾整库核对，有一张非聚簇就报错停下。<br>守卫另核：没有一张表声明非聚簇主键或它的打散选项，手写建表语句里没有 `NONCLUSTERED`。 | **重建**：建新表、搬数据、换名。 |
| **1.12 匹配与组队热表分区** | 64，等于后台分工片数。匹配八张、组队三张在 TiDB 上各按一列哈希分 64 区（主键是字符串的两张用 `KEY` 分区），MySQL 上不分区。<br>`game-common/src/main/java/com/game/common/workshard/WorkShard.java` 的 `SHARDS`、`shardOf`<br>`game-match/src/main/java/com/game/match/global/GlobalMatchStore.java`、`game-match/src/main/java/com/game/match/rating/BattleCompletionStore.java`、`game-match/src/main/java/com/game/match/rating/MatchRatingTables.java`、`game-team/src/main/java/com/game/team/store/TeamTables.java` 的分区声明 | 分区子句写在建表语句里，改不了已经建好的表。分区号还要等于分工片号，各副本的后台扫描才只读自己的分区。分区列同样定死：它必须在主键里。 | 字面金样 `WorkShardTest`（2026-12-25 补）。<br>启动核对：分区方式、列、数与声明不符，迁移以退出码 4 停下，常驻进程拒绝启动。<br>`MatchPartitionedStatementsTest`、`TeamPartitionedStatementsTest`（按玩家的语句只进一个分区）。 | **重建**：上线后只能逐表 `ALTER TABLE … PARTITION BY`，要重写整张表。 |
| **1.13 邮件、帮会、交易按玩家分区的表，以及存成列的片号** | 同一个 64。<br>分区：`game-mail/src/main/java/com/game/mail/MailTables.java`（收件状态、资产指令两张）、`game-guild/src/main/java/com/game/guild/store/GuildTables.java`（资产指令、日计数、客户端请求三张）、`game-trade/src/main/java/com/game/trade/store/TradeTables.java`（资产指令一张），都按 `player_id`。<br>存成列的 `work_shard`，都由 `WorkShard.shardOf` 算，写入点：<br>好友 `game-friend/src/main/java/com/game/friend/store/JdbcFriendStore.java`<br>帮会 `game-guild/src/main/java/com/game/guild/jianghu/GuildJianghuGrudgeService.java`、`game-guild/src/main/java/com/game/guild/store/GuildActivityStore.java`、`game-guild/src/main/java/com/game/guild/store/TrialLaunchAuthority.java`、`game-guild/src/main/java/com/game/guild/war/GuildWarStore.java`<br>邮件 `game-mail/src/main/java/com/game/mail/MailStore.java`<br>交易 `game-trade/src/main/java/com/game/trade/commerce/CommerceStore.java`<br>支付 `game-payment/src/main/java/com/game/payment/store/JdbcPaymentStore.java`<br>商城 `game-mall/src/main/java/com/game/mall/MallOrderStore.java`、`game-mall/src/main/java/com/game/mall/MallNonceStore.java`<br>最终存档 `game-player-store/src/main/java/com/game/player/store/PlayerStore.java` | 分区同 1.12。片号列只有后台扫描读：逐片列出 0..63 去找到期的行。减片之后高片号的老行没人处理，押着的钱和道具就停在那里。用哪个号算片号反而不要紧，算完只存不再重算。 | 同 1.12，另有 `MailPartitionedStatementsTest`、`GuildPartitionedStatementsTest`、`TradePartitionedStatementsTest`。<br>守卫另核：写片号的文件与左边登记的一致，新加一处要登记。 | **重建**。片号列本身是**只加**：加片之后老行不用动。 |

读这张表要记住的两件事：

- **队列表和账本表不一样。** 发件箱会排空，片号算法可以换；流水、收件箱、投榜来源的行要长期按片号读，不能换。
- **64 同时管着四件事**：分工片数、哈希分区数、存成列的片号、Redis 唤醒频道。它们用同一个常量是故意的：分区号等于分工片号，一个副本才只读自己的分区。

## 2. 发号

Java 版不用 C++ 版的双本地 etcd 发号器：永久号由雪花发号再打散，worker 号是 Redis 租约；邮件、榜单两个号源是 SQL 里的一行计数。两版的号互不相通，各在各的库里。

| 参数 | 值与位置 | 为什么定死 | 谁守着 | 真要改得做什么 |
|---|---|---|---|---|
| **2.1 位布局** | `[符号 1][毫秒 41][worker 10][序号 12]`。<br>`game-common/src/main/java/com/game/common/id/Snowflake.java` 的 `WORKER_BITS`、`SEQUENCE_BITS`、`nextId` | 发过的号永久有效。布局一变，新号可能落在已经发过的值上。 | 字面金样 `SnowflakeTest`（`1000 << 22 \| 5 << 12`）。 | **永不**。余量：41 位毫秒约 69 年；同一种号同时至多 1023 个发号进程（匹配、组队从 0 号租起，是 1024 个），每个每毫秒 4096 个。 |
| **2.2 时间纪元** | `1767225600000`（2026-01-01 00:00:00 UTC）。<br>`game-common/src/main/java/com/game/common/id/Snowflake.java` 的 `DEFAULT_EPOCH_MS` | 纪元调晚，以后算出的时间段会与已经发过的重叠。调早只浪费值域。 | 字面金样 `SnowflakeTest`（2026-12-25 补，之前全用这个常量拼期望值）。 | **永不**。 |
| **2.3 打散函数** | 63 位上的 splitmix64 变体：右移 30、27、31，乘数 `0xbf58476d1ce4e5b9`、`0x94d049bb133111eb`，每步截到 63 位。与 C++、Go 的 `MixID` 同一个函数。<br>`game-common/src/main/java/com/game/common/id/Snowflake.java` 的 `mix` | 发出去的号 = `mix(原值)`，是 63 位上的一一映射。换了常量，新的原值会映射到老号已经占用的值上。两个 SQL 号源（2.5）也用它。 | 字面金样 `SnowflakeTest`（14 组，与另外两种语言同一份）。 | **永不**。 |
| **2.5 号源计数行** | `mail_id_sequence`、`rank_id_sequence` 各一行 `next_value`，存的是打散之前的计数。<br>`game-discovery/src/main/java/com/game/discovery/sql/AuthorityIds.java` | 计数只增不减是唯一性的前提。清掉这一行、改小它、或者只恢复它所在的表，旧号会再发一次。 | 领号在事务里锁住这一行再加。<br>字面金样 `MailIdSourceTest`（计数 1 和 1025 各发出哪个号，2026-12-25 补）。 | 没有「改」。从备份恢复之后，先把计数抬到比恢复点之后可能发过的都大。每次领的段长（`BLOCK`）可以随时改。 |

## 3. 账号、名字与支付的键

| 参数 | 值与位置 | 为什么定死 | 谁守着 | 真要改得做什么 |
|---|---|---|---|---|
| **3.1 账号键** | 前缀加平台给的用户标识，按原字节存。<br>`apple_`、`google_`：`game-login/src/main/java/com/game/login/auth/IdTokenProvider.java`<br>`passport_`：`game-login/src/main/java/com/game/login/auth/PassportProvider.java`<br>`qq_`：`game-login/src/main/java/com/game/login/auth/QqProvider.java`<br>`wx_`：`game-login/src/main/java/com/game/login/auth/WeChatProvider.java`、`game-login/src/main/java/com/game/login/auth/WeChatMinigameProvider.java`<br>`dy_`：`game-login/src/main/java/com/game/login/auth/DouyinMinigameProvider.java`<br>注销回执按账号的 SHA-256 存：`game-player-store/src/main/java/com/game/player/store/PlayerStore.java` 的 `accountDigest` | 账号键是 `account` 表的主键，角色、实名、注销回执都挂在它下面。前缀或大小写处理一改，老玩家登录进来就是另一个空账号。微信 App 与微信小游戏共用 `wx_`，同一个 unionid 才认得出是同一个人。 | 字面金样 `ExternalAuthProvidersTest`、`MinigameAndOidcAuthTest`（`wx_u1`、`qq_u1`、`apple_apple-sub-1`、`passport_uuid-1234` 等）。 | **只加**：只能加新前缀，已有的永不改。 |
| **3.2 缺 unionid 时不回落 openid** | 微信、微信小游戏、抖音小游戏、QQ 四处配置的缺省都是要求 unionid。<br>`game-login/src/main/java/com/game/login/LoginAuthProperties.java` 的 `requireUnionId` | openid 每个 App 各不相同。开了回落，同一个人在不同 App 下建出几个账号，合不回来。 | 缺省拒绝登录（`ExternalAuthProvidersTest`）；配成允许回落时启动打警告。 | 开过回落之后建的账号永久按 openid。上线前把各 App 绑到同一个开放平台主体，保持缺省。 |
| **3.3 登录方式名 `auth_type`** | `apple`、`google`：`game-login/src/main/java/com/game/login/auth/IdTokenProvider.java`<br>`passport`：`game-login/src/main/java/com/game/login/auth/PassportProvider.java`<br>`wechat_minigame`：`game-login/src/main/java/com/game/login/auth/WeChatMinigameProvider.java`<br>`douyin_minigame`：`game-login/src/main/java/com/game/login/auth/DouyinMinigameProvider.java`<br>`wechat`、`qq`、`netease`：`game-login/src/main/java/com/game/login/LoginConfiguration.java`<br>`satoken`：`game-login/src/main/java/com/game/login/auth/ExternalAuthProviders.java`<br>`password`、`access_token`：`game-login/src/main/java/com/game/login/auth/LoginAuthenticator.java` | 客户端用这个字符串选登录方式，已发布的包里写死；它同时是指标的 label。这一行两版服务器必须相同。 | 字面金样 `ExternalAuthProvidersTest`（2026-12-25 补）。 | **只加**。 |
| **3.4 名字归一化** | 角色名：NFKC → 去首尾空白 → 小写，`game-player-store/src/main/java/com/game/player/store/PlayerStore.java` 的 `nameKey`<br>帮名：NFKC → 按 Go 的空白集合去首尾 → 逐码点小写，`game-guild/src/main/java/com/game/guild/rules/GuildNames.java` 的 `nameNorm`<br>战队名：去掉全部空白 → 逐码点小写，`game-match/src/main/java/com/game/match/tournament/TournamentRules.java` 的 `normalizeSquadName` | 归一化结果是角色名、帮名、赛季内战队名的唯一键，改名保护期的名单也按它存。公式一改，同一个名字算出另一个键：重名漏判。 | 字面金样 `PlayerStoreTest`、`GuildNamesTest`、`TournamentRulesTest`。 | **永不**。升级 JDK 大版本之前先跑这几条：Unicode 表更新也算改公式。 |
| **3.5 支付派生键**（C++ 版总表缺这一行） | 付款行主键：渠道交易号的 SHA-256 前 16 字节<br>未成年人消费主体键：`spender\|` 加实名标识，同样取前 16 字节<br>退款单号：`rf` 加 `refund\|渠道名\|交易号` 的 SHA-256 前 15 字节；渠道名是 `game-payment/src/main/java/com/game/payment/channel/ChannelTypes.java` 的 `NAME_*`<br>商户单号：商城订单号去掉连字符<br>`game-payment/src/main/java/com/game/payment/store/PaymentKeys.java`<br>给 Google 的账号标识：`account:` 加玩家号的 SHA-256，`game-payment/src/main/java/com/game/payment/channel/GoogleChannel.java` 的 `accountRef` | 付款行主键一改，同一笔渠道交易换副本重试时认不出来，会入账两次。退款单号是渠道的退款幂等键，改了会对同一笔付款再退一次。消费主体键一改，当月额度从零重算。 | 字面金样 `PaymentServiceAndStoreTest`（三个派生键，2026-12-25 补，期望值与 Go 版相同；之前只断言「前缀对、两次相等」）、`PaymentChannelsAndMallHttpTest`（给 Google 的标识，同日补）。 | **永不**。 |

## 4. 部署参数与数据库设置

| 参数 | 值 | 为什么定死 | 谁守着 | 真要改得做什么 |
|---|---|---|---|---|
| **4.6 部署命名空间** | 环境变量 `GAME_NAMESPACE`，缺省 `game`；小写字母开头，只含小写字母与数字，最长 28 个字符。<br>`game-common/src/main/java/com/game/common/GameNamespace.java` | 库名、Redis 键前缀、Kafka topic 与消费组、SQL 账号名都由它派生。换一个值等于换一套空环境。 | 字面金样 `GameNamespaceTest`。<br>启动核对：命名空间与连上的库名不一致就拒绝启动。 | **重建**：停服改库名，Redis 与 Kafka 从空的开始。 |
| **4.7 TiDB `tidb_enable_check_constraint`** | ON，建表之前打开。<br>打开它的地方：`deploy/compose/tidb/init.sh`、`deploy/compose/tidb/it-init.sh`、`deploy/helm/game-infra/templates/tidb.yaml`；自管 TiDB 按 `docs/ops/kubernetes.md` 的建库步骤<br>核对：`game-pbmysql/src/main/java/com/game/pbmysql/TidbLayout.java` 的 `requireClusterSettings`，两个建表入口 `game-pbmysql/src/main/java/com/game/pbmysql/SchemaSync.java`、`game-data/src/main/java/com/game/data/tools/InitializeRouteAuthority.java` 都先调它 | TiDB 缺省不执行 CHECK，建表语句里的约束会被悄悄忽略；建完表才打开不一定补得上。闸门槽号、商城金额平衡都靠它。 | 两个建表入口先查，没开就一张表都不建（`SchemaMigrationTest`）。 | 开了不要再关。 |
| **4.8 TiDB `new_collations_enabled_on_first_bootstrap`** | 保持缺省的 `true`。<br>核对：同上，`game-pbmysql/src/main/java/com/game/pbmysql/TidbLayout.java` | 只在集群首次初始化时生效。关着的话全部排序规则都按字节比，商品标题搜索就分大小写了。 | 同 4.7，按实际比较结果核，不信配置值。 | 重建集群。 |
| **4.9 键列的排序规则**（C++ 版不在总表里） | 字符串键列一律 `utf8mb4_0900_bin`：按码点比，尾部空格算数。<br>`game-pbmysql/src/main/java/com/game/pbmysql/TableSchema.java` 的 `KEY_STRING_COLLATION` | 唯一键按它判重。换成更宽松的规则，原来算两个键的值会变成同一个，唯一键建不回去。 | 字面金样 `CreateTableSqlTest`。<br>启动核对：线上键列的规则不同就拒绝，迁移以退出码 4 停下。 | **重建**。 |

## 5. 已有规则，这里只引用

- **proto 字段号、枚举值**：上线后不复用。存档相关的消息另有只追加的台账（`docs/porting/player-state-schema-ledger-20261106.md`），`deploy/ci/compat-check.sh` 在 CI 里核对。
- **消息号、事件号、客户端可见 proto**：由 C++ 仓同步而来，破坏性改动要写进 `contract/accepted-breaks.tsv` 才放行。
- **tip 码、配置表 ID 与位图 bit**：C++ 仓的规则（`AGENTS.md` §4、§13），Java 版只消费同步来的数据。
- **数据库里的 proto 二进制**（存档、收件箱指令、审计行）：同第一条，字段号就是它们的格式。

## 6. 判过、不算单向门的

| 项 | 位置 | 为什么不算 |
|---|---|---|
| 赛事计数片 64 | `game-match/src/main/java/com/game/match/feature/MatchFeatureTables.java` 的 `TOURNAMENT_TALLY_SHARDS` | 读的时候把全部片加起来，不按人重算。赛季进行中只许加不许减（减掉的片里的计数就丢了），换季随便改。 |
| 只当锁用的行号：赛事闸条 256、成交市场锁 | 同上的 `TOURNAMENT_GATE_STRIPES`；`game-trade/src/main/java/com/game/trade/commerce/CommerceMatching.java` | 行里没有业务数据。但新旧两版同时跑时锁的不是同一行，要停着换。 |
| 资产唤醒频道 `player_id % 64` | `game-scene/src/main/java/com/game/scene/asset/AssetWakePublisher.java`、`game-discovery/src/main/java/com/game/discovery/asset/AssetOpWakeSubscriber.java` | Redis 发布订阅，不落盘；唤醒只是提示，丢了行照常按退避重投，只慢不错。 |
| Kafka 分区数：流水 6、快照 3、对局结果 3 | `game-audit/src/main/java/com/game/audit/AuditTopics.java`、`game-audit/src/main/java/com/game/audit/BattleResultTopics.java` | 不能原地改（同一个键会换分区、顺序断开），但有换代机制：topic 名带代次，新建一代。 |
| Redis 短暂态分桶：防沉迷账本 16、观战索引 16 | `game-login/src/main/java/com/game/login/compliance/NppaRedisKeys.java`、`game-match/src/main/java/com/game/match/spectate/RankedSpectateIndex.java` | 不进持久数据，但要挑时候：防沉迷账本按连接身份落片，要在登录会话全部排空时改；观战索引的旧成员要等按分数的定期清理摘掉。 |
| TiDB 预切的切点与 `merge_option=deny` | `game-pbmysql/src/main/java/com/game/pbmysql/TidbLayout.java` 的 `place` | 只影响写入分散，不参与寻址，重跑迁移就能再切。 |
| 场景实体号、频道场景号 | `game-scene/src/main/java/com/game/scene/SceneNode.java`、`game-scene-manager/src/main/java/com/game/scenemanager/SceneIdAllocator.java` | 只在运行期有效。存档里存的是场景配置号。场景实体号的 worker 是按区分配的，所以**绝不能**拿它当永久号；物品、流水、邮件请求用另一个全服租约。 |
| 聊天原件保留天数 30 | `game-chat/src/main/java/com/game/chat/ChatProperties.java` 的 `ORIGINAL_RETENTION_DAYS` | 可改，但要三处一起：常量、策略原件、表上的 TTL。 |
| 微信小游戏会话密钥的封存密钥 | `game-payment/src/main/java/com/game/payment/channel/WechatMinigameChannel.java` 的 `sealKey` | 由 AppSecret 派生，封的是下单意图里的 `session_key`，玩家下次登录它就换了。换 AppSecret 只影响还没结束的单：主动查单解不开，等平台推送。 |
| 请求摘要：收件箱内容、交易请求键、最终存档等 | `game-inbox/src/main/java/com/game/inbox/rules/InboxRules.java`、`game-trade/src/main/java/com/game/trade/commerce/CommerceEngine.java`、`game-player-store/src/main/java/com/game/player/store/PlayerStore.java` 的 `finalSaveDigest` | 只在重试窗口里比对「同一个请求号，内容是不是同一份」。换算法之前把未决的请求排空，否则重试会被当成冲突拒绝（宁可拒绝，不会重复入账）。 |

## 7. 漏洞分析

整理这张表时查出、当天就改掉的：

1. **TiDB 上的 CHECK 约束全部没生效**（4.7）。建表语句里有二十多条，TiDB 缺省不执行，也没有任何地方打开开关或核对。闸门槽号能插到 64 以上，商城金额不平也写得进去。现在建表前先查开关，compose 与 helm 都在建库时打开。
2. **永久号低 12 位几乎恒为 0**（2.3，2026-12-24 改）。原来直接发雪花号：平时一毫秒发不到一个号，序号位恒为 0，`号 % 64` 就恒为 0，64 个分工片、64 个哈希分区都只用到第 0 个；主键也全写在末尾。现在发出去之前先打散。
3. **支付派生键没有字面金样**（3.5）。原来的单测只断言退款单号前缀对、两次算出来相等，把公式整个换掉它照样通过。
4. **分工片数、发号纪元、聊天流键、登录方式名没有字面金样**。单测都引用被测常量拼期望值。
5. **合区围栏**。每个区 64 行，写玩家的事务要把本区这 64 行全部加锁。TiDB 没有真正的共享行锁，结果是同一个区的写入一笔一笔排队；启动核对还要扫整张 `player` 表，人一多服务就起不来。而且没有任何流程会关上这道围栏：不停服合服只改一行映射，不需要它。已整个删除，C++ 版 10 月 30 日也删了；理由见 [不停服合服](./live-zone-merge.md)。

**两级分片的规则。** 同一个号上叠两级分片时，第二级不能直接取模：第一级已经按低位分过，同一片里的号低位相同，第二级就只会用到其中几片。第二级要先打散，或者换一个无关的哈希。Java 版现在没有嵌套：全部数据在一个逻辑库，`分区号 = 分工片号` 是同一级、故意对齐的。以后再加一级时要按这条核。

**worker 号靠 Redis 租约。** 两个进程拿到同一个 worker 就会发出相同的号。租约过期、续期滞后、被别人占用时发号器都停发；剩下的口子是 Redis 自己丢数据（内存淘汰、没落盘就重启），所以 Redis 必须 `noeviction` 且持久化，见 `docs/ops/kubernetes.md` 第 3 节。

## 8. 变更记录

- 2026-12-25 第一版。

## 9. 执行步骤：谁跑、什么时候跑、红了怎么办

| 检查 | 谁跑 | 什么时候 | 红了怎么办 |
|---|---|---|---|
| 静态守卫 `LaunchIrreversibleParametersTest`（`game-robot`） | CI 的「构建与单测」；Gemini 提交前跑一次 | 每次推 `main`、每个 PR | 输出点名是哪一行、哪个文件。**上线前**：代码、总表那一行、金样、守卫里的登记四处一起改。**上线后**：先看那一行的「真要改得做什么」，写「永不」的把改动撤回。 |
| 各行点名的字面金样 | 同上 | 同上 | 保留首错原文交回写代码的一方。不许只改金样里的字面值让它变绿：字面值要和总表那一行一起改，而且只在上线前。 |
| 启动核对与迁移 | 部署时自动执行 | 每次部署 | 退出码 4 是要人处理的结构不符，照 [数据库迁移](./db-migrations.md) 处理；上线前就是清库重建。 |

只跑这些用例：

```bash
./mvnw -B -ntp -pl game-robot -am -Dtest=LaunchIrreversibleParametersTest -Dsurefire.failIfNoSpecifiedTests=false test
./mvnw -B -ntp -pl game-common,game-player-store,game-data,game-chat,game-login,game-guild,game-match,game-team,game-mail,game-trade,game-payment,game-pbmysql -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest='InboxShardsTest,SnowflakeTest,WorkShardTest,WriterSlotPartitionTest,GameNamespaceTest,AuditOutboxForwarderTest,PlayerStoreTest,AuditPipelineHorizontalScaleTest,ChatSafetyAndModerationTest,ExternalAuthProvidersTest,MinigameAndOidcAuthTest,GuildNamesTest,TournamentRulesTest,*PartitionedStatementsTest,MailIdSourceTest,PaymentServiceAndStoreTest,PaymentChannelsAndMallHttpTest,SchemaMigrationTest,CreateTableSqlTest' test
```

**以后新增一个分片常量、哈希函数或派生键时**，只要它的结果写进主键、索引、对外的号，或者交给了第三方：

1. 在本表加一行，五栏写全。
2. 在守卫里照源码原文加它的登记，值写死在原文里；字面金样也登记一条。总表有这一行而守卫没有登记，守卫会红。
3. 配一条字面金样：期望值用别的语言独立算，不引用被测常量。
4. 按 §7 的规则核它有没有嵌在另一级分片里面。

**守卫挡不住的。**

- 它只看文本。值没变但含义变了（例如换掉一个同名函数的实现），要靠字面金样。
- 它不知道库里实际存的是什么，那是启动核对的事。
- 没登记的单向门它不知道（写片号的地方和分区声明除外，这两样是全仓扫的）。漏了的话两处都没有，守卫不会红。
- 两级分片相不相关要按语义判断，它不核。

## 10. 与 C++ 版的关系

两版各有各的库，常量不必相同。**必须相同的只有客户端契约里的几项**：登录方式名（3.3）、proto 字段号、消息号、tip 码。打散函数、收件箱分片、支付派生键两版恰好用同一个公式，便于互相对金样，但没有一处依赖它们相同。

C++ 版有、Java 版没有的编号：

- **1.1～1.4（存档库数、存档库编号、目录片、路由行分片）与 4.1～4.5（对应的部署参数）**：Java 版的存档、目录都在同一个逻辑库里，由 TiDB 自己按主键切 Region，没有分库，也就没有分库的分母。
- **2.4（发号地域码）**：Java 版按单地域部署，worker 号靠租约。以后要多地域，得先给位布局里腾出地域位，那是一次改 2.1，只能在上线前做。

## 11. 步骤分析

1. **先盘点。** 按 §0 的三条后果逐个模块找候选，不按注释里有没有「上线后不能改」来收：注释没写的（支付派生键、登录方式名）可能才是真的改不了。
2. **再分档。** 分档决定「真要改得做什么」那一栏，也决定守卫要钉多死。
3. **核守卫。** 逐条看有没有字面金样、CHECK、启动核对、落库记录。§7 前四条就是这一步查出来的。
4. **补金样。** 期望值用 Python 独立算；Go 版有同一公式的，再与 Go 的金样对一遍。
5. **写表，加静态守卫。** 守卫以表为输入，所以放在表之后。

## 12. 设计分析

**三样东西，各管一件事。** 总表管「为什么定死、真要改得做什么」，这两栏只能写成文字；字面金样管「值和算法在运行时没变」，能核函数的实际输出；静态守卫管「表和代码对得上，而且金样本身还在」，还能核 SQL、部署脚本这些没有单测的文件。

**守卫怎么钉值。** 每条登记是（行号、文件、次数、源码原文），值就写在原文里。比对前两边都去掉空白，所以缩进、换行、空格怎么排都不误报；不用正则，登记和源码一眼就能对上。数次数而不是只看「出现过」：同一个文件里多出一处也算改动；次数 0 表示不许出现。写法变了就照新写法改登记，但不能把值从原文里拿掉。

**表和登记怎么互相覆盖。** 用行号做连接键：表的每一行都要有登记，每条登记的行号表里都要有，登记的文件要写在表的那一行里。只改表或只改登记都会红。金样断言本身也登记：把红的金样删掉、或者把期望值改成新算出来的，是最省事的「修绿」，这两种都会红。

**两样东西不靠登记、直接扫全仓**：谁在用 `WorkShard.shardOf` 写片号、谁声明了哈希分区。这两样新加一处的概率最大，只钉已知的几个文件挡不住新加的。

**为什么是 JUnit 用例而不是单独的脚本。** 仓库没有 Python 工具链，已有的仓库扫描（告警名、迁移次序、热尾索引）都是 `game-robot` 里的单测，跟着 `mvnw verify` 跑，不用另接流程。

## 13. 思想分析

1. **判单向门看后果，不看注释怎么写。**
2. **单向门要有字面值的守卫。** 用被测常量拼期望值的单测，常量一改它跟着改，等于没守。
3. **改一个单向门要四处一起动**：代码、总表那一行、金样、守卫登记。任何一处单独改都应该红，「忘了同步」在提交时就暴露，不靠人记。
4. **上线后要停写才能改的值，上线前就取到够用的上限。** 闸门槽一槽一区、热表 64 区都是这样定的：「到时候再调」在上线后等于一次停写重建。
5. **写在建表语句里的约束，要核它真的在执行。** §7 第 1 条就是约束写了、库里没有。

## 14. 没有采纳的做法

| 做法 | 为什么不采纳 |
|---|---|
| 只靠字面金样，不加静态守卫 | 部署脚本和 SQL 里的值没有单测能钉；金样被删掉时没有东西会红。 |
| 把单向门常量收拢进一个共享类 | 值跟着各自的算法走才看得懂；收拢之后还是要有人写「为什么定死」。 |
| 给常量加注解，由守卫收集 | 注解被连同值一起删掉时，守卫只看到少了一个，不知道该有几个，还是要一份中心登记。 |
| 直接复用 C++ 仓的 Python 守卫 | 它的登记表是 C++ 仓的文件；两仓各自提交，跨仓跑检查会互相卡住。 |
| 给会话号、场景实体号也登记 | 它们不落盘。登记多了，真正改不了的反而不显眼。 |
