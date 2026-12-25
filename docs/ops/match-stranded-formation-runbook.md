# 滞留成局人工处置手册

一局打到截止还没有终局，匹配服会自己取证、自己作废，不需要人。只有一种局程序不敢下结论：成局行、建房原件、终局围栏三者对不上，或者能力证据不全。自动作废可能把一局已经打完的对局判没，所以它停在那里等人，成员的票一直占着，谁都开不了下一局。这种局叫「滞留成局」。

权威手册是 C++/Go 仓 `docs/ops/match-formation-manual-abort-runbook.md`，放行条件两版一致。本文只写 Java 版的告警、入口、原因码与差别。2026-12-25 写成，代码还没编译、没测试，也没有在任何环境演练过；代码行为变了，回来改这里。

代码：判据在 `StrandedCase` 与 `FormationOriginal`，写入在 `GlobalMatchStore.resolveStranded`，准入在 `StrandedFormationOps`。

## 1. 告警怎么读

规则在 `deploy/k8s/match-alerts.yaml`，日志都在 game-match。

| 告警 | 意思 | 先做什么 |
|---|---|---|
| `MatchExpiredFormationStranded` | 有局的形状不合格，到期恢复永远不会选它 | 按第 4 节查出来处置 |
| `MatchDeadlineAbortOverdue` | 有局过了截止 14 分钟还没有终局 | 先看 `game_match_deadline_abort_overdue_oldest_seconds`。一直在涨、局数也多，是恢复跟不上：加 game-match 副本、查匹配库的延迟。只有几局不动，才是滞留成局 |
| `MatchTerminalOriginalMismatch` | 到期恢复或战斗服提交时，发现原件与成局对不上 | 日志 `battle can never reach a terminal outcome automatically: battle=…` 有局号，按第 4 节处置 |

## 2. 作废以后会怎样

- 这一局全员白打：不计评分，不发结算，票放开，马上能重新匹配。
- 每名成员收到一份「作废」结算，场景服据此解冻；带进去的道具与战书的钱照自动作废一样退。
- 论剑的局留一行「已作废」的战果，问道赛的对局退回可重开，帮会历练按没打成收尾。这些和自动作废走的是同一段代码，不用另外处理。
- 战斗服之后再提交这一局，会读到作废并收尾。原件里的开局号或执行实例和成局对不上时（`operation_mismatch`、`target_instance_mismatch`、`target_instance_missing`、`operation_missing`），战斗服的提交仍会被拒，它按自己的重放期限删房，这段时间的滞留房间告警是正常的。

## 3. 不要做的事

- **不要改表。** `match_global_formation`、`match_global_ticket`、`match_battle_completion`、`match_manual_resolution` 任何一张都不要手改。只放票不写终局，战斗服晚到的结果会把已经开了下一局的人再结算一次。
- **不要拿它催自动路径。** 原件合格的局回 `auto_recoverable`，等就行，最多到截止后 14 分钟。
- **`expectTarget` 按工单填，不要照抄查询结果里的 `target`。** 照抄就查不出连错了环境。

## 4. 处置

### 4.1 开入口

缺省关着。K8s 环境文件里写两项，跑 `deploy secrets`（两把密钥自动生成），再 `platform-up`：

```yaml
services:
  game-match:
    env:
      GAME_MATCH_MANUAL_RESOLUTION_ENVIRONMENT: prod   # 就是处置时要填的 expectTarget，每个环境不同
  game-gm-admin:
    env:
      GAME_GM_MATCHOPSENABLED: "true"
```

环境名是 1 到 64 个字母、数字或 `.` `_` `-`。启动日志里出现 `manual resolution stays closed` 说明环境名或密钥只配对了一样，入口仍关着。处置完把环境名去掉，再滚动一次。

`GAME_MATCH_MANUAL_RESOLUTION_ALLOW_UNAPPROVED` 只给本机开发用，正式环境打开它，服务拒绝启动。

### 4.2 步骤

