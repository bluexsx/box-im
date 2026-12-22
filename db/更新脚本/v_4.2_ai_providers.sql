-- Box-IM v4.2 AI-bot 多服务商独立配置与专属直连 AI 增量脚本

create table if not exists `im_ai_provider`
(
    `id`             bigint       not null auto_increment primary key comment 'id',
    `code`           varchar(64)  not null comment '服务商唯一编码: deepseek|qwen|gemini|openai|zhipu|ollama|custom_xxx',
    `name`           varchar(64)  not null comment '服务商名称（同时作为直连 AI 机器人昵称）',
    `base_url`       varchar(255) not null comment 'OpenAI 兼容接口 BaseURL',
    `api_key`        varchar(512) not null default '' comment 'API Key',
    `model`          varchar(128) not null comment '默认模型名称',
    `temperature`    double       not null default 0.4 comment '采样温度',
    `enabled`        tinyint(1)   not null default 0 comment '是否启用',
    `is_default`     tinyint(1)   not null default 0 comment '是否为默认协作角色使用的服务商',
    `bot_user_id`    bigint       default null comment '对应直连对话 AI 的 im_user.id (type=3)',
    `last_test_ok`   tinyint(1)   default null comment '最近一次连通测试结果',
    `last_test_msg`  varchar(512) not null default '' comment '最近一次连通测试详情',
    `last_test_time` datetime     default null comment '最近一次连通测试时间',
    `sort_order`     int          not null default 0 comment '排序',
    `updated_time`   datetime     not null default current_timestamp on update current_timestamp comment '更新时间',
    unique key `uk_ai_provider_code` (`code`)
) engine = innodb charset = utf8mb4 comment '大模型服务商独立配置';

-- 为 im_ai_bot 补充机器人类型与绑定服务商字段（幂等升级由 AiBotBootstrapRunner 自动检查执行）
-- ALTER TABLE `im_ai_bot` ADD COLUMN `bot_type` VARCHAR(16) NOT NULL DEFAULT 'role' COMMENT 'role(协作角色) | provider(服务商直连)';
-- ALTER TABLE `im_ai_bot` ADD COLUMN `provider_code` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '绑定的服务商 code，空则跟随默认服务商';
