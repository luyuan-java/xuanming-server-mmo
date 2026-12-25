# 充值支付微服务（`game-payment`）设计文档

> 对应 C++/Go 权威版 `go/payment`、`go/shared/antiaddiction`、`proto/payment/payment.proto` 与 `payment_table.proto`（含 2026-11-20 审计修复项）：向客户端提供 `ClientPlayerPayment`（396–399）RPC 入口，向外部支付渠道提供 `/notify/{channel}` HTTP 回调入口，并以 `payment` 角色通过 HMAC-SHA256 签名与 `game-mall` 完成订单只读、付款记账、修订同步与退款闭环。

---

## 一、需求分析

1. **客户端协议面（`ClientPlayerPayment`，消息号 396–399，经 `game-gate` 路由至 Dubbo group `payment`）**：
   - `ListPayChannels`（396）：按发行平台（`android_app`/`ios_app`/`wechat_minigame`/`douyin_minigame`/`desktop`）返回开放且已启用的渠道列表（按配置展示序）。
   - `CreatePayIntent`（397）：核对渠道/平台、向商城只读订单冻结条款、按合规闸执行实名与未成年人消费限额预占、落库 `payment_intent`（每单至多一条、渠道首次锁定），并返回对应渠道 SDK 调起参数（微信 APP / 支付宝 APP / DevPay / 微信小游戏 / 抖音小游戏 / Apple IAP / Google Play）。
   - `GetPayIntent`（398）：买家查询自身订单支付意图；处于 `CREATED` 时按最小间隔限频触发一次主动查单并落账。
   - `SubmitPurchase`（399）：处理商店渠道（App Store / Google Play）客户端上报的交易号或购买令牌，向商店服务端核实后记账，并准确返回 `finish_transaction`（Google 仅在已进入商城记账链路时允许结束/确认，冲突或转人工时返回 `false` 保留 Google 3 天自动退款）。
2. **渠道回调与后台闭环**：
   - HTTP 入口 `GET/POST /notify/{channel}`：处理微信小游戏 / 抖音小游戏配置握手与全部 7 渠道异步通知；验签后仅写本服务 SQL 库即返回渠道约定应答，不阻塞在商城可用性上。
   - 6 个后台循环，各占一条线程、互不等待。5 个按租约推进：到期查单与关单（`sweepIntents`）、付款与修订推送商城（`pushMall`）、商城退款待办执行与回执/转人工（`processRefunds`）、Google Play 消耗收尾（`finalizePending`）、App Store 通知历史与 Google Play 作废列表游标补漏（`pollHistory`，逐渠道隔离）。第 6 个只读：两个「最老未完成」指标（`observeOldestPending`，30 秒一次）。
3. **国内未成年人防沉迷充值限额合规闸（国新出发〔2019〕34 号 + 《未成年人网络保护条例》）**：
   - 支持 `none` / `realname` / `overseas` 三档；生产模式下 `none` 禁止启用 App 真钱渠道（微信支付/支付宝/Apple/Google），小游戏渠道依赖平台侧实名与限额。
   - 在 `game-common` 沉淀无 I/O 纯规则 `AntiAddictionRules`（`pi` 26 进制出生日期解码、北京时间周岁、可玩日历 20:00–21:00、单次/单日/每月消费上限、GB 11643 身份证校验），供 `game-payment` 与后续 `game-login` / `game-gate` 共用。
   - 未满 8 周岁禁止充值（31009）；8–15 周岁单次/单日 50 元、每月 200 元；16–17 周岁单次/单日 100 元、每月 400 元；多账号按 `SHA-256("spender|" + pi)` 前 16 字节合并计额，库中不存 `pi` 原文。
4. **2026-11-20 安全审计硬约束**：
   - Google OIDC JWKS 拉取必须在锁外执行、同批并发未命中合并为单次请求（singleflight），并在最近成功拉取 60 秒内对未知 `kid` 直接拒签，防随机 `kid` 触发 JWKS 刷新 DoS。
   - Apple StoreKit 2 价格毫单位（`×1000`）按 ISO-4217 币种小数位精确折算（0 位小数币种 `÷1000`，3 位小数币种 `÷1`，常规 2 位小数币种 `÷10`）。
   - `sameFact` 重复事实比对必须校验 `paidAmountMinor` 与 `paidCurrency`（两方非零/非空时必须一致），拦截金额或币种篡改冲突。
   - 后台最老待推进年龄指标对时钟回拨做无符号防下溢保护（`nowMs > oldestCreated` 才相减）。

