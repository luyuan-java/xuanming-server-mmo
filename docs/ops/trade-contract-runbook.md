# 交易合同转人工与资产指令卡死处置手册

交易把双方的东西先扣进合同，再发给对方。中间出了程序不敢自己下结论的事，合同就停下来等人，叫「转人工」：扣下的东西还在合同里，不会自己发出去，也不会自己退。

权威手册是 C++/Go 仓 `docs/ops/trade-commerce-quarantine-runbook.md`。合同为什么会转人工、每个动作的含义与拒绝条件、官方订单怎么和商城一起收尾、违约与误清信用怎么核实，两版规则一致，都看那一份（§2～§4）。
本文只写 Java 版的告警、查询、入口与差别。2026-12-25 写成，没有在任何环境演练过；代码行为变了，回来改这里。

## 1. 告警怎么读

规则在 `deploy/k8s/game-service-alerts.yaml`，日志都在 game-trade。

| 告警 | 意思 | 先做什么 |
|---|---|---|
| `GameTradeContractQuarantined` | 有合同转了人工 | 日志 `contract quarantined for manual handling` 或 `market counterparty quarantined and taken off the book` 有合同号；第 3 节取证，第 4 节处置 |
| `GameTradeContractBlockedByRole` | 有合同停着：参与的角色正挂着角色寄售，或人民币寄售的卖家换过主人 | 3.3 |
| `GameTradeContractsRetrying` | 推进一直出现暂时失败 | 日志 `contract step failed class=retry` 看原因，多半是库、发号或商城不通；修好以后自己恢复 |
| `GameTradeMatchingFailing` | 集市撮合一直失败 | 日志 `order matching failed`。类别是 `role_conflict` 时，最优价上那张对手单的角色正被寄售冻结，冻结解除就好 |
| `GameTradeContractsLagging` | 每一轮都推不完 | 查库的延迟、副本数，看上面那条 Retrying 有没有同时响 |
| `GameTradeAssetOpUnknown` | 场景服答不出一条扣发到底做没做 | 不会自己好。先查场景服的验签密钥与玩家库有没有回过档，再按第 5 节终结 |
| `GameTradeAssetOutcomeFlip` | 同一条扣发先后得到两个相反的结局 | 停手，保留现场，交给程序。不要终结 |
| `GameTradeAssetOpPartial` | 只扣到或只发到一部分 | 合同已转人工，用 `partial` |
| `GameTradeAssetPayloadBroken` | 有解不开的指令，不会投递 | 按日志里的指令号查行，交给程序 |
| `GameTradeAssetOpStuck` | 最老一条扣发挂了一天以上 | 玩家一直不上线就会这样，不用管；同时有 `GameTradeAssetOpUnknown` 才按第 5 节 |
| `GameTradeAssetWakeShardsUnsubscribed` | 玩家上线后，扣发要等定时重投才动 | 只是慢，不会丢。查 game-trade 到 Redis 的连接 |
| `GameTradeAssetAbandoned` | 建了半年还没扣到的托管自动放弃了 | 不用做，玩家没有损失 |
| `GameTradeSellerCreditClearedSurge` | 一小时里大批卖家的信用被清 0 | 第 6 节 |

## 2. 不要做的事

- **不要改 `trade_commerce`、`trade_asset_op` 两张表。** 版本号、加锁次序、每名玩家的指令序号、「同一条补偿只发一次」都靠程序自己的写路径保证，手改一处就会重复发货或者再也推不动。
- **不要终结转人工合同名下还没结局的扣款。** 转人工时已经把它的截止提前，程序会用同一个序号改发「作废」，等它给出结论。
- **不要拿流水当证据。** 流水里有，只说明多半做过；流水里没有，证明不了从没做过。只认玩家已经存盘的账本，工具会自己读。
- **维护排空期间不要跑终结工具。**

## 3. 取证

用只读账号。所有表都在同一个库（库名就是部署命名空间，缺省 `game`）。

### 3.1 有哪些转人工的合同

后台 `GET /gm/ops/trade/contracts`，或者：

```sql
SELECT commerce_id, kind, status, seller_player_id, buyer_player_id, parent_id, counterparty_id,
       unit_price, quantity, filled_quantity, currency_type, expires_ms, updated_ms, version
FROM trade_commerce
WHERE status = 10
ORDER BY updated_ms;
```

`kind`：1 官方商城，2 当面交易，3 寄售，4 集市单（`side = 0` 是成交子单，`parent_id` 是买单，`counterparty_id` 是卖单），5 拍品，6 人民币寄售，7 求书单，100 出价。`updated_ms` 约等于转人工的时刻。

