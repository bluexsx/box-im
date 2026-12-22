package com.bx.implatform.ai.service;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bx.implatform.ai.entity.AiBot;
import com.bx.implatform.ai.entity.AiConfig;
import com.bx.implatform.ai.entity.AiKnowledge;
import com.bx.implatform.ai.entity.AiProvider;
import com.bx.implatform.ai.mapper.AiBotMapper;
import com.bx.implatform.ai.mapper.AiConfigMapper;
import com.bx.implatform.ai.mapper.AiKnowledgeMapper;
import com.bx.implatform.ai.mapper.AiProviderMapper;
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
 * 启动时幂等建表/升级字段、初始化多服务商配置、专属直连对话 AI 及 4 位协作角色，并自动平滑迁移旧版配置。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiBotBootstrapRunner implements ApplicationRunner {

    public static final int USER_TYPE_AI_BOT = 3;

    private final JdbcTemplate jdbcTemplate;
    private final AiConfigMapper aiConfigMapper;
    private final AiBotMapper aiBotMapper;
    private final AiProviderMapper aiProviderMapper;
    private final AiKnowledgeMapper aiKnowledgeMapper;
    private final UserMapper userMapper;
    private final GroupMapper groupMapper;
    private final GroupMemberService groupMemberService;
    private final PasswordEncoder passwordEncoder;

    @Override
    public void run(ApplicationArguments args) {
        try {
            ensureTablesAndColumns();
            ensureDefaultConfig();
            ensureDefaultRoleBots();
            ensureDefaultProvidersAndMigrateLegacy();
            ensureProviderDirectBots();
            ensureExistingGroupsHaveAutoJoinBots();
            ensureDefaultKnowledge();
            log.info("Box-IM AI-bot 多服务商模块初始化完成");
        } catch (Exception e) {
            log.error("Box-IM AI-bot 模块初始化失败", e);
        }
    }

    private void ensureTablesAndColumns() {
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS `im_ai_config` (
                `id` BIGINT NOT NULL PRIMARY KEY,
                `mode` VARCHAR(16) NOT NULL DEFAULT 'mock',
                `base_url` VARCHAR(255) NOT NULL DEFAULT 'https://api.deepseek.com/v1',
                `api_key` VARCHAR(512) NOT NULL DEFAULT '',
                `model` VARCHAR(128) NOT NULL DEFAULT 'deepseek-chat',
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
                `code` VARCHAR(64) NOT NULL,
                `bot_type` VARCHAR(16) NOT NULL DEFAULT 'role',
                `provider_code` VARCHAR(64) NOT NULL DEFAULT '',
                `name` VARCHAR(64) NOT NULL,
                `badge` VARCHAR(64) NOT NULL DEFAULT '',
                `description` VARCHAR(512) NOT NULL DEFAULT '',
                `system_prompt` TEXT NOT NULL,
                `trigger_keywords` VARCHAR(255) NOT NULL DEFAULT '',
                `enabled` TINYINT(1) NOT NULL DEFAULT 1,
                `auto_join` TINYINT(1) NOT NULL DEFAULT 1,
                `sort_order` INT NOT NULL DEFAULT 0,
                `updated_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                UNIQUE KEY `uk_ai_bot_code` (`code`),
                UNIQUE KEY `uk_ai_bot_user_id` (`user_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);

        // 幂等为存量 im_ai_bot 表补充列
        ensureColumn("im_ai_bot", "bot_type", "ALTER TABLE `im_ai_bot` ADD COLUMN `bot_type` VARCHAR(16) NOT NULL DEFAULT 'role' AFTER `code`");
        ensureColumn("im_ai_bot", "provider_code", "ALTER TABLE `im_ai_bot` ADD COLUMN `provider_code` VARCHAR(64) NOT NULL DEFAULT '' AFTER `bot_type`");
        try {
            jdbcTemplate.execute("ALTER TABLE `im_ai_bot` MODIFY COLUMN `code` VARCHAR(64) NOT NULL");
        } catch (Exception ignored) {
        }

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS `im_ai_provider` (
                `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                `code` VARCHAR(64) NOT NULL,
                `name` VARCHAR(64) NOT NULL,
                `base_url` VARCHAR(255) NOT NULL,
                `api_key` VARCHAR(512) NOT NULL DEFAULT '',
                `model` VARCHAR(128) NOT NULL,
                `temperature` DOUBLE NOT NULL DEFAULT 0.4,
                `thinking_effort` VARCHAR(16) NOT NULL DEFAULT '',
                `context_window` INT NOT NULL DEFAULT 20,
                `enabled` TINYINT(1) NOT NULL DEFAULT 0,
                `is_default` TINYINT(1) NOT NULL DEFAULT 0,
                `bot_user_id` BIGINT DEFAULT NULL,
                `last_test_ok` TINYINT(1) DEFAULT NULL,
                `last_test_msg` VARCHAR(512) NOT NULL DEFAULT '',
                `last_test_time` DATETIME DEFAULT NULL,
                `sort_order` INT NOT NULL DEFAULT 0,
                `updated_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                UNIQUE KEY `uk_ai_provider_code` (`code`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);

        // 幂等为存量 im_ai_provider 表补充 thinking_effort 与 context_window 列
        ensureColumn("im_ai_provider", "thinking_effort", "ALTER TABLE `im_ai_provider` ADD COLUMN `thinking_effort` VARCHAR(16) NOT NULL DEFAULT '' AFTER `temperature`");
        ensureColumn("im_ai_provider", "context_window", "ALTER TABLE `im_ai_provider` ADD COLUMN `context_window` INT NOT NULL DEFAULT 20 AFTER `thinking_effort`");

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

    private void ensureColumn(String tableName, String columnName, String alterSql) {
        Integer cnt = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?",
            Integer.class,
            tableName,
            columnName
        );
        if (cnt == null || cnt == 0) {
            jdbcTemplate.execute(alterSql);
        }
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

    private void ensureDefaultRoleBots() {
        createRoleBotIfAbsent(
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

        createRoleBotIfAbsent(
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

        createRoleBotIfAbsent(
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

        createRoleBotIfAbsent(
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

    private void createRoleBotIfAbsent(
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
        AiBot existing = aiBotMapper.selectOne(botQuery);
        if (existing != null) {
            if (StrUtil.isBlank(existing.getBotType())) {
                existing.setBotType("role");
                aiBotMapper.updateById(existing);
            }
            return;
        }

        User botUser = ensureBotUser(userName, nickName, "[" + badge + "] " + description);

        AiBot bot = new AiBot();
        bot.setUserId(botUser.getId());
        bot.setCode(code);
        bot.setBotType("role");
        bot.setProviderCode("");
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

    private void ensureDefaultProvidersAndMigrateLegacy() {
        createProviderIfAbsent("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat", 10);
        createProviderIfAbsent("qwen", "通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus", 20);
        createProviderIfAbsent("gemini", "Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-4-neon", 30);
        createProviderIfAbsent("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o-mini", 40);
        createProviderIfAbsent("zhipu", "智谱GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4-plus", 50);
        createProviderIfAbsent("ollama", "Ollama", "http://127.0.0.1:11434/v1", "qwen2.5:7b", 60);

        // 若尚无任何已启用服务商，但旧版 im_ai_config 里已配置真实大模型 Key，则自动平滑迁入对应服务商
        List<AiProvider> all = aiProviderMapper.selectList(null);
        boolean anyConfigured = all.stream().anyMatch(p -> Boolean.TRUE.equals(p.getEnabled()) || StrUtil.isNotBlank(p.getApiKey()));
        AiConfig legacy = aiConfigMapper.selectById(1L);
        if (!anyConfigured && legacy != null && "llm".equalsIgnoreCase(legacy.getMode()) && StrUtil.isNotBlank(legacy.getApiKey())) {
            String targetCode = inferProviderCode(legacy.getBaseUrl(), legacy.getModel());
            AiProvider matched = all.stream().filter(p -> targetCode.equals(p.getCode())).findFirst().orElse(null);
            if (matched != null) {
                matched.setBaseUrl(legacy.getBaseUrl());
                matched.setApiKey(legacy.getApiKey());
                matched.setModel(legacy.getModel());
                matched.setTemperature(legacy.getTemperature() != null ? legacy.getTemperature() : 0.4);
                matched.setEnabled(true);
                matched.setIsDefault(true);
                matched.setUpdatedTime(new Date());
                aiProviderMapper.updateById(matched);
                log.info("已将旧版 im_ai_config 中的 {}({}) 无损迁移至独立服务商 {}", matched.getName(), matched.getModel(), matched.getCode());
            }
        }
    }

    private String inferProviderCode(String baseUrl, String model) {
        String u = StrUtil.blankToDefault(baseUrl, "").toLowerCase();
        String m = StrUtil.blankToDefault(model, "").toLowerCase();
        if (u.contains("deepseek") || m.contains("deepseek")) return "deepseek";
        if (u.contains("dashscope") || m.contains("qwen")) return "qwen";
        if (u.contains("googleapis") || m.contains("gemini")) return "gemini";
        if (u.contains("bigmodel") || m.contains("glm")) return "zhipu";
        if (u.contains("11434") || u.contains("localhost") || u.contains("127.0.0.1")) return "ollama";
        return "openai";
    }

    private void createProviderIfAbsent(String code, String name, String baseUrl, String model, int sortOrder) {
        LambdaQueryWrapper<AiProvider> q = Wrappers.lambdaQuery();
        q.eq(AiProvider::getCode, code);
        if (aiProviderMapper.selectOne(q) != null) {
            return;
        }
        AiProvider p = new AiProvider();
        p.setCode(code);
        p.setName(name);
        p.setBaseUrl(baseUrl);
        p.setApiKey("");
        p.setModel(model);
        p.setTemperature(0.4);
        p.setThinkingEffort("");
        p.setContextWindow(20);
        p.setEnabled(false);
        p.setIsDefault(false);
        p.setLastTestMsg("");
        p.setSortOrder(sortOrder);
        p.setUpdatedTime(new Date());
        aiProviderMapper.insert(p);
    }

    /**
     * 确保每个服务商都有一个专属的直连对话 AI 机器人（im_user + im_ai_bot）。
     */
    private void ensureProviderDirectBots() {
        List<AiProvider> providers = aiProviderMapper.selectList(null);
        for (AiProvider p : providers) {
            String botCode = "provider_" + p.getCode();
            String userName = "ai_p_" + p.getCode();
            LambdaQueryWrapper<AiBot> q = Wrappers.lambdaQuery();
            q.eq(AiBot::getCode, botCode);
            AiBot bot = aiBotMapper.selectOne(q);
            boolean providerActive = Boolean.TRUE.equals(p.getEnabled());

            if (bot == null) {
                User botUser = ensureBotUser(userName, p.getName(), "[直连模型] " + p.getName() + " (" + p.getModel() + ")");
                bot = new AiBot();
                bot.setUserId(botUser.getId());
                bot.setCode(botCode);
                bot.setBotType("provider");
                bot.setProviderCode(p.getCode());
                bot.setName(p.getName());
                bot.setBadge("直连模型");
                bot.setDescription("直连 " + p.getName() + "（" + p.getModel() + "）直接对话，不经过其他厂商中转或模拟兜底。");
                bot.setSystemPrompt("你是直连 " + p.getName() + " API 的群聊 AI 对话助手。请直接、准确、简洁地回应群成员的问题，充分利用群聊上下文提供有价值的帮助。");
                bot.setTriggerKeywords(p.getName() + "," + p.getCode());
                bot.setEnabled(providerActive);
                bot.setAutoJoin(providerActive);
                bot.setSortOrder(100 + (p.getSortOrder() != null ? p.getSortOrder() : 0));
                bot.setUpdatedTime(new Date());
                aiBotMapper.insert(bot);
            }
            if (!Objects.equals(p.getBotUserId(), bot.getUserId())) {
                p.setBotUserId(bot.getUserId());
                aiProviderMapper.updateById(p);
            }
        }
    }

    private User ensureBotUser(String userName, String nickName, String signature) {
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
            botUser.setSignature(StrUtil.sub(signature, 0, 200));
            botUser.setCreatedTime(new Date());
            userMapper.insert(botUser);
        }
        return botUser;
    }

    private void ensureExistingGroupsHaveAutoJoinBots() {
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
                log.info("已为现有群聊 {} 补齐 AI 成员: {}", group.getId(),
                    toAdd.stream().map(GroupMember::getUserNickName).collect(Collectors.joining(",")));
            }
        }
    }

    private void ensureDefaultKnowledge() {
        Long count = aiKnowledgeMapper.selectCount(null);
        if (count != null && count > 0) {
            return;
        }
        Date now = new Date();
        insertKb(0L, "群聊 AI 助手协作指南", "团队指南", "AI,群聊,指令,角色,待办",
            "1. 在群聊中输入 @ 即可选择直连大模型（如 @DeepSeek、@通义千问、@Gemini）或协作角色（@AI助手、@AI纪要、@AI产品、@AI研发）。\n"
                + "2. 支持快捷指令：/总结（整理纪要并拆解待办）、/公告（汇总共识更新群公告）、/知识库（检索团队规范）。\n"
                + "3. 每条 AI 回复末尾都会附带真实 API 调用来源、HTTP 状态、耗时与 Token 消耗。", now);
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