入口只有运营后台，没有 C++/Go 版的 `formationfix` 命令行。两个人：发起人是 `gm_operator`，批准人是 `gm_approver`。

1. 列出：`GET /gm/ops/match/formations?afterBattleId=0&limit=50`。按局号翻页，`nextBattleId` 填进下一页的 `afterBattleId`，是 0 就到头了。列表里也有等自动恢复的局；`refusal` 为空的才能作废。
2. 看这一局：`GET /gm/ops/match/formations/{局号}`。看 `formationClass`、`failedCheck` 与每名成员的票，记下 `digest`。
3. 另查战斗服日志里这个局号。终局提交一直被拒，说明这一局打完了、只是对不上，把 `failedCheck` 交给程序查原因。它不影响能不能作废，但工单里要写明。
4. 发起人 `POST /gm/ops/drafts`。后台先演练一遍，过不去就不建申请。

   ```json
   {
     "clientRequestId": "5a0f6f0e-6d5c-4f51-9d5d-2b7b0c1f9e21",
     "target": "match",
     "command": "ResolveStrandedFormation",
     "reason": "ticket-88: 原件的截止与成局不符，战斗服已删房",
     "body": {"battleId": "90071992547409931", "expectDigest": "<第 2 步的 digest>", "expectTarget": "prod"}
   }
   ```

5. 批准人 `POST /gm/ops/commands/{编号}/preview` 再演练一遍，看还是不是这一局、还能不能作废，然后 `POST /gm/commands/{编号}/approve`。
6. 发起人 `POST /gm/ops/commands/{编号}/send`。答复里 `auditLine` 以 `executed=true` 结尾就是做完了，把这一行贴进工单。
7. 再查一次这一局，`verdict` 是 `RESOLVED`。告警下一分钟回落。

**答复丢了、申请停在 UNKNOWN 时不能重发**：作废过的局再来一次只会答「已有终局」，分不清是不是自己做的。先做第 7 步，已经是 `RESOLVED` 就结束；还是能作废，就重新起草。

### 4.3 答复里的结论

答复里写的是全名（`STRANDED_FORMATION_VERDICT_ELIGIBLE`、`STRANDED_FORMATION_CLASS_SHAPE_INVALID` 这样），下面只写最后一段。

| `verdict` | 意思 | 下一步 |
|---|---|---|
| `ELIGIBLE` | 查询与演练：可以作废。执行：已经作废 | — |
| `REFUSED` | 不能作废，原因在 `refusal` | 按 4.4 |
| `CHANGED` | 查过之后这一局变过 | 重新从第 2 步来 |
| `RESOLVED` | 已经有终局了 | 不用做 |
| `NOT_FOUND` | 没有这一局 | 核对局号 |
| `RETRY` | 库没读成或没写成，确定什么都没改 | 稍后再来 |

### 4.4 拒绝的原因

| `refusal` | 意思 | 怎么办 |
|---|---|---|
| `auto_recoverable` | 原件合格，归自动路径 | 等 |
| `deadline_not_due` | 还没过 `effectiveDeadlineMs` 加 60 秒 | 等到那个时刻 |
| `work_lease_active` | 有副本还拿着这一局的工作租约 | 最多等 2 分钟 |
| `not_started` | 还没有建房原件 | 开局失败会自己收尾；一直不动交给程序 |
| `target_mismatch` | 填的环境名不是这个部署 | 核对连的是哪个环境 |
| `dual_control_approval_required`、`dual_control_approval_invalid: …` | 没带批准记录，或批准记录不合格 | 从后台走，不要直接调接口 |
| `tickets_not_original`、`ticket_missing` | 有成员的票已经不属于这一局，或票行不见了 | 交给程序，附第 2 步的输出 |
| `has_terminal_row`、`state_released`、`state_invalid`、`create_missing`、`deadline_missing`、`originals_inconsistent`、`formation_unreadable` | 行本身不完整或自相矛盾 | 交给程序，附第 2 步的输出 |

