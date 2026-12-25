# 选型表（Java 版）

规则（用户 2026-09-29 定）：按 Java 最标准的方式做，不照抄 C++/Go；第三方库优先 GitHub ≥ 2 万 star，
同类候选取 **star 最高**者。JDK 与 Spring 自带组件（Jackson、Micrometer、JUnit 等随 Spring Boot 管理的依赖）
视为事实标准，不受 star 门槛约束。偏离这条规则必须在本表写明原因。

star 数为 2026-09-29 GitHub API 实测（CI、本地编排、依赖镜像、镜像构建、构建信息这几行是 2026-10-05 实测，批次 7.1a）。

| 用途 | 选用 | star | 落选（star） | 说明 |
|---|---|---|---|---|
| 游戏商城与市场适配（2026-10-15 用户选定） | [macrozheng/mall](https://github.com/macrozheng/mall) 固定 `dcaa93b3150352e5044708d7211b5bed0af4509f`，Apache-2.0；按模块复用模型/库存订单结构与后续后台 | 84.9K（2026-10-15 官方仓页面） | Medusa/Mercur、Vendure（此前仅比较，未采用） | 对应主仓移植决定 D-17。game-mall 是本版独立适配与独立数据库，不跨仓依赖 mall-game jar、不与 C++/Go 版混部；直接复用的第三方模型保留原包、LICENSE、来源 SHA 与改动说明。复用现有 Boot 3.5.16/JDBC/测试栈；经济写入口重做行锁/CAS、幂等与支付证明，排除上游直接改支付/后台 REPLACE。mall PMS/OMS 的审查后 SQL 迁移是第三方模型例外，不反造并行 proto；游戏资产与客户端契约仍按本仓规则。首批官方 SKU 订单到待交付，不代表聚宝斋、拍卖、真实渠道或全球强一致全部完成。 |
| 应用框架 / 装配 | Spring Boot 3.5.16 | 81.5K | — | Dubbo 3.3.6 只支持 Boot 3.x，因此不上 Boot 4 |
| 网络（gate / scene / 节点链路） | Netty（Boot 管理的 4.1.x） | 35.1K | Vert.x (14.7K) | gate 客户端面与节点间长连接都在 Netty 上 |
| 服务间 RPC | Apache Dubbo 3.3.6（Triple 协议） | 41.6K | grpc-java (12.1K) | 接口参数与返回值都用 protobuf 消息，Triple 直接走 protobuf 序列化。game-data 自批次 7.2b 起是 `GuildInternalService`（group guild）的调用方（回档的帮会资产检查）：编程式引用（game-api 的 `IsolatedDubboModule`，同 game-scene / game-guild 的资产通道客户端），只依赖 dubbo 核心包、不引入 dubbo-spring-boot-starter，只读与 dry-run 的进程不起 Dubbo；只支持直连 `game.dubbo.guild-url`，nacos 发现未接。不新增第三方库。批次 6.3 起 game-scene 在资产 RPC 端口上多导出一个 `SceneBattleService`（group scene-battle，`register = false`），game-battle 是它的调用方：按 Redis 节点目录直连的编程式引用（game-api 的 `NodeRpcClients<S>`，`retries = 0`），两端用的都是已有的 dubbo 核心包，同样不新增第三方库。批次 6.4 的新进程 game-match 是 Dubbo 提供方（group match：`ClientMessageService` / `MatchTeamService` / `MatchInternalService`，dubbo-spring-boot-starter，同其它后端进程），又是 `SceneBattleService` 与 `BattleNodeService` 的调用方（按节点目录直连的 `NodeRpcClients<S>`）；game-gate、game-team 各多一个到它的直连引用（`game.dubbo.match-url`）。整队开战的结果靠一次长挂的异步 Triple 调用回来（调用级超时最长 101 s）。逐模块核对过 pom：game-match 的依赖全部是已有的（Spring Boot starter、Dubbo starter、Druid、mysql-connector-j、Micrometer、仓库内模块），没有新的第三方库 |
| 注册中心 / 配置中心 | Nacos | 33.4K | ZooKeeper (12.8K)、jetcd (1.2K) | 只做 Dubbo 注册中心；`local` profile 用 Dubbo 直连，不需要 Nacos 服务端（见 architecture.md §6） |
| 消息队列 | Apache Kafka，官方客户端 `kafka-clients`（版本由 Spring Boot BOM 管理，当前 3.9.2；本机 broker 4.3.1 KRaft） | 33.9K | RocketMQ (22.6K) | 资产审计管线（architecture.md §4.5）：game-scene 生产资产流水与玩家快照，game-data 消费落库。批次 6.4 起第二个使用面是对局结果（topic `game-battle-result-g<代次>`，architecture.md §4.22、§4.24）：game-battle 生产（幂等生产者、专用发送线程、没确认的写兜底日志），game-match 消费后入评分（一条专用线程，入账成功才提交位点，可恢复故障暂停不跳过）；topic 规格件与启动期核对复用 game-audit（`BattleResultTopics`），game-battle 与 game-match 经 game-audit 传递依赖 kafka-clients，不是新的第三方库。不用 spring-kafka 的监听容器 / KafkaTemplate：线程归属与「落库成功才提交位点」要显式掌握 |
| Redis 客户端 | Redisson 3.50.0（核心包） | 24.4K | Jedis (12.4K)、Lettuce (5.8K) | 不用 redisson-spring-boot-starter：它会带进 Lettuce |
| SQL 映射 | MyBatis（mybatis-spring-boot-starter 3.0.5） | 20.4K | MyBatis-Plus (17.5K)、Hibernate | |
| proto → MySQL 表映射 | game-pbmysql（用户自有 proto2mysql 的 Java 实现，对齐 Go v0.2.0） | — | MyBatis 手写 DDL / Mapper | 用户自有库，不受 star 门槛约束；行就是 protobuf message 的表（好友 / 邮件 / 帮会等社交服务，表选项写在 proto 上，与 mmorpg `proto/db` 的表消息同一套写法）由它生成建表 DDL（与 Go 版逐字节相同）、只扩不缩地同步结构、按消息做 CRUD。纯 JDBC、不依赖 Spring，事务由调用方传入的 `Connection` 掌握；`player` / `player_state` 仍走 MyBatis。game-data 的运维作业表（`ops_job` 等，批次 7.2a）也用它；批次 7.2b 起 `ops_active`（全集群单飞槽）/ `ops_job_player`（逐玩家明细）启用、`ops_job` 加 `cancel_requested`（启动时只扩不缩地补列），与 MyBatis 的 Mapper（玩家归属 / 快照 / 流水）共用同一条事务连接；已有的 `transaction_log` / `player_snapshot` 仍是 MyBatis 手写表。批次 6.4 的 game-match 用它建评分两张表（`match_rating` / `match_rating_applied`，db-migrations M11），读写是手写 JDBC（一局一笔事务，行锁顺序自己掌握），不引入 MyBatis。用法与边界见 architecture.md §7 |
| 连接池 | Druid（druid-spring-boot-3-starter 1.2.28） | 28.2K | HikariCP (21.2K) | 同类取 star 最高 |
| 限流 / 熔断 | Sentinel | 23.1K | resilience4j (10.8K) | 进程内限流 / 熔断，后续批次（gateway 的开服限流见下一行） |
| 开服限流（gateway 多副本共享的令牌桶） | Redis Lua 令牌桶（经 Redisson `RScript`，不加依赖） | — | Bucket4j（2.6K，基线用它 + Redis）、Sentinel 集群流控 | Bucket4j 不到 2 万 star；Sentinel 的集群流控要另起 token server，按 IP 的热点参数限流是进程内统计，多副本下不是一个桶。一段 Lua 原子地「按流逝时间补充、取一个」就是分布式令牌桶（与 Bucket4j 的贪心补充同算法），冷却用 `SET NX PX`。见 PARITY「开服限流」行 |
| 通用工具 / 本地缓存 | JDK 自带的集合与并发容器 | — | Guava (51.9K)、Caffeine (17.9K) | 还没有哪处非外部库不可。2026-12-25 查实：这一行原来写的 Guava 从没进过任何一个 pom，代码里也没有用到，写 `com.google.common` 编译不过；真要用，先在根 BOM 里声明再改这一行 |
| 注册中心之外的节点在线目录 | Redis（Redisson `RMapCache`，条目带 TTL） | — | — | 见 architecture.md §6 |
| 序列化（协议） | Protobuf 4.35.1 | 72.1K | — | 与 mmorpg 的 protoc 35.1 同代，生成代码对运行时有强校验 |
| JSON | Jackson（Spring 自带） | — | fastjson 1.x (25.6K) | **偏离说明**：fastjson 1.x 已停止维护且有 autotype 远程代码执行漏洞史；按 AGENTS.md 取舍顺序「安全 > 其他」，改用 Spring 自带的 Jackson。例外：把 protobuf 消息转成 JSON 用 protobuf 自带的 `protobuf-java-util`（`JsonFormat`，与 protobuf-java 同一项目、同一版本，根 BOM 管理），目前只用在 game-data 快照详情里把 `player_state` 给运维看（批次 7.2a） |
| 指标 | Micrometer（`micrometer-core`）+ `micrometer-registry-prometheus`，经 `spring-boot-starter-actuator` 导出（版本均由 Spring Boot 3.5.16 BOM 管理：Micrometer 1.15.12、Prometheus Java client 1.3.10） | — | Dropwizard Metrics、直接用 Prometheus client | 属于「Spring Boot 管理的依赖」，不受 star 门槛约束。端点、端口与指标清单见 architecture.md §11。gate / login / scene-manager / scene 本身不是 Web 进程，为管理端点引入 `spring-boot-starter-web`（Tomcat，只挂 actuator，4 个线程、默认只绑本机）；不引入 Spring 之外的 HTTP 服务器 |
| 测试 | JUnit 5 / Mockito / AssertJ / Awaitility（spring-boot-starter-test 自带） | — | Testcontainers (8.7K) | 集成测试连本机进程（Redis / MySQL / Kafka），按 `-Dgame.it.*` 开启，缺省跳过；Kafka 用客户端自带的 MockProducer / MockConsumer 做单测。CI 的集成测试用 `deploy/compose/infra.yaml` 起同样版本的依赖（批次 7.1a，见下面 CI 行）。执行器是 Maven 自带的 maven-surefire-plugin（缺省绑定，不是新依赖）：批次 6.3 起根 pom 的 pluginManagement 把它钉在 3.2.5（就是此前 Maven 缺省解析出来的版本，行为不变），并设测试进程时限 `forkedProcessTimeoutInSeconds = 1800`——某条用例无限等待（例如对永不完成的 future 调 `join()`）时构建在 30 分钟后失败，而不是把测试进程永远挂住；各模块自己的 surefire `configuration`（如测试用的环境变量）与它合并。另：JUnit 5 的 `@Timeout` 缺省是 SAME_THREAD，到时只对测试线程发一次中断，对 `CompletableFuture.join()` 无效；要靠它兜「无限等待」的回归必须显式写 `SEPARATE_THREAD`（`TeamDisplayTest` 的做法） |
| 测试用内存数据库（仅 test 作用域） | H2（Spring Boot BOM 管理的版本，当前 2.3.232） | — | HSQLDB、Derby | game-player-store 的 `PlayerStoreSqlTest` 以 MySQL 兼容模式跑生产建表脚本与 Mapper，验证归属夺权 / 释放 / 续约与建角上限的 SQL 和事务语义，不需要外部 MySQL。按本表规则属于「随 Spring Boot 管理的依赖」，不受 star 门槛约束；只进测试 classpath。H2 的重键错误码与 MySQL 不同，「撞名」分支仍由替身测试覆盖。批次 6.4 的 game-match 同样只在 test 作用域用它：评分入账的用例 `RatingStoreCases` 由 `RatingStoreTest`（H2）与 `RatingStoreSqlTest`（真 MySQL，`-Dgame.it.mysql`）共跑，「重复入账」两边分别认 SQLState 23505 与 MySQL 1062 |
| 口令哈希（Argon2id，生产口令认证） | BouncyCastle `bcprov-jdk18on` 1.86（只用 `Argon2BytesGenerator`） | 2.7K | spring-security-crypto 的 `Argon2PasswordEncoder`（Spring Security 9.6K，内部同样调 BouncyCastle）、Password4j (0.4K)、argon2-jvm (0.4K，要本机 libargon2) | **偏离说明**：JDK 没有 Argon2，Java 生态也没有 ≥ 2 万 star 的 Argon2 实现；BouncyCastle 是 JDK 之外的 Java 密码学事实标准（Spring Security 的 Argon2 也基于它），纯 Java、无本机库。不经 Spring Security 包一层：PHC 串的解析策略（参数上下限、拒绝填充与重复键）要与 mmorpg 逐条对齐，自己编解码更直接。见 PARITY「生产口令认证」行 |
| CI | GitHub Actions；只用 GitHub 官方 action：`actions/checkout` v7.0.1、`actions/setup-java` v6.0.1、`actions/upload-artifact` v7.0.1，都按 commit SHA 钉死 | — | 第三方 action（如 docker/build-push-action 5.4K）、Testcontainers (8.7K)；静态检查 hadolint (12.5K) / actionlint (4.3K) | 仓库托管平台自带，不受 star 门槛约束（批次 7.1a，deploy-ci-spec §4）。runner 钉 ubuntu-24.04；docker 直接用 runner 预装的 CLI；测试汇总与「IT 真的执行了」的检查是自写的 `tools/TestReport.java`（JDK 单文件，不加依赖）。hadolint / actionlint 不到 2 万 star，不引入（workflow 语法由 GitHub 在推送时校验） |
| 本地编排 / CI 依赖 | Docker Compose v2 | 38.3K | — | `deploy/compose/infra.yaml` 起 MySQL / Redis / Kafka（批次 7.1a）；7.1b 的整栈 `stack.yaml` 用 `include`，要求 Compose ≥ 2.20 |
| 依赖镜像 | `mysql:8.4.11`、`redis:8.10.2`、`apache/kafka:4.3.1`，钉 tag + 多架构 index digest | redis 76.6K、kafka 33.9K、mysql-server 12.4K | — | 存储选型早已定下，这里只定版本：与开发机上实装的版本相同。更新方法写在 `infra.yaml` 文件头 |
| 镜像构建 | Dockerfile（Docker / BuildKit，moby 72.1K）+ Spring Boot 自带的 `-Djarmode=tools extract --layers` 分层解包 | 72.1K / Boot 自带 | Jib (14.4K)、Buildpacks（buildpacks/pack 3.0K、paketo-buildpacks/java 151） | 一个参数化 Dockerfile 服务全部进程模块，jar 由宿主 Maven 打出（deploy-ci-spec §3）。Buildpacks 的 goal 虽然是 Boot 自带的，实际干活的是 Paketo builder，不满足 star 门槛，而且会用它的内存计算器改写 `-Xmx` |
| 基础镜像 | `eclipse-temurin:21.0.12.1_1-jre-noble`（钉 index digest） | — | alpine（基线 `Dockerfile.java-svc`）、Paketo 缺省的 Liberica | 与开发机 JDK 21.0.12.1+1 是同一发行版的同一个构建；glibc，自带 curl 和 bash（compose healthcheck 要用） |
| 构建信息 | spring-boot-maven-plugin 的 `build-info` goal（Boot 自带） | — | git-commit-id-maven-plugin (1.7K) | commit 与契约来源由 CI / 镜像构建用 `-D` 传入（批次 7.1a，deploy-ci-spec §5） |
| 长串行 RPC 链的并发（匹配的开局管线） | JDK 21 虚拟线程（`Thread.ofVirtual()`，JDK 自带）+ `java.util.concurrent.Semaphore` 做在途上限 | — | 有界平台线程池；`CompletableFuture` 链；响应式库（Reactor 等） | JDK 自带，不受 star 门槛约束，不加依赖。批次 6.4 的 game-match 每次开局跑在一个虚拟线程上（`VirtualThreadGatherLauncher`，全局上限 256）：一次开局是最长约 90 s 的串行调用链，平台线程池在下游卡住时会被堵满、排队还会吃掉票据 TTL 的预算，写成 future 链又失去与基线逐段对照的可读性。这是虚拟线程第一次用在服务端进程里（此前只有 game-robot 探针与测试用过）。纪律：虚拟线程里不在 `synchronized` 块内阻塞、不直接跑 JDBC（JDK 21 下驱动内部的 `synchronized` 会钉住载体线程，读评分经有界的平台线程池 `match-db`）；Redisson / Dubbo 一律用异步 API 加限时等。工作包分支上带 `-Djdk.tracePinnedThreads=short` 跑过整模块、钉住栈 0 次，集成之后没有重做这项检查。见 architecture.md §4.24、§5 |
| ECS | 不引入，也不手写 ECS 模式（无 ≥2 万 star 的 Java ECS 库；Java 版没有 entt，按领域对象 + 服务实现） | — | Artemis-odb、Ashley（均 < 3K） | 场景用普通领域对象，见 architecture.md §5 |
| 部署命名空间（多个游戏共用中间件时的名字隔离） | 自有的不可变值类型 `GameNamespace` + `@ConfigurationProperties`（`GameNamespaceProperties`）加 Bean Validation（`@Validated` + `@Pattern`）绑定校验 + 自动配置注册的名字类 bean（Redis `RedisKeys` 的 `<ns>:`、Kafka `KafkaNames` 的 `<ns>-`），经构造器注入；JDBC URL 写 `${game.namespace:game}`。非法值由 Spring Boot 自带的绑定校验失败报告（`BindValidationFailureAnalyzer`）拒启，不写自定义 EnvironmentPostProcessor / FailureAnalyzer，没有进程级全局值 | — | 进程级静态全局值（5df849e 的做法：EnvironmentPostProcessor 定格 + 自写 FailureAnalyzer + 测试按系统属性分 surefire 执行，2026-10-12 换掉）；Redisson `NameMapper`；Spring Cloud 一类的多租户框架 | 与 Spring Session 的 `spring.session.redis.namespace`、Spring Cache 的 `key-prefix` 同构（一个配置项 → 注入的唯一键工厂统一加前缀）。测试直接构造任意命名空间的实例，同一个 JVM 里可以并存。**不用 Redisson NameMapper**：它只映射对象名，管不到 Lua 里经 ARGV 拼的键前缀与 SCAN 模式，会静默读到别的部署（本仓库有三处这样的 Lua）。见 architecture.md §6.2 |
| 配置校验（`@ConfigurationProperties` 的 `@Validated`） | Hibernate Validator 8.0.3.Final（Bean Validation 3.0 实现，经 `spring-boot-starter-validation` 引入，版本由 Spring Boot BOM 管理） | Boot 自带 | 自写校验（让属性类实现 Spring 的 `Validator`，同样产生 BindValidationException；作为离线时的退路保留在设计里，没有采用） | Spring Boot 自带的 starter，视为事实标准，不受 star 门槛约束。目前只有 game-discovery 的 `GameNamespaceProperties` 用到（13 个进程都经 game-discovery 带上它）；传递依赖 jakarta.validation-api 3.0.2、jboss-logging、classmate 与 `tomcat-embed-el`（消息插值用的 EL） |

## 2026-11-06 接续移植的标准库选择

本轮继续优先使用 JDK 和现有 Spring 管理的依赖，不为 C++ 的容器、ECS、数值工具或调度器建立平行 Java 框架：

| 移植职责 | 采用方式 | 原因 |
|---|---|---|
| 职业技能、玩家存档与规则结果 | 领域对象、不可变 record、`List/Map/Set`、构造器注入 | 持久重数和当前生效视图分开；场景逻辑线程拥有可变状态。 |
| uint64 比例、治疗与耗蓝 | JDK `BigInteger`、无符号比较与精确缺口计算 | 不依赖浮点表达完整 uint64，不新增数值库。 |
| 导航寻路与服务器坐标 | JDK `PriorityQueue`、不可变网格与独立查询工作区 | 保留既有 UE double/uint64 ABI；未证明兼容前不换成另一种 MSET 读取器。 |
| 存档字段演进 | 现有 protobuf descriptor API、JDK NIO/SHA-256、JUnit | 使用真实生成类导出两代台账，普通 Maven 测试执行门禁；不引入源码解析器。 |

2026-11-06 从官方 GitHub API 重新核验：Spring Boot 81,738、Guava 51,923（没有实际引入，见上表）、Dubbo 41,572、Netty 35,072、Redisson 24,422 stars。均未归档，继续沿用现有依赖；没有借本批工作升级版本。候选 recast4j 293 stars，且其 float 参数不能直接替代本项目 UE double 格式，本次不引入。来源、时间与尚未移植的真实差距见 [本轮依赖与差距核对](../porting/java-native-library-audit-20261106.md)。

## 2026-11-06 消费停滞监控候选

Java 采样端沿用现有 Kafka `AdminClient`、Micrometer 与 JDK 定时执行器，不增加 Maven 依赖。部署候选使用 [Prometheus](https://github.com/prometheus/prometheus) 与同项目的 [Alertmanager](https://github.com/prometheus/alertmanager)：2026-11-06 官方仓页面分别约 67.0K、8.7K stars。Alertmanager 低于通常的 20K 优先线，此处作为 Prometheus 官方告警去重、分组和路由组件记录例外，避免在 Java 中自建通知与重试服务；它不是新的 Java 依赖。

官方 `promtool` 3.13.5、`amtool` 0.34.2 已在仓外安装并校验发布摘要；候选的配置、8 条规则、15 组语义样例和 Compose 展开均实际通过。监控服务尚未启动，未发送通知，也尚未完成实际指标抓取验收；离线校验不能代表告警闭环已上线。

## 2026-12-25 集群部署与观测（批次 7.6）

star 为 2026-12-25 GitHub API 实测。都不是 Java 依赖，只在集群里或流水线上用；镜像钉 digest，写在 `deploy/observability/**` 与 chart 里。

| 用途 | 选用 | star | 落选（star） | 说明 |
|---|---|---|---|---|
| 清单与发布记录 | Helm 3（≥ 3.12） | 30.8K | Kustomize（12.2K） | 取值校验、发布历史与回滚现成。先后次序、等待、排空这些命令式步骤在自写的 `game-ops`，它只调 `helm`、`kubectl`、`docker`、`git`，不引入 Kubernetes Java 客户端（4.0K / 3.7K） |
| 指标、告警规则、看板 | [kube-prometheus-stack](https://github.com/prometheus-community/helm-charts)：Prometheus、Prometheus Operator、Alertmanager、Grafana 一次装齐 | Prometheus 68.4K、Grafana 78.6K | 自己写抓取与重标规则 | 主体都过门槛；Operator（10.0K）是 Prometheus 在 K8s 上的标准装法，C++/Go 版的告警也是它的 `PrometheusRule` |
| 日志存储 | Loki 3.5.8 | 29.7K | Elasticsearch（79.6K） | **偏离说明**：同类 star 最高的是 Elasticsearch。选 Loki：与 C++/Go 版同一套，值班查询写法通用；只给标签建索引、正文放对象存储，不用为几十个进程的日志养一个 ES 集群。服务只往标准输出写，以后换存储只动采集配置 |
| 日志与链路采集 | Grafana Alloy v1.10.0 | 3.8K | Vector（23.2K） | **偏离说明**：C++/Go 版在 K8s 上就用它，配置跑过；一个采集器同时管日志和链路，并能等整条链路结束再决定留不留（出错的、超过 1 秒的全留），Vector 只能按比例抽。日志格式是标准 JSON，换采集器不动服务 |
| 链路存储 | Tempo 2.6.1 | 5.6K | SkyWalking（25.1K）、Jaeger（23.6K） | **偏离说明**：C++/Go 版同款；只要对象存储，另两个都要再养一个数据库；日志里的 `trace_id` 点一下就跳到链路 |
| 镜像仓库 | GHCR（`ghcr.io/luyuan-java`） | — | Docker Hub | 仓库托管平台自带，流水线用自己的 `GITHUB_TOKEN` 推，不用另存口令 |
| CI 里的一次性集群 | kind | 15.7K | k3s（34.1K） | **偏离说明**：GitHub 的 runner 自带，不用另下载；C++/Go 版也用它。只在 `k8s.yml` 手动触发时起，用完即删 |

## 传递依赖说明

- Dubbo 3.3.6 会传递引入 fastjson2（alibaba/fastjson2，约 4K star），用于其内部元数据 / 配置序列化。本仓库代码不直接使用它，
  JSON 一律用 Jackson（protobuf 消息转 JSON 用 protobuf 自带的 `JsonFormat`，见 JSON 行）；Dubbo 的业务序列化走 protobuf（接口参数与返回值都是 protobuf 消息）。

## 版本约束

- protobuf-java 必须与 protoc 同版本（4.35.1），升级时两者一起动，并同步检查 mmorpg 的 protoc 版本。protobuf-java-util 与 protobuf-java 同版本（根 pom 同一个属性）。
- 依赖镜像、基础镜像与 GitHub 官方 action 都钉 digest / commit SHA。升级方法写在各文件头（`deploy/compose/infra.yaml`、`deploy/docker/Dockerfile`、`.github/workflows/ci.yml`）。
  依赖镜像的版本要与开发机上实装的进程一起动。
- Netty、Jackson、Micrometer（含 micrometer-registry-prometheus 及其 Prometheus client）、Actuator、Tomcat、mysql-connector-j、
  kafka-clients 由 Spring Boot BOM 统一管理，不单独指定版本。
- Dubbo 由 dubbo-bom 管理。Dubbo 发布支持 Spring Boot 4 之前，Spring Boot 停在 3.5.x。
- maven-surefire-plugin 的版本（3.2.5）与测试进程时限（1800 s）在根 pom 的 pluginManagement 里统一给，模块里不再单独写版本（见「测试」行）。
