package com.bx.implatform.ai.service;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bx.imcommon.util.ThreadPoolExecutorFactory;
import com.bx.implatform.ai.entity.AiBot;
import com.bx.implatform.ai.entity.AiConfig;
import com.bx.implatform.entity.Group;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.mapper.GroupMapper;
import com.bx.implatform.mapper.GroupMessageMapper;
import com.bx.implatform.service.GroupMemberService;
import com.bx.implatform.service.GroupMessageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 群聊 @AI 异步编排器：
 * - 零阻塞监听群聊消息
 * - 严格防 AI 互 @ 死循环
 * - 按群分布式锁串行调度，支持一条消息同时 @多个 AI 角色协作
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiGroupOrchestrator {

    private static final ScheduledThreadPoolExecutor EXECUTOR = ThreadPoolExecutorFactory.getThreadPoolExecutor();
    private static final Pattern TEXT_MENTION_PATTERN = Pattern.compile("@([A-Za-z0-9_\\u4e00-\\u9fff-]+)");

    private final AiWorkspaceService workspaceService;
    private final AiLlmClient llmClient;
    private final GroupMapper groupMapper;
    private final GroupMessageMapper groupMessageMapper;
    private final GroupMemberService groupMemberService;
    private final RedissonClient redissonClient;

    @Lazy
    @Autowired
    private GroupMessageService groupMessageService;

    public void onGroupMessageSent(GroupMessage message, List<Long> atUserIds) {
        if (message == null || !MessageType.TEXT.code().equals(message.getType())) {
            return;
        }
        // 防死循环：机器人自己发出的消息绝对不再次触发 AI
        if (workspaceService.isBotUserId(message.getSendId())) {
            return;
        }
        List<AiBot> triggeredBots = resolveTriggeredBots(message.getGroupId(), message.getContent(), atUserIds);
        if (triggeredBots.isEmpty()) {
            return;
        }
        EXECUTOR.execute(() -> executeBotsSequentially(message, triggeredBots));
    }

    private List<AiBot> resolveTriggeredBots(Long groupId, String content, List<Long> atUserIds) {
        List<AiBot> enabledBots = workspaceService.listAllBotEntities().stream()
            .filter(b -> Boolean.TRUE.equals(b.getEnabled()))
            .collect(Collectors.toList());
        if (enabledBots.isEmpty()) {
            return Collections.emptyList();
        }

        Set<Long> inGroupUserIds = new HashSet<>(groupMemberService.findUserIdsByGroupId(groupId));
        Map<Long, AiBot> botByUserId = enabledBots.stream().collect(Collectors.toMap(AiBot::getUserId, b -> b, (a, b) -> a));

        List<AiBot> matched = new ArrayList<>();
        Set<Long> seenBotIds = new HashSet<>();

        // 1. 优先匹配原生 @成员 选中的 AI 机器人（atUserIds）
        if (CollectionUtil.isNotEmpty(atUserIds)) {
            for (Long uid : atUserIds) {
                AiBot bot = botByUserId.get(uid);
                if (bot != null && inGroupUserIds.contains(bot.getUserId()) && seenBotIds.add(bot.getId())) {
                    matched.add(bot);
                }
            }
        }
        if (!matched.isEmpty()) {
            return matched;
        }

        // 2. 兜底匹配手动键入的 @AI / @AI纪要 等文本或行首斜杠指令（/总结 /待办 /公告 /知识库 /ai）
        String text = StrUtil.blankToDefault(content, "").trim();
        if (text.isEmpty()) {
            return Collections.emptyList();
        }

        // 先筛选在当前群里的机器人
        List<AiBot> inGroupBots = enabledBots.stream()
            .filter(b -> inGroupUserIds.contains(b.getUserId()))
            .collect(Collectors.toList());
        if (inGroupBots.isEmpty()) {
            return Collections.emptyList();
        }

        // 检查文本 @ 词
        Matcher matcher = TEXT_MENTION_PATTERN.matcher(text);
        while (matcher.find()) {
            String token = matcher.group(1).trim().toLowerCase();
            for (AiBot bot : inGroupBots) {
                if (matchesBotToken(bot, token) && seenBotIds.add(bot.getId())) {
                    matched.add(bot);
                    break;
                }
            }
        }
        if (!matched.isEmpty()) {
            return matched;
        }

        // 检查行首斜杠指令
        if (text.startsWith("/")) {
            String cmd = text.split("\\s+")[0].toLowerCase();
            for (AiBot bot : inGroupBots) {
                if (matchesBotToken(bot, cmd) && seenBotIds.add(bot.getId())) {
                    matched.add(bot);
                    break;
                }
            }
            // 若命中了通用指令但特定角色未入群，则由群内首位 AI 机器人兜底响应
            if (matched.isEmpty() && Set.of("/ai", "/总结", "/待办", "/公告", "/知识库", "/方案").contains(cmd)) {
                matched.add(inGroupBots.get(0));
            }
        }
        return matched;
    }

    private boolean matchesBotToken(AiBot bot, String tokenLower) {
        if (StrUtil.isBlank(tokenLower)) {
            return false;
        }
        if (bot.getName().toLowerCase().equals(tokenLower) || bot.getCode().toLowerCase().equals(tokenLower)) {
            return true;
        }
        if (StrUtil.isNotBlank(bot.getTriggerKeywords())) {
            for (String kw : bot.getTriggerKeywords().split(",")) {
                if (kw.trim().toLowerCase().equals(tokenLower)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void executeBotsSequentially(GroupMessage triggerMessage, List<AiBot> bots) {
        Long groupId = triggerMessage.getGroupId();
        RLock lock = redissonClient.getLock("im:lock:ai:group:" + groupId);
        boolean locked = false;
        try {
            locked = lock.tryLock(60, 120, TimeUnit.SECONDS);
            Group group = groupMapper.selectById(groupId);
            if (group == null || Boolean.TRUE.equals(group.getDissolve())) {
                return;
            }
            for (AiBot bot : bots) {
                try {
                    int window = workspaceService.resolveContextWindowForBot(bot);
                    List<GroupMessage> history = window > 0
                        ? loadRecentContextMessages(groupId, window, triggerMessage.getId())
                        : Collections.emptyList();
                    String reply = llmClient.generateReply(group, bot, triggerMessage, history, window);
                    if (StrUtil.isNotBlank(reply)) {
                        String finalContent = reply.length() > 6000 ? reply.substring(0, 5990) + "\n...(已截断)" : reply;
                        groupMessageService.sendBotMessage(
                            groupId,
                            bot.getUserId(),
                            bot.getName(),
                            finalContent,
                            triggerMessage.getSendId()
                        );
                    }
                } catch (Exception e) {
                    log.error("AI 机器人 {} 回复群聊 {} 失败", bot.getName(), groupId, e);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private List<GroupMessage> loadRecentContextMessages(Long groupId, int limit, Long excludeTriggerId) {
        int safeLimit = Math.max(0, Math.min(100, limit));
        if (safeLimit == 0) {
            return Collections.emptyList();
        }
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(GroupMessage::getGroupId, groupId)
            .in(GroupMessage::getType, List.of(
                MessageType.TEXT.code(),
                MessageType.IMAGE.code(),
                MessageType.FILE.code()
            ))
            .ne(GroupMessage::getStatus, MessageStatus.RECALL.code());
        if (excludeTriggerId != null) {
            wrapper.lt(GroupMessage::getId, excludeTriggerId);
        }
        wrapper.orderByDesc(GroupMessage::getId)
            .last("limit " + safeLimit);
        List<GroupMessage> list = groupMessageMapper.selectList(wrapper);
        Collections.reverse(list);
        return list;
    }
}