---

## 二、设计分析

1. **模块划分与依赖边界**：
   - `game-common`：新增 `com.game.common.compliance.AntiAddictionRules` 纯规则类（零外部依赖）。
   - `game-api`：新增 `DubboGroups.PAYMENT = "payment"`。
   - 新增独立 Spring Boot 进程模块 `game-payment`（直接依赖 `game-discovery` 以满足部署命名空间自动配置与 `NamespaceLiteralGuardTest` R5 守卫）：
     - Dubbo Triple 端口 `20920`（group `payment`），对外渠道回调 HTTP 端口 `18122`，Actuator 独立管理端口 `18125`（默认仅绑 `127.0.0.1`）。
     - 入口 `PaymentRpcService` 复用 `game-proto-codegen` 编译期生成的 `ClientPlayerPaymentHandler` 与零反射 `ClientPlayerPaymentContractDispatcher`。
   - `game-gate`：将 `ClientPlayerPayment` 接入 `MessageRoutes.SERVICE_BACKENDS` / `NODE_BACKENDS`、`GateConfiguration`（`@DubboReference(group = DubboGroups.PAYMENT, ...)`，`handle` 零重试 + 超时倒计时传播）与 `application.yaml` / `application-nacos.yaml`。
2. **数据存储与并发一致性（`payment-authority.sql`）**：
   - 4 张表：`payment_intent`、`payment_spend`、`payment_txn`、`payment_channel_cursor`，全部自然键整型派生主键，不依赖外部发号器。
   - **到点扫描按工作分片取**（2026-12-25）：`payment_intent` 与 `payment_txn` 各有一列 `work_shard`（主键低位对 64 取余，插入时写定、以后不变），三条到点索引都由它打头：`(work_shard, state, next_check_ms)`、`(work_shard, mall_due, next_attempt_ms)`、`(work_shard, finalize_state, finalize_next_ms)`。状态列只有几个取值，单独打头会让全部待推进的行挤在索引末尾一小段，TiDB 上写入和扫描都压在同一个 Region。扫描从随机一片开始绕一圈（至多两条语句，片号逐个列出），片内先到点的先取，取满一批就停。从随机片起是为了积压时每一片都轮得到：总从 0 号片取的话，前几片的积压没清完，后面的片一笔都推不动。
   - **最老未完成指标**是封顶采样：每个指标至多读 10000 行。积压超过它时读到的不一定是全局最老的一笔，但那时等待时间早就过了告警线。
   - 普通状态推进与后台认领走单语句条件 `UPDATE`（以旧 `next_check_ms` / `next_attempt_ms` / `refund_next_ms` / `finalize_next_ms` / `fact_revision` 作乐观 CAS 租约，多副本安全水平扩展）。
   - 未成年人额度预占（`reserveIntent`）、未成年人付款原子落账（`recordMinorPaymentTxn`）、关闭意图复活复核（`reviveMinorIntent`）全部运行在 `READ COMMITTED` 显式事务内，严格按锁序：`payment_spend` 行锁 → `payment_intent` `FOR UPDATE` → `payment_txn` `FOR UPDATE`，杜绝跨请求 TOCTOU 与提前占额。
3. **跨模块通信与零新增依赖**：
   - 所有 HTTP 渠道通信与商城 HMAC 客户端均采用 JDK 21 标准 `java.net.http.HttpClient`（禁重定向、有限流响应体读取上限），所有加密/验签（RSA-SHA256、ES256 `SHA256withECDSAinP1363Format`、AES-256-GCM、AES-256-CBC、HMAC-SHA256、SHA-1、X.509 链验证）均采用 JDK 21 标准 JCA/JCE 与既有 Jackson，零新增第三方库。

