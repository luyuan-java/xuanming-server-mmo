{{- /*
每个服务不随环境变的事实，全仓只写这一份：端口、调用谁、读哪些秘密、停机要多久。工作负载、Service、网络策略、写者名册都从它生成。
随环境变的（副本数、资源、开关、镜像、地址）在 values；values 能改的字段见 values.schema.json 的 services。
tools/k8s-chart-check.py 直接解析这两段 YAML，与各模块的 application.yaml、ServiceSecret.java 和调用代码逐项对，所以里面不能写模板语法。

  managementPort  /actuator 与各 /admin 的端口；容器端口名固定叫 mgmt
  rpcPort         Dubbo 提供方端口。每个副本另有一个固定 IP 的 Service，原因见 docs/porting/ops-release-spec.md §5.3
  httpPort        别的服务要调的 HTTP 端口（data、trade、inbox 的就是管理端口）；publicPath = 其中给玩家或支付平台访问的路径，配了 Ingress 只转发它
  clientPort      客户端直连端口，每个副本要有自己的客户端地址；clientHostVar / clientPortVar = 告诉进程这个地址的变量
  nodePorts       按 Pod IP 直连的端口（地址在 Redis 节点目录里）；进程用 GAME_ADVERTISE_HOST 登记 Pod IP
  podNamespaceVar 进程要查本 namespace 里还有哪些 Pod：变量收 namespace，主容器多挂一份令牌，另给 pods 的 list 权限
  zonal           按区部署（game-zone），其余全环境一份（game-platform）
  memory          容器内存上限，也是 request。堆与堆外各分多少由 _workload.tpl 的 javaOptions 算
  uses            database / redis / kafka。database 还意味着：启动前登记写者槽位、发布前跑 --migrate
  peers           变量 → 被调服务，值是它全部副本的地址，用 ; 隔开。只能用在 @DubboReference(url=…) 或 ReferenceConfig.setUrl 直接收的变量上。
                  game-gate 列的就是能起试验副本的服务（见 _release.tpl 的 canaryModules）
  singlePeers     变量 → 被调服务，只给一个地址：这些变量由代码自己拆 host 和 port
  httpPeers       变量 → 被调服务的 http 地址；hostPeers 只给主机名
  nodePeers       直连哪个服务的哪个 nodePorts，只用来算网络策略
  secrets         从 Secret game-secrets 取的键，照 ServiceSecret.java；? 结尾 = 那边写了条件，该不该有由进程自检
*/ -}}
{{- define "game-lib.serviceDefaults" -}}
replicas: 2
maxReplicas: 6
autoscale: true
cpu: 500m
memory: 1Gi
terminationGracePeriodSeconds: 45
uses: [database, redis]
{{- end -}}

{{- define "game-lib.services" -}}
game-login:
  managementPort: 18101
  rpcPort: 20881
  peers:
    GAME_DUBBO_SCENEMANAGERURL: game-scene-manager
    GAME_DUBBO_CONTENTGUARDURL: game-content-guard
    GAME_DUBBO_GUILDURL: game-guild
    GAME_DUBBO_MATCHURL: game-match
    GAME_DUBBO_TRADEURL: game-trade
    GAME_DUBBO_INBOXURL: game-inbox
    GAME_DUBBO_FRIENDURL: game-friend
    GAME_DUBBO_MAILURL: game-mail
    GAME_DUBBO_TEAMURL: game-team
  nodePeers: {game-scene: rpc}
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_GATE_TOKEN_SECRET?
    - GAME_GATE_IDENTITY_PUBLIC_KEYS
    - GAME_REDIS_PASSWORD
    - GAME_LOGIN_DEV_PASSWORD?
    - GAME_PLAYER_TRADE_SECRET?
    - GAME_SATOKEN_REDIS_PASSWORD?
    - GAME_WECHAT_APP_SECRET?
    - GAME_WECHAT_MINIGAME_APP_SECRET?
    - GAME_DOUYIN_MINIGAME_APP_SECRET?
    - GAME_APPLE_PRIVATE_KEY_PEM?
    - GAME_PASSPORT_ADMIN_CLIENT_SECRET?
    - NPPA_SECRET_KEY?
