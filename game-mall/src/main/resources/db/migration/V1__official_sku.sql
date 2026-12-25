-- 固定上游 mall dcaa93b3 的 PMS/OMS 游戏适配；由发布步骤 java -jar game-mall.jar --migrate 执行，只建缺的表。
-- 不执行 DROP，不导入账号/样例数据，不在应用启动时自动建表。
-- 本版本库名必须等于 game.namespace，不与另一版商城/实物电商数据库混用。
CREATE TABLE IF NOT EXISTS commerce_schema_version (
  version INT PRIMARY KEY,
  storage_contract VARCHAR(80) NOT NULL
);
CREATE TABLE IF NOT EXISTS commerce_buyer_guard (buyer_id VARCHAR(20) PRIMARY KEY);
CREATE TABLE IF NOT EXISTS pms_sku_stock (
  id BIGINT PRIMARY KEY,
  product_id BIGINT NOT NULL,
  sku_code VARCHAR(64) NOT NULL,
  price_minor BIGINT NOT NULL,
  currency VARCHAR(16) NOT NULL,
  stock INT NOT NULL,
  lock_stock INT NOT NULL DEFAULT 0,
  published INT NOT NULL DEFAULT 0,
  catalog_revision BIGINT NOT NULL DEFAULT 0,
  CHECK (price_minor > 0), CHECK (stock >= 0), CHECK (lock_stock >= 0 AND lock_stock <= stock)
);
-- 订单号是随机 UUID，直接当主键；不设自增 id：那样全服每一单都写在表的末尾，加节点也分不出去。
-- work_shard 是工作分片号（订单号低 64 位对 64 取模，插入时写定、之后不改），只给到期扫描的索引打头：一个写入末尾变成 64 个。
CREATE TABLE IF NOT EXISTS oms_order (
  order_sn VARCHAR(36) PRIMARY KEY,
  buyer_id VARCHAR(20) NOT NULL,
  request_id VARBINARY(128) NOT NULL,
  sku_id BIGINT NOT NULL,
  quantity INT NOT NULL,
  pay_amount BIGINT NOT NULL,
  currency VARCHAR(16) NOT NULL,
  status INT NOT NULL,
  create_time_ms BIGINT NOT NULL,
  payment_deadline_ms BIGINT NOT NULL,
  payment_time_ms BIGINT NULL,
  work_shard INT NOT NULL,
  CONSTRAINT uk_mall_order_request UNIQUE (buyer_id,request_id),
  INDEX idx_commerce_buyer_status (buyer_id,status),
  -- 玩家的订单列表按下单先后翻页（MallOrderStore.list），一页只读这一页，不随历史订单变多而变慢。
  INDEX idx_commerce_buyer_created (buyer_id,create_time_ms,order_sn),
  -- 过期未付款订单的清理（MallOrderStore.expireOverdueOrders），人工处置列表（ManualAdminStore.list）列出全部片号也走它。
  INDEX idx_commerce_status_deadline (work_shard,status,payment_deadline_ms),
  CHECK (quantity > 0), CHECK (pay_amount > 0)
);
CREATE TABLE IF NOT EXISTS oms_order_item (
  order_sn VARCHAR(36) PRIMARY KEY,
  product_id BIGINT NOT NULL,
  product_sku_id BIGINT NOT NULL,
  product_sku_code VARCHAR(64) NOT NULL,
  product_quantity INT NOT NULL,
  product_price_minor BIGINT NOT NULL
);
CREATE TABLE IF NOT EXISTS commerce_payment_receipt (
  channel VARBINARY(32) NOT NULL,
  transaction_id VARBINARY(128) NOT NULL,
  order_sn VARCHAR(36) NULL,
  amount_minor BIGINT NOT NULL,
  currency VARCHAR(16) NOT NULL,
  revision INT NOT NULL DEFAULT 0,
  fact VARCHAR(8) NOT NULL DEFAULT 'PAID',
  PRIMARY KEY (channel,transaction_id),
  CONSTRAINT uk_mall_payment_order UNIQUE (order_sn),
  CHECK (revision >= 0),
  CHECK (fact IN ('PAID','REVOKED')),
  CHECK ((MOD(revision, 2) = 1 AND fact = 'REVOKED') OR (MOD(revision, 2) = 0 AND fact = 'PAID'))
);
CREATE TABLE IF NOT EXISTS commerce_abnormal_payment (
  channel VARBINARY(32) NOT NULL,
  transaction_id VARBINARY(128) NOT NULL,
  order_sn VARCHAR(36) NOT NULL,
  reason VARCHAR(24) NOT NULL,
  created_ms BIGINT NOT NULL,
  PRIMARY KEY (channel,transaction_id),
  INDEX idx_commerce_abnormal_order (order_sn),
  CHECK (reason IN ('DUPLICATE_PAYMENT','AMOUNT_MISMATCH','CURRENCY_MISMATCH')),
  CHECK (created_ms >= 0)
);
CREATE TABLE IF NOT EXISTS commerce_delivery_intent (
  order_sn VARCHAR(36) PRIMARY KEY,
  buyer_id VARCHAR(20) NOT NULL,
  sku_id BIGINT NOT NULL,
  quantity INT NOT NULL,
  status VARCHAR(24) NOT NULL,
  created_ms BIGINT NOT NULL,
  -- 待办按订单号翻页（DeliveryStore.afterOrder），不按时刻：按时刻排的话，全服每一笔付款都写在 PENDING 那一段的末尾。
  INDEX idx_commerce_delivery_pending(status,order_sn)
);
-- 每一次内部签名请求都写一行。work_shard 是 nonce 内容散列到的工作分片号，只给过期清理的索引打头。
CREATE TABLE IF NOT EXISTS commerce_request_nonce (
  caller_role VARCHAR(16) NOT NULL,
  nonce VARBINARY(128) NOT NULL,
  work_shard INT NOT NULL,
  expires_ms BIGINT NOT NULL,
  PRIMARY KEY (caller_role,nonce),
  INDEX idx_commerce_nonce_expiry (work_shard,expires_ms)
);
-- 仅在全部DDL成功后登记版本；重复安装必须显式检查已有版本，不覆盖旧事实。
-- 游戏交付扩展：仅创建新的可靠合同表，绝不修改已经支付订单的事实。
-- 发放物二选一：物品（item_config_id × count_per_unit）或货币（currency_type × currency_amount，如充值灵石包）；下单时冻结进 commerce_order_grant。
-- 货币种类 0 是银两（CurrencyType 枚举），有没有货币发放看 currency_amount 是否大于 0。
CREATE TABLE IF NOT EXISTS commerce_sku_grant (sku_id BIGINT PRIMARY KEY,item_config_id INT NOT NULL,count_per_unit INT NOT NULL,currency_type INT NOT NULL DEFAULT 0,currency_amount BIGINT NOT NULL DEFAULT 0,title VARCHAR(128) NOT NULL,
  CHECK ((item_config_id>0 AND count_per_unit>0 AND count_per_unit<=4096 AND currency_type=0 AND currency_amount=0) OR (item_config_id=0 AND count_per_unit=0 AND currency_type IN (0,1,2) AND currency_amount>0 AND currency_amount<=9000000000000000)));
