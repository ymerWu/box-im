-- Box-IM AI-bot v4.4：DeepSeek Harness 驱动可配置 + 一群一工作区 + 公共上下文(80w->40w) + 多AI受控互调

ALTER TABLE `im_ai_config`
    ADD COLUMN `default_driver_type` VARCHAR(24) NOT NULL DEFAULT 'harness' COMMENT '默认运行驱动: harness | api',
    ADD COLUMN `harness_bridge_url` VARCHAR(255) NOT NULL DEFAULT 'http://127.0.0.1:8899' COMMENT 'DeepSeek Harness Bridge 地址',
    ADD COLUMN `harness_bridge_token` VARCHAR(128) NOT NULL DEFAULT '' COMMENT 'Harness Bridge 内部鉴权 Token';

ALTER TABLE `im_ai_provider`
    ADD COLUMN `driver_type` VARCHAR(24) NOT NULL DEFAULT 'harness' COMMENT '服务商驱动模式: harness | api',
    ADD COLUMN `context_limit` INT NOT NULL DEFAULT 1000000 COMMENT '模型最大上下文 Token 上限(如 DeepSeek 1000000)';

CREATE TABLE IF NOT EXISTS `im_ai_group_workspace` (
    `group_id` BIGINT NOT NULL PRIMARY KEY,
    `harness_enabled` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 DeepSeek Harness 工作区驱动',
    `allow_terminal` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否允许工作区沙盒执行终端脚本',
    `allow_html_sandbox` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启独立 HTML 沙盒预览区',
    `context_max_tokens` INT NOT NULL DEFAULT 1000000 COMMENT '群公共上下文最大上限(默认100w)',
    `compact_trigger_tokens` INT NOT NULL DEFAULT 800000 COMMENT '触发自动压缩的 Token 水位(默认80w)',
    `compact_target_tokens` INT NOT NULL DEFAULT 400000 COMMENT '压缩后目标 Token 水位(默认40w)',
    `current_tokens` INT NOT NULL DEFAULT 0 COMMENT '当前有效公共上下文 Token 数',
    `compaction_count` INT NOT NULL DEFAULT 0 COMMENT '历史压缩次数',
    `last_compacted_time` DATETIME DEFAULT NULL,
    `peer_call_enabled` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否允许群内多 AI 相互调用协作',
    `peer_call_max_hops` INT NOT NULL DEFAULT 3 COMMENT '防循环规则: 单轮最大接力跳数(1-6)',
    `peer_call_max_seconds` INT NOT NULL DEFAULT 180 COMMENT '防循环规则: 单轮协作总超时秒数',
    `peer_call_whitelist` VARCHAR(512) NOT NULL DEFAULT '' COMMENT '防循环规则: 允许互调的 AI code 白名单(空=全部已启用)',
    `workspace_rules` TEXT COMMENT '本群工作区自定义指令(AGENTS.md)',
    `updated_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `im_ai_shared_context` (
    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    `group_id` BIGINT NOT NULL,
    `entry_type` VARCHAR(32) NOT NULL DEFAULT 'message' COMMENT 'message | file | compaction_summary | tool',
    `speaker_type` VARCHAR(16) NOT NULL DEFAULT 'human' COMMENT 'human | ai | system',
    `speaker_name` VARCHAR(64) NOT NULL DEFAULT '',
    `bot_code` VARCHAR(64) NOT NULL DEFAULT '',
    `content` MEDIUMTEXT NOT NULL,
    `token_count` INT NOT NULL DEFAULT 0,
    `compacted` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '0=当前有效公共上下文, 1=已压缩归档',
    `compaction_batch_id` BIGINT DEFAULT NULL,
    `source_msg_id` BIGINT DEFAULT NULL,
    `created_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY `idx_shared_ctx_group` (`group_id`, `compacted`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
