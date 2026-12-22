package com.bx.implatform.ai.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bx.implatform.ai.entity.AiBot;
import com.bx.implatform.ai.entity.AiConfig;
import com.bx.implatform.ai.entity.AiKnowledge;
import com.bx.implatform.ai.mapper.AiBotMapper;
import com.bx.implatform.ai.mapper.AiConfigMapper;
import com.bx.implatform.ai.mapper.AiKnowledgeMapper;
import com.bx.implatform.entity.Group;
import com.bx.implatform.entity.GroupMember;
import com.bx.implatform.entity.User;
import com.bx.implatform.mapper.GroupMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.service.GroupMemberService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 启动时幂等建表并初始化默认 AI 配置、4 位多角色 AI 机器人系统用户与示例知识库。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiBotBootstrapRunner implements ApplicationRunner {

    public static final int USER_TYPE_AI_BOT = 3;

    private final JdbcTemplate jdbcTemplate;
    private final AiConfigMapper aiConfigMapper;
    private final AiBotMapper aiBotMapper;
    private final AiKnowledgeMapper aiKnowledgeMapper;
    private final UserMapper userMapper;
    private final GroupMapper groupMapper;
    private final GroupMemberService groupMemberService;
    private final PasswordEncoder passwordEncoder;

    @Override
    public void run(ApplicationArguments args) {
        try {
            ensureTables();
            ensureDefaultConfig();
            ensureDefaultBots();
            ensureExistingGroupsHaveDefaultBots();
            ensureDefaultKnowledge();
            log.info("Box-IM AI-bot 模块初始化完成");
        } catch (Exception e) {
            log.error("Box-IM AI-bot 模块初始化失败", e);
        }
    }

    private void ensureTables() {
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS `im_ai_config` (
                `id` BIGINT NOT NULL PRIMARY KEY,
                `mode` VARCHAR(16) NOT NULL DEFAULT 'mock',
                `base_url` VARCHAR(255) NOT NULL DEFAULT 'https://api.openai.com/v1',
                `api_key` VARCHAR(512) NOT NULL DEFAULT '',
                `model` VARCHAR(128) NOT NULL DEFAULT 'gpt-4o-mini',
                `temperature` DOUBLE NOT NULL DEFAULT 0.4,
                `context_window` INT NOT NULL DEFAULT 20,
                `auto_join_new_group` TINYINT(1) NOT NULL DEFAULT 1,
                `updated_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS `im_ai_bot` (
                `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                `user_id` BIGINT NOT NULL,
                `code` VARCHAR(32) NOT NULL,
                `name` VARCHAR(64) NOT NULL,
                `badge` VARCHAR(64) NOT NULL DEFAULT '',
                `description` VARCHAR(512) NOT NULL DEFAULT '',
                `system_prompt` TEXT NOT NULL,
                `trigger_keywords` VARCHAR(255) NOT NULL DEFAULT '',
                `enabled` TINYINT(1) NOT NULL DEFAULT 1,
                `auto_join` TINYINT(1) NOT NULL DEFAULT 0,
                `sort_order` INT NOT NULL DEFAULT 0,
                `updated_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                UNIQUE KEY `uk_ai_bot_code` (`code`),
                UNIQUE KEY `uk_ai_bot_user_id` (`user_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS `im_ai_task` (
                `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                `group_id` BIGINT NOT NULL,
                `title` VARCHAR(255) NOT NULL,
                `description` TEXT,
                `assignee` VARCHAR(64) NOT NULL DEFAULT '待认领',
                `priority` VARCHAR(8) NOT NULL DEFAULT 'P1',
                `status` VARCHAR(16) NOT NULL DEFAULT 'todo',
                `created_by` VARCHAR(64) NOT NULL DEFAULT '',
                `created_by_ai` TINYINT(1) NOT NULL DEFAULT 0,
                `source_msg_id` BIGINT DEFAULT NULL,
                `created_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                `updated_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                KEY `idx_ai_task_group` (`group_id`, `status`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS `im_ai_knowledge` (
                `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                `group_id` BIGINT NOT NULL DEFAULT 0,
                `title` VARCHAR(255) NOT NULL,
                `category` VARCHAR(64) NOT NULL DEFAULT '团队规范',
                `tags` VARCHAR(255) NOT NULL DEFAULT '',
                `content` TEXT NOT NULL,
                `creator_name` VARCHAR(64) NOT NULL DEFAULT '系统',
                `updated_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                KEY `idx_ai_kb_group` (`group_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);
    }

    private void ensureDefaultConfig() {
        if (aiConfigMapper.selectById(1L) == null) {
            AiConfig cfg = new AiConfig();
            cfg.setId(1L);
            cfg.setMode("mock");
            cfg.setBaseUrl("https://api.deepseek.com/v1");
            cfg.setApiKey("");
            cfg.setModel("deepseek-chat");
            cfg.setTemperature(0.4);
            cfg.setContextWindow(20);
            cfg.setAutoJoinNewGroup(true);
            cfg.setUpdatedTime(new Date());
            aiConfigMapper.insert(cfg);
        }
    }

    private void ensureDefaultBots() {
        createBotIfAbsent(
            "general",
            "ai_general",
            "AI助手",
            "全能协同",
            "结合群聊上下文回答问题、查知识库、查待办进度并协调推进工作。",
            "你是嵌入在盒子IM群聊中的全能协作助手（AI助手）。请充分结合群内近期各成员发言上下文作答，明确区分谁提出了什么观点。需要知识库、群待办或群公告时优先调用工具获取或更新真实数据，使用简洁清晰的中文回复。",
            "AI,ai,助手,/ai",
            true,
            1
        );

        createBotIfAbsent(
            "secretary",
            "ai_secretary",
            "AI纪要",
            "总结与待办",
            "提炼群聊讨论共识、遗留问题，并自动拆解待办任务写入群待办看板。",
            "你是群聊中的会议纪要与行动项推进官（AI纪要）。请基于群聊历史提炼「核心共识」「待决问题」「下一步行动」，先调用 list_group_tasks 避免重复建单，再调用 create_group_task 把新的行动项写入本群待办看板。",
            "纪要,总结,待办,/总结,/待办",
            true,
            2
        );

        createBotIfAbsent(
            "pm",
            "ai_pm",
            "AI产品",
            "方案与公告",
            "梳理需求边界、验收标准，并可将讨论共识沉淀到群公告或需求方案中。",
            "你是群聊中的资深产品经理与需求共创官（AI产品）。请吸收群聊讨论，补齐交互边界条件、异常处理与验收标准；当群成员要求同步沉淀结论时，调用 update_group_notice 将最新共识更新至群公告。",
            "产品,需求,PRD,/公告,/方案",
            true,
            3
        );

        createBotIfAbsent(
            "dev",
            "ai_dev",
            "AI研发",
            "架构与代码",
            "检索团队研发规范与知识库，输出接口设计、代码片段与上线风控建议。",
            "你是群聊中的资深架构师与研发顾问（AI研发）。回答技术设计前先调用 search_knowledge_base 查询团队规范与既有约定，输出结构化的接口契约、核心代码思路与回滚风险提示。",
            "研发,技术,架构,代码,/知识库",
            true,
            4
        );
    }

    /**
     * 若已有群聊缺少默认自动进群的 AI 机器人（例如旧版仅拉入了 AI助手），自动补齐，确保打开群即可 @ 全部角色。
     */
    private void ensureExistingGroupsHaveDefaultBots() {
        List<AiBot> allBots = aiBotMapper.selectList(null);
        // 兼容旧版初始化数据：如果仅有 general 为 autoJoin=true 而其余 3 个均为 false，自动开启 4 位默认入群
        boolean onlyGeneralAuto = allBots.size() >= 4
            && allBots.stream().filter(b -> Boolean.TRUE.equals(b.getAutoJoin())).count() == 1
            && allBots.stream().anyMatch(b -> "general".equals(b.getCode()) && Boolean.TRUE.equals(b.getAutoJoin()));
        if (onlyGeneralAuto) {
            for (AiBot b : allBots) {
                if (!Boolean.TRUE.equals(b.getAutoJoin())) {
                    b.setAutoJoin(true);
                    b.setUpdatedTime(new Date());
                    aiBotMapper.updateById(b);
                }
            }
            log.info("已将 4 位内置 AI 角色升级为默认自动进群");
        }

        List<AiBot> autoBots = aiBotMapper.selectList(null).stream()
            .filter(b -> Boolean.TRUE.equals(b.getEnabled()) && Boolean.TRUE.equals(b.getAutoJoin()))
            .collect(Collectors.toList());
        if (autoBots.isEmpty()) {
            return;
        }

        LambdaQueryWrapper<Group> gq = Wrappers.lambdaQuery();
        gq.eq(Group::getDissolve, false);
        List<Group> activeGroups = groupMapper.selectList(gq);
        for (Group group : activeGroups) {
            List<GroupMember> existingMembers = groupMemberService.findByGroupId(group.getId(), 0L);
            Map<Long, GroupMember> byUserId = existingMembers.stream()
                .collect(Collectors.toMap(GroupMember::getUserId, m -> m, (a, b) -> a));
            List<GroupMember> toAdd = new ArrayList<>();
            Date now = new Date();
            for (AiBot bot : autoBots) {
                // 只补齐从未进过该群的机器人（如果用户主动移除过 quit=true 则尊重用户选择不强行拉回）
                if (!byUserId.containsKey(bot.getUserId())) {
                    GroupMember gm = new GroupMember();
                    gm.setGroupId(group.getId());
                    gm.setUserId(bot.getUserId());
                    gm.setUserNickName(bot.getName());
                    gm.setHeadImage("");
                    gm.setQuit(false);
                    gm.setIsDnd(false);
                    gm.setIsTop(false);
                    gm.setCreatedTime(now);
                    toAdd.add(gm);
                }
            }
            if (!toAdd.isEmpty()) {
                groupMemberService.saveOrUpdateBatch(group.getId(), toAdd);
                log.info("已为现有群聊 {} 补齐默认 AI 角色: {}", group.getId(),
                    toAdd.stream().map(GroupMember::getUserNickName).collect(Collectors.joining(",")));
            }
        }
    }

    private void createBotIfAbsent(
        String code,
        String userName,
        String nickName,
        String badge,
        String description,
        String systemPrompt,
        String triggerKeywords,
        boolean autoJoin,
        int sortOrder
    ) {
        LambdaQueryWrapper<AiBot> botQuery = Wrappers.lambdaQuery();
        botQuery.eq(AiBot::getCode, code);
        if (aiBotMapper.selectOne(botQuery) != null) {
            return;
        }

        LambdaQueryWrapper<User> userQuery = Wrappers.lambdaQuery();
        userQuery.eq(User::getUserName, userName);
        User botUser = userMapper.selectOne(userQuery);
        if (botUser == null) {
            botUser = new User();
            botUser.setUserName(userName);
            botUser.setNickName(nickName);
            botUser.setHeadImage("");
            botUser.setHeadImageThumb("");
            botUser.setPassword(passwordEncoder.encode("BOT_" + UUID.randomUUID()));
            botUser.setSex(0);
            botUser.setIsBanned(false);
            botUser.setReason("");
            botUser.setType(USER_TYPE_AI_BOT);
            botUser.setSignature("[" + badge + "] " + description);
            botUser.setCreatedTime(new Date());
            userMapper.insert(botUser);
        }

        AiBot bot = new AiBot();
        bot.setUserId(botUser.getId());
        bot.setCode(code);
        bot.setName(nickName);
        bot.setBadge(badge);
        bot.setDescription(description);
        bot.setSystemPrompt(systemPrompt);
        bot.setTriggerKeywords(triggerKeywords);
        bot.setEnabled(true);
        bot.setAutoJoin(autoJoin);
        bot.setSortOrder(sortOrder);
        bot.setUpdatedTime(new Date());
        aiBotMapper.insert(bot);
    }

    private void ensureDefaultKnowledge() {
        Long count = aiKnowledgeMapper.selectCount(null);
        if (count != null && count > 0) {
            return;
        }
        Date now = new Date();
        insertKb(0L, "群聊 AI 助手协作指南", "团队指南", "AI,群聊,指令,角色,待办",
            "1. 在群聊中输入 @ 即可从成员列表选择 @AI助手、@AI纪要、@AI产品、@AI研发。\n"
                + "2. 支持快捷指令：/总结（整理纪要并拆解待办）、/公告（汇总共识更新群公告）、/知识库（检索团队规范）。\n"
                + "3. 点击群聊右上角「AI协作」可随时邀请/移出 AI 角色、管理群待办看板与维护知识库。", now);
        insertKb(0L, "接口幂等与超时治理规范", "研发规范", "幂等,超时,Redis,重试,接口",
            "1. 所有写交易与状态变更接口必须校验客户端传递的 Idempotency-Key。\n"
                + "2. 外部依赖同步调用超时建议控制在 3000ms 内，长尾场景降级为 PENDING 异步轮询与定时补偿对账。\n"
                + "3. 高风险变更采用 5% -> 20% -> 50% -> 100% 灰度放量并设置自动回滚阈值。", now);
        insertKb(0L, "需求评审与上线验收检查清单", "产品规范", "需求,评审,验收,上线,PRD",
            "1. 需求文档需明确正常流、异常兜底提示、并发防重及权限边界。\n"
                + "2. 关键变更须补充埋点监控指标与回滚预案，并在群内 @AI纪要 拆解明确负责人与优先级。", now);
    }

    private void insertKb(Long groupId, String title, String category, String tags, String content, Date now) {
        AiKnowledge kb = new AiKnowledge();
        kb.setGroupId(groupId);
        kb.setTitle(title);
        kb.setCategory(category);
        kb.setTags(tags);
        kb.setContent(content);
        kb.setCreatorName("系统");
        kb.setUpdatedTime(now);
        aiKnowledgeMapper.insert(kb);
    }
}