game-scene-manager:
  managementPort: 18102
  rpcPort: 20882
  maxReplicas: 4
  uses: [redis]
  secrets: [GAME_DUBBO_SECRET, GAME_GATE_TOKEN_SECRET, GAME_REDIS_PASSWORD]
game-gate:
  zonal: true
  managementPort: 18103
  clientPort: 11000
  clientHostVar: GAME_ADVERTISE_HOST
  clientPortVar: GAME_GATE_ADVERTISE_PORT
  autoscale: false
  cpu: 1000m
  memory: 1536Mi
  terminationGracePeriodSeconds: 60
  uses: [redis]
  peers:
    GAME_DUBBO_LOGINURL: game-login
    GAME_DUBBO_FRIENDURL: game-friend
    GAME_DUBBO_CHATURL: game-chat
    GAME_DUBBO_TEAMURL: game-team
    GAME_DUBBO_GUILDURL: game-guild
    GAME_DUBBO_TRADEURL: game-trade
    GAME_DUBBO_MAILURL: game-mail
    GAME_DUBBO_RANKURL: game-rank
    GAME_DUBBO_MATCHURL: game-match
    GAME_DUBBO_PAYMENTURL: game-payment
  nodePeers: {game-scene: link}
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_GATE_TOKEN_SECRET
    - GAME_NODE_LINK_SECRET
    - GAME_SPECTATE_TOKEN_SECRET
    - GAME_GATE_IDENTITY_PRIVATE_KEY
    - GAME_GATE_IDENTITY_PUBLIC_KEYS
    - GAME_REDIS_PASSWORD
    - GAME_GM_ADMIN_SECRET?
game-scene:
  zonal: true
  managementPort: 18104
  nodePorts: {link: 21000, rpc: 21100}
  autoscale: false
  cpu: 1000m
  memory: 2Gi
  terminationGracePeriodSeconds: 90
  env:
    GAME_SCENE_LINKBINDHOST: 0.0.0.0
  peers:
    GAME_SCENE_MANAGER_URL: game-scene-manager
  singlePeers:
    GAME_SCENE_INBOX_URL: game-inbox
    GAME_DUBBO_FRIENDURL: game-friend
    GAME_DUBBO_MAILURL: game-mail
    GAME_DUBBO_MATCHURL: game-match
    GAME_DUBBO_CONTENTGUARDURL: game-content-guard
  # 托管归位：把离线托管的人放到另一台 scene
  nodePeers: {game-scene: rpc}
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_NODE_LINK_SECRET
    - GAME_ASSET_OP_SECRET_GUILD
    - GAME_ASSET_OP_SECRET_MAIL
    - GAME_ASSET_OP_SECRET_TRADE?
    - MMORPG_INTERNAL_SECRET_SCENE
    - MAIL_PRODUCER_SECRET_BATTLE?
    - GAME_REDIS_PASSWORD
    - GAME_ADMIN_TOKEN?
    - GAME_GM_ADMIN_SECRET?
    - MMORPG_GM_PLAYER_COMMAND_SECRET?
game-gateway:
  managementPort: 18105
  httpPort: 18081
  publicPath: /api
  peers:
    GAME_DUBBO_LOGINURL: game-login
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_GATE_TOKEN_SECRET
    - GAME_REDIS_PASSWORD
    - GAME_GATEWAY_ADMIN_API_KEY?
    - GAME_GATEWAY_ADMIN_MACHINE_KEY?
    - GAME_GATEWAY_PASSPORT_WEBHOOK_SECRET?
