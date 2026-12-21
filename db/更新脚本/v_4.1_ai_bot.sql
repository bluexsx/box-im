-- Box-IM v4.1 AI-bot 增量表结构（支持多角色群聊 AI 机器人、大模型配置、群待办与知识库）

create table if not exists `im_ai_config`
(
    `id`                  bigint       not null primary key comment '固定主键 1',
    `mode`                varchar(16)  not null default 'mock' comment '运行模式: mock(演示) | llm(真实大模型)',
    `base_url`            varchar(255) not null default 'https://api.openai.com/v1' comment 'OpenAI 兼容接口 BaseURL',
    `api_key`             varchar(512) not null default '' comment '大模型 API Key',
    `model`               varchar(128) not null default 'gpt-4o-mini' comment '模型名称',
    `temperature`         double       not null default 0.4 comment '采样温度',
    `context_window`      int          not null default 20 comment '群聊上下文消息窗口条数',
    `auto_join_new_group` tinyint(1)   not null default 1 comment '新建群聊时是否自动拉入默认 AI 机器人',
    `updated_time`        datetime     not null default current_timestamp on update current_timestamp comment '更新时间'
) engine = innodb charset = utf8mb4 comment 'AI 大模型全局配置';

create table if not exists `im_ai_bot`
(
    `id`               bigint        not null auto_increment primary key comment 'id',
    `user_id`          bigint        not null comment '对应的 im_user.id (im_user.type=3)',
    `code`             varchar(32)   not null comment '角色编码: general|secretary|pm|dev',
    `name`             varchar(64)   not null comment '机器人展示昵称',
    `badge`            varchar(64)   not null default '' comment '角色标签',
    `description`      varchar(512)  not null default '' comment '角色能力简介',
    `system_prompt`    text          not null comment '角色系统提示词',
    `trigger_keywords` varchar(255)  not null default '' comment '额外文本触发词(逗号分隔)',
    `enabled`          tinyint(1)    not null default 1 comment '是否启用',
    `auto_join`        tinyint(1)    not null default 0 comment '建群时是否默认自动入群',
    `sort_order`       int           not null default 0 comment '排序权重',
    `updated_time`     datetime      not null default current_timestamp on update current_timestamp comment '更新时间',
    unique key `uk_ai_bot_code` (`code`),
    unique key `uk_ai_bot_user_id` (`user_id`)
) engine = innodb charset = utf8mb4 comment '多角色 AI 机器人配置';

create table if not exists `im_ai_task`
(
    `id`            bigint        not null auto_increment primary key comment 'id',
    `group_id`      bigint        not null comment '所属群聊 id',
    `title`         varchar(255)  not null comment '待办标题',
    `description`   text          comment '待办描述与验收要点',
    `assignee`      varchar(64)   not null default '待认领' comment '负责人',
    `priority`      varchar(8)    not null default 'P1' comment '优先级 P0|P1|P2',
    `status`        varchar(16)   not null default 'todo' comment '状态 todo|in_progress|done',
    `created_by`    varchar(64)   not null default '' comment '创建者名称',
    `created_by_ai` tinyint(1)    not null default 0 comment '是否由 AI 创建',
    `source_msg_id` bigint        default null comment '关联群消息 id',
    `created_time`  datetime      not null default current_timestamp comment '创建时间',
    `updated_time`  datetime      not null default current_timestamp on update current_timestamp comment '更新时间',
    key `idx_ai_task_group` (`group_id`, `status`)
) engine = innodb charset = utf8mb4 comment '群聊 AI 协作待办看板';

create table if not exists `im_ai_knowledge`
(
    `id`           bigint        not null auto_increment primary key comment 'id',
    `group_id`     bigint        not null default 0 comment '所属群聊 id，0 表示全团队共享知识库',
    `title`        varchar(255)  not null comment '知识标题',
    `category`     varchar(64)   not null default '团队规范' comment '分类',
    `tags`         varchar(255)  not null default '' comment '关键词标签(逗号分隔)',
    `content`      text          not null comment '知识正文',
    `creator_name` varchar(64)   not null default '系统' comment '创建人',
    `updated_time` datetime      not null default current_timestamp on update current_timestamp comment '更新时间',
    key `idx_ai_kb_group` (`group_id`)
) engine = innodb charset = utf8mb4 comment 'AI 团队与群聊知识库';