### 3.2 一张合同的东西现在在哪

后台 `GET /gm/ops/trade/contracts/{合同号}`：每条扣发的现状、两方角色现在归谁、关联的出价、每个动作现在能不能做。库里对应的是：

```sql
SELECT op_id, player_id, stream, seq, status, attempts, last_outcome, last_reason,
       deadline_ms, next_attempt_ms, resolved_by, business_consumed
FROM trade_asset_op
WHERE ref_kind = 2 AND ref_id = ?   -- 合同号
ORDER BY op_id;
```

`stream` 3 是扣、4 是发；`status` 1 未决、2 做成、3 被拒、4 作废、5 只做了一部分、6 放弃。组合起来怎么判断东西在谁手里，见权威手册 §3.2 的表。

### 3.3 停在「角色被冻结」

日志 `contract blocked by a party role` 有合同号，查出两方角色之后：

```sql
SELECT player_id, owner_revision, trade_listing_id FROM player WHERE player_id IN (?, ?);
```

- `trade_listing_id` 不是 0：角色正挂着角色寄售。寄售一结束，合同最多再等约 5 分钟自己继续，不用处理。
- 是 0、合同是人民币寄售（`kind = 6`）：角色换了主人，或冻结对不上。还没上架的，建单满 15 分钟自动撤掉；已经上架的牵着商城的订单，程序不会自己转人工，一直停着就和商城那张寄售单一起查。
- 是 0、别的合同：再等一轮复查；一直这样就把日志里的原因交给程序。

Java 版的角色和交易在同一个库里，没有 C++/Go 版的「目录投票」，所以没有 `prepare_token` 这一种情形。换主、删角在下一次推进时当场转人工（原因 `owner_changed`）。

## 4. 处置转人工的合同

### 4.1 开入口

缺省关着。K8s：环境文件里给 trade 写下面两项，跑 `deploy secrets`（密钥自动生成），再 `platform-up`，完整步骤见 [kubernetes.md](kubernetes.md) 第 4 节「运营后台」。

```yaml
GAME_TRADE_MANUAL_RESOLUTION_ENABLED: "true"
GAME_TRADE_MANUAL_RESOLUTION_ENVIRONMENT: prod
```

环境名就是后面每次处置都要填的 `expectTarget`，用来挡住「连错环境」。启动日志里出现 `trade manual resolution stays closed` 说明密钥、环境名或交易开关缺一样，入口仍关着。处置完把开关写回 `"false"`。

`GAME_TRADE_MANUAL_ALLOW_UNAPPROVED` 只给本机开发用，正式环境打开它，服务拒绝启动。

### 4.2 步骤

入口只有运营后台，没有 C++/Go 版的 `commercefix` 命令行。两个人：发起人是 `gm_operator`，批准人是 `gm_approver`。

1. 发起人看 `GET /gm/ops/trade/contracts/{合同号}`，记下版本。还有没结局的扣发就等；等不到的先按第 5 节终结。
2. 发起人 `POST /gm/ops/drafts`，`target` 填 `trade`，`command` 填 `ResolveManualContract`，`reason` 写工单号与核对结论。后台先演练一遍，做不了就不建申请。

   ```json
   {
     "clientRequestId": "7f0c2a9e-3d0b-4f0a-9c55-2f6f0a1b7c11",
     "target": "trade",
     "command": "ResolveManualContract",
     "reason": "ticket-1234: 买家没收到，卖家的货还在托管里",
     "body": {"commerceId": "90071992547409931", "action": "refund", "expectVersion": "7", "expectTarget": "prod"}
   }
   ```

3. 批准人 `POST /gm/ops/commands/{编号}/preview` 按现在的合同再演练一遍，看新增的、作废的、改投的各是哪几条，然后 `POST /gm/commands/{编号}/approve`。
4. 发起人 `POST /gm/ops/commands/{编号}/send`。答复丢了、或交易服回 503「提交结果不明」，申请会停在 UNKNOWN：**用原申请再 send 一次**，交易服按批准号认得出来，做过了只回当时的记录，不会再加一条。
5. 用 3.2 的查询确认新的扣发已经做成、合同已经结案。

合同在这期间又动过，会回「版本变了」，从第 1 步重来。

### 4.3 用哪个动作

