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
import com.bx.implatform.ai.entity.AiBot;
import com.bx.implatform.ai.entity.AiConfig;
import com.bx.implatform.ai.entity.AiKnowledge;
import com.bx.implatform.ai.entity.AiTask;
import com.bx.implatform.ai.mapper.AiBotMapper;
import com.bx.implatform.ai.mapper.AiConfigMapper;
import com.bx.implatform.ai.mapper.AiKnowledgeMapper;
import com.bx.implatform.ai.mapper.AiTaskMapper;
import com.bx.implatform.ai.vo.AiBotVO;
import com.bx.implatform.ai.vo.AiConfigVO;
import com.bx.implatform.entity.Group;
import com.bx.implatform.entity.GroupMember;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.entity.User;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.GroupMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.service.GroupMemberService;
import com.bx.implatform.service.GroupMessageService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class AiWorkspaceService {

    private final AiConfigMapper aiConfigMapper;
    private final AiBotMapper aiBotMapper;
    private final AiTaskMapper aiTaskMapper;
    private final AiKnowledgeMapper aiKnowledgeMapper;
    private final UserMapper userMapper;
    private final GroupMapper groupMapper;
    private final GroupMemberService groupMemberService;
    private final IMClient imClient;

    @Lazy
    @Autowired
    private GroupMessageService groupMessageService;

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

    public boolean isLiveLlmReady(AiConfig cfg) {
        if (cfg == null || !"llm".equalsIgnoreCase(cfg.getMode())) {
            return false;
        }
        if (StrUtil.isBlank(cfg.getBaseUrl()) || StrUtil.isBlank(cfg.getModel())) {
            return false;
        }
        String url = cfg.getBaseUrl().toLowerCase();
        if (url.contains("127.0.0.1") || url.contains("localhost")) {
            return true;
        }
        return StrUtil.isNotBlank(cfg.getApiKey());
    }

    public AiConfigVO getPublicConfig() {
        return toConfigVO(getRawConfig());
    }

    public AiConfigVO updateConfig(AiConfigUpdateDTO dto) {
        AiConfig cfg = getRawConfig();
        if ("mock".equalsIgnoreCase(dto.getMode()) || "llm".equalsIgnoreCase(dto.getMode())) {
            cfg.setMode(dto.getMode().toLowerCase());
        }
        if (StrUtil.isNotBlank(dto.getBaseUrl())) {
            cfg.setBaseUrl(dto.getBaseUrl().trim());
        }
        if (Boolean.TRUE.equals(dto.getClearApiKey())) {
            cfg.setApiKey("");
        } else if (StrUtil.isNotBlank(dto.getApiKey())) {
            cfg.setApiKey(dto.getApiKey().trim());
        }
        if (StrUtil.isNotBlank(dto.getModel())) {
            cfg.setModel(dto.getModel().trim());
        }
        if (dto.getTemperature() != null) {
            double t = Math.max(0.0, Math.min(1.5, dto.getTemperature()));
            cfg.setTemperature(t);
        }
        if (dto.getContextWindow() != null) {
            int w = Math.max(4, Math.min(50, dto.getContextWindow()));
            cfg.setContextWindow(w);
        }
        if (dto.getAutoJoinNewGroup() != null) {
            cfg.setAutoJoinNewGroup(dto.getAutoJoinNewGroup());
        }
        cfg.setUpdatedTime(new Date());
        aiConfigMapper.updateById(cfg);
        return toConfigVO(cfg);
    }

    private AiConfigVO toConfigVO(AiConfig cfg) {
        AiConfigVO vo = new AiConfigVO();
        vo.setMode(cfg.getMode());
        vo.setEffectiveMode(isLiveLlmReady(cfg) ? "llm" : "mock");
        vo.setBaseUrl(cfg.getBaseUrl());
        vo.setHasApiKey(StrUtil.isNotBlank(cfg.getApiKey()));
        vo.setApiKeyMasked(maskKey(cfg.getApiKey()));
        vo.setModel(cfg.getModel());
        vo.setTemperature(cfg.getTemperature());
        vo.setContextWindow(cfg.getContextWindow());
        vo.setAutoJoinNewGroup(Boolean.TRUE.equals(cfg.getAutoJoinNewGroup()));
        return vo;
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
        return listAllBotEntities().stream().map(bot -> toBotVO(bot, groupUserIds.contains(bot.getUserId()))).collect(Collectors.toList());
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
        if (dto.getEnabled() != null) {
            bot.setEnabled(dto.getEnabled());
        }
        if (dto.getAutoJoin() != null) {
            bot.setAutoJoin(dto.getAutoJoin());
        }
        bot.setUpdatedTime(new Date());
        aiBotMapper.updateById(bot);

        // 同步更新 im_user 和已有群成员里的展示昵称
        User botUser = userMapper.selectById(bot.getUserId());
        if (botUser != null) {
            botUser.setNickName(bot.getName());
            botUser.setSignature("[" + bot.getBadge() + "] " + bot.getDescription());
            userMapper.updateById(botUser);
        }
        if (nameChanged) {
            LambdaUpdateWrapper<GroupMember> gmUpdate = Wrappers.lambdaUpdate();
            gmUpdate.eq(GroupMember::getUserId, bot.getUserId());
            gmUpdate.set(GroupMember::getUserNickName, bot.getName());
            gmUpdate.set(GroupMember::getVersion, groupMemberService.getNextVersion());
            groupMemberService.update(gmUpdate);
        }
        return toBotVO(bot, false);
    }

    /**
     * 新建群聊时自动拉入已启用且 autoJoin=true 的 AI 机器人
     */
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
        log.info("新建群聊 {} 自动加入默认 AI 机器人: {}", groupId, autoBots.stream().map(AiBot::getName).collect(Collectors.joining(",")));
    }

    /**
     * 群成员一键将指定 AI 机器人拉入群或移出群（无需先加好友）
     */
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
                String.format("%s 邀请 AI 助手「%s」加入了群聊，输入 @%s 即可协助工作", session.getNickName(), bot.getName(), bot.getName()));
        } else {
            if (existing != null && !Boolean.TRUE.equals(existing.getQuit())) {
                groupMemberService.removeByGroupAndUserId(dto.getGroupId(), bot.getUserId());
                sendSystemTip(dto.getGroupId(), session.getUserId(),
                    String.format("%s 将 AI 助手「%s」移出了群聊", session.getNickName(), bot.getName()));
            }
        }
        return listBots(dto.getGroupId());
    }

    /**
     * 一键将全部已启用的 AI 机器人拉入当前群聊
     */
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
                String.format("%s 一键邀请 AI 团队（%s）加入了群聊，输入 @ 即可随时协作",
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

    private AiBotVO toBotVO(AiBot bot, boolean inGroup) {
        AiBotVO vo = new AiBotVO();
        vo.setId(bot.getId());
        vo.setUserId(bot.getUserId());
        vo.setCode(bot.getCode());
        vo.setName(bot.getName());
        vo.setBadge(bot.getBadge());
        vo.setDescription(bot.getDescription());
        vo.setSystemPrompt(bot.getSystemPrompt());
        vo.setTriggerKeywords(bot.getTriggerKeywords());
        vo.setEnabled(Boolean.TRUE.equals(bot.getEnabled()));
        vo.setAutoJoin(Boolean.TRUE.equals(bot.getAutoJoin()));
        vo.setSortOrder(bot.getSortOrder());
        vo.setInGroup(inGroup);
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
        // 去重：同群同标题未完成任务直接复用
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