4. **时限（2026-12-25）**：

   | 场合 | 上限 | 说明 |
   |---|---|---|
   | 一条客户端请求 | 3.5 秒，含排队；不晚于网关给的截止 | 在 Dubbo 线程上受理时定下（`PaymentRpcService`） |
   | 请求里的一次渠道 / 商城调用 | 2 秒，不晚于请求截止 | 一次操作的多个 HTTP 往返共用 |
   | 后台与回调里的一次渠道调用 | 8 秒 | 一次推进至多三次调用，合计 24 秒，在 30 秒租约之内 |
   | 一轮历史补漏 | 25 秒 | 在 90 秒的游标租约之内 |
   | 访问令牌、公钥集的抓取 | 10 秒 | 在自己的虚拟线程上跑，等的人各按自己的截止放弃 |
   | 到点扫描 / 最老未完成的语句 | 2 秒 / 3 秒 | 必须比连接的 4 秒套接字超时先到 |

   HTTP 时限覆盖建连、应答头和应答体（`BoundedHttp`）。`HttpRequest.timeout` 只管到应答头，对端发一半正文就卡住时线程会一直等。

   后台节奏与 Go `core.Options.withDefaults` 相同：推进循环 2 秒，退款轮询 10 秒，历史补漏 10 分钟；首次查单在建意图 1 分钟之后，之后每 2 分钟一次，过支付截止 2 分钟后关单，24 小时仍无结论就放弃；推商城退避封顶 10 分钟，退款退避封顶 30 分钟；历史游标首次回看 72 小时；每批 50 行。非商店渠道要求离支付截止至少还有 1 分钟才让调起支付（微信要求 `time_expire` 至少在一分钟之后）。

5. **客户端请求的截止管到哪里（2026-12-25）**：网关等到截止就放行同一会话的下一条请求，排在线程池里的这一条之后再执行就会和下一条交错。所以轮到执行时已经过期的直接回「服务不可用」，不碰库；建意图之前、写渠道单号之前、主动查单之前各再看一次。**渠道已经核实的付款事实不受截止限制，照记**：钱已经收了，按交易号幂等，和同会话的其他请求没有先后关系。截止前一刻发出的写可能晚几毫秒落地，也没有害处：意图以订单号为主键，后来的请求看到的是同一行。

---

## 三、思想分析

- **策略模式（Strategy）与接口隔离（ISP）**：
  - `PaymentChannel` 定义全部 7 个渠道的统一协议操作（`prepare`/`query`/`close`/`refund`/`parseNotification`/`writeAck`），而商店回执验证（`ReceiptChannel`）、消耗收尾（`Finalizer`）、历史补漏（`HistoryPoller`）、配置握手（`Handshaker`）拆成细粒度可选能力接口，避免让支付宝/微信支付实现无意义的空方法。
  - `RealNameReader` 与 `MallClient` 采用薄接口隔离，方便生产接 Dubbo/HTTP、单测直连本地回环或内存桩。
- **不可变消息与事件驱动（Actor 隔离）**：
  - 跨线程/跨服务边界仅传递不可变 `record` 与 Protobuf 对象；`PaymentWorkers` 通过非阻塞信号槽（`Kick`）唤醒商城推送器，写库与远端 I/O 解耦。
- **单一事实源与最小完整实现（Ponytail）**：
  - 未成年人已用额度不维护冗余计数器，直接由 `payment_intent` 行状态机（`CREATED` 占全额、`PAID` 按 `paid_ms` 归入北京月/日、`CLOSED` 释放）在行锁下派生，杜绝计数漂移。
  - 仅支持微信支付公钥模式（`PUB_KEY_ID_`）与支付宝 RSA2 公钥模式，不引入多余证书轮换框架。

---

## 四、漏洞分析

1. **退款通知先于付款通知到达导致先发货后发现已退款**：
   - 规避：`revoke` 在 `payment_txn` 查无此行时写入 `fact_revision = 1`、`mall_state = ORPHAN` 的墓碑行；迟到付款命中墓碑直接按重复吞掉，不推商城、不发货。
