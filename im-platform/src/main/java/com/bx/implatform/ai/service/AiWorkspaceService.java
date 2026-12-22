package com.bx.implatform.ai.service;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bx.imclient.IMClient;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMGroupMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.implatform.ai.dto.*;
import com.bx.implatform.ai.entity.*;
import com.bx.implatform.ai.mapper.*;
import com.bx.implatform.ai.vo.AiBotVO;
import com.bx.implatform.ai.vo.AiConfigVO;
import com.bx.implatform.ai.vo.AiProviderVO;
import com.bx.implatform.entity.Friend;
import com.bx.implatform.entity.Group;
import com.bx.implatform.entity.GroupMember;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.entity.User;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.GroupMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.GroupMemberService;
import com.bx.implatform.service.GroupMessageService;
import com.bx.implatform.service.PrivateMessageService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.vo.FriendVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class AiWorkspaceService {

    public static final Set<String> BUILTIN_PROVIDER_CODES = Set.of(
        "deepseek", "qwen", "gemini", "openai", "zhipu", "ollama"
    );

    private final AiConfigMapper aiConfigMapper;
    private final AiBotMapper aiBotMapper;
    private final AiProviderMapper aiProviderMapper;
    private final AiTaskMapper aiTaskMapper;
    private final AiKnowledgeMapper aiKnowledgeMapper;
    private final UserMapper userMapper;
    private final GroupMapper groupMapper;
    private final GroupMemberService groupMemberService;
    private final PasswordEncoder passwordEncoder;
    private final IMClient imClient;

    @Lazy
    @Autowired
    private GroupMessageService groupMessageService;

    @Lazy
    @Autowired
    private FriendService friendService;

    @Lazy
    @Autowired
    private PrivateMessageService privateMessageService;

    public static final String PRIVATE_NEW_SESSION_MARKER = "已开启新对话，以上消息不再计入上下文";
    public static final Set<String> VALID_THINKING_EFFORTS = Set.of("", "off", "low", "medium", "high");

    public static String normalizeThinkingEffort(String raw) {
        if (StrUtil.isBlank(raw)) {
            return "";
        }
        String v = raw.trim().toLowerCase();
        if ("default".equals(v) || "auto".equals(v)) {
            return "";
        }
        if ("none".equals(v) || "disabled".equals(v)) {
            return "off";
        }
        return VALID_THINKING_EFFORTS.contains(v) ? v : "";
    }

    public static int clampContextWindow(Integer raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        return Math.max(0, Math.min(100, raw));
    }

    // ==================== 全局配置 ====================

    public AiConfig getRawConfig() {
        AiConfig cfg = aiConfigMapper.selectById(1L);
        if (cfg == null) {
            cfg = new AiConfig();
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
        return cfg;
    }

    public boolean isProviderReady(AiProvider p) {
        if (p == null || !Boolean.TRUE.equals(p.getEnabled())) {
            return false;
        }
        if (StrUtil.isBlank(p.getBaseUrl()) || StrUtil.isBlank(p.getModel())) {
            return false;
        }
        String url = p.getBaseUrl().toLowerCase();
        if (url.contains("127.0.0.1") || url.contains("localhost")) {
            return true;
        }
        return StrUtil.isNotBlank(p.getApiKey());
    }

    public AiProvider getDefaultReadyProvider() {
        List<AiProvider> all = listAllProviderEntities();
        // 优先取 isDefault 且已启用就绪的
        for (AiProvider p : all) {
            if (Boolean.TRUE.equals(p.getIsDefault()) && isProviderReady(p)) {
                return p;
            }
        }
        // 其次任意已启用就绪的服务商
        for (AiProvider p : all) {
            if (isProviderReady(p)) {
                return p;
            }
        }
        return null;
    }

    public AiProvider findProviderByCode(String code) {
        if (StrUtil.isBlank(code)) {
            return null;
        }
        LambdaQueryWrapper<AiProvider> q = Wrappers.lambdaQuery();
        q.eq(AiProvider::getCode, code.trim());
        return aiProviderMapper.selectOne(q);
    }

    /**
     * 解析指定机器人应当调用的大模型服务商：
     * - 直连服务商机器人（botType=provider）：严格只返回其绑定的对应服务商，绝不串台
     * - 协作角色机器人（botType=role）：若显式绑定 providerCode 则返回它；否则返回默认就绪服务商
     */
    public AiProvider resolveProviderForBot(AiBot bot) {
        if (bot == null) {
            return getDefaultReadyProvider();
        }
        if ("provider".equalsIgnoreCase(bot.getBotType())) {
            return findProviderByCode(bot.getProviderCode());
        }
        if (StrUtil.isNotBlank(bot.getProviderCode())) {
            return findProviderByCode(bot.getProviderCode());
        }
        return getDefaultReadyProvider();
    }

    public int resolveContextWindowForBot(AiBot bot) {
        AiProvider provider = resolveProviderForBot(bot);
        if (provider != null && provider.getContextWindow() != null) {
            return clampContextWindow(provider.getContextWindow(), 20);
        }
        AiConfig cfg = getRawConfig();
        return clampContextWindow(cfg.getContextWindow(), 20);
    }

    public AiBot findBotByUserId(Long userId) {
        if (userId == null) {
            return null;
        }
        LambdaQueryWrapper<AiBot> q = Wrappers.lambdaQuery();
        q.eq(AiBot::getUserId, userId).last("limit 1");
        return aiBotMapper.selectOne(q);
    }

    /**
     * 静默建立用户与 AI 机器人的双向好友关系（无冗余系统打扰消息），使 1 对 1 私聊原生支持离线同步与推送
     */
    public void ensureBotFriendshipSilent(Long userId, Long botUserId) {
        if (userId == null || botUserId == null || userId.equals(botUserId)) {
            return;
        }
        if (!Boolean.TRUE.equals(friendService.isFriend(userId, botUserId))) {
            friendService.bindFriend(userId, botUserId);
        }
        if (!Boolean.TRUE.equals(friendService.isFriend(botUserId, userId))) {
            friendService.bindFriend(botUserId, userId);
        }
    }

    /**
     * 一键开启与指定 AI 机器人的 1 对 1 私聊
     */
    public FriendVO startPrivateChatWithBot(Long botId) {
        UserSession session = SessionContext.getSession();
        AiBot bot = aiBotMapper.selectById(botId);
        if (bot == null) {
            throw new GlobalException("AI 机器人不存在");
        }
        if (!Boolean.TRUE.equals(bot.getEnabled())) {
            throw new GlobalException("该 AI 尚未启用，请先在「设置 → AI 助手配置」开启后再私聊");
        }
        ensureBotFriendshipSilent(session.getUserId(), bot.getUserId());
        return friendService.findFriend(bot.getUserId());
    }

    /**
     * 重置当前用户与指定 AI 机器人的 1 对 1 私聊上下文（发送分割线，之后提问只携带该线之后的新消息）
     */
    public void resetPrivateContext(Long botUserId) {
        UserSession session = SessionContext.getSession();
        AiBot bot = findBotByUserId(botUserId);
        if (bot == null) {
            throw new GlobalException("目标用户不是 AI 机器人");
        }
        ensureBotFriendshipSilent(session.getUserId(), bot.getUserId());
        privateMessageService.sendBotPrivateTip(
            bot.getUserId(),
            session.getUserId(),
            "——— " + PRIVATE_NEW_SESSION_MARKER + " ———"
        );
    }

    public AiConfigVO getPublicConfig() {
        AiConfig cfg = getRawConfig();
        AiProvider def = getDefaultReadyProvider();
        AiConfigVO vo = new AiConfigVO();
        vo.setMode(cfg.getMode());
        vo.setEffectiveMode(def != null && !"mock".equalsIgnoreCase(cfg.getMode()) ? "llm" : "mock");
        vo.setBaseUrl(def != null ? def.getBaseUrl() : cfg.getBaseUrl());
        vo.setHasApiKey(def != null ? StrUtil.isNotBlank(def.getApiKey()) : StrUtil.isNotBlank(cfg.getApiKey()));
        vo.setApiKeyMasked(maskKey(def != null ? def.getApiKey() : cfg.getApiKey()));
        vo.setModel(def != null ? (def.getName() + " · " + def.getModel()) : cfg.getModel());
        vo.setTemperature(cfg.getTemperature());
        vo.setContextWindow(cfg.getContextWindow());
        vo.setAutoJoinNewGroup(Boolean.TRUE.equals(cfg.getAutoJoinNewGroup()));
        return vo;
    }

    public AiConfigVO updateConfig(AiConfigUpdateDTO dto) {
        AiConfig cfg = getRawConfig();
        if ("mock".equalsIgnoreCase(dto.getMode()) || "llm".equalsIgnoreCase(dto.getMode())) {
            cfg.setMode(dto.getMode().toLowerCase());
        }
        if (dto.getTemperature() != null) {
            cfg.setTemperature(Math.max(0.0, Math.min(1.5, dto.getTemperature())));
        }
        if (dto.getContextWindow() != null) {
            cfg.setContextWindow(clampContextWindow(dto.getContextWindow(), 20));
        }
        if (dto.getAutoJoinNewGroup() != null) {
            cfg.setAutoJoinNewGroup(dto.getAutoJoinNewGroup());
        }
        cfg.setUpdatedTime(new Date());
        aiConfigMapper.updateById(cfg);
        return getPublicConfig();
    }

    private String maskKey(String key) {
        if (StrUtil.isBlank(key)) {
            return "";
        }
        if (key.length() <= 8) {
            return "****";
        }
        return key.substring(0, 4) + "..." + key.substring(key.length() - 4);
    }

    // ==================== 独立大模型服务商管理 ====================

    public List<AiProvider> listAllProviderEntities() {
        LambdaQueryWrapper<AiProvider> q = Wrappers.lambdaQuery();
        q.orderByAsc(AiProvider::getSortOrder).orderByAsc(AiProvider::getId);
        return aiProviderMapper.selectList(q);
    }

    public List<AiProviderVO> listProviders() {
        List<AiProvider> providers = listAllProviderEntities();
        Map<String, AiBot> botByProviderCode = listAllBotEntities().stream()
            .filter(b -> "provider".equalsIgnoreCase(b.getBotType()))
            .collect(Collectors.toMap(AiBot::getProviderCode, b -> b, (a, b) -> a));

        return providers.stream()
            .map(p -> toProviderVO(p, botByProviderCode.get(p.getCode())))
            .collect(Collectors.toList());
    }

    public AiProvider getProviderById(Long id) {
        AiProvider p = aiProviderMapper.selectById(id);
        if (p == null) {
            throw new GlobalException("服务商配置不存在");
        }
        return p;
    }

    public AiProviderVO createProvider(AiProviderSaveDTO dto) {
        if (StrUtil.isBlank(dto.getName())) {
            throw new GlobalException("服务商/AI 名称不能为空");
        }
        if (StrUtil.isBlank(dto.getBaseUrl()) || StrUtil.isBlank(dto.getModel())) {
            throw new GlobalException("API Base URL 和模型名称不能为空");
        }
        String code = StrUtil.isNotBlank(dto.getCode())
            ? dto.getCode().trim().toLowerCase().replaceAll("[^a-z0-9_-]", "")
            : "custom_" + UUID.randomUUID().toString().substring(0, 6);
        if (findProviderByCode(code) != null) {
            code = code + "_" + UUID.randomUUID().toString().substring(0, 4);
        }

        AiProvider p = new AiProvider();
        p.setCode(code);
        p.setName(dto.getName().trim());
        p.setBaseUrl(dto.getBaseUrl().trim());
        p.setApiKey(StrUtil.blankToDefault(dto.getApiKey(), "").trim());
        p.setModel(dto.getModel().trim());
        p.setTemperature(dto.getTemperature() != null ? Math.max(0.0, Math.min(1.5, dto.getTemperature())) : 0.4);
        p.setThinkingEffort(normalizeThinkingEffort(dto.getThinkingEffort()));
        AiConfig globalCfg = getRawConfig();
        int defaultWin = clampContextWindow(globalCfg.getContextWindow(), 20);
        p.setContextWindow(clampContextWindow(dto.getContextWindow(), defaultWin));
        boolean enabled = dto.getEnabled() == null || Boolean.TRUE.equals(dto.getEnabled());
        p.setEnabled(enabled);
        p.setIsDefault(Boolean.TRUE.equals(dto.getIsDefault()));
        p.setLastTestMsg("");
        p.setSortOrder(200);
        p.setUpdatedTime(new Date());
        aiProviderMapper.insert(p);

        if (Boolean.TRUE.equals(p.getIsDefault())) {
            markOnlyDefaultProvider(p.getId());
        }
        AiBot directBot = syncDirectBotForProvider(p, true);
        ensureConfigModeLlmIfAnyReady();
        return toProviderVO(aiProviderMapper.selectById(p.getId()), directBot);
    }

    public AiProviderVO updateProvider(Long id, AiProviderSaveDTO dto) {
        AiProvider p = getProviderById(id);
        boolean wasEnabled = Boolean.TRUE.equals(p.getEnabled());

        if (StrUtil.isNotBlank(dto.getName())) {
            p.setName(dto.getName().trim());
        }
        if (StrUtil.isNotBlank(dto.getBaseUrl())) {
            p.setBaseUrl(dto.getBaseUrl().trim());
        }
        if (Boolean.TRUE.equals(dto.getClearApiKey())) {
            p.setApiKey("");
        } else if (StrUtil.isNotBlank(dto.getApiKey())) {
            p.setApiKey(dto.getApiKey().trim());
        }
        if (StrUtil.isNotBlank(dto.getModel())) {
            p.setModel(dto.getModel().trim());
        }
        if (dto.getTemperature() != null) {
            p.setTemperature(Math.max(0.0, Math.min(1.5, dto.getTemperature())));
        }
        if (dto.getThinkingEffort() != null) {
            p.setThinkingEffort(normalizeThinkingEffort(dto.getThinkingEffort()));
        }
        if (dto.getContextWindow() != null) {
            p.setContextWindow(clampContextWindow(dto.getContextWindow(), 20));
        }
        if (dto.getEnabled() != null) {
            p.setEnabled(dto.getEnabled());
        }
        if (dto.getIsDefault() != null) {
            p.setIsDefault(dto.getIsDefault());
        }
        p.setUpdatedTime(new Date());
        aiProviderMapper.updateById(p);

        if (Boolean.TRUE.equals(p.getIsDefault())) {
            markOnlyDefaultProvider(p.getId());
        }

        boolean newlyEnabled = !wasEnabled && Boolean.TRUE.equals(p.getEnabled());
        AiBot directBot = syncDirectBotForProvider(p, newlyEnabled || Boolean.TRUE.equals(p.getEnabled()));
        ensureConfigModeLlmIfAnyReady();
        return toProviderVO(aiProviderMapper.selectById(p.getId()), directBot);
    }

    public void deleteProvider(Long id) {
        AiProvider p = getProviderById(id);
        if (BUILTIN_PROVIDER_CODES.contains(p.getCode())) {
            throw new GlobalException("内置服务商不可删除，可点击停用");
        }
        LambdaQueryWrapper<AiBot> bq = Wrappers.lambdaQuery();
        bq.eq(AiBot::getCode, "provider_" + p.getCode());
        AiBot bot = aiBotMapper.selectOne(bq);
        if (bot != null) {
            bot.setEnabled(false);
            bot.setAutoJoin(false);
            aiBotMapper.updateById(bot);
        }
        aiProviderMapper.deleteById(id);
    }

    public void recordProviderTestResult(Long providerId, boolean ok, String msg) {
        if (providerId == null) {
            return;
        }
        AiProvider p = aiProviderMapper.selectById(providerId);
        if (p == null) {
            return;
        }
        p.setLastTestOk(ok);
        p.setLastTestMsg(StrUtil.sub(StrUtil.blankToDefault(msg, ""), 0, 500));
        p.setLastTestTime(new Date());
        aiProviderMapper.updateById(p);
    }

    private void markOnlyDefaultProvider(Long defaultId) {
        LambdaUpdateWrapper<AiProvider> uw = Wrappers.lambdaUpdate();
        uw.ne(AiProvider::getId, defaultId).set(AiProvider::getIsDefault, false);
        aiProviderMapper.update(null, uw);

        AiProvider def = aiProviderMapper.selectById(defaultId);
        if (def != null) {
            AiConfig cfg = getRawConfig();
            cfg.setBaseUrl(def.getBaseUrl());
            cfg.setModel(def.getModel());
            if (isProviderReady(def)) {
                cfg.setMode("llm");
            }
            cfg.setUpdatedTime(new Date());
            aiConfigMapper.updateById(cfg);
        }
    }

    private void ensureConfigModeLlmIfAnyReady() {
        AiProvider ready = getDefaultReadyProvider();
        if (ready != null) {
            AiConfig cfg = getRawConfig();
            if (!"llm".equalsIgnoreCase(cfg.getMode())) {
                cfg.setMode("llm");
                cfg.setUpdatedTime(new Date());
                aiConfigMapper.updateById(cfg);
            }
            // 若当前还没有默认服务商，自动把第一个就绪的服务商设为默认
            boolean hasDef = listAllProviderEntities().stream().anyMatch(x -> Boolean.TRUE.equals(x.getIsDefault()) && isProviderReady(x));
            if (!hasDef) {
                ready.setIsDefault(true);
                aiProviderMapper.updateById(ready);
            }
        }
    }

    /**
     * 同步服务商与它专属的直连对话 AI 机器人；服务商启用时自动把该直连 AI 拉入所有活跃群聊！
     */
    private AiBot syncDirectBotForProvider(AiProvider p, boolean autoAddToActiveGroups) {
        String botCode = "provider_" + p.getCode();
        String userName = "ai_p_" + p.getCode();
        LambdaQueryWrapper<AiBot> q = Wrappers.lambdaQuery();
        q.eq(AiBot::getCode, botCode);
        AiBot bot = aiBotMapper.selectOne(q);
        boolean active = Boolean.TRUE.equals(p.getEnabled());

        if (bot == null) {
            User botUser = new User();
            botUser.setUserName(userName);
            botUser.setNickName(p.getName());
            botUser.setHeadImage("");
            botUser.setHeadImageThumb("");
            botUser.setPassword(passwordEncoder.encode("BOT_" + UUID.randomUUID()));
            botUser.setSex(0);
            botUser.setIsBanned(false);
            botUser.setReason("");
            botUser.setType(AiBotBootstrapRunner.USER_TYPE_AI_BOT);
            botUser.setSignature("[直连模型] " + p.getName() + " (" + p.getModel() + ")");
            botUser.setCreatedTime(new Date());
            userMapper.insert(botUser);

            bot = new AiBot();
            bot.setUserId(botUser.getId());
            bot.setCode(botCode);
            bot.setBotType("provider");
            bot.setProviderCode(p.getCode());
            bot.setName(p.getName());
            bot.setBadge("直连模型");
            bot.setDescription("直连 " + p.getName() + "（" + p.getModel() + "）直接对话，不走模拟引擎。");
            bot.setSystemPrompt("你是直连 " + p.getName() + " API 的群聊 AI 对话助手。请直接、准确、简洁地回应群成员的问题，充分利用群聊上下文提供有价值的帮助。");
            bot.setTriggerKeywords(p.getName() + "," + p.getCode());
            bot.setEnabled(active);
            bot.setAutoJoin(active);
            bot.setSortOrder(100 + (p.getSortOrder() != null ? p.getSortOrder() : 0));
            bot.setUpdatedTime(new Date());
            aiBotMapper.insert(bot);

            p.setBotUserId(botUser.getId());
            aiProviderMapper.updateById(p);
        } else {
            boolean nameChanged = !p.getName().equals(bot.getName());
            bot.setName(p.getName());
            bot.setDescription("直连 " + p.getName() + "（" + p.getModel() + "）直接对话，不走模拟引擎。");
            bot.setTriggerKeywords(p.getName() + "," + p.getCode());
            bot.setEnabled(active);
            bot.setAutoJoin(active);
            bot.setUpdatedTime(new Date());
            aiBotMapper.updateById(bot);

            User botUser = userMapper.selectById(bot.getUserId());
            if (botUser != null) {
                botUser.setNickName(p.getName());
                botUser.setSignature("[直连模型] " + p.getName() + " (" + p.getModel() + ")");
                userMapper.updateById(botUser);
            }
            if (nameChanged) {
                LambdaUpdateWrapper<GroupMember> gmUpdate = Wrappers.lambdaUpdate();
                gmUpdate.eq(GroupMember::getUserId, bot.getUserId())
                    .set(GroupMember::getUserNickName, p.getName())
                    .set(GroupMember::getVersion, groupMemberService.getNextVersion());
                groupMemberService.update(gmUpdate);

                LambdaUpdateWrapper<Friend> fUpdate = Wrappers.lambdaUpdate();
                fUpdate.eq(Friend::getFriendId, bot.getUserId())
                    .set(Friend::getFriendNickName, p.getName())
                    .set(Friend::getVersion, friendService.getNextVersion());
                friendService.update(fUpdate);
            }
            if (!Objects.equals(p.getBotUserId(), bot.getUserId())) {
                p.setBotUserId(bot.getUserId());
                aiProviderMapper.updateById(p);
            }
        }

        // 服务商启用后，自动将其直连 AI 机器人拉入所有未解散群，立即可 @
        if (active && autoAddToActiveGroups) {
            addBotToAllActiveGroups(bot);
        }
        return bot;
    }

    private void addBotToAllActiveGroups(AiBot bot) {
        LambdaQueryWrapper<Group> gq = Wrappers.lambdaQuery();
        gq.eq(Group::getDissolve, false);
        List<Group> groups = groupMapper.selectList(gq);
        Date now = new Date();
        for (Group g : groups) {
            GroupMember ex = groupMemberService.findByGroupAndUserId(g.getId(), bot.getUserId());
            if (ex == null || Boolean.TRUE.equals(ex.getQuit())) {
                GroupMember gm = ex != null ? ex : new GroupMember();
                gm.setGroupId(g.getId());
                gm.setUserId(bot.getUserId());
                gm.setUserNickName(bot.getName());
                gm.setHeadImage("");
                gm.setQuit(false);
                gm.setQuitTime(null);
                gm.setCreatedTime(now);
                if (gm.getIsDnd() == null) gm.setIsDnd(false);
                if (gm.getIsTop() == null) gm.setIsTop(false);
                groupMemberService.saveOrUpdateBatch(g.getId(), List.of(gm));
            }
        }
    }

    private AiProviderVO toProviderVO(AiProvider p, AiBot bot) {
        AiProviderVO vo = new AiProviderVO();
        vo.setId(p.getId());
        vo.setCode(p.getCode());
        vo.setName(p.getName());
        vo.setBaseUrl(p.getBaseUrl());
        vo.setHasApiKey(StrUtil.isNotBlank(p.getApiKey()));
        vo.setApiKeyMasked(maskKey(p.getApiKey()));
        vo.setModel(p.getModel());
        vo.setTemperature(p.getTemperature());
        vo.setThinkingEffort(normalizeThinkingEffort(p.getThinkingEffort()));
        vo.setContextWindow(clampContextWindow(p.getContextWindow(), 20));
        vo.setEnabled(Boolean.TRUE.equals(p.getEnabled()));
        vo.setReady(isProviderReady(p));
        vo.setIsDefault(Boolean.TRUE.equals(p.getIsDefault()));
        vo.setBuiltin(BUILTIN_PROVIDER_CODES.contains(p.getCode()));
        vo.setBotId(bot != null ? bot.getId() : null);
        vo.setBotUserId(bot != null ? bot.getUserId() : p.getBotUserId());
        vo.setLastTestOk(p.getLastTestOk());
        vo.setLastTestMsg(p.getLastTestMsg());
        vo.setLastTestTime(p.getLastTestTime());
        vo.setSortOrder(p.getSortOrder());
        return vo;
    }

    // ==================== AI 机器人角色管理 ====================

    public List<AiBot> listAllBotEntities() {
        LambdaQueryWrapper<AiBot> wrapper = Wrappers.lambdaQuery();
        wrapper.orderByAsc(AiBot::getSortOrder).orderByAsc(AiBot::getId);
        return aiBotMapper.selectList(wrapper);
    }

    public Set<Long> getAllBotUserIds() {
        return listAllBotEntities().stream().map(AiBot::getUserId).collect(Collectors.toSet());
    }

    public boolean isBotUserId(Long userId) {
        if (userId == null) {
            return false;
        }
        return getAllBotUserIds().contains(userId);
    }

    public List<AiBotVO> listBots(Long groupId) {
        Set<Long> groupUserIds = groupId != null
            ? new HashSet<>(groupMemberService.findUserIdsByGroupId(groupId))
            : Collections.emptySet();
        Map<String, AiProvider> providerMap = listAllProviderEntities().stream()
            .collect(Collectors.toMap(AiProvider::getCode, p -> p, (a, b) -> a));
        AiProvider defaultProvider = getDefaultReadyProvider();

        return listAllBotEntities().stream()
            .map(bot -> toBotVO(bot, groupUserIds.contains(bot.getUserId()), providerMap, defaultProvider))
            .collect(Collectors.toList());
    }

    public AiBotVO updateBot(Long botId, AiBotUpdateDTO dto) {
        AiBot bot = aiBotMapper.selectById(botId);
        if (bot == null) {
            throw new GlobalException("AI 机器人不存在");
        }
        boolean nameChanged = false;
        if (StrUtil.isNotBlank(dto.getName()) && !dto.getName().trim().equals(bot.getName())) {
            bot.setName(dto.getName().trim());
            nameChanged = true;
        }
        if (dto.getBadge() != null) {
            bot.setBadge(dto.getBadge().trim());
        }
        if (dto.getDescription() != null) {
            bot.setDescription(dto.getDescription().trim());
        }
        if (StrUtil.isNotBlank(dto.getSystemPrompt())) {
            bot.setSystemPrompt(dto.getSystemPrompt().trim());
        }
        if (dto.getTriggerKeywords() != null) {
            bot.setTriggerKeywords(dto.getTriggerKeywords().trim());
        }
        if (dto.getProviderCode() != null && !"provider".equalsIgnoreCase(bot.getBotType())) {
            bot.setProviderCode(dto.getProviderCode().trim());
        }
        if (dto.getEnabled() != null) {
            bot.setEnabled(dto.getEnabled());
        }
        if (dto.getAutoJoin() != null) {
            bot.setAutoJoin(dto.getAutoJoin());
        }
        bot.setUpdatedTime(new Date());
        aiBotMapper.updateById(bot);

        User botUser = userMapper.selectById(bot.getUserId());
        if (botUser != null) {
            botUser.setNickName(bot.getName());
            botUser.setSignature("[" + bot.getBadge() + "] " + bot.getDescription());
            userMapper.updateById(botUser);
        }
        if (nameChanged) {
            LambdaUpdateWrapper<GroupMember> gmUpdate = Wrappers.lambdaUpdate();
            gmUpdate.eq(GroupMember::getUserId, bot.getUserId())
                .set(GroupMember::getUserNickName, bot.getName())
                .set(GroupMember::getVersion, groupMemberService.getNextVersion());
            groupMemberService.update(gmUpdate);

            LambdaUpdateWrapper<Friend> fUpdate = Wrappers.lambdaUpdate();
            fUpdate.eq(Friend::getFriendId, bot.getUserId())
                .set(Friend::getFriendNickName, bot.getName())
                .set(Friend::getVersion, friendService.getNextVersion());
            friendService.update(fUpdate);
        }
        Map<String, AiProvider> providerMap = listAllProviderEntities().stream()
            .collect(Collectors.toMap(AiProvider::getCode, p -> p, (a, b) -> a));
        return toBotVO(bot, false, providerMap, getDefaultReadyProvider());
    }

    public void autoJoinBotsForNewGroup(Long groupId) {
        AiConfig cfg = getRawConfig();
        if (!Boolean.TRUE.equals(cfg.getAutoJoinNewGroup())) {
            return;
        }
        List<AiBot> autoBots = listAllBotEntities().stream()
            .filter(b -> Boolean.TRUE.equals(b.getEnabled()) && Boolean.TRUE.equals(b.getAutoJoin()))
            .collect(Collectors.toList());
        if (autoBots.isEmpty()) {
            return;
        }
        List<GroupMember> members = new ArrayList<>();
        Date now = new Date();
        for (AiBot bot : autoBots) {
            GroupMember gm = new GroupMember();
            gm.setGroupId(groupId);
            gm.setUserId(bot.getUserId());
            gm.setUserNickName(bot.getName());
            gm.setHeadImage("");
            gm.setQuit(false);
            gm.setIsDnd(false);
            gm.setIsTop(false);
            gm.setCreatedTime(now);
            members.add(gm);
        }
        groupMemberService.saveOrUpdateBatch(groupId, members);
        log.info("新建群聊 {} 自动加入 AI 成员: {}", groupId, autoBots.stream().map(AiBot::getName).collect(Collectors.joining(",")));
    }

    public List<AiBotVO> toggleGroupBot(AiGroupBotToggleDTO dto) {
        UserSession session = SessionContext.getSession();
        checkUserInGroup(dto.getGroupId(), session.getUserId());
        Group group = groupMapper.selectById(dto.getGroupId());
        if (group == null || Boolean.TRUE.equals(group.getDissolve())) {
            throw new GlobalException("群聊不存在或已解散");
        }
        AiBot bot = aiBotMapper.selectById(dto.getBotId());
        if (bot == null) {
            throw new GlobalException("AI 机器人不存在");
        }

        GroupMember existing = groupMemberService.findByGroupAndUserId(dto.getGroupId(), bot.getUserId());
        if (Boolean.TRUE.equals(dto.getJoined())) {
            GroupMember gm = existing != null ? existing : new GroupMember();
            gm.setGroupId(dto.getGroupId());
            gm.setUserId(bot.getUserId());
            gm.setUserNickName(bot.getName());
            gm.setHeadImage("");
            gm.setQuit(false);
            gm.setQuitTime(null);
            gm.setCreatedTime(new Date());
            if (gm.getIsDnd() == null) gm.setIsDnd(false);
            if (gm.getIsTop() == null) gm.setIsTop(false);
            groupMemberService.saveOrUpdateBatch(dto.getGroupId(), List.of(gm));
            sendSystemTip(dto.getGroupId(), session.getUserId(),
                String.format("%s 邀请 AI「%s」加入了群聊，输入 @%s 即可直接对话", session.getNickName(), bot.getName(), bot.getName()));
        } else {
            if (existing != null && !Boolean.TRUE.equals(existing.getQuit())) {
                groupMemberService.removeByGroupAndUserId(dto.getGroupId(), bot.getUserId());
                sendSystemTip(dto.getGroupId(), session.getUserId(),
                    String.format("%s 将 AI「%s」移出了群聊", session.getNickName(), bot.getName()));
            }
        }
        return listBots(dto.getGroupId());
    }

    public List<AiBotVO> joinAllEnabledBots(Long groupId) {
        UserSession session = SessionContext.getSession();
        checkUserInGroup(groupId, session.getUserId());
        Group group = groupMapper.selectById(groupId);
        if (group == null || Boolean.TRUE.equals(group.getDissolve())) {
            throw new GlobalException("群聊不存在或已解散");
        }
        List<AiBot> enabledBots = listAllBotEntities().stream()
            .filter(b -> Boolean.TRUE.equals(b.getEnabled()))
            .collect(Collectors.toList());
        List<GroupMember> existingMembers = groupMemberService.findByGroupId(groupId, 0L);
        Map<Long, GroupMember> byUserId = existingMembers.stream()
            .collect(Collectors.toMap(GroupMember::getUserId, m -> m, (a, b) -> a));

        List<GroupMember> toSave = new ArrayList<>();
        List<String> newlyJoinedNames = new ArrayList<>();
        Date now = new Date();
        for (AiBot bot : enabledBots) {
            GroupMember ex = byUserId.get(bot.getUserId());
            if (ex == null || Boolean.TRUE.equals(ex.getQuit())) {
                GroupMember gm = ex != null ? ex : new GroupMember();
                gm.setGroupId(groupId);
                gm.setUserId(bot.getUserId());
                gm.setUserNickName(bot.getName());
                gm.setHeadImage("");
                gm.setQuit(false);
                gm.setQuitTime(null);
                gm.setCreatedTime(now);
                if (gm.getIsDnd() == null) gm.setIsDnd(false);
                if (gm.getIsTop() == null) gm.setIsTop(false);
                toSave.add(gm);
                newlyJoinedNames.add(bot.getName());
            }
        }
        if (!toSave.isEmpty()) {
            groupMemberService.saveOrUpdateBatch(groupId, toSave);
            sendSystemTip(groupId, session.getUserId(),
                String.format("%s 一键邀请 AI（%s）加入了群聊，输入 @ 即可随时对话",
                    session.getNickName(), String.join("、", newlyJoinedNames)));
        }
        return listBots(groupId);
    }

    private void sendSystemTip(Long groupId, Long operatorId, String tipText) {
        try {
            GroupMessage msg = new GroupMessage();
            msg.setGroupId(groupId);
            msg.setSendId(operatorId);
            msg.setSendNickName("");
            msg.setContent(tipText);
            msg.setType(MessageType.TIP_TEXT.code());
            msg.setStatus(MessageStatus.PENDING.code());
            msg.setReceipt(false);
            msg.setReceiptOk(false);
            msg.setSendTime(new Date());
            groupMessageService.saveMessage(msg);

            Set<Long> botIds = getAllBotUserIds();
            List<Long> recvIds = groupMemberService.findUserIdsByGroupId(groupId).stream()
                .filter(id -> !botIds.contains(id))
                .collect(Collectors.toList());

            com.bx.implatform.vo.GroupMessageVO vo = new com.bx.implatform.vo.GroupMessageVO();
            vo.setId(msg.getId());
            vo.setSeqNo(msg.getSeqNo());
            vo.setLocalId(msg.getLocalId());
            vo.setGroupId(groupId);
            vo.setSendId(operatorId);
            vo.setContent(tipText);
            vo.setType(MessageType.TIP_TEXT.code());
            vo.setStatus(MessageStatus.PENDING.code());
            vo.setSendTime(msg.getSendTime());

            IMGroupMessage<com.bx.implatform.vo.GroupMessageVO> push = new IMGroupMessage<>();
            push.setSender(new IMUserInfo(operatorId, IMTerminalType.UNKNOW.code()));
            push.setRecvIds(recvIds);
            push.setSendToSelf(false);
            push.setSendResult(false);
            push.setData(vo);
            imClient.sendGroupMessage(push);
        } catch (Exception e) {
            log.warn("发送 AI 入退群系统提示失败: {}", e.getMessage());
        }
    }

    private AiBotVO toBotVO(
        AiBot bot,
        boolean inGroup,
        Map<String, AiProvider> providerMap,
        AiProvider defaultProvider
    ) {
        AiBotVO vo = new AiBotVO();
        vo.setId(bot.getId());
        vo.setUserId(bot.getUserId());
        vo.setCode(bot.getCode());
        vo.setBotType(StrUtil.blankToDefault(bot.getBotType(), "role"));
        vo.setProviderCode(StrUtil.blankToDefault(bot.getProviderCode(), ""));
        vo.setName(bot.getName());
        vo.setBadge(bot.getBadge());
        vo.setDescription(bot.getDescription());
        vo.setSystemPrompt(bot.getSystemPrompt());
        vo.setTriggerKeywords(bot.getTriggerKeywords());
        vo.setEnabled(Boolean.TRUE.equals(bot.getEnabled()));
        vo.setAutoJoin(Boolean.TRUE.equals(bot.getAutoJoin()));
        vo.setSortOrder(bot.getSortOrder());
        vo.setInGroup(inGroup);

        AiProvider effective = StrUtil.isNotBlank(bot.getProviderCode())
            ? providerMap.get(bot.getProviderCode())
            : defaultProvider;
        if (effective != null) {
            vo.setProviderId(effective.getId());
            vo.setProviderName(effective.getName());
            vo.setProviderModel(effective.getModel());
            vo.setProviderThinkingEffort(normalizeThinkingEffort(effective.getThinkingEffort()));
            vo.setProviderContextWindow(clampContextWindow(effective.getContextWindow(), 20));
            vo.setProviderReady(isProviderReady(effective));
        } else {
            vo.setProviderId(null);
            vo.setProviderName("内置演示引擎");
            vo.setProviderModel("Mock");
            vo.setProviderThinkingEffort("");
            vo.setProviderContextWindow(clampContextWindow(getRawConfig().getContextWindow(), 20));
            vo.setProviderReady(false);
        }
        return vo;
    }

    // ==================== 群待办看板 ====================

    public void checkUserInGroup(Long groupId, Long userId) {
        GroupMember member = groupMemberService.findByGroupAndUserId(groupId, userId);
        if (member == null || Boolean.TRUE.equals(member.getQuit())) {
            throw new GlobalException("您不在该群聊中，无权访问群协作数据");
        }
    }

    public List<AiTask> listGroupTasks(Long groupId, String status) {
        LambdaQueryWrapper<AiTask> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(AiTask::getGroupId, groupId);
        if (StrUtil.isNotBlank(status) && !"all".equalsIgnoreCase(status)) {
            wrapper.eq(AiTask::getStatus, status);
        }
        wrapper.orderByDesc(AiTask::getCreatedTime);
        return aiTaskMapper.selectList(wrapper);
    }

    public AiTask createTask(Long groupId, AiTaskDTO dto, String createdBy, boolean createdByAi, Long sourceMsgId) {
        if (StrUtil.isBlank(dto.getTitle())) {
            throw new GlobalException("待办标题不能为空");
        }
        String title = dto.getTitle().trim();
        LambdaQueryWrapper<AiTask> dupQ = Wrappers.lambdaQuery();
        dupQ.eq(AiTask::getGroupId, groupId)
            .eq(AiTask::getTitle, title)
            .ne(AiTask::getStatus, "done")
            .last("limit 1");
        AiTask existing = aiTaskMapper.selectOne(dupQ);
        if (existing != null) {
            return existing;
        }
        AiTask task = new AiTask();
        task.setGroupId(groupId);
        task.setTitle(title);
        task.setDescription(StrUtil.blankToDefault(dto.getDescription(), ""));
        task.setAssignee(StrUtil.blankToDefault(dto.getAssignee(), "待认领"));
        String prio = StrUtil.blankToDefault(dto.getPriority(), "P1").toUpperCase();
        if (!Set.of("P0", "P1", "P2").contains(prio)) {
            prio = "P1";
        }
        task.setPriority(prio);
        task.setStatus("todo");
        task.setCreatedBy(StrUtil.blankToDefault(createdBy, "成员"));
        task.setCreatedByAi(createdByAi);
        task.setSourceMsgId(sourceMsgId);
        Date now = new Date();
        task.setCreatedTime(now);
        task.setUpdatedTime(now);
        aiTaskMapper.insert(task);
        return task;
    }

    public AiTask updateTask(Long taskId, AiTaskDTO dto) {
        AiTask task = aiTaskMapper.selectById(taskId);
        if (task == null) {
            throw new GlobalException("待办任务不存在");
        }
        if (StrUtil.isNotBlank(dto.getTitle())) {
            task.setTitle(dto.getTitle().trim());
        }
        if (dto.getDescription() != null) {
            task.setDescription(dto.getDescription().trim());
        }
        if (dto.getAssignee() != null) {
            task.setAssignee(StrUtil.blankToDefault(dto.getAssignee().trim(), "待认领"));
        }
        if (StrUtil.isNotBlank(dto.getPriority()) && Set.of("P0", "P1", "P2").contains(dto.getPriority().toUpperCase())) {
            task.setPriority(dto.getPriority().toUpperCase());
        }
        if (StrUtil.isNotBlank(dto.getStatus()) && Set.of("todo", "in_progress", "done").contains(dto.getStatus())) {
            task.setStatus(dto.getStatus());
        }
        task.setUpdatedTime(new Date());
        aiTaskMapper.updateById(task);
        return task;
    }

    public void deleteTask(Long taskId) {
        AiTask task = aiTaskMapper.selectById(taskId);
        if (task != null) {
            UserSession session = SessionContext.getSession();
            checkUserInGroup(task.getGroupId(), session.getUserId());
            aiTaskMapper.deleteById(taskId);
        }
    }

    // ==================== 知识库管理与检索 ====================

    public List<AiKnowledge> listKnowledge(Long groupId) {
        LambdaQueryWrapper<AiKnowledge> wrapper = Wrappers.lambdaQuery();
        if (groupId != null && groupId > 0) {
            wrapper.in(AiKnowledge::getGroupId, List.of(0L, groupId));
        } else {
            wrapper.eq(AiKnowledge::getGroupId, 0L);
        }
        wrapper.orderByDesc(AiKnowledge::getUpdatedTime);
        return aiKnowledgeMapper.selectList(wrapper);
    }

    public AiKnowledge addKnowledge(AiKnowledgeDTO dto, String creatorName) {
        if (StrUtil.isBlank(dto.getTitle()) || StrUtil.isBlank(dto.getContent())) {
            throw new GlobalException("知识库标题和正文不能为空");
        }
        AiKnowledge kb = new AiKnowledge();
        kb.setGroupId(dto.getGroupId() != null && dto.getGroupId() > 0 ? dto.getGroupId() : 0L);
        kb.setTitle(dto.getTitle().trim());
        kb.setCategory(StrUtil.blankToDefault(dto.getCategory(), "团队规范").trim());
        kb.setTags(StrUtil.blankToDefault(dto.getTags(), "").trim());
        kb.setContent(dto.getContent().trim());
        kb.setCreatorName(StrUtil.blankToDefault(creatorName, "成员"));
        kb.setUpdatedTime(new Date());
        aiKnowledgeMapper.insert(kb);
        return kb;
    }

    public void deleteKnowledge(Long id) {
        aiKnowledgeMapper.deleteById(id);
    }

    public List<AiKnowledge> searchKnowledge(Long groupId, String query, int limit) {
        List<AiKnowledge> all = listKnowledge(groupId);
        String q = StrUtil.blankToDefault(query, "").trim().toLowerCase();
        if (q.isEmpty()) {
            return all.stream().limit(limit).collect(Collectors.toList());
        }
        String[] rawTokens = q.replace("，", " ").replace(",", " ").replace("、", " ").split("\\s+");
        Set<String> terms = new LinkedHashSet<>();
        for (String tk : rawTokens) {
            if (tk.isEmpty()) continue;
            terms.add(tk);
            if (tk.length() >= 4) {
                for (int i = 0; i < tk.length() - 1; i++) {
                    terms.add(tk.substring(i, i + 2));
                }
            }
        }
        List<Map.Entry<Integer, AiKnowledge>> scored = new ArrayList<>();
        for (AiKnowledge item : all) {
            String title = StrUtil.blankToDefault(item.getTitle(), "").toLowerCase();
            String tags = StrUtil.blankToDefault(item.getTags(), "").toLowerCase();
            String haystack = (title + " " + StrUtil.blankToDefault(item.getCategory(), "") + " " + tags + " " + StrUtil.blankToDefault(item.getContent(), "")).toLowerCase();
            int score = 0;
            if (haystack.contains(q)) {
                score += 10;
            }
            for (String term : terms) {
                if (title.contains(term)) {
                    score += 5;
                } else if (tags.contains(term)) {
                    score += 4;
                } else if (haystack.contains(term)) {
                    score += 1;
                }
            }
            if (score > 0) {
                scored.add(Map.entry(score, item));
            }
        }
        scored.sort((a, b) -> Integer.compare(b.getKey(), a.getKey()));
        return scored.stream().limit(limit).map(Map.Entry::getValue).collect(Collectors.toList());
    }
}
