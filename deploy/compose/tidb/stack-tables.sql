-- 由全模块 PbMysql 注册表与帮战/江湖/评级发件箱精确导出的整栈开发库业务表（仅 dev compose 预建表）。

CREATE TABLE IF NOT EXISTS `audit_replay_line` (
  `file_sha256` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:1',
  `line_no` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `tx_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `at_ms` bigint NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `outcome` MEDIUMTEXT COMMENT 'pb:5',
  PRIMARY KEY (`file_sha256`,`line_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='audit_replay_line';

CREATE TABLE IF NOT EXISTS `friend` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `friend_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `since_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  PRIMARY KEY (`player_id`,`friend_player_id`) /*T![clustered_index] NONCLUSTERED */,
  INDEX `idx_friend_0` (`friend_player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci /*T! SHARD_ROW_ID_BITS=4 PRE_SPLIT_REGIONS=4 */ COMMENT='friend';

CREATE TABLE IF NOT EXISTS `friend_block` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `blocked_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `since_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  PRIMARY KEY (`player_id`,`blocked_player_id`) /*T![clustered_index] NONCLUSTERED */,
  INDEX `idx_friend_block_0` (`blocked_player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci /*T! SHARD_ROW_ID_BITS=4 PRE_SPLIT_REGIONS=4 */ COMMENT='friend_block';

CREATE TABLE IF NOT EXISTS `friend_capacity` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `friend_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  PRIMARY KEY (`player_id`) /*T![clustered_index] NONCLUSTERED */,
  INDEX `idx_friend_capacity_0` (`friend_count`,`created_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci /*T! SHARD_ROW_ID_BITS=4 PRE_SPLIT_REGIONS=4 */ COMMENT='friend_capacity';

CREATE TABLE IF NOT EXISTS `friend_request` (
  `from_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `to_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `request_time_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `status` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  PRIMARY KEY (`from_player_id`,`to_player_id`) /*T![clustered_index] NONCLUSTERED */,
  INDEX `idx_friend_request_0` (`to_player_id`,`status`),
  INDEX `idx_friend_request_1` (`status`,`updated_ms`),
  INDEX `idx_friend_request_2` (`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci /*T! SHARD_ROW_ID_BITS=4 PRE_SPLIT_REGIONS=4 */ COMMENT='friend_request';

CREATE TABLE IF NOT EXISTS `guild` (
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `name` MEDIUMTEXT COMMENT 'pb:2',
  `leader_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `level` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `announcement` MEDIUMTEXT COMMENT 'pb:5',
  `create_time_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `max_members` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `zone_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `score` bigint NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `funds` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `name_norm` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:11',
  `score_version` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `renamed_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `emblem_skin_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `unlocked_emblem_bits` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  PRIMARY KEY (`guild_id`),
  INDEX `idx_guild_0` (`zone_id`),
  INDEX `idx_guild_1` (`leader_id`),
  UNIQUE KEY `uk_guild` (`name_norm`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild';

CREATE TABLE IF NOT EXISTS `guild_activity_progress` (
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `activity_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `period_key` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `progress` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `threshold_reached` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `funds_granted` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:6',
  PRIMARY KEY (`guild_id`,`activity_id`,`period_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_activity_progress';

CREATE TABLE IF NOT EXISTS `guild_activity_result_poison` (
  `partition_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `offset_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `payload` MEDIUMBLOB COMMENT 'pb:3',
  `topic` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:4',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`topic`,`partition_id`,`offset_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_activity_result_poison';

CREATE TABLE IF NOT EXISTS `guild_activity_reward_owed` (
  `reward_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `activity_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `period_key` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `payload` MEDIUMBLOB COMMENT 'pb:6',
  `status` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `op_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `next_attempt_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  PRIMARY KEY (`reward_id`),
  INDEX `idx_guild_activity_reward_owed_0` (`status`,`next_attempt_ms`,`reward_id`),
  INDEX `idx_guild_activity_reward_owed_1` (`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_activity_reward_owed';

CREATE TABLE IF NOT EXISTS `guild_activity_slot` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `lobby_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `cooldown_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  PRIMARY KEY (`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_activity_slot';

CREATE TABLE IF NOT EXISTS `guild_application` (
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `apply_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `expire_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  PRIMARY KEY (`guild_id`,`player_id`),
  INDEX `idx_guild_application_0` (`player_id`),
  INDEX `idx_guild_application_1` (`expire_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_application';

CREATE TABLE IF NOT EXISTS `guild_asset_op` (
  `op_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `stream` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `seq` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `kind` int NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `status` int NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `durable` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `attempts` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `next_attempt_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `deadline_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `payload` MEDIUMBLOB COMMENT 'pb:12',
  `ref_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `ref_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `period_key` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `contribution_delta` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `funds_delta` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `reason_tip_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:20',
  `lease_until_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:21',
  `lease_token` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:22',
  `tx_type` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:23',
  `last_outcome` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:24',
  `last_reason` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:25',
  `stream_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:26',
  `resolved_by` MEDIUMTEXT COMMENT 'pb:27',
  `resolve_reason` MEDIUMTEXT COMMENT 'pb:28',
  `last_send_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:29',
  PRIMARY KEY (`op_id`),
  INDEX `idx_guild_asset_op_0` (`status`,`next_attempt_ms`,`op_id`,`player_id`),
  INDEX `idx_guild_asset_op_1` (`guild_id`,`op_id`),
  INDEX `idx_guild_asset_op_2` (`player_id`,`stream`,`stream_epoch`,`status`,`seq`),
  UNIQUE KEY `uk_guild_asset_op` (`player_id`,`stream`,`stream_epoch`,`seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_asset_op';

CREATE TABLE IF NOT EXISTS `guild_client_request` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `client_request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `op_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  PRIMARY KEY (`player_id`,`client_request_id`),
  INDEX `idx_guild_client_request_0` (`created_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_client_request';

CREATE TABLE IF NOT EXISTS `guild_daily_counter` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `counter_kind` int NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `ref_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `period_key` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `used_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  PRIMARY KEY (`player_id`,`counter_kind`,`ref_id`,`period_key`),
  INDEX `idx_guild_daily_counter_0` (`period_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_daily_counter';

CREATE TABLE IF NOT EXISTS `guild_member` (
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `role` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `join_time_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `last_active_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `contribution_total` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `contribution_balance` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  PRIMARY KEY (`guild_id`,`player_id`),
  UNIQUE KEY `uk_guild_member` (`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_member';

CREATE TABLE IF NOT EXISTS `guild_name_hold` (
  `hold_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `name_norm` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:2',
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `held_until_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  PRIMARY KEY (`hold_id`),
  UNIQUE KEY `uk_guild_name_hold` (`name_norm`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_name_hold';

CREATE TABLE IF NOT EXISTS `guild_player_op_seq` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `stream` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `next_seq` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`player_id`,`stream`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_player_op_seq';

CREATE TABLE IF NOT EXISTS `guild_player_state` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  PRIMARY KEY (`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_player_state';

CREATE TABLE IF NOT EXISTS `guild_trial_battle` (
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `activity_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `context_proto` MEDIUMBLOB COMMENT 'pb:4',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `result_hash` MEDIUMBLOB COMMENT 'pb:7',
  `result_proto` MEDIUMBLOB COMMENT 'pb:8',
  `next_inspect_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  PRIMARY KEY (`battle_id`),
  INDEX `idx_guild_trial_battle_0` (`state`,`next_inspect_ms`),
  INDEX `idx_guild_trial_battle_1` (`guild_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_trial_battle';

CREATE TABLE IF NOT EXISTS `guild_trial_launch` (
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `original_proto` MEDIUMBLOB COMMENT 'pb:4',
  `request_digest` MEDIUMBLOB COMMENT 'pb:5',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `cancel_receipt` MEDIUMBLOB COMMENT 'pb:8',
  `next_check_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `check_attempts` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `realtime_end_tip` MEDIUMBLOB COMMENT 'pb:11',
  PRIMARY KEY (`request_id`) /*T![clustered_index] NONCLUSTERED */,
  INDEX `idx_guild_trial_launch_0` (`state`,`updated_ms`),
  INDEX `idx_guild_trial_launch_1` (`battle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci /*T! SHARD_ROW_ID_BITS=4 PRE_SPLIT_REGIONS=4 */ COMMENT='guild_trial_launch';

CREATE TABLE IF NOT EXISTS `guild_trial_launch_role` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `account` MEDIUMTEXT COMMENT 'pb:3',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`player_id`,`request_id`) /*T![clustered_index] NONCLUSTERED */,
  INDEX `idx_guild_trial_launch_role_0` (`request_id`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci /*T! SHARD_ROW_ID_BITS=4 PRE_SPLIT_REGIONS=4 */ COMMENT='guild_trial_launch_role';

CREATE TABLE IF NOT EXISTS `guild_trial_lobby` (
  `lobby_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `activity_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `view_proto` MEDIUMBLOB COMMENT 'pb:5',
  `request_proto` MEDIUMBLOB COMMENT 'pb:6',
  `next_attempt_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `lease_token` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `lease_until_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  PRIMARY KEY (`lobby_id`),
  INDEX `idx_guild_trial_lobby_0` (`state`,`next_attempt_ms`),
  INDEX `idx_guild_trial_lobby_1` (`guild_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='guild_trial_lobby';

CREATE TABLE IF NOT EXISTS `mail_asset_op` (
  `op_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `stream` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `seq` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `stream_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `mail_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `claim_version` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `status` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `payload` MEDIUMBLOB COMMENT 'pb:9',
  `tx_type` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `attempts` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `next_attempt_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `lease_until_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `lease_token` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `last_outcome` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `last_reason` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `durable` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `reason_tip_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:20',
  `last_send_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:21',
  `resolved_by` MEDIUMTEXT COMMENT 'pb:22',
  `resolve_reason` MEDIUMTEXT COMMENT 'pb:23',
  PRIMARY KEY (`op_id`) /*T![clustered_index] NONCLUSTERED */,
  INDEX `idx_mail_asset_op_0` (`status`,`next_attempt_ms`,`op_id`,`player_id`),
  INDEX `idx_mail_asset_op_1` (`player_id`,`stream`,`stream_epoch`,`status`,`seq`),
  INDEX `idx_mail_asset_op_2` (`player_id`,`mail_id`,`claim_version`),
  INDEX `idx_mail_asset_op_3` (`mail_id`,`status`),
  UNIQUE KEY `uk_mail_asset_op` (`player_id`,`stream`,`stream_epoch`,`seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci /*T! SHARD_ROW_ID_BITS=4 PRE_SPLIT_REGIONS=4 */ COMMENT='mail_asset_op';

CREATE TABLE IF NOT EXISTS `mail_box` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  PRIMARY KEY (`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='mail_box';

CREATE TABLE IF NOT EXISTS `mail_campaign` (
  `sender_kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `campaign_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `manifest_generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `mail_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `producer` MEDIUMTEXT COMMENT 'pb:6',
  `request_hash` MEDIUMTEXT COMMENT 'pb:7',
  `title` MEDIUMTEXT COMMENT 'pb:8',
  `body` MEDIUMTEXT COMMENT 'pb:9',
  `attachments` MEDIUMBLOB COMMENT 'pb:10',
  `expire_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `expected_recipient_count` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `expected_shard_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `manifest_hash` MEDIUMTEXT COMMENT 'pb:14',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `sealed_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  PRIMARY KEY (`sender_kind`,`campaign_id`,`manifest_generation`),
  INDEX `idx_mail_campaign_0` (`mail_id`),
  UNIQUE KEY `uk_mail_campaign` (`sender_kind`,`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='mail_campaign';

CREATE TABLE IF NOT EXISTS `mail_campaign_recipient` (
  `sender_kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `campaign_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `manifest_generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `shard_index` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`sender_kind`,`campaign_id`,`manifest_generation`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='mail_campaign_recipient';

CREATE TABLE IF NOT EXISTS `mail_campaign_shard` (
  `sender_kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `campaign_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `manifest_generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `shard_index` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `shard_hash` MEDIUMTEXT COMMENT 'pb:5',
  `recipient_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  PRIMARY KEY (`sender_kind`,`campaign_id`,`manifest_generation`,`shard_index`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='mail_campaign_shard';

CREATE TABLE IF NOT EXISTS `mail_id_sequence` (
  `sequence_key` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `next_value` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  PRIMARY KEY (`sequence_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='mail_id_sequence';

CREATE TABLE IF NOT EXISTS `mail_message` (
  `mail_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `owner_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `sender_kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `request_hash` MEDIUMTEXT COMMENT 'pb:7',
  `title` MEDIUMTEXT COMMENT 'pb:8',
  `body` MEDIUMTEXT COMMENT 'pb:9',
  `attachments` MEDIUMBLOB COMMENT 'pb:10',
  `sent_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `expire_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `campaign_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `manifest_generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  PRIMARY KEY (`mail_id`) /*T![clustered_index] NONCLUSTERED */,
  INDEX `idx_mail_message_0` (`owner_player_id`,`mail_id`),
  INDEX `idx_mail_message_1` (`kind`,`expire_ms`),
  INDEX `idx_mail_message_2` (`guild_id`,`mail_id`),
  UNIQUE KEY `uk_mail_message` (`sender_kind`,`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci /*T! SHARD_ROW_ID_BITS=4 PRE_SPLIT_REGIONS=4 */ COMMENT='mail_message';

CREATE TABLE IF NOT EXISTS `mail_player_op_seq` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `stream` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `next_seq` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`player_id`,`stream`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='mail_player_op_seq';

CREATE TABLE IF NOT EXISTS `mail_request_receipt` (
  `sender_kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `mail_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `request_hash` MEDIUMTEXT COMMENT 'pb:4',
  `kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  PRIMARY KEY (`sender_kind`,`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='mail_request_receipt';

CREATE TABLE IF NOT EXISTS `mail_state` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `mail_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `read_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `deleted_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `claim_state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `current_op_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `claim_version` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `reason_tip_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  PRIMARY KEY (`player_id`,`mail_id`),
  INDEX `idx_mail_state_0` (`mail_id`,`claim_state`),
  INDEX `idx_mail_state_1` (`claim_state`,`updated_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='mail_state';

CREATE TABLE IF NOT EXISTS `match_battle_completion` (
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `format_version` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `original` MEDIUMBLOB COMMENT 'pb:3',
  `original_digest` MEDIUMBLOB COMMENT 'pb:4',
  `source_topic` MEDIUMTEXT COMMENT 'pb:5',
  `source_partition` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `source_offset` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `player_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `terminal_decision` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `placement_operation_id` MEDIUMTEXT COMMENT 'pb:10',
  `target_instance_id` MEDIUMTEXT COMMENT 'pb:11',
  `outcome_protocol_version` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `preflight_supported_version` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `preflight_instance_id` MEDIUMTEXT COMMENT 'pb:14',
  `adopted_outcome_protocol_version` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `result_published` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `retry_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `issued_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `source_kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `adopted_outcome_observed` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:20',
  PRIMARY KEY (`battle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_battle_completion';

CREATE TABLE IF NOT EXISTS `match_battle_player_completion` (
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `original` MEDIUMBLOB COMMENT 'pb:3',
  `original_digest` MEDIUMBLOB COMMENT 'pb:4',
  `owner_account` MEDIUMTEXT COMMENT 'pb:5',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `issued_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `inbox_seq` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `applied` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `retry_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  PRIMARY KEY (`battle_id`,`player_id`),
  INDEX `idx_match_battle_player_completion_0` (`applied`,`retry_ms`,`battle_id`,`player_id`),
  INDEX `idx_match_battle_player_completion_1` (`applied`,`inbox_seq`,`retry_ms`,`battle_id`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_battle_player_completion';

CREATE TABLE IF NOT EXISTS `match_battle_report` (
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `match_mode` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `battle_config_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `envelope` MEDIUMBLOB COMMENT 'pb:5',
  `envelope_digest` MEDIUMBLOB COMMENT 'pb:6',
  `ref_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  PRIMARY KEY (`battle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_battle_report';

CREATE TABLE IF NOT EXISTS `match_battle_script` (
  `script_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `owner_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `revision` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `content` MEDIUMBLOB COMMENT 'pb:4',
  `review_state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `approved_revision` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `approved_content` MEDIUMBLOB COMMENT 'pb:7',
  `reject_reason` MEDIUMTEXT COMMENT 'pb:8',
  `submitted_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `reviewed_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  PRIMARY KEY (`script_id`),
  INDEX `idx_match_battle_script_0` (`owner_player_id`,`submitted_ms`,`script_id`),
  INDEX `idx_match_battle_script_1` (`review_state`,`submitted_ms`,`script_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_battle_script';

CREATE TABLE IF NOT EXISTS `match_battle_script_loadout` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `match_mode` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `battle_config_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `origin` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `official_script_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `player_script_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  PRIMARY KEY (`player_id`,`match_mode`,`battle_config_id`),
  INDEX `idx_match_battle_script_loadout_0` (`player_id`,`player_script_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_battle_script_loadout';

CREATE TABLE IF NOT EXISTS `match_battle_script_review` (
  `script_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `revision` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `owner_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `approved` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `reviewer` MEDIUMTEXT COMMENT 'pb:5',
  `reason` MEDIUMTEXT COMMENT 'pb:6',
  `reviewed_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `content` MEDIUMBLOB COMMENT 'pb:8',
  PRIMARY KEY (`script_id`,`revision`),
  INDEX `idx_match_battle_script_review_0` (`reviewed_ms`,`script_id`,`revision`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_battle_script_review';

CREATE TABLE IF NOT EXISTS `match_global_challenge` (
  `challenge_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `challenger_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `target_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `config_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `challenger_account` MEDIUMTEXT COMMENT 'pb:6',
  `challenger_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `target_account` MEDIUMTEXT COMMENT 'pb:8',
  `target_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `response_payload` MEDIUMBLOB COMMENT 'pb:11',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `custom_rules_payload` MEDIUMBLOB COMMENT 'pb:14',
  PRIMARY KEY (`challenge_id`),
  INDEX `idx_match_global_challenge_0` (`target_id`,`state`,`expires_ms`),
  INDEX `idx_match_global_challenge_1` (`challenger_id`,`state`,`expires_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_challenge';

CREATE TABLE IF NOT EXISTS `match_global_direct_intent` (
  `kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `owner_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `request_high` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `request_low` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `payload` MEDIUMBLOB COMMENT 'pb:5',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `cancelled` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `owner_account` MEDIUMTEXT COMMENT 'pb:8',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `observer_exits` MEDIUMBLOB COMMENT 'pb:10',
  `admission_prepared` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `start_original` MEDIUMBLOB COMMENT 'pb:12',
  `admission_completed` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:13',
  PRIMARY KEY (`kind`,`owner_id`,`request_high`,`request_low`),
  INDEX `idx_match_global_direct_intent_0` (`admission_prepared`,`admission_completed`,`battle_id`,`kind`,`owner_id`,`request_high`,`request_low`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_direct_intent';

CREATE TABLE IF NOT EXISTS `match_global_formation` (
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `operation_id` MEDIUMTEXT COMMENT 'pb:2',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `region` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `node_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `instance_id` MEDIUMTEXT COMMENT 'pb:6',
  `host` MEDIUMTEXT COMMENT 'pb:7',
  `port` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `mode` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `config_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `members` MEDIUMBLOB COMMENT 'pb:11',
  `create_request` MEDIUMBLOB COMMENT 'pb:12',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `deadline_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `retry_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `activity_context` MEDIUMBLOB COMMENT 'pb:16',
  `requeue_on_failure` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `prepared` MEDIUMBLOB COMMENT 'pb:18',
  `spectate_public` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `tournament_context` MEDIUMBLOB COMMENT 'pb:20',
  `ai_defender_snapshots` MEDIUMBLOB COMMENT 'pb:21',
  `trial_vow_mask` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:22',
  `tactical_puzzle_context` MEDIUMBLOB COMMENT 'pb:23',
  `custom_duel_rules` MEDIUMBLOB COMMENT 'pb:24',
  `ranked_context` MEDIUMBLOB COMMENT 'pb:25',
  `is_wuxing_tower` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:26',
  PRIMARY KEY (`battle_id`),
  INDEX `idx_match_global_formation_0` (`state`,`retry_ms`),
  INDEX `idx_match_global_formation_1` (`state`,`spectate_public`,`created_ms`,`battle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_formation';

CREATE TABLE IF NOT EXISTS `match_global_join_intent` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `request_id` MEDIUMTEXT COMMENT 'pb:2',
  `ticket_record` MEDIUMBLOB COMMENT 'pb:3',
  `cancelled` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `request_high` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `request_low` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `owner_account` MEDIUMTEXT COMMENT 'pb:7',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `request_payload` MEDIUMBLOB COMMENT 'pb:9',
  `observer_exits` MEDIUMBLOB COMMENT 'pb:10',
  `admission_prepared` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `admission_ticket` MEDIUMBLOB COMMENT 'pb:12',
  `session_binding` MEDIUMTEXT COMMENT 'pb:13',
  `admission_completed` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `response_payload` MEDIUMBLOB COMMENT 'pb:15',
  PRIMARY KEY (`player_id`,`request_high`,`request_low`),
  INDEX `idx_match_global_join_intent_0` (`admission_prepared`,`admission_completed`,`cancelled`,`player_id`,`request_high`,`request_low`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_join_intent';

CREATE TABLE IF NOT EXISTS `match_global_policy` (
  `policy_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `fingerprint` MEDIUMBLOB COMMENT 'pb:2',
  PRIMARY KEY (`policy_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_policy';

CREATE TABLE IF NOT EXISTS `match_global_profile` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `payload` MEDIUMBLOB COMMENT 'pb:2',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  PRIMARY KEY (`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_profile';

CREATE TABLE IF NOT EXISTS `match_global_queue_unit` (
  `unit_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:1',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `mode` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `config_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `target_size` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `member_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `enqueued_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `not_before_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `preferred_region` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `original_tickets` MEDIUMBLOB COMMENT 'pb:11',
  `launch_original` MEDIUMBLOB COMMENT 'pb:12',
  `team_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `profile_digest` MEDIUMBLOB COMMENT 'pb:15',
  `home_zone` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  PRIMARY KEY (`unit_id`),
  INDEX `idx_match_global_queue_unit_0` (`state`,`enqueued_ms`,`unit_id`),
  INDEX `idx_match_global_queue_unit_1` (`team_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_queue_unit';

CREATE TABLE IF NOT EXISTS `match_global_queue_unit_region` (
  `unit_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:1',
  `region` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `mode` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `config_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `target_size` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `member_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `preferred_region` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `enqueued_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `not_before_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `max_rtt_ms` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `profile_digest` MEDIUMBLOB COMMENT 'pb:12',
  `home_zone` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  PRIMARY KEY (`unit_id`,`region`),
  INDEX `idx_match_global_queue_unit_region_0` (`region`,`mode`,`config_id`,`target_size`,`member_count`,`home_zone`,`preferred_region`,`enqueued_ms`,`unit_id`),
  INDEX `idx_match_global_queue_unit_region_1` (`region`,`mode`,`config_id`,`target_size`,`member_count`,`home_zone`,`enqueued_ms`,`unit_id`),
  INDEX `idx_match_global_queue_unit_region_2` (`region`,`mode`,`config_id`,`target_size`,`member_count`,`preferred_region`,`enqueued_ms`,`unit_id`),
  INDEX `idx_match_global_queue_unit_region_3` (`region`,`mode`,`config_id`,`target_size`,`member_count`,`enqueued_ms`,`unit_id`),
  INDEX `idx_match_global_queue_unit_region_4` (`expires_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_queue_unit_region';

CREATE TABLE IF NOT EXISTS `match_global_rank_outbox` (
  `source_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `source_cursor` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `entries` MEDIUMBLOB COMMENT 'pb:4',
  `payload_digest` MEDIUMBLOB COMMENT 'pb:5',
  PRIMARY KEY (`source_epoch`,`source_cursor`),
  UNIQUE KEY `uk_match_global_rank_outbox` (`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_rank_outbox';

CREATE TABLE IF NOT EXISTS `match_global_rank_source` (
  `source_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `produced_cursor` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `committed_cursor` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `board_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `stopped` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`source_epoch`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_rank_source';

CREATE TABLE IF NOT EXISTS `match_global_ticket` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `ticket` MEDIUMTEXT COMMENT 'pb:2',
  `request_id` MEDIUMTEXT COMMENT 'pb:3',
  `mode` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `config_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `team_size` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `enqueued_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `not_before_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `zone_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `rating_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `formation_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `profile` MEDIUMBLOB COMMENT 'pb:13',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `selected_region` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `team_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `preferred_region` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `owner_account` MEDIUMTEXT COMMENT 'pb:18',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `queue_unit_id` MEDIUMTEXT COMMENT 'pb:20',
  PRIMARY KEY (`player_id`),
  INDEX `idx_match_global_ticket_0` (`state`,`mode`,`config_id`,`team_size`,`enqueued_ms`),
  INDEX `idx_match_global_ticket_1` (`formation_id`),
  INDEX `idx_match_global_ticket_2` (`state`,`enqueued_ms`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_ticket';

CREATE TABLE IF NOT EXISTS `match_global_ticket_region` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `physical_region` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `ticket` MEDIUMTEXT COMMENT 'pb:3',
  `mode` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `config_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `team_size` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `preferred_region` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `enqueued_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `rating_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `rtt_ms` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  PRIMARY KEY (`player_id`,`physical_region`),
  INDEX `idx_match_global_ticket_region_0` (`physical_region`,`mode`,`config_id`,`team_size`,`preferred_region`,`enqueued_ms`,`player_id`),
  INDEX `idx_match_global_ticket_region_1` (`physical_region`,`mode`,`config_id`,`team_size`,`enqueued_ms`,`player_id`),
  INDEX `idx_match_global_ticket_region_2` (`expires_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_ticket_region';

CREATE TABLE IF NOT EXISTS `match_global_watch_head` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `request_id` MEDIUMTEXT COMMENT 'pb:2',
  PRIMARY KEY (`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_watch_head';

CREATE TABLE IF NOT EXISTS `match_global_watch_request` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `request_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:2',
  `owner_account` MEDIUMTEXT COMMENT 'pb:3',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `request_payload` MEDIUMBLOB COMMENT 'pb:5',
  `response_payload` MEDIUMBLOB COMMENT 'pb:6',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `cancelled` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `original_add` MEDIUMBLOB COMMENT 'pb:10',
  PRIMARY KEY (`player_id`,`request_id`),
  INDEX `idx_match_global_watch_request_0` (`created_ms`,`player_id`,`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_watch_request';

CREATE TABLE IF NOT EXISTS `match_global_watching` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `mark` MEDIUMTEXT COMMENT 'pb:2',
  `operation_id` MEDIUMTEXT COMMENT 'pb:3',
  `owner_account` MEDIUMTEXT COMMENT 'pb:4',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `add_request` MEDIUMBLOB COMMENT 'pb:7',
  `placement` MEDIUMBLOB COMMENT 'pb:8',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `admit_before_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `retry_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `lease_version` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `lease_until_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  PRIMARY KEY (`player_id`),
  INDEX `idx_match_global_watching_0` (`state`,`retry_ms`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_global_watching';

CREATE TABLE IF NOT EXISTS `match_grudge_applied` (
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `applied_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  PRIMARY KEY (`battle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_grudge_applied';

CREATE TABLE IF NOT EXISTS `match_grudge_log` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `peer_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `outcome_for_self` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `total_rounds` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `writ_tier` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `team_size` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `finished_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  PRIMARY KEY (`player_id`,`owner_revision`,`peer_player_id`,`battle_id`),
  INDEX `idx_match_grudge_log_0` (`player_id`,`owner_revision`,`peer_player_id`,`finished_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_grudge_log';

CREATE TABLE IF NOT EXISTS `match_grudge_relation` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `peer_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `peer_name` MEDIUMTEXT COMMENT 'pb:4',
  `wins` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `losses` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `draws` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `win_streak` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `lose_streak` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `last_battle_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `dismissed` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:11',
  PRIMARY KEY (`player_id`,`owner_revision`,`peer_player_id`),
  INDEX `idx_match_grudge_relation_0` (`player_id`,`owner_revision`,`last_battle_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_grudge_relation';

CREATE TABLE IF NOT EXISTS `match_jianghu_duel_cooldown` (
  `challenger_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `target_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `cooldown_until_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `day_key` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `daily_unmatched_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  PRIMARY KEY (`challenger_player_id`,`target_player_id`),
  INDEX `idx_match_jianghu_duel_cooldown_0` (`challenger_player_id`,`day_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_jianghu_duel_cooldown';

CREATE TABLE IF NOT EXISTS `match_jianghu_duel_invitation` (
  `duel_invite_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `writ_tier` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `team_size` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `challenger_captain_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `target_captain_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `challenger_account` MEDIUMTEXT COMMENT 'pb:7',
  `challenger_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `target_account` MEDIUMTEXT COMMENT 'pb:9',
  `target_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `zone_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `side_a_guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `side_a_guild_name` MEDIUMTEXT COMMENT 'pb:13',
  `side_b_guild_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `side_b_guild_name` MEDIUMTEXT COMMENT 'pb:15',
  `members_payload` MEDIUMBLOB COMMENT 'pb:16',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `confirm_deadline_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:20',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:21',
  PRIMARY KEY (`duel_invite_id`),
  INDEX `idx_match_jianghu_duel_invitation_0` (`target_captain_id`,`state`,`expires_ms`,`duel_invite_id`),
  INDEX `idx_match_jianghu_duel_invitation_1` (`challenger_captain_id`,`state`,`expires_ms`,`duel_invite_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_jianghu_duel_invitation';

CREATE TABLE IF NOT EXISTS `match_player_battle_report` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `summary` MEDIUMBLOB COMMENT 'pb:4',
  PRIMARY KEY (`player_id`,`created_ms`,`battle_id`),
  INDEX `idx_match_player_battle_report_0` (`player_id`,`battle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_player_battle_report';

CREATE TABLE IF NOT EXISTS `match_ranked_battle` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `team_size` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `status` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `outcome` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `player_team_index` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `total_rounds` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `participated` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `fled` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `rating_before_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `rating_after_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `rating_delta_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `tier_before` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `tier_after` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `newly_qualified` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `season_valid_matches_after` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `newly_unlocked_rewards_proto` MEDIUMBLOB COMMENT 'pb:18',
  `settled_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `character_preset_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:20',
  `pet_preset_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:21',
  `win_streak_after` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:22',
  `ended_opponent_streak` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:23',
  `revenged_rival` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:24',
  `revenged_opponent_name` MEDIUMTEXT COMMENT 'pb:25',
  `revenged_wins_after` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:26',
  `revenged_losses_after` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:27',
  PRIMARY KEY (`player_id`,`battle_id`),
  INDEX `idx_match_ranked_battle_0` (`player_id`,`settled_at_ms`,`battle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_ranked_battle';

CREATE TABLE IF NOT EXISTS `match_ranked_featured_build` (
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `build_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:2',
  `season_seal_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `starter_pet_table_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `core_skill_ids` MEDIUMTEXT COMMENT 'pb:5',
  `appearances` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `wins` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `high_tier_wins` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `featured_battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `featured_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `featured_player_name` MEDIUMTEXT COMMENT 'pb:11',
  `featured_rating_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `featured_team_size` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `featured_total_rounds` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  PRIMARY KEY (`season_id`,`build_key`),
  INDEX `idx_match_ranked_featured_build_0` (`season_id`,`high_tier_wins`,`wins`,`featured_rating_centi`),
  INDEX `idx_match_ranked_featured_build_1` (`featured_battle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_ranked_featured_build';

CREATE TABLE IF NOT EXISTS `match_ranked_player_prefs` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `character_preset_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `pet_preset_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `rule_version` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `equipped_talisman_code` MEDIUMTEXT COMMENT 'pb:5',
  `equipped_avatar_pattern_code` MEDIUMTEXT COMMENT 'pb:6',
  `equipped_card_bg_code` MEDIUMTEXT COMMENT 'pb:7',
  `equipped_title_code` MEDIUMTEXT COMMENT 'pb:8',
  `hide_talisman` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  PRIMARY KEY (`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_ranked_player_prefs';

CREATE TABLE IF NOT EXISTS `match_ranked_player_season` (
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `qualified` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `rating_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `peak_rating_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `valid_matches` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `wins` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `losses` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `draws` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `qualified_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `milestone_bits` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `final_rank` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `champion_awarded` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `current_win_streak` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `best_win_streak` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  PRIMARY KEY (`season_id`,`player_id`),
  INDEX `idx_match_ranked_player_season_0` (`player_id`,`season_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_ranked_player_season';

CREATE TABLE IF NOT EXISTS `match_ranked_reward` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `tier_value` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `item_code` MEDIUMTEXT COMMENT 'pb:5',
  `granted_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  PRIMARY KEY (`player_id`,`season_id`,`kind`,`tier_value`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_ranked_reward';

CREATE TABLE IF NOT EXISTS `match_ranked_rivalry` (
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `opponent_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `opponent_name` MEDIUMTEXT COMMENT 'pb:4',
  `wins` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `losses` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `draws` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `last_outcome` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `last_battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  PRIMARY KEY (`season_id`,`player_id`,`opponent_id`),
  INDEX `idx_match_ranked_rivalry_0` (`season_id`,`player_id`,`updated_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_ranked_rivalry';

CREATE TABLE IF NOT EXISTS `match_ranked_season` (
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `season_key` MEDIUMTEXT COMMENT 'pb:2',
  `season_name` MEDIUMTEXT COMMENT 'pb:3',
  `rank_generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `rule_version` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `start_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `end_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `battle_config_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `champion_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `champion_name` MEDIUMTEXT COMMENT 'pb:11',
  `champion_rating_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `rank_board_sealed` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:13',
  PRIMARY KEY (`season_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_ranked_season';

CREATE TABLE IF NOT EXISTS `match_rating` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `rating_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `games` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `updated_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `match_mode` int NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`player_id`,`match_mode`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_rating';

CREATE TABLE IF NOT EXISTS `match_rating_applied` (
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `match_mode` int NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `delta_a_centi` bigint NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `applied_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  PRIMARY KEY (`battle_id`),
  INDEX `idx_match_rating_applied_0` (`applied_at_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_rating_applied';

CREATE TABLE IF NOT EXISTS `match_tactical_puzzle` (
  `puzzle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `author_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `author_name` MEDIUMTEXT COMMENT 'pb:3',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `spec_revision` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `title` MEDIUMTEXT COMMENT 'pb:6',
  `hint_text` MEDIUMTEXT COMMENT 'pb:7',
  `tag_mask` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `spec_payload` MEDIUMBLOB COMMENT 'pb:9',
  `verified_battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `author_best_rounds` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `attempt_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `clear_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `global_best_rounds` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `like_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `published_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  PRIMARY KEY (`puzzle_id`),
  INDEX `idx_match_tactical_puzzle_0` (`author_player_id`,`updated_ms`,`puzzle_id`),
  INDEX `idx_match_tactical_puzzle_1` (`state`,`like_count`,`clear_count`,`puzzle_id`),
  INDEX `idx_match_tactical_puzzle_2` (`state`,`published_ms`,`puzzle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tactical_puzzle';

CREATE TABLE IF NOT EXISTS `match_tactical_puzzle_clear` (
  `puzzle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `attempts` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `cleared` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `best_rounds` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `liked` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `first_cleared_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  PRIMARY KEY (`puzzle_id`,`player_id`),
  INDEX `idx_match_tactical_puzzle_clear_0` (`player_id`,`cleared`,`updated_ms`,`puzzle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tactical_puzzle_clear';

CREATE TABLE IF NOT EXISTS `match_tournament_cheer` (
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `rewarded` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`season_id`,`player_id`),
  INDEX `idx_match_tournament_cheer_0` (`season_id`,`squad_id`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tournament_cheer';

CREATE TABLE IF NOT EXISTS `match_tournament_invite` (
  `squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `invitee_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `inviter_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  PRIMARY KEY (`squad_id`,`invitee_player_id`),
  INDEX `idx_match_tournament_invite_0` (`invitee_player_id`,`state`,`expires_ms`,`squad_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tournament_invite';

CREATE TABLE IF NOT EXISTS `match_tournament_match` (
  `match_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `phase` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `round_index` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `slot_index` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `squad_a_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `squad_b_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `lineup_a` MEDIUMBLOB COMMENT 'pb:8',
  `lineup_b` MEDIUMBLOB COMMENT 'pb:9',
  `ready_a` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `ready_b` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `winner_squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `outcome` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `featured_spectate` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `scheduled_start_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `deadline_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `finished_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:20',
  `best_of` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:21',
  `current_game_index` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:22',
  `wins_a` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:23',
  `wins_b` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:24',
  `current_leyline_element` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:25',
  `leyline_sequence` MEDIUMTEXT COMMENT 'pb:26',
  `intermission_deadline_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:27',
  `is_third_place` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:28',
  `mvp_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:29',
  `mvp_player_name` MEDIUMTEXT COMMENT 'pb:30',
  `mvp_squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:31',
  `mvp_score` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:32',
  `mvp_damage` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:33',
  `mvp_healing` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:34',
  `mvp_controls` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:35',
  `banned_leyline_a` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:36',
  `banned_leyline_b` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:37',
  PRIMARY KEY (`match_id`),
  INDEX `idx_match_tournament_match_0` (`season_id`,`phase`,`round_index`,`slot_index`),
  INDEX `idx_match_tournament_match_1` (`battle_id`),
  INDEX `idx_match_tournament_match_2` (`season_id`,`phase`,`state`,`match_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tournament_match';

CREATE TABLE IF NOT EXISTS `match_tournament_match_game` (
  `match_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `game_index` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `phase` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `leyline_element` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `winner_squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `outcome` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `finished_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  PRIMARY KEY (`match_id`,`game_index`),
  INDEX `idx_match_tournament_match_game_0` (`season_id`,`battle_id`),
  UNIQUE KEY `uk_match_tournament_match_game` (`battle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tournament_match_game';

CREATE TABLE IF NOT EXISTS `match_tournament_member` (
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `role` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `starter_slot` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `player_name` MEDIUMTEXT COMMENT 'pb:6',
  `zone_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `joined_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `class_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `gender` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `appearance_id` MEDIUMTEXT COMMENT 'pb:11',
  PRIMARY KEY (`season_id`,`player_id`),
  INDEX `idx_match_tournament_member_0` (`squad_id`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tournament_member';

CREATE TABLE IF NOT EXISTS `match_tournament_prediction` (
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `match_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `predicted_squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `round_index` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `is_third_place` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `player_name` MEDIUMTEXT COMMENT 'pb:7',
  `result_state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `earned_points` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  PRIMARY KEY (`season_id`,`player_id`,`match_id`),
  INDEX `idx_match_tournament_prediction_0` (`season_id`,`match_id`,`predicted_squad_id`),
  INDEX `idx_match_tournament_prediction_1` (`season_id`,`result_state`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tournament_prediction';

CREATE TABLE IF NOT EXISTS `match_tournament_reward` (
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `tier_kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `reward_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `final_rank` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `tier_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `gold_amount` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `attachments` MEDIUMBLOB COMMENT 'pb:9',
  `title_code` MEDIUMTEXT COMMENT 'pb:10',
  `badge_code` MEDIUMTEXT COMMENT 'pb:11',
  `delivery_state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `mail_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `claimed_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `mail_title` MEDIUMTEXT COMMENT 'pb:16',
  `mail_body` MEDIUMTEXT COMMENT 'pb:17',
  PRIMARY KEY (`season_id`,`player_id`,`tier_kind`),
  INDEX `idx_match_tournament_reward_0` (`player_id`,`season_id`,`tier_kind`),
  INDEX `idx_match_tournament_reward_1` (`delivery_state`,`updated_ms`,`reward_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tournament_reward';

CREATE TABLE IF NOT EXISTS `match_tournament_season` (
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `season_key` MEDIUMTEXT COMMENT 'pb:2',
  `season_name` MEDIUMTEXT COMMENT 'pb:3',
  `rule_version` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `stage` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `registration_start_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `qualifier_start_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `knockout_start_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `settle_start_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `end_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `battle_team_size` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `roster_max_size` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `knockout_team_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `champion_squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `champion_squad_name` MEDIUMTEXT COMMENT 'pb:15',
  `champion_member_summary` MEDIUMTEXT COMMENT 'pb:16',
  `settled_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `champion_members_blob` MEDIUMBLOB COMMENT 'pb:19',
  `champion_emblem_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:21',
  `third_place_squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:22',
  `third_place_squad_name` MEDIUMTEXT COMMENT 'pb:23',
  `third_place_emblem_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:24',
  `final_mvp_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:25',
  `final_mvp_player_name` MEDIUMTEXT COMMENT 'pb:26',
  `final_mvp_score` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:27',
  `champion_honor_bits` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:28',
  PRIMARY KEY (`season_id`),
  INDEX `idx_match_tournament_season_0` (`stage`,`season_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tournament_season';

CREATE TABLE IF NOT EXISTS `match_tournament_squad` (
  `squad_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `season_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `name` MEDIUMTEXT COMMENT 'pb:3',
  `name_norm` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:4',
  `captain_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `member_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `qualifier_points` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `qualifier_played` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `qualifier_wins` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `qualifier_losses` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `qualifier_draws` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `seed_rank` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `final_rank` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `cheer_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `registered_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `emblem_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `honor_bits` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  PRIMARY KEY (`squad_id`),
  INDEX `idx_match_tournament_squad_0` (`season_id`,`state`,`qualifier_points`,`squad_id`),
  INDEX `idx_match_tournament_squad_1` (`season_id`,`final_rank`,`squad_id`),
  UNIQUE KEY `uk_match_tournament_squad` (`season_id`,`name_norm`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_tournament_squad';

CREATE TABLE IF NOT EXISTS `match_trial_challenge_card` (
  `card_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `owner_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `journal_entry_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `vow_mask` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `total_rounds` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `card_view` MEDIUMBLOB COMMENT 'pb:9',
  PRIMARY KEY (`card_id`),
  INDEX `idx_match_trial_challenge_card_0` (`owner_player_id`,`created_ms`,`card_id`),
  INDEX `idx_match_trial_challenge_card_1` (`owner_player_id`,`battle_id`),
  INDEX `idx_match_trial_challenge_card_2` (`expires_ms`),
  INDEX `idx_match_trial_challenge_card_3` (`battle_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='match_trial_challenge_card';

CREATE TABLE IF NOT EXISTS `ops_active` (
  `slot` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `job_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `runner` MEDIUMTEXT COMMENT 'pb:3',
  `heartbeat_ms` bigint NOT NULL DEFAULT 0 COMMENT 'pb:4',
  PRIMARY KEY (`slot`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ops_active';

CREATE TABLE IF NOT EXISTS `ops_job` (
  `job_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `idem_key` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:2',
  `kind` int NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `status` int NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `request_json` MEDIUMTEXT COMMENT 'pb:5',
  `request_hash` MEDIUMTEXT COMMENT 'pb:6',
  `operator` MEDIUMTEXT COMMENT 'pb:7',
  `reason` MEDIUMTEXT COMMENT 'pb:8',
  `result_code` MEDIUMTEXT COMMENT 'pb:9',
  `players_planned` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `players_affected` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `players_failed` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `divergence_rows` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `unprovable_players` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `accepted_divergence` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `accepted_recall_reversal` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `runner` MEDIUMTEXT COMMENT 'pb:17',
  `created_ms` bigint NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `started_ms` bigint NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `finished_ms` bigint NOT NULL DEFAULT 0 COMMENT 'pb:20',
  `summary_json` MEDIUMTEXT COMMENT 'pb:21',
  `cancel_requested` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:22',
  PRIMARY KEY (`job_id`),
  INDEX `idx_ops_job_0` (`status`,`created_ms`),
  INDEX `idx_ops_job_1` (`kind`,`created_ms`),
  UNIQUE KEY `uk_ops_job` (`idem_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ops_job';

CREATE TABLE IF NOT EXISTS `ops_job_event` (
  `job_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `seq` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `type` int NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `payload_json` MEDIUMTEXT COMMENT 'pb:4',
  `at_ms` bigint NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`job_id`,`seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ops_job_event';

CREATE TABLE IF NOT EXISTS `ops_job_player` (
  `job_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `planned_snapshot_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `planned_snapshot_ms` bigint NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `claimed_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `pre_snapshot_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `outcome` MEDIUMTEXT COMMENT 'pb:7',
  `detail_json` MEDIUMTEXT COMMENT 'pb:8',
  `written_ms` bigint NOT NULL DEFAULT 0 COMMENT 'pb:9',
  PRIMARY KEY (`job_id`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ops_job_player';

CREATE TABLE IF NOT EXISTS `player_inbox_audit` (
  `shard` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `domain` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `seq` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `action` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `operator` MEDIUMTEXT COMMENT 'pb:6',
  `peer_addr` MEDIUMTEXT COMMENT 'pb:7',
  `reason` MEDIUMTEXT COMMENT 'pb:8',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `msg_type` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `issued_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `content_sha256` MEDIUMBLOB COMMENT 'pb:13',
  `payload` MEDIUMBLOB COMMENT 'pb:14',
  `void_reason` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `approval_id` MEDIUMTEXT COMMENT 'pb:16',
  `approver` MEDIUMTEXT COMMENT 'pb:17',
  PRIMARY KEY (`shard`,`player_id`,`domain`,`seq`,`action`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='player_inbox_audit';

CREATE TABLE IF NOT EXISTS `player_inbox_item` (
  `shard` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `domain` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `seq` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `msg_type` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `producer_kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `content_sha256` MEDIUMBLOB COMMENT 'pb:8',
  `payload` MEDIUMBLOB COMMENT 'pb:9',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `directive` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `void_reason` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `delivery_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `last_delivered_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `last_delivered_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `outcome_reason` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `finalized_by` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `decided_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `issued_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:20',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:21',
  `operator_name` MEDIUMTEXT COMMENT 'pb:22',
  `note` MEDIUMTEXT COMMENT 'pb:23',
  `owner_account` MEDIUMTEXT COMMENT 'pb:24',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:25',
  PRIMARY KEY (`shard`,`player_id`,`domain`,`seq`),
  INDEX `idx_player_inbox_item_0` (`shard`,`state`,`updated_ms`),
  INDEX `idx_player_inbox_item_1` (`shard`,`player_id`,`state`),
  UNIQUE KEY `uk_player_inbox_item` (`shard`,`player_id`,`producer_kind`,`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='player_inbox_item';

CREATE TABLE IF NOT EXISTS `player_inbox_stream` (
  `shard` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `domain` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `next_seq` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `fence_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `open_count` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `notify_due_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  PRIMARY KEY (`shard`,`player_id`,`domain`),
  INDEX `idx_player_inbox_stream_0` (`shard`,`notify_due_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='player_inbox_stream';

CREATE TABLE IF NOT EXISTS `rank_board` (
  `board_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `board_type` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `scope` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `scope_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `period` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:5',
  `generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `producer` MEDIUMTEXT COMMENT 'pb:7',
  `source_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `committed_cursor` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `ascending` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `settlement_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `open_request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `open_request_hash` MEDIUMTEXT COMMENT 'pb:14',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `sealed_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `deleted_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `entries` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  PRIMARY KEY (`board_id`),
  UNIQUE KEY `uk_rank_board` (`board_type`,`scope`,`scope_id`,`period`,`generation`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='rank_board';

CREATE TABLE IF NOT EXISTS `rank_board_shard` (
  `board_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `source_shard` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `committed_cursor` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `entries` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`board_id`,`generation`,`source_shard`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='rank_board_shard';

CREATE TABLE IF NOT EXISTS `rank_id_sequence` (
  `sequence_key` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `next_value` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  PRIMARY KEY (`sequence_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='rank_id_sequence';

CREATE TABLE IF NOT EXISTS `rank_input_receipt` (
  `board_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `source_cursor` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `request_hash` MEDIUMTEXT COMMENT 'pb:5',
  `committed_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `source_shard` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  PRIMARY KEY (`board_id`,`generation`,`source_shard`,`source_cursor`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='rank_input_receipt';

CREATE TABLE IF NOT EXISTS `rank_mail_reward` (
  `reward_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `settlement_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `rank` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `attachments` MEDIUMBLOB COMMENT 'pb:5',
  `status` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `mail_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `next_attempt_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `lease_until_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `lease_token` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `attempts` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  PRIMARY KEY (`reward_id`),
  INDEX `idx_rank_mail_reward_0` (`status`,`next_attempt_ms`),
  UNIQUE KEY `uk_rank_mail_reward` (`settlement_id`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='rank_mail_reward';

CREATE TABLE IF NOT EXISTS `rank_mutation` (
  `request_hash` MEDIUMTEXT COMMENT 'pb:1',
  `board_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`board_id`,`generation`,`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='rank_mutation';

CREATE TABLE IF NOT EXISTS `rank_removed_entry` (
  `board_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `entity_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `removed_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  PRIMARY KEY (`board_id`,`generation`,`entity_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='rank_removed_entry';

CREATE TABLE IF NOT EXISTS `rank_score` (
  `board_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `entity_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `score` bigint NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `achieved_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `source_cursor` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `order_key` bigint NOT NULL DEFAULT 0 COMMENT 'pb:7',
  PRIMARY KEY (`board_id`,`generation`,`entity_id`),
  INDEX `idx_rank_score_0` (`board_id`,`generation`,`score`,`achieved_ms`,`entity_id`),
  INDEX `idx_rank_score_1` (`board_id`,`generation`,`order_key`,`achieved_ms`,`entity_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='rank_score';

CREATE TABLE IF NOT EXISTS `rank_settlement` (
  `settlement_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `board_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `generation` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `source_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `final_cursor` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `request_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `request_hash` MEDIUMTEXT COMMENT 'pb:7',
  `winner_count` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `sealed_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  PRIMARY KEY (`settlement_id`),
  UNIQUE KEY `uk_rank_settlement` (`board_id`,`generation`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='rank_settlement';

CREATE TABLE IF NOT EXISTS `rank_snapshot` (
  `settlement_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `rank` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `entity_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `score` bigint NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `achieved_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`settlement_id`,`rank`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='rank_snapshot';

CREATE TABLE IF NOT EXISTS `recall_source` (
  `tx_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `job_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `asset_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `matched_qty` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `recovered_qty` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `at_ms` bigint NOT NULL DEFAULT 0 COMMENT 'pb:8',
  PRIMARY KEY (`tx_id`),
  INDEX `idx_recall_source_0` (`job_id`),
  INDEX `idx_recall_source_1` (`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='recall_source';

CREATE TABLE IF NOT EXISTS `team_action` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `request_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:2',
  `method` MEDIUMTEXT COMMENT 'pb:3',
  `request_digest` MEDIUMBLOB COMMENT 'pb:4',
  `owner_account` MEDIUMTEXT COMMENT 'pb:5',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `result_proto` MEDIUMBLOB COMMENT 'pb:7',
  `response_proto` MEDIUMBLOB COMMENT 'pb:8',
  PRIMARY KEY (`player_id`,`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='team_action';

CREATE TABLE IF NOT EXISTS `team_application_authority` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `team_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `owner_account` MEDIUMTEXT COMMENT 'pb:4',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `recipient_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  PRIMARY KEY (`player_id`,`team_id`),
  INDEX `idx_team_application_authority_0` (`team_id`,`player_id`),
  INDEX `idx_team_application_authority_1` (`player_id`,`expires_ms`,`team_id`),
  INDEX `idx_team_application_authority_2` (`recipient_player_id`,`expires_ms`,`team_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='team_application_authority';

CREATE TABLE IF NOT EXISTS `team_authority` (
  `team_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `version` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `record_proto` MEDIUMBLOB COMMENT 'pb:3',
  `tombstone` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `projection_proto` MEDIUMBLOB COMMENT 'pb:5',
  `active_launch_id` MEDIUMTEXT COMMENT 'pb:6',
  PRIMARY KEY (`team_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='team_authority';

CREATE TABLE IF NOT EXISTS `team_invite_authority` (
  `invitee_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `team_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `owner_account` MEDIUMTEXT COMMENT 'pb:4',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `initiator_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  PRIMARY KEY (`invitee_id`,`team_id`),
  INDEX `idx_team_invite_authority_0` (`team_id`,`invitee_id`),
  INDEX `idx_team_invite_authority_1` (`invitee_id`,`expires_ms`,`team_id`),
  INDEX `idx_team_invite_authority_2` (`initiator_player_id`,`expires_ms`,`team_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='team_invite_authority';

CREATE TABLE IF NOT EXISTS `team_launch` (
  `request_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:1',
  `team_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `team_version` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `lock_token` MEDIUMTEXT COMMENT 'pb:4',
  `actor_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `owner_account` MEDIUMTEXT COMMENT 'pb:6',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `request_proto` MEDIUMBLOB COMMENT 'pb:8',
  `record_proto` MEDIUMBLOB COMMENT 'pb:9',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `battle_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `original_proto` MEDIUMBLOB COMMENT 'pb:13',
  `submission_proto` MEDIUMBLOB COMMENT 'pb:14',
  `active` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:15',
  PRIMARY KEY (`request_id`),
  INDEX `idx_team_launch_0` (`state`,`updated_ms`,`request_id`),
  INDEX `idx_team_launch_1` (`team_id`,`request_id`),
  INDEX `idx_team_launch_2` (`active`,`updated_ms`,`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='team_launch';

CREATE TABLE IF NOT EXISTS `team_launch_role` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `request_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:2',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `owner_account` MEDIUMTEXT COMMENT 'pb:4',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`player_id`,`request_id`),
  INDEX `idx_team_launch_role_0` (`request_id`,`player_id`),
  INDEX `idx_team_launch_role_1` (`player_id`,`state`,`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='team_launch_role';

CREATE TABLE IF NOT EXISTS `team_member_authority` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `team_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `owner_account` MEDIUMTEXT COMMENT 'pb:4',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`player_id`),
  INDEX `idx_team_member_authority_0` (`team_id`,`player_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='team_member_authority';

CREATE TABLE IF NOT EXISTS `team_policy` (
  `id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `contract` MEDIUMBLOB COMMENT 'pb:2',
  `allow_cross_zone` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `contract_digest` MEDIUMBLOB COMMENT 'pb:4',
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='team_policy';

CREATE TABLE IF NOT EXISTS `trade_asset_op` (
  `op_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `stream` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `stream_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `seq` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `status` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `durable` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `attempts` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `next_attempt_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `deadline_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `lease_until_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `lease_token` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `tx_type` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `ref_kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `ref_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `payload` MEDIUMBLOB COMMENT 'pb:17',
  `last_outcome` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `last_reason` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:20',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:21',
  `resolved_by` MEDIUMTEXT COMMENT 'pb:22',
  `resolve_reason` MEDIUMTEXT COMMENT 'pb:23',
  `last_send_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:24',
  `escrow_snapshot` MEDIUMBLOB COMMENT 'pb:25',
  `receipt_ack_pending` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:26',
  `business_consumed` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:27',
  PRIMARY KEY (`op_id`),
  INDEX `idx_trade_asset_op_0` (`status`,`next_attempt_ms`,`op_id`,`player_id`),
  INDEX `idx_trade_asset_op_1` (`player_id`,`stream`,`stream_epoch`,`status`,`seq`),
  INDEX `idx_trade_asset_op_2` (`ref_kind`,`ref_id`),
  UNIQUE KEY `uk_trade_asset_op` (`player_id`,`stream`,`stream_epoch`,`seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='trade_asset_op';

CREATE TABLE IF NOT EXISTS `trade_commerce` (
  `commerce_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `request_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:2',
  `request_digest` MEDIUMBLOB COMMENT 'pb:3',
  `kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `status` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `seller_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `buyer_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `market_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `item_config_id` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `side` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `unit_price` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `quantity` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `filled_quantity` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `currency_type` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `expires_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `version` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `workflow_proto` MEDIUMBLOB COMMENT 'pb:19',
  `parent_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:20',
  `counterparty_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:21',
  `on_order_book` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:22',
  PRIMARY KEY (`commerce_id`),
  INDEX `idx_trade_commerce_0` (`status`,`updated_ms`),
  INDEX `idx_trade_commerce_1` (`seller_player_id`,`commerce_id`),
  INDEX `idx_trade_commerce_2` (`buyer_player_id`,`commerce_id`),
  INDEX `idx_trade_commerce_3` (`kind`,`market_id`,`item_config_id`,`side`,`status`,`on_order_book`,`unit_price`,`commerce_id`),
  INDEX `idx_trade_commerce_4` (`kind`,`status`,`expires_ms`),
  INDEX `idx_trade_commerce_5` (`parent_id`,`status`),
  INDEX `idx_trade_commerce_6` (`counterparty_id`,`status`),
  UNIQUE KEY `uk_trade_commerce` (`request_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='trade_commerce';

CREATE TABLE IF NOT EXISTS `trade_commerce_guard` (
  `guard_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  PRIMARY KEY (`guard_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='trade_commerce_guard';

CREATE TABLE IF NOT EXISTS `trade_favorite` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `listing_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  PRIMARY KEY (`player_id`,`listing_id`),
  INDEX `idx_trade_favorite_0` (`listing_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='trade_favorite';

CREATE TABLE IF NOT EXISTS `trade_listing` (
  `listing_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `seller_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `seller_account` MEDIUMTEXT COMMENT 'pb:3',
  `market_zone` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `seller_zone_at_listing` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `category` int NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `subcategory` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `title` MEDIUMTEXT COMMENT 'pb:8',
  `level` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `price_fen` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `status` int NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `summary` MEDIUMTEXT COMMENT 'pb:12',
  `description` MEDIUMTEXT COMMENT 'pb:13',
  `icon_key` MEDIUMTEXT COMMENT 'pb:14',
  `notice_end_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `sale_end_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `version` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  PRIMARY KEY (`listing_id`),
  INDEX `idx_trade_listing_0` (`market_zone`,`status`,`category`,`subcategory`,`price_fen`),
  INDEX `idx_trade_listing_1` (`status`,`category`,`subcategory`,`price_fen`),
  INDEX `idx_trade_listing_2` (`seller_player_id`,`listing_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='trade_listing';

CREATE TABLE IF NOT EXISTS `trade_player_op_seq` (
  `player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `stream` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `next_seq` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`player_id`,`stream`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='trade_player_op_seq';

CREATE TABLE IF NOT EXISTS `trade_seller_completed_order` (
  `record_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `order_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:2',
  `seller_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  PRIMARY KEY (`record_id`),
  INDEX `idx_trade_seller_completed_order_0` (`seller_player_id`,`owner_revision`),
  UNIQUE KEY `uk_trade_seller_completed_order` (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='trade_seller_completed_order';

CREATE TABLE IF NOT EXISTS `trade_seller_credit` (
  `seller_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `owner_account` MEDIUMTEXT COMMENT 'pb:3',
  `ownership_changed` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `ownership_changed_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `epoch_started_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:6',
  `completed_orders` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `positive_reviews` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `neutral_reviews` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `negative_reviews` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `violation_count` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:11',
  `env_credit_cleared` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:12',
  `env_reset_count` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:13',
  `last_env_changed_at_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:14',
  `last_ip` MEDIUMTEXT COMMENT 'pb:15',
  `last_device_id` MEDIUMTEXT COMMENT 'pb:16',
  `known_devices_json` MEDIUMTEXT COMMENT 'pb:17',
  `credit_score` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:18',
  `star_rating_tenths` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:19',
  `positive_rate_bps` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:20',
  `risk_tier` MEDIUMTEXT COMMENT 'pb:21',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:22',
  PRIMARY KEY (`seller_player_id`,`owner_revision`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='trade_seller_credit';

CREATE TABLE IF NOT EXISTS `trade_seller_review` (
  `review_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `order_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:2',
  `seller_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `seller_owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `buyer_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `buyer_account` MEDIUMTEXT COMMENT 'pb:6',
  `buyer_ip` MEDIUMTEXT COMMENT 'pb:7',
  `buyer_device_id` MEDIUMTEXT COMMENT 'pb:8',
  `rating` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `counted_for_score` tinyint(1) NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `comment` MEDIUMTEXT COMMENT 'pb:11',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:12',
  PRIMARY KEY (`review_id`),
  INDEX `idx_trade_seller_review_0` (`seller_player_id`,`seller_owner_revision`,`created_ms`),
  UNIQUE KEY `uk_trade_seller_review` (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='trade_seller_review';

CREATE TABLE IF NOT EXISTS `trade_seller_violation` (
  `violation_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:1',
  `case_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:2',
  `order_id` MEDIUMTEXT COMMENT 'pb:3',
  `seller_player_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `seller_owner_revision` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `seller_account` MEDIUMTEXT COMMENT 'pb:6',
  `reason` MEDIUMTEXT COMMENT 'pb:7',
  `recorded_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  PRIMARY KEY (`violation_id`),
  INDEX `idx_trade_seller_violation_0` (`seller_player_id`,`seller_owner_revision`),
  UNIQUE KEY `uk_trade_seller_violation` (`case_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='trade_seller_violation';

CREATE TABLE IF NOT EXISTS `zone_merge_history` (
  `run_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:1',
  `action` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `source_zone` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `target_zone` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `original_run_id` MEDIUMTEXT COMMENT 'pb:5',
  `operator_name` MEDIUMTEXT COMMENT 'pb:6',
  `recorded_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  PRIMARY KEY (`run_id`,`action`),
  INDEX `idx_zone_merge_history_0` (`source_zone`,`recorded_ms`),
  INDEX `idx_zone_merge_history_1` (`target_zone`,`recorded_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='zone_merge_history';

CREATE TABLE IF NOT EXISTS `zone_merge_item` (
  `run_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:1',
  `kind` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `entity_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `original_proto` MEDIUMBLOB COMMENT 'pb:4',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:5',
  `after_digest` MEDIUMBLOB COMMENT 'pb:6',
  `after_epoch` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  PRIMARY KEY (`run_id`,`kind`,`entity_id`),
  INDEX `idx_zone_merge_item_0` (`run_id`,`state`,`kind`,`entity_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='zone_merge_item';

CREATE TABLE IF NOT EXISTS `zone_merge_run` (
  `run_id` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '' COMMENT 'pb:1',
  `mode` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:2',
  `source_zone` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:3',
  `target_zone` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:4',
  `generation` MEDIUMTEXT COMMENT 'pb:5',
  `original_run_id` MEDIUMTEXT COMMENT 'pb:6',
  `state` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:7',
  `phase` int unsigned NOT NULL DEFAULT 0 COMMENT 'pb:8',
  `cursor_id` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:9',
  `item_count` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:10',
  `plan_hash` MEDIUMBLOB COMMENT 'pb:11',
  `requested_by` MEDIUMTEXT COMMENT 'pb:12',
  `approved_by` MEDIUMTEXT COMMENT 'pb:13',
  `released_by` MEDIUMTEXT COMMENT 'pb:14',
  `created_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:15',
  `updated_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:16',
  `expected_players` bigint unsigned NOT NULL DEFAULT 0 COMMENT 'pb:17',
  `initial_hash` MEDIUMBLOB COMMENT 'pb:18',
  PRIMARY KEY (`run_id`),
  INDEX `idx_zone_merge_run_0` (`state`,`created_ms`),
  INDEX `idx_zone_merge_run_1` (`source_zone`,`created_ms`),
  INDEX `idx_zone_merge_run_2` (`target_zone`,`created_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='zone_merge_run';

CREATE TABLE IF NOT EXISTS guild_war_leyline (
  zone_id INT NOT NULL,
  leyline_id INT NOT NULL,
  owner_guild_id BIGINT NOT NULL DEFAULT 0,
  banner_hp INT NOT NULL DEFAULT 600,
  shield_until_ms BIGINT NOT NULL DEFAULT 0,
  captured_at_ms BIGINT NOT NULL DEFAULT 0,
  last_dividend_at_ms BIGINT NOT NULL DEFAULT 0,
  dividend_week_key INT NOT NULL DEFAULT 0,
  weekly_dividend_count INT NOT NULL DEFAULT 0,
  last_siege_alert_ms BIGINT NOT NULL DEFAULT 0,
  updated_ms BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (zone_id, leyline_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_war_garrison (
  guild_id BIGINT NOT NULL,
  slot_index INT NOT NULL,
  player_id BIGINT NOT NULL,
  player_name VARCHAR(64) NOT NULL DEFAULT '',
  level INT NOT NULL DEFAULT 50,
  appearance_id VARCHAR(64) NOT NULL DEFAULT '',
  pet_name VARCHAR(64) NOT NULL DEFAULT '',
  pet_table_id INT NOT NULL DEFAULT 0,
  snapshot_payload BLOB,
  updated_ms BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (guild_id, slot_index)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_war_weekly_progress (
  guild_id BIGINT NOT NULL,
  week_key INT NOT NULL,
  guild_merit BIGINT NOT NULL DEFAULT 0,
  dividend_pool_count INT NOT NULL DEFAULT 0,
  mvp1_player_id BIGINT NOT NULL DEFAULT 0,
  mvp1_merit BIGINT NOT NULL DEFAULT 0,
  mvp2_player_id BIGINT NOT NULL DEFAULT 0,
  mvp2_merit BIGINT NOT NULL DEFAULT 0,
  first_win_names_json VARCHAR(512) NOT NULL DEFAULT '',
  first_win_at_ms BIGINT NOT NULL DEFAULT 0,
  updated_ms BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (guild_id, week_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_war_player_state (
  player_id BIGINT NOT NULL,
  zone_id INT NOT NULL DEFAULT 0,
  peace_mode INT NOT NULL DEFAULT 0,
  peace_ready_at_ms BIGINT NOT NULL DEFAULT 0,
  open_challenge INT NOT NULL DEFAULT 1,
  protect_until_ms BIGINT NOT NULL DEFAULT 0,
  streak_count INT NOT NULL DEFAULT 0,
  streak_distinct_count INT NOT NULL DEFAULT 0,
  last_streak_opponent_id BIGINT NOT NULL DEFAULT 0,
  week_key INT NOT NULL DEFAULT 0,
  weekly_merit BIGINT NOT NULL DEFAULT 0,
  milestone_claimed_mask INT NOT NULL DEFAULT 0,
  dividend_claimed_count INT NOT NULL DEFAULT 0,
  bounty_immunity_until_ms BIGINT NOT NULL DEFAULT 0,
  bounty_payout_day_key INT NOT NULL DEFAULT 0,
  bounty_payout_count_today INT NOT NULL DEFAULT 0,
  next_garrison_refresh_ms BIGINT NOT NULL DEFAULT 0,
  next_track_at_ms BIGINT NOT NULL DEFAULT 0,
  updated_ms BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (player_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_war_bounty (
  bounty_id BIGINT NOT NULL,
  zone_id INT NOT NULL,
  issuer_player_id BIGINT NOT NULL,
  issuer_guild_id BIGINT NOT NULL,
  target_player_id BIGINT NOT NULL,
  target_guild_id BIGINT NOT NULL,
  tier INT NOT NULL,
  escrow_silver BIGINT NOT NULL DEFAULT 0,
  tax_silver BIGINT NOT NULL DEFAULT 0,
  public_board INT NOT NULL DEFAULT 0,
  status INT NOT NULL DEFAULT 2,
  counter_kills INT NOT NULL DEFAULT 0,
  counter_killers_json VARCHAR(512) NOT NULL DEFAULT '',
  escrow_op_id BIGINT NOT NULL DEFAULT 0,
  created_at_ms BIGINT NOT NULL DEFAULT 0,
  expires_at_ms BIGINT NOT NULL DEFAULT 0,
  resolved_at_ms BIGINT NOT NULL DEFAULT 0,
  winner_player_id BIGINT NOT NULL DEFAULT 0,
  escrow_guild_funds BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (bounty_id),
  KEY idx_guild_war_bounty_escrow_op (escrow_op_id),
  KEY idx_guild_war_bounty_status_resolved (status, resolved_at_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_war_credit_owed (
  player_id BIGINT NOT NULL,
  op_id BIGINT NOT NULL,
  guild_id BIGINT NOT NULL,
  kind INT NOT NULL,
  tx_type INT NOT NULL,
  ref_id INT NOT NULL,
  period_key INT NOT NULL,
  payload BLOB NOT NULL,
  next_attempt_ms BIGINT NOT NULL DEFAULT 0,
  created_ms BIGINT NOT NULL DEFAULT 0,
  updated_ms BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (player_id, op_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_war_battle (
  battle_id BIGINT NOT NULL,
  zone_id INT NOT NULL,
  war_battle_kind INT NOT NULL,
  leyline_id INT NOT NULL DEFAULT 0,
  bounty_id BIGINT NOT NULL DEFAULT 0,
  attacker_guild_id BIGINT NOT NULL,
  defender_guild_id BIGINT NOT NULL DEFAULT 0,
  outcome INT NOT NULL,
  total_rounds INT NOT NULL DEFAULT 0,
  banner_hp_before INT NOT NULL DEFAULT 0,
  banner_hp_after INT NOT NULL DEFAULT 0,
  banner_shielded INT NOT NULL DEFAULT 0,
  bounty_outcome_tag INT NOT NULL DEFAULT 0,
  jackpot_contribution BIGINT NOT NULL DEFAULT 0,
  jackpot_silver BIGINT NOT NULL DEFAULT 0,
  diminish_percent INT NOT NULL DEFAULT 100,
  attacker_contribution BIGINT NOT NULL DEFAULT 0,
  attacker_silver BIGINT NOT NULL DEFAULT 0,
  attacker_funds BIGINT NOT NULL DEFAULT 0,
  attacker_merit BIGINT NOT NULL DEFAULT 0,
  defender_contribution BIGINT NOT NULL DEFAULT 0,
  defender_silver BIGINT NOT NULL DEFAULT 0,
  defender_funds BIGINT NOT NULL DEFAULT 0,
  defender_merit BIGINT NOT NULL DEFAULT 0,
  summary_payload BLOB,
  finished_at_ms BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (battle_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_war_rivalry (
  guild_a_id BIGINT NOT NULL,
  guild_b_id BIGINT NOT NULL,
  week_key INT NOT NULL,
  clash_count INT NOT NULL DEFAULT 0,
  mutual_bounty INT NOT NULL DEFAULT 0,
  updated_ms BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (guild_a_id, guild_b_id, week_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_war_feud (
  feud_id BIGINT NOT NULL,
  zone_id INT NOT NULL,
  issuer_guild_id BIGINT NOT NULL,
  issuer_guild_name VARCHAR(64) NOT NULL DEFAULT '',
  target_guild_id BIGINT NOT NULL,
  target_guild_name VARCHAR(64) NOT NULL DEFAULT '',
  status INT NOT NULL DEFAULT 1,
  issuer_wins INT NOT NULL DEFAULT 0,
  target_wins INT NOT NULL DEFAULT 0,
  issuer_merit BIGINT NOT NULL DEFAULT 0,
  target_merit BIGINT NOT NULL DEFAULT 0,
  created_at_ms BIGINT NOT NULL DEFAULT 0,
  accept_deadline_ms BIGINT NOT NULL DEFAULT 0,
  started_at_ms BIGINT NOT NULL DEFAULT 0,
  ends_at_ms BIGINT NOT NULL DEFAULT 0,
  winner_guild_id BIGINT NOT NULL DEFAULT 0,
  updated_ms BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (feud_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_jianghu_rival_summary (
  guild_id BIGINT UNSIGNED NOT NULL DEFAULT 0,
  rival_guild_id BIGINT UNSIGNED NOT NULL DEFAULT 0,
  rival_guild_name VARCHAR(128) NOT NULL DEFAULT '',
  wins INT UNSIGNED NOT NULL DEFAULT 0,
  losses INT UNSIGNED NOT NULL DEFAULT 0,
  draws INT UNSIGNED NOT NULL DEFAULT 0,
  last_battle_ms BIGINT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (guild_id, rival_guild_id),
  KEY idx_guild_jianghu_rival_summary_0 (guild_id, last_battle_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_jianghu_grudge_record (
  guild_id BIGINT UNSIGNED NOT NULL DEFAULT 0,
  battle_id BIGINT UNSIGNED NOT NULL DEFAULT 0,
  rival_guild_id BIGINT UNSIGNED NOT NULL DEFAULT 0,
  rival_guild_name VARCHAR(128) NOT NULL DEFAULT '',
  outcome_for_guild INT UNSIGNED NOT NULL DEFAULT 0,
  writ_tier INT UNSIGNED NOT NULL DEFAULT 0,
  team_size INT UNSIGNED NOT NULL DEFAULT 0,
  total_rounds INT UNSIGNED NOT NULL DEFAULT 0,
  our_captain_name VARCHAR(128) NOT NULL DEFAULT '',
  rival_captain_name VARCHAR(128) NOT NULL DEFAULT '',
  finished_ms BIGINT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (guild_id, battle_id),
  KEY idx_guild_jianghu_grudge_record_0 (guild_id, finished_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS guild_jianghu_grudge_applied (
  battle_id BIGINT UNSIGNED NOT NULL DEFAULT 0,
  applied_ms BIGINT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (battle_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS match_rank_removal (
  source_epoch BIGINT UNSIGNED NOT NULL,
  player_id BIGINT UNSIGNED NOT NULL,
  created_ms BIGINT UNSIGNED NOT NULL,
  PRIMARY KEY (source_epoch, player_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
