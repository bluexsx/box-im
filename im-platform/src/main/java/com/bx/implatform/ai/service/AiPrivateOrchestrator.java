package com.bx.implatform.ai.service;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bx.imcommon.util.ThreadPoolExecutorFactory;
import com.bx.implatform.ai.entity.AiBot;
import com.bx.implatform.entity.MessageDeletion;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.entity.User;
import com.bx.implatform.enums.ChatType;
import com.bx.implatform.enums.DeleteType;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.service.PrivateMessageService;
import com.bx.implatform.util.ConvUtil;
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
import java.util.stream.Collectors;

/**
 * 1 对 1 私聊 AI 异步编排器：
 * - 用户给任意 AI 机器人发送私聊文本即自动回复（无需 @）；
 * - 严格防死循环，按 (userId, botUserId) 分布式锁串行回复；
 * - 支持独立上下文条数、自动过滤已清空的聊天记录及「新对话」分割线前的历史；
 * - 支持 /new /clear /重置 快捷开启新上下文。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiPrivateOrchestrator {

    private static final ScheduledThreadPoolExecutor EXECUTOR = ThreadPoolExecutorFactory.getThreadPoolExecutor();
    private static final Set<String> RESET_COMMANDS = Set.of("/new", "/clear", "/reset", "/重置", "/新对话");

    private final AiWorkspaceService workspaceService;
    private final AiLlmClient llmClient;
    private final PrivateMessageMapper privateMessageMapper;
    private final UserMapper userMapper;
    private final MessageDeletionService messageDeletionService;
    private final RedissonClient redissonClient;

    @Lazy
    @Autowired
    private PrivateMessageService privateMessageService;

    private static final Set<Integer> SUPPORTED_TYPES = Set.of(
        MessageType.TEXT.code(),
        MessageType.IMAGE.code(),
        MessageType.FILE.code()
    );

    public void onPrivateMessageSent(PrivateMessage message) {
        if (message == null || !SUPPORTED_TYPES.contains(message.getType())) {
            return;
        }
        // 防死循环：AI 自己发的消息绝不再次触发
        if (workspaceService.isBotUserId(message.getSendId())) {
            return;
        }
        AiBot bot = workspaceService.findBotByUserId(message.getRecvId());
        if (bot == null) {
            return;
        }
        // 文件/图片消息延迟 1.2 秒执行：若用户同批紧接着发了配套提问文字，则合并交由文字消息统一携带该附件回复，避免重复刷两条
        if (!MessageType.TEXT.code().equals(message.getType())) {
            EXECUTOR.schedule(() -> handlePrivateTurn(message, bot, true), 1200, TimeUnit.MILLISECONDS);
        } else {
            EXECUTOR.execute(() -> handlePrivateTurn(message, bot, false));
        }
    }

    private void handlePrivateTurn(PrivateMessage triggerMessage, AiBot bot, boolean skipIfFollowedByUserMsg) {
        Long userId = triggerMessage.getSendId();
        Long botUserId = bot.getUserId();
        RLock lock = redissonClient.getLock("im:lock:ai:private:" + userId + ":" + botUserId);
        boolean locked = false;
        try {
            locked = lock.tryLock(60, 180, TimeUnit.SECONDS);

            if (skipIfFollowedByUserMsg && hasNewerUserMessage(userId, botUserId, triggerMessage.getId())) {
                log.info("用户 {} 在发送附件消息 {} 后紧接着发送了新消息，合并由后续消息统一回复", userId, triggerMessage.getId());
                return;
            }

            if (!Boolean.TRUE.equals(bot.getEnabled())) {
                privateMessageService.sendBotPrivateMessage(
                    botUserId,
                    userId,
                    String.format("⚠️ 「%s」当前处于停用状态，请前往左侧「设置 → AI 助手配置」重新启用后再对话。", bot.getName())
                );
                return;
            }

            if (MessageType.TEXT.code().equals(triggerMessage.getType())) {
                String rawText = StrUtil.blankToDefault(triggerMessage.getContent(), "").trim();
                if (RESET_COMMANDS.contains(rawText.toLowerCase())) {
                    privateMessageService.sendBotPrivateTip(
                        botUserId,
                        userId,
                        "——— " + AiWorkspaceService.PRIVATE_NEW_SESSION_MARKER + " ———"
                    );
                    return;
                }
            }

            int window = workspaceService.resolveContextWindowForBot(bot);
            List<PrivateMessage> history = window > 0
                ? loadRecentPrivateMessages(userId, botUserId, triggerMessage.getId(), window)
                : Collections.emptyList();

            User user = userMapper.selectById(userId);
            String reply = llmClient.generatePrivateReply(user, bot, triggerMessage, history, window);
            if (StrUtil.isNotBlank(reply)) {
                String finalContent = reply.length() > 6000 ? reply.substring(0, 5990) + "\n...(已截断)" : reply;
                privateMessageService.sendBotPrivateMessage(botUserId, userId, finalContent);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("AI 机器人 {} 私聊回复用户 {} 失败", bot.getName(), userId, e);
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private boolean hasNewerUserMessage(Long userId, Long botUserId, Long msgId) {
        if (msgId == null) {
            return false;
        }
        LambdaQueryWrapper<PrivateMessage> q = Wrappers.lambdaQuery();
        q.eq(PrivateMessage::getConvKey, ConvUtil.buildConvKey(userId, botUserId))
            .eq(PrivateMessage::getSendId, userId)
            .gt(PrivateMessage::getId, msgId)
            .in(PrivateMessage::getType, SUPPORTED_TYPES)
            .last("limit 1");
        return privateMessageMapper.selectCount(q) > 0;
    }

    private List<PrivateMessage> loadRecentPrivateMessages(Long userId, Long botUserId, Long triggerMsgId, int limit) {
        int safeLimit = Math.max(0, Math.min(100, limit));
        if (safeLimit == 0) {
            return Collections.emptyList();
        }
        String convKey = ConvUtil.buildConvKey(userId, botUserId);

        // 1. 过滤用户已清空或单条删除的消息
        long minValidId = 0L;
        Set<Long> deletedMsgIds = new HashSet<>();
        List<MessageDeletion> deletions = messageDeletionService.findByChatIdAndType(userId, ChatType.PRIVATE.getCode(), botUserId);
        if (deletions != null) {
            for (MessageDeletion d : deletions) {
                if (DeleteType.BY_CHAT.getCode().equals(d.getDeleteType()) && d.getMessageId() != null) {
                    minValidId = Math.max(minValidId, d.getMessageId());
                } else if (DeleteType.BY_MESSAGE.getCode().equals(d.getDeleteType()) && d.getMessageId() != null) {
                    deletedMsgIds.add(d.getMessageId());
                }
            }
        }

        // 2. 过滤最近一次「新对话」分割线之前的消息
        LambdaQueryWrapper<PrivateMessage> resetQ = Wrappers.lambdaQuery();
        resetQ.eq(PrivateMessage::getConvKey, convKey)
            .eq(PrivateMessage::getType, MessageType.TIP_TEXT.code())
            .like(PrivateMessage::getContent, AiWorkspaceService.PRIVATE_NEW_SESSION_MARKER);
        if (triggerMsgId != null) {
            resetQ.lt(PrivateMessage::getId, triggerMsgId);
        }
        resetQ.orderByDesc(PrivateMessage::getId).last("limit 1");
        PrivateMessage lastReset = privateMessageMapper.selectOne(resetQ);
        if (lastReset != null && lastReset.getId() != null) {
            minValidId = Math.max(minValidId, lastReset.getId());
        }

        // 3. 拉取有效历史消息（含文字、图片、文件附件）
        int fetchLimit = Math.min(150, safeLimit + deletedMsgIds.size());
        LambdaQueryWrapper<PrivateMessage> q = Wrappers.lambdaQuery();
        q.eq(PrivateMessage::getConvKey, convKey)
            .in(PrivateMessage::getType, List.of(
                MessageType.TEXT.code(),
                MessageType.IMAGE.code(),
                MessageType.FILE.code()
            ))
            .ne(PrivateMessage::getStatus, MessageStatus.RECALL.code());
        if (minValidId > 0) {
            q.gt(PrivateMessage::getId, minValidId);
        }
        if (triggerMsgId != null) {
            q.lt(PrivateMessage::getId, triggerMsgId);
        }
        q.orderByDesc(PrivateMessage::getId).last("limit " + fetchLimit);
        List<PrivateMessage> raw = privateMessageMapper.selectList(q);
        List<PrivateMessage> filtered = raw.stream()
            .filter(m -> !deletedMsgIds.contains(m.getId()))
            .limit(safeLimit)
            .collect(Collectors.toList());
        Collections.reverse(filtered);
        return filtered;
    }
}