2. **未成年人并发建单或意图刚过期关闭与付款回调竞态绕过月/日限额**：
   - 规避：`reserveIntent` 与 `recordMinorPaymentTxn` 共用 `payment_spend` 行锁，并在 `READ COMMITTED` 下 `FOR UPDATE` 读取该主体所有在途与本月已付意图；意图已关闭且迟到付款超限时在同事务内标 `ORPHAN` 转人工，不恢复意图、不发货。
3. **Google Play OIDC 公钥随机 `kid` 引发外部 JWKS 刷新 DoS**：
   - 规避：并发抓取合并成一次（`SharedFetch`）+ 60 秒冷却期内未知 `kid` 直接拒签（`401`）；网络抓取失败包装为临时不可用（`500`）让 Pub/Sub 重投而不误报伪造签名。
4. **微信小游戏 `session_key` 明文落库泄露与传输错误泄露敏感 URL 参数**：
   - 规避：`session_key` 使用 `SHA-256("payment:wechat-minigame:session-key-seal:v1\n" + appSecret)` 派生密钥经 AES-256-GCM 加密后存入 `channel_ref`，意图关闭或已付即清空；所有 HTTP 传输错误只记录 `method + host + cause`，不回显带 `secret`/`access_token`/`purchaseToken` 的完整 URL。
5. **商店渠道金额篡改或币种小数位误算**：
   - 规避：Apple 价格按 ISO-4217 精确折算，同币种价格与订单冻结价不符直接转 `ORPHAN`；`sameFact` 校验 `paidAmountMinor`/`paidCurrency`/`storeAmountMinor`，不一致返冲突且 Google 不发 `finish_transaction`。
6. **配置误启导致生产开放 `devpay`、明文 HTTP 回调或裸奔跳过防沉迷**：
   - 规避：`PaymentProperties.validate(...)` 启动期 fail-fast：非 `dev`/`test` 模式禁止 `devpay`、禁止覆盖微信/支付宝网关、禁止微信小游戏沙箱 `env=1`、禁止 HTTP 回调基址、`minor_spending_gate=none` 时禁止启用 App 真钱渠道、禁止跨平台乱挂渠道（如 iOS 挂支付宝/微信）。

7. **积压时读指标把推进饿死（2026-12-25 修，Go 2026-12-22 同修）**：
   - 原来推商城那一轮先读「最老未完成」再取到点的行，指标要把未完成的行全读一遍；商城故障久了积压几十万笔，光读指标就超时，整轮推进跟着放弃，积压再也消不下去。
   - 规避：指标单独一个循环、单独时限、读行数封顶；读不出来时保留旧值并记 ERROR，推进照做。
8. **对端应答发到一半卡住，占死工作线程（2026-12-25 修）**：
   - 原来只有应答头有时限，读应答体没有；几笔这样的调用就能占满客户端请求的线程池或停住一个后台循环。
   - 规避：全部渠道与商城调用走 `BoundedHttp`，总时限一到就取消连接；应答体超过上限（渠道 1 MiB）也立即取消。
9. **令牌抓取随第一个请求一起被掐断（2026-12-25 修，自己想到的方案，Go 没有这么做）**：
   - 并发的令牌抓取合并成一次之后，如果由第一个请求自己去抓，它要么被自己的 2 秒时限掐断（后面每个请求都从头再抓，谁都等不到），要么像 Go 那样用独立的 10 秒时限、让第一个请求超出自己的预算。
   - 规避：抓取放在独立的虚拟线程上跑到底并写缓存，所有请求（包括第一个）都只是等它，各按自己的截止放弃。
10. **收了钱却写不进库，没有告警（2026-12-25 修）**：
   - 写付款事实失败计 `payment.facts{outcome="store_error"}`。全部计数器在启动时按取值预建为 0：用到才注册的话第一次出现就是 1，`increase()` 看不到这一次。
   - 未成年人闸的结论取值与 Go `payment_minor_gate_total` 统一：`adult`、`platform_managed`、`reserved`、`real_name_required`、`under_8`、`currency`、`single_limit`、`daily_limit`、`monthly_limit`、`lookup_failed`、`late_payment_admitted`、`late_payment_over_limit`、`recounted_over_limit`。