CREATE TABLE IF NOT EXISTS commerce_order_grant (order_sn VARCHAR(36) PRIMARY KEY,item_config_id INT NOT NULL,count_per_unit INT NOT NULL,currency_type INT NOT NULL DEFAULT 0,currency_amount BIGINT NOT NULL DEFAULT 0,title VARCHAR(128) NOT NULL);
CREATE TABLE IF NOT EXISTS commerce_delivery_receipt (order_sn VARCHAR(36) PRIMARY KEY,trade_order_id VARCHAR(20) NOT NULL,state VARCHAR(24) NOT NULL,proof VARCHAR(64) NOT NULL);
CREATE TABLE IF NOT EXISTS commerce_refund_intent (
  channel VARBINARY(32) NOT NULL,
  transaction_id VARBINARY(128) NOT NULL,
  order_sn VARCHAR(36) NOT NULL,
  source VARCHAR(24) NOT NULL,
  status VARCHAR(24) NOT NULL,
  close_reason VARCHAR(64) NULL,
  PRIMARY KEY (channel,transaction_id),
  INDEX idx_commerce_refund_pending (status,order_sn,channel,transaction_id),
  CHECK (source IN ('CANCELLED_LATE','DELIVERY_REJECTED','DUPLICATE_PAYMENT','AMOUNT_MISMATCH','CURRENCY_MISMATCH')),
  CHECK (status IN ('PENDING','REFUNDED','MANUAL','REVOKED'))
);
CREATE TABLE IF NOT EXISTS commerce_refund_receipt (
  channel VARBINARY(32) NOT NULL,
  payment_transaction_id VARBINARY(128) NOT NULL,
  transaction_id VARBINARY(128) NOT NULL,
  order_sn VARCHAR(36) NOT NULL,
  amount_minor BIGINT NOT NULL,
  currency VARCHAR(16) NOT NULL,
  PRIMARY KEY (channel,payment_transaction_id),
  UNIQUE (channel,transaction_id)
);
CREATE TABLE IF NOT EXISTS commerce_reversal_intent (
  order_sn VARCHAR(36) PRIMARY KEY,
  revision INT NOT NULL,
  status VARCHAR(24) NOT NULL,
  updated_ms BIGINT NOT NULL,
  INDEX idx_commerce_reversal_pending (status,order_sn),
  CHECK (revision > 0),
  CHECK (status IN ('PENDING','REVERSED','DELIVERED','REFUND_PENDING','MANUAL')),
  CHECK (updated_ms >= 0)
);
CREATE TABLE IF NOT EXISTS commerce_reversal_receipt (
  order_sn VARCHAR(36) NOT NULL,
  revision INT NOT NULL,
  trade_order_id VARCHAR(20) NOT NULL,
  state VARCHAR(24) NOT NULL,
  proof VARCHAR(64) NOT NULL,
  PRIMARY KEY (order_sn,revision)
);
-- 成功的目录命令与响应快照同事务提交，不允许后台覆写订单或支付终态。
-- 后台下发的命令 request_id 就是双人复核批准号；proposer / approver 是身份提供方主体，不带批准记录（系统补齐、本机放开）时为 NULL。
CREATE TABLE IF NOT EXISTS commerce_admin_command (
  actor VARBINARY(64) NOT NULL,
  request_id VARBINARY(128) NOT NULL,
  command_type VARCHAR(16) NOT NULL,
  request_digest VARCHAR(64) NOT NULL,
  result_json MEDIUMTEXT NOT NULL,
  created_ms BIGINT NOT NULL,
  proposer VARBINARY(64) NULL,
  approver VARBINARY(64) NULL,
  PRIMARY KEY(actor,request_id)
);
CREATE TABLE IF NOT EXISTS commerce_mock_transaction (
  kind VARCHAR(8) NOT NULL,
  order_sn VARCHAR(36) NOT NULL,
  request_id VARBINARY(128) NOT NULL,
  transaction_id VARBINARY(128) NOT NULL,
  payment_transaction_id VARBINARY(128) NOT NULL,
  amount_minor BIGINT NOT NULL,
  currency VARCHAR(16) NOT NULL,
  created_ms BIGINT NOT NULL,
  applied INT NOT NULL DEFAULT 0,
  PRIMARY KEY(kind,order_sn), UNIQUE(kind,request_id), UNIQUE(transaction_id),
  INDEX idx_commerce_mock_pending(kind,applied,order_sn),
  CHECK (kind IN ('PAYMENT','REFUND')), CHECK (amount_minor>0), CHECK (created_ms>=0), CHECK (applied IN (0,1))
);
-- 寄售关联同一OMS订单，不建立第二套订单或玩家游戏货币余额。
CREATE TABLE IF NOT EXISTS commerce_consignment (
  listing_id VARCHAR(20) PRIMARY KEY,
  seller_player_id VARCHAR(20) NOT NULL,
  seller_account VARBINARY(191) NOT NULL,
  market_zone BIGINT NOT NULL,
  asset_kind VARCHAR(16) NOT NULL,
  asset_currency_type INT NULL,
  escrow_reference VARCHAR(32) NOT NULL,
  escrow_proof VARCHAR(64) NOT NULL,
  request_digest VARCHAR(64) NOT NULL,
  title VARCHAR(128) NOT NULL,
  price_fen BIGINT NOT NULL,
  fee_bps INT NOT NULL,
  cooling_ms BIGINT NOT NULL,
  notice_end_ms BIGINT NOT NULL,
  sale_end_ms BIGINT NOT NULL,
  state VARCHAR(24) NOT NULL,
  current_order_sn VARCHAR(36) NULL,
  designated_buyer_account VARBINARY(191) NULL,
  created_ms BIGINT NOT NULL,
  UNIQUE(escrow_reference),
  INDEX idx_consignment_state(state,listing_id),
  CHECK(price_fen>0), CHECK(fee_bps>=0 AND fee_bps<=10000), CHECK(cooling_ms>=0)
);
CREATE TABLE IF NOT EXISTS commerce_consignment_order (
  order_sn VARCHAR(36) PRIMARY KEY,
  listing_id VARCHAR(20) NOT NULL,
  buyer_account VARBINARY(191) NOT NULL,
  buyer_owner_revision VARBINARY(20) NOT NULL,
  request_id VARBINARY(128) NOT NULL,
  seller_account VARBINARY(191) NOT NULL,
  escrow_reference VARCHAR(32) NOT NULL,
  escrow_proof VARCHAR(64) NOT NULL,
  fee_bps INT NOT NULL,
  cooling_ms BIGINT NOT NULL,
  -- 等于 oms_order.create_time_ms（同一事务写入），买家的寄售订单列表按它翻页（MallOrderStore.listConsignments）。
  created_ms BIGINT NOT NULL,
  INDEX idx_consignment_order_listing(listing_id),
  INDEX idx_consignment_order_buyer(buyer_account,created_ms,order_sn),
  UNIQUE(buyer_account,request_id)
);
CREATE TABLE IF NOT EXISTS commerce_seller_guard(account VARBINARY(191) PRIMARY KEY);
CREATE TABLE IF NOT EXISTS commerce_seller_income (
  order_sn VARCHAR(36) PRIMARY KEY,
  account VARBINARY(191) NOT NULL,
  gross_fen BIGINT NOT NULL,
  fee_fen BIGINT NOT NULL,
  net_fen BIGINT NOT NULL,
  reserved_fen BIGINT NOT NULL DEFAULT 0,
  paid_fen BIGINT NOT NULL DEFAULT 0,
  forfeited_fen BIGINT NOT NULL DEFAULT 0,
  dispute_frozen_fen BIGINT NOT NULL DEFAULT 0,
  dispute_case_id VARCHAR(64) NULL,
  available_ms BIGINT NOT NULL,
  INDEX idx_seller_income(account,order_sn),
  CHECK(gross_fen>0), CHECK(fee_fen>=0 AND net_fen>=0), CHECK(fee_fen+net_fen=gross_fen),
  CHECK(reserved_fen>=0 AND paid_fen>=0 AND forfeited_fen>=0 AND dispute_frozen_fen>=0 AND reserved_fen+paid_fen+forfeited_fen+dispute_frozen_fen<=net_fen)
);
CREATE TABLE IF NOT EXISTS commerce_withdrawal (
  withdrawal_id VARCHAR(36) PRIMARY KEY,
  account VARBINARY(191) NOT NULL,
  request_id VARBINARY(128) NOT NULL,
  amount_fen BIGINT NOT NULL,
  state VARCHAR(24) NOT NULL,
  channel VARBINARY(32) NULL,
  transaction_id VARBINARY(128) NULL,
  created_ms BIGINT NOT NULL,
  UNIQUE(account,request_id),
  INDEX idx_withdrawal_pending(state,withdrawal_id),
  CHECK(amount_fen>0)
);
CREATE TABLE IF NOT EXISTS commerce_withdrawal_allocation (
  withdrawal_id VARCHAR(36) NOT NULL,
  order_sn VARCHAR(36) NOT NULL,
  amount_fen BIGINT NOT NULL,
  PRIMARY KEY(withdrawal_id,order_sn),
  CHECK(amount_fen>0)
);
CREATE TABLE IF NOT EXISTS commerce_withdrawal_receipt (
  withdrawal_id VARCHAR(36) PRIMARY KEY,
  channel VARBINARY(32) NOT NULL,
  transaction_id VARBINARY(128) NOT NULL,
  amount_fen BIGINT NOT NULL,
  successful INT NOT NULL,
  UNIQUE(channel,transaction_id)
);
CREATE TABLE IF NOT EXISTS commerce_consignment_return (
  listing_id VARCHAR(20) PRIMARY KEY,
  return_proof VARCHAR(64) NOT NULL
);
-- 本地mock出款原件与结算回执分事务，支持两个提交窗口的同单恢复。
CREATE TABLE IF NOT EXISTS commerce_mock_payout (
  withdrawal_id VARCHAR(36) PRIMARY KEY,
  request_id VARBINARY(128) NOT NULL,
  transaction_id VARBINARY(128) NOT NULL,
  amount_fen BIGINT NOT NULL,
  successful INT NOT NULL,
  created_ms BIGINT NOT NULL,
  applied INT NOT NULL DEFAULT 0,
  UNIQUE(request_id), UNIQUE(transaction_id),
  INDEX idx_mock_payout_pending(applied,withdrawal_id),
  CHECK(amount_fen>0), CHECK(successful IN (0,1)), CHECK(applied IN (0,1))
);

CREATE TABLE IF NOT EXISTS commerce_official_owner (
  order_sn VARCHAR(36) PRIMARY KEY,
  buyer_account VARBINARY(191) NOT NULL,
  buyer_owner_revision VARBINARY(20) NOT NULL,
  INDEX idx_official_owner(buyer_account,buyer_owner_revision,order_sn)
);

-- 印记须与 MallSchemaVerifier.STORAGE_CONTRACT 一致。之前装的库对不上就拒启，要清库重装（项目未上线，不写升级脚本）。
-- 已有版本行就不动它：旧库的旧印记留着，启动核对据此拒启。
INSERT IGNORE INTO commerce_schema_version(version,storage_contract) VALUES (1,'mall-game-official-sku-v7-scattered-writes');