game-data:
  managementPort: 18106
  httpPort: 18106
  maxReplicas: 4
  terminationGracePeriodSeconds: 70
  uses: [database, redis, kafka]
  env:
    GAME_AUDIT_REPLICATIONFACTOR: "3"
    GAME_AUDIT_MININSYNCREPLICAS: "2"
  peers:
    GAME_DUBBO_GUILD_URL: game-guild
  secrets:
    - GAME_DUBBO_SECRET?
    - GAME_ADMIN_TOKEN?
    - GAME_REDIS_PASSWORD
    - GAME_DATA_CONSISTENCY_PASSWORD?
game-friend:
  managementPort: 18107
  rpcPort: 20883
  env:
    GAME_FRIEND_REQUIRETIDB: "true"
  secrets: [GAME_DUBBO_SECRET, GAME_GATE_IDENTITY_PUBLIC_KEYS, GAME_REDIS_PASSWORD]
game-chat:
  managementPort: 18108
  rpcPort: 20884
  peers:
    GAME_DUBBO_CONTENTGUARDURL: game-content-guard
  secrets: [GAME_DUBBO_SECRET, GAME_GATE_IDENTITY_PUBLIC_KEYS, GAME_REDIS_PASSWORD]
game-team:
  managementPort: 18109
  rpcPort: 20885
  terminationGracePeriodSeconds: 75
  peers:
    GAME_DUBBO_MATCHURL: game-match
  nodePeers: {game-scene: rpc}
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_GATE_IDENTITY_PUBLIC_KEYS
    - GAME_REDIS_PASSWORD
    - TEAM_VOICE_ROOM_SALT?
    - TEAM_VOICE_LIVEKIT_API_KEY?
    - TEAM_VOICE_LIVEKIT_API_SECRET?
    - TEAM_VOICE_WECHAT_APP_SECRET?
    - TEAM_VOICE_DOUYIN_RTC_APP_KEY?
game-guild:
  managementPort: 18110
  rpcPort: 20886
  terminationGracePeriodSeconds: 75
  uses: [database, redis, kafka]
  peers:
    GAME_DUBBO_CONTENTGUARDURL: game-content-guard
    GAME_DUBBO_FRIENDURL: game-friend
    GAME_DUBBO_TEAMURL: game-team
    GAME_MATCH_URL: game-match
  nodePeers: {game-scene: rpc}
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_GATE_IDENTITY_PUBLIC_KEYS
    - GAME_ASSET_OP_SECRET_GUILD?
    - MMORPG_MATCH_INTERNAL_SECRET_GUILD
    - GAME_REDIS_PASSWORD
game-trade:
  managementPort: 18111
  rpcPort: 20887
  httpPort: 18111
  peers:
    GAME_DUBBO_CONTENTGUARDURL: game-content-guard
    GAME_PLAYER_TRADE_URL: game-login
  httpPeers:
    GAME_TRADE_MALL_URL: game-mall
  nodePeers: {game-scene: rpc}
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_GATE_IDENTITY_PUBLIC_KEYS
    - GAME_ASSET_OP_SECRET_TRADE?
    - GAME_MALL_GATEWAY_SECRET?
    - GAME_MALL_DELIVERY_SECRET?
    - GAME_PLAYER_TRADE_SECRET?
    - GAME_TRADE_MANUAL_SECRET?
    - GAME_ADMIN_TOKEN?
    - GAME_REDIS_PASSWORD
game-battle:
  managementPort: 18112
  clientPort: 12000
  clientHostVar: GAME_BATTLE_CLIENT_ADVERTISE_HOST
  clientPortVar: GAME_BATTLE_ADVERTISE_PORT
  nodePorts: {rpc: 21200}
  autoscale: false
  cpu: 1000m
  memory: 1536Mi
  terminationGracePeriodSeconds: 360
  uses: [redis, kafka]
  env:
    KAFKA_TOPIC_REPLICATION_FACTOR: "3"
    GAME_BATTLE_PLANNED_DRAIN_BUDGET: 300s
  peers:
    GAME_DUBBO_MATCHURL: game-match
  nodePeers: {game-scene: rpc}
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_BATTLE_TOKEN_SECRET
    - MMORPG_MATCH_OUTCOME_SECRET_BATTLE
    - MATCH_PROBE_SECRET
    - GAME_REDIS_PASSWORD
    - GAME_ADMIN_TOKEN?
    - MMORPG_PVE_LLM_API_KEY?