### 4.5 为什么会滞留

`failedCheck` 是第一条没通过的核对。

终局围栏或能力证据不合格（`SHAPE_INVALID`）：

| `failedCheck` | 意思 |
|---|---|
| `outcome_fence_missing` | 没有围栏行。Java 落原件时一定会一起写，没有就是数据被动过 |
| `outcome_protocol`、`preflight_version` | 终局协议或发房前的能力版本不是现行版本 |
| `target_instance_missing`、`operation_missing` | 成局行上没有执行实例或开局号 |
| `outcome_fence_mismatch`、`preflight_instance_mismatch` | 围栏行、预检的实例与成局行不是同一个 |
| `adopted_legacy` | 战斗服回执说它用的是旧协议。先查这一局是不是已经发过结算 |

建房原件与成局不符（`ORIGINAL_MISMATCH`）：

| `failedCheck` | 意思 |
|---|---|
| `create_undecodable`、`create_protocol`、`mode_unsupported` | 原件解不开、协议不对，或模式不归全局匹配 |
| `battle_id_mismatch`、`operation_mismatch`、`target_instance_mismatch`、`config_mismatch`、`mode_mismatch`、`region_mismatch`、`activity_mismatch` | 这一项与成局行不同 |
| `deadline_missing`、`deadline_mismatch`、`created_before_formation`、`created_after_deadline` | 时刻对不上 |
| `players_count_mismatch`、`roster_mismatch`、`team_mismatch` | 人数、名单或分队与成局行不同 |

## 5. 为什么只会放一次

- 演练、执行、战斗服提交结果、到期恢复、进程失效作废，拿的是同一组锁，次序也一样：全员的玩家行、排队单位、票、成局行、围栏行，同一种里按编号从小到大。谁先提交谁算数，后来的读到终局就停手。
- 作废和审计写在同一笔事务里，审计写不进去就整笔不算，不会出现作废了却查不到是谁做的。`match_manual_resolution` 主键就是局号，一局只有一行。
- 演练不是另一套判断：它把作废真的写一遍再整笔回滚，所以演练过得去，执行就过得去，除非中间有变化。
- 执行时比对的 `digest` 盖住成局行、围栏行与分类，唯独不含排期时刻 `retry_ms`。对不上原件的局每分钟会被到期恢复推后一次，把它算进摘要，人永远赶不上。同理，判断「工作租约还在不在」用截止加一个租期，不用 `retry_ms`：被推后不等于有人在处理。

## 6. 审计

```sql
SELECT battle_id, formation_class, failed_check, operator_name, approver, approval_id, reason,
       resolved_ms, digest_before, effective_deadline_ms, replica
FROM match_manual_resolution
ORDER BY resolved_ms DESC LIMIT 50;
```

处置前的成局行、围栏行与全员的票原样存在 `formation_before`、`fence_before`、`tickets_before`。每次演练与执行另打一行 `[FormationManual] …` 到审计日志 `game.audit.admin`，执行成功的是 ERROR 级。作废计入 `game_match_terminal_aborts_total{cause="manual"}`；本机免复核放行的计入 `game_admin_unapproved_accepted_total`，正式环境恒为 0。

## 7. 和 C++/Go 版的差别

| 项 | C++/Go 版 | Java 版 |
|---|---|---|
| 入口 | 后台与 `formationfix` 命令行 | 只有后台，角色与双人复核都由它管 |
| 列表 | 按 `(排期时刻, 局号)` 翻页，自动处理中的局两次取证之间不出现 | 按局号翻页，刚被推后一分钟的也列出来，不会漏 |
| 围栏行 | 终局时才写，处置前有这一行就拒绝 | 落原件时就写好（终局为空），缺了或对不上都能处置，作废时把身份写齐 |
| 租约判断 | `retry_at_ms` 过了没有 | 截止加一个租期过了没有，原因见第 5 节 |
| 重放同一份申请 | 退出码 3 | 答 `RESOLVED`；后台不允许重试，先查再说 |