| 情形 | `action` | 另外要填 |
|---|---|---|
| 停下来的原因已经没了（数据修好、扣发已终结、拍品已结算） | `resume` | — |
| 最后那次发放没到账 | `reissue` | — |
| 什么都还没发出去，全部退回 | `refund` | — |
| 只扣到或只发到一部分 | `partial` | `parts`：每条 `"<腿名>=<缺口>"`，缺口写 `instance:<唯一编号>`、`pet` 或 `currency:<类型>`，逗号分隔；一次给全 |
| 角色换了主人或已经删掉 | `redirect` | `party`：`seller` 或 `buyer`；`toPlayerId`：原账号名下接手的角色 |
| 有出价的拍品成交不了 | `void-auction` | `linkedCommerceId`、`linkedVersion`：引用的那份出价与它的版本 |
| 官方商城订单，扣不回也补不了 | `close-as-is` | — |
| 核实了卖家欺诈、违约 | `seller-violation` | —（合同不用转人工） |
| 上一条登记错了 | `seller-violation-revoke` | — |
| 卖家信用被误清 | `seller-credit-restore` | `linkedVersion`：看到的清 0 次数 |

每个动作都要填 `commerceId`、`action`、`expectVersion`、`expectTarget`。人民币寄售不能 `refund`，要和商城的寄售人工单一起处理。

官方商城订单处理完合同，还要到后台的商城人工单收尾（`RETRY_DELIVERY` 或 `RETRY_REVERSAL`），次序与对应关系见权威手册 §4.2。

### 4.4 与 C++/Go 版的差别

- 求书单退书没到账，`reissue` 能补发退书的那一条。Go 版的代码没收这一种（它的手册写着能补）。
- 改合同与问答复之间断线时，Java 回 503 并要求用原申请重试；Go 回「重试」，那在契约里是「没写」的意思。

## 5. 终结卡死的扣发

只处理一种：场景服反复答「不知道」，程序永远收不了口。离线、背包满、在战斗里，这些程序自己会等到。

工具在发布镜像里，另起一个同镜像的临时 Pod 跑，不要进服务 Pod（两个 JVM 会共用一份内存上限）。临时 Pod 怎么起、库账号怎么给，见 [kubernetes.md](kubernetes.md) 9.1 节；它不连 Redis，也不连场景服。

```bash
java -cp /app/app.jar com.game.trade.commerce.TradeAssetOpFixMain list
```

```bash
java -cp /app/app.jar com.game.trade.commerce.TradeAssetOpFixMain resolve -op 7001 -as applied -operator zhang -reason ticket-12 -confirm 7001
```

`list` 列出挂了一小时以上的扣发，带着账本给出的证据。`resolve` 不带 `-txlog-checked` 时只打印核对清单，核对完带上它再跑一次才写。

| 账本给出的证据 | 能判成 |
|---|---|
| `applied`：记着全额做过，收据就是这一条 | 只能 `applied` |
| `rejected`：记着被拒，收据就是这一条 | 只能 `aborted` |
| `never_applied`：现在没有场景服持有这名玩家，账本没见过它，半小时内也不可能还有投递在路上 | 只能 `aborted`。工具会先等一分钟再把行与账本各读一遍 |
| `partial`、`none` | 都不能。逐件核对，交给程序 |

| 退出码 | 意思 |
|---|---|
| 0 | 做完了 |
| 1 | 出错，包括账本读不到。稍后重跑；输出里写着 `finalized=unknown` 时可能已经写进去了，重跑会看到现状 |
| 2 | 参数、前置或证据不满足 |
| 3 | 这期间行被处理或被领走，什么都没改；重新 `list` |

判完之后合同下一拍就继续：`applied` 照常往下走；`aborted` 与场景服拒绝一样，把已经扣下的还给原主。

比 Go 工具多做一件事：判 `applied` 时，把收据里的扣下来的原件一起写回指令行。扣走的是具体一件装备或一只宝宝时，合同要凭原件才能转交；Go 不写，合同随后会再转一次人工。

前置：在 K8s 上要先有「人工修复专用」的库账号，没有它工具连不上库。

## 6. 卖家信用

- **成批清 0。** 没见过的设备出现在没去过的网段才会清。日志 `seller credit cleared, unfamiliar device on an unfamiliar network` 有卖家号。先对时间：客户端有没有改设备标识的取法、gate 前面的入口有没有改动、运营商有没有公告改地址段。判断与补救见权威手册 §3.4。
- **来源地址从哪来。** 玩家直连 gate 时取连接的地址；gate 前面有代理时，取代理写在 `X-Forwarded-For` 最后一段的地址。代理没写这个头，来源就是空的，不登记也不会清；代理用公网地址连 gate，会把代理自己当成所有人的来源。改入口时两样都要看。
- **登记违约、撤销、补回误清**都从合同发起，动作见 4.3，核实要求见权威手册 §4.2。