game-match:
  managementPort: 18113
  rpcPort: 20888
  terminationGracePeriodSeconds: 75
  uses: [database, redis, kafka]
  env:
    KAFKA_TOPIC_REPLICATION_FACTOR: "3"
    GAME_MATCH_FRIEND_ENABLED: "true"
    GAME_MATCH_CHAT_ENABLED: "true"
    GAME_MATCH_MAIL_ENABLED: "true"
  peers:
    GAME_DUBBO_INBOXURL: game-inbox
  singlePeers:
    GAME_DUBBO_CONTENTGUARDURL: game-content-guard
    GAME_DUBBO_FRIENDURL: game-friend
    GAME_DUBBO_CHATURL: game-chat
    GAME_MATCH_MAILURL: game-mail
  hostPeers:
    GAME_RANK_RPC_HOST: game-rank
  nodePeers: {game-scene: rpc, game-battle: rpc}
  podNamespaceVar: GAME_MATCH_BATTLE_POD_NAMESPACE
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_GATE_IDENTITY_PUBLIC_KEYS
    - GAME_SPECTATE_TOKEN_SECRET?
    - MMORPG_INTERNAL_SECRET_SCENE
    - MMORPG_PLAYER_INBOX_SECRET_MATCH
    - MMORPG_MATCH_INTERNAL_SECRET_GUILD
    - MMORPG_MATCH_OUTCOME_SECRET_BATTLE
    - MATCH_PROBE_SECRET
    - RANK_PRODUCER_SECRET_MATCH
    - MAIL_PRODUCER_SECRET_MATCH?
    - GAME_ADMIN_TOKEN?
    - MMORPG_MATCH_OPS_SECRET?
    - MMORPG_MATCH_MANUAL_RESOLUTION_SECRET?
    - GAME_REDIS_PASSWORD
game-mail:
  managementPort: 18116
  rpcPort: 20916
  nodePeers: {game-scene: rpc}
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_GATE_IDENTITY_PUBLIC_KEYS
    - GAME_ASSET_OP_SECRET_MAIL
    - GAME_REDIS_PASSWORD
    - MAIL_PRODUCER_SECRET_ADMIN?
    - MAIL_PRODUCER_SECRET_BATTLE?
    - MAIL_PRODUCER_SECRET_GUILD?
    - MAIL_PRODUCER_SECRET_MATCH?
    - MAIL_PRODUCER_SECRET_RANK?
    - MAIL_PRODUCER_SECRET_TRADE?
game-rank:
  managementPort: 18117
  rpcPort: 20917
  peers:
    GAME_RANK_MAILURL: game-mail
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_GATE_IDENTITY_PUBLIC_KEYS
    - MAIL_PRODUCER_SECRET_RANK
    - GAME_REDIS_PASSWORD
    - RANK_PRODUCER_SECRET_ADMIN?
    - RANK_PRODUCER_SECRET_BATTLE?
    - RANK_PRODUCER_SECRET_GUILD?
    - RANK_PRODUCER_SECRET_MATCH?
game-inbox:
  managementPort: 18118
  rpcPort: 20918
  httpPort: 18118
  nodePeers: {game-scene: rpc}
  secrets:
    - GAME_DUBBO_SECRET
    - MMORPG_INTERNAL_SECRET_SCENE
    - GAME_REDIS_PASSWORD
    - MMORPG_PLAYER_INBOX_SECRET_MATCH?
    - GAME_INBOX_ADMIN_TOKEN?
