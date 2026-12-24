-- Box-IM AI-bot v4.5: 管理员账号权限收敛、系统管理端、沙盒策略持久化与自动休眠回调
-- （后端 AiBotBootstrapRunner 启动时也会自动幂等执行以下升级）

ALTER TABLE `im_ai_config`
    ADD COLUMN `admin_user_ids` VARCHAR(512) NOT NULL DEFAULT '' COMMENT '系统管理员用户ID列表（逗号分隔，空时自动初始化主账号为管理员）' AFTER `harness_bridge_token`;