11. **一个渠道的历史补漏出错，后面的渠道都不补（2026-12-25 修）**：
   - 规避：逐渠道隔离；出错的渠道只交还租约，游标不动，下一轮从原处再来。
12. **后台循环悄悄停了，没有人知道（2026-12-25 修）**：
   - 规避：五条推进循环（对账、推商城、退款、收尾、历史补漏）各登记一份活性，超过 5 分钟没完成一轮报 `GameLoopStalled`，一轮里抛出没接住的错误报 `GameLoopPanic`，下一轮照常继续。
13. **灰度副本拿新代码推进全服的订单（2026-12-25 修）**：
   - 灰度副本读写的是同一个库，它的后台循环处理的是全体玩家的付款，不是灰度那一小批人的。
   - 规避：发布轨道不是 `stable` 的副本不启动后台推进，只服务分到它的请求（`ReleaseTrack`，读环境变量 `MMORPG_RELEASE_TRACK`）。支付全环境只有一份，部署模板不许把它标成灰度，渲染时就报错（`deploy/helm/game-lib/templates/_workload.tpl`）；进程里这一道防的是手工拉起来的灰度副本。
14. **谷歌查不通，照样退款或判购买作废（2026-12-25 修）**：
   - 退款之前要先问谷歌这笔购买的状态。原来查询失败也接着发起退款，网络抖动时会对一笔状态不明的购买动钱。
   - 规避：只有谷歌明确不认这个购买令牌（400、404、410）才下结论，其余一律当作暂时失败，下一轮重试。
   - 换访问令牌被拒，说的是我们自己的服务账号配错了，不是购买有问题，也按暂时失败处理。这一条是自己发现的：Go 版收尾时把这种 400 当成购买被永久拒绝，服务账号一配错，所有等待收尾的购买都会被判失败。

---

## 五、步骤分析

1. **公共规则与契约常量**：
   - 在 `game-common` 新增 `AntiAddictionRules` 及其单测 `AntiAddictionRulesTest`。
   - 在 `game-api` 新增 `DubboGroups.PAYMENT`。
2. **创建 `game-payment` 模块与存储层**：
   - 创建 `game-payment/pom.xml` 并注册进根 `pom.xml`；编写 `payment-authority.sql`、`PaymentKeys`、`PaymentRecords`、`PaymentStore`、`JdbcPaymentStore`。
3. **商城客户端与 7 渠道协议适配器**：
   - 实现 `MallClient` / `HttpMallClient`（HMAC v1 签名、全接口支持）。
   - 实现 `ChannelCrypto` 及全部 7 个渠道（`DevPayChannel`、`WechatPayChannel`、`AlipayChannel`、`WechatMinigameChannel`、`DouyinMinigameChannel`、`AppleChannel`、`GoogleChannel`）。
4. **核心服务、后台推进器、RPC 与 HTTP 回调装配**：
   - 实现 `PaymentService`、`PaymentWorkers`、`PaymentMetrics`、`PaymentTips`、`PaymentRpcService`、`PaymentNotifyController`、`PaymentProperties`、`PaymentConfiguration`、`PaymentApplication` 及 `application.yaml` / `application-nacos.yaml`。
5. **接入 `game-gate` 与全仓守卫**：
   - 更新 `MessageRoutes`、`GateConfiguration`、`game-gate` yaml、`MessageRoutesTest`、`GateConfigurationTest` 与 `game-robot` `NamespaceLiteralGuardTest`。
6. **验证与对账交付**：
   - 编写覆盖核心状态机、未成年人限额并发/迟到/复活、退款与修订翻转、7 渠道验签/加解密/HTTP 回环（含 Apple ISO-4217 小数位、Google JWKS 60s 冷却防 DoS、微信小游戏 AES 加密推送）、配置 fail-fast 的全套单测，验证 `game-common`、`game-api`、`game-payment`、`game-gate` 及 `NamespaceLiteralGuardTest` 全绿，登记 `PARITY.md` 并提交推送。

---

## 六、执行步骤（最终确定版）

严格按步骤 1 → 6 依次落地；每模块就绪后即运行离线 Maven 编译与定向单测，全部通过后更新 `PARITY.md` 并推送 `origin/main`。