game-content-guard:
  managementPort: 18119
  rpcPort: 20919
  uses: [redis]
  peers:
    GAME_LOGIN_URL: game-login
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_REDIS_PASSWORD
    - GAME_WECHAT_APP_SECRET?
    - GAME_DOUYIN_APP_SECRET?
game-mall:
  managementPort: 18121
  httpPort: 18120
  maxReplicas: 4
  uses: [database]
  env:
    GAME_MALL_BIND_ADDRESS: 0.0.0.0
  secrets:
    - GAME_MALL_GATEWAY_SECRET
    - GAME_MALL_PAYMENT_SECRET
    - GAME_MALL_DELIVERY_SECRET?
    - GAME_MALL_ADMIN_SECRET?
game-payment:
  managementPort: 18125
  rpcPort: 20920
  httpPort: 18122
  publicPath: /notify
  maxReplicas: 4
  terminationGracePeriodSeconds: 60
  uses: [database]
  env:
    GAME_PAYMENT_NOTIFY_ADDRESS: 0.0.0.0
  peers:
    GAME_DUBBO_LOGINURL: game-login
  httpPeers:
    GAME_PAYMENT_MALL_BASE_URL: game-mall
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_GATE_IDENTITY_PUBLIC_KEYS
    - GAME_MALL_PAYMENT_SECRET
    - PAYMENT_DEVPAY_SECRET?
    - PAYMENT_WECHATPAY_PRIVATE_KEY?
    - PAYMENT_WECHATPAY_APIV3_KEY?
    - PAYMENT_WECHATPAY_PUBLIC_KEY?
    - PAYMENT_ALIPAY_PRIVATE_KEY?
    - PAYMENT_ALIPAY_PUBLIC_KEY?
    - PAYMENT_WECHAT_MINIGAME_APP_SECRET?
    - PAYMENT_WECHAT_MINIGAME_APP_KEY?
    - PAYMENT_WECHAT_MINIGAME_PUSH_TOKEN?
    - PAYMENT_WECHAT_MINIGAME_ENCODING_AES_KEY?
    - PAYMENT_DOUYIN_PUSH_TOKEN?
    - PAYMENT_APPLE_PRIVATE_KEY?
    - PAYMENT_APPLE_ROOT_CERTIFICATES?
    - PAYMENT_GOOGLE_PRIVATE_KEY?
game-gm-admin:
  managementPort: 18129
  httpPort: 18128
  autoscale: false
  cpu: 250m
  memory: 768Mi
  env:
    GAME_GM_BIND_ADDRESS: 0.0.0.0
    GAME_GM_ALLOW_INSECURE_INTERNAL_GATEWAY: "true"
  # 下游地址总是给：没有对应的口令或开关，那条通道照样是关的
  peers:
    GAME_DUBBO_MAILURL: game-mail
    GAME_DUBBO_MATCHURL: game-match
    GAME_DUBBO_LOGINURL: game-login
    GAME_DUBBO_RANKURL: game-rank
  httpPeers:
    GAME_GM_GATEWAY_URL: game-data
    GAME_GM_OPS_MALLURL: game-mall
    GAME_GM_OPS_INBOXURL: game-inbox
    GAME_GM_OPS_TRADEURL: game-trade
  # 在线玩家命令直连玩家所在的 scene
  nodePeers: {game-scene: rpc}
  secrets:
    - GAME_DUBBO_SECRET
    - GAME_ADMIN_TOKEN
    - GAME_REDIS_PASSWORD
    - MAIL_PRODUCER_SECRET_ADMIN?
    - MMORPG_MATCH_OPS_SECRET?
    - MMORPG_MATCH_MANUAL_RESOLUTION_SECRET?
    - MMORPG_GM_PLAYER_COMMAND_SECRET?
    - GAME_MALL_ADMIN_SECRET?
    - GAME_INBOX_ADMIN_TOKEN?
    - GAME_TRADE_MANUAL_SECRET?
    - RANK_PRODUCER_SECRET_ADMIN?
{{- end -}}
