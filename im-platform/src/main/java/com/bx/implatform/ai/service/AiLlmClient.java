package com.bx.implatform.ai.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.bx.implatform.ai.dto.AiConfigUpdateDTO;
import com.bx.implatform.ai.dto.AiProviderSaveDTO;
import com.bx.implatform.ai.entity.AiBot;
import com.bx.implatform.ai.entity.AiConfig;
import com.bx.implatform.ai.entity.AiProvider;
import com.bx.implatform.ai.entity.AiTask;
import com.bx.implatform.ai.vo.AiConfigTestVO;
import com.bx.implatform.entity.Group;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.entity.User;
import com.bx.implatform.enums.MessageType;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 多服务商大模型执行器：
 * - 支持群聊协同 + 1对1私聊直连
 * - 支持多厂商 Thinking Effort 自动适配 + 400 自动回退并诚实标注
 * - 支持每服务商独立上下文窗口（0-100条）
 * - 支持群聊/私聊文件附件正文提取（PDF/DOCX/XLSX/PPTX/文本/代码）及图片多模态识图（纯文本模型 400 自动降级）
 * - 所有回复末尾附带真实 HTTP API 溯源回执
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiLlmClient {

    private static final String RECEIPT_MARKER = "\n\n—— ✅ API回执：";
    private static final String MOCK_MARKER = "\n\n—— 🧪 运行模式：";
    private static final int MAX_TOTAL_ATTACHMENT_CHARS = 24_000;
    private static final int MAX_INLINE_IMAGES = 3;
    private static final DateTimeFormatter CN_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (EEEE)", Locale.CHINA);
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[\\w\\-._~:/?#\\[\\]@!$&'()*+,;=%]+");
    private static final Pattern WEATHER_CITY_PATTERN = Pattern.compile(
        "([\\u4e00-\\u9fffA-Za-z]{2,12}?)\\s*(?:今天|明天|后天|近期|最近|未来|实时|当前|现在|本周|这周)?\\s*(?:的)?(?:天气|气温|温度|预报|下雨|下雪|降雨|冷不冷|热不热)"
    );

    private enum ToolMode {
        DIRECT_WEB,
        GROUP_ROLE,
        PRIVATE_ROLE
    }

    private final AiWorkspaceService workspaceService;
    private final AiToolService toolService;
    private final AiAttachmentService attachmentService;
    private final AiWebService webService;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .build();

    @Data
    private static class AttachmentStats {
        private int filesMentioned = 0;
        private int filesParsed = 0;
        private int imagesAttached = 0;
        private boolean imageFallback = false;

        boolean hasAny() {
            return filesMentioned > 0 || imagesAttached > 0;
        }

        String formatSummary() {
            List<String> parts = new ArrayList<>();
            if (filesMentioned > 0) {
                if (filesParsed == filesMentioned) {
                    parts.add("已读" + filesParsed + "个文件");
                } else {
                    parts.add("已读" + filesParsed + "/" + filesMentioned + "个文件");
                }
            }
            if (imagesAttached > 0) {
                parts.add(imageFallback
                    ? imagesAttached + "张图(纯文本模型不支持识图)"
                    : "已传" + imagesAttached + "张图");
            }
            return String.join("+", parts);
        }
    }

    @Data
    private static class BuiltPrompt {
        private final JSONArray messages;
        private final AttachmentStats attachmentStats;
    }

    // ==================== 群聊回复 ====================

    public String generateReply(
        Group group,
        AiBot bot,
        GroupMessage triggerMessage,
        List<GroupMessage> historyMessages
    ) {
        return generateReply(group, bot, triggerMessage, historyMessages, workspaceService.resolveContextWindowForBot(bot));
    }

    public String generateReply(
        Group group,
        AiBot bot,
        GroupMessage triggerMessage,
        List<GroupMessage> historyMessages,
        int contextWindowLimit
    ) {
        AiConfig cfg = workspaceService.getRawConfig();
        AiProvider provider = workspaceService.resolveProviderForBot(bot);
        boolean isDirectProviderBot = "provider".equalsIgnoreCase(bot.getBotType());

        if (isDirectProviderBot) {
            if (provider == null || !workspaceService.isProviderReady(provider)) {
                String pName = provider != null ? provider.getName() : bot.getName();
                String pModel = provider != null ? provider.getModel() : "-";
                return String.format(
                    "⚠️ [%s · %s | 未调用外部 API]\n该服务商尚未配置有效 API Key 或未启用，无法直连调用。\n请前往左侧「设置 → AI 助手配置」为「%s」填入 API Key、开启启用开关并点击「测试连通」。",
                    pName, pModel, pName
                );
            }
            BuiltPrompt built = buildGroupMessages(provider, group, bot, triggerMessage, historyMessages, false);
            return executeChatCompletion(provider, built, ToolMode.DIRECT_WEB, group.getId(), bot.getName(), triggerMessage.getId(),
                stripBotMention(triggerMessage.getContent(), bot.getName()), countValidGroupHistory(historyMessages, triggerMessage.getId()), contextWindowLimit, "群聊");
        }

        boolean explicitBound = StrUtil.isNotBlank(bot.getProviderCode());
        if (explicitBound) {
            if (provider == null || !workspaceService.isProviderReady(provider)) {
                String pName = provider != null ? provider.getName() : bot.getProviderCode();
                return String.format(
                    "⚠️ [%s 绑定的服务商「%s」未就绪]\n请前往「设置 → AI 助手配置」启用并配置「%s」的 API Key，或将该角色改回跟随默认服务商。",
                    bot.getName(), pName, pName
                );
            }
            BuiltPrompt built = buildGroupMessages(provider, group, bot, triggerMessage, historyMessages, true);
            return executeChatCompletion(provider, built, ToolMode.GROUP_ROLE, group.getId(), bot.getName(), triggerMessage.getId(),
                stripBotMention(triggerMessage.getContent(), bot.getName()), countValidGroupHistory(historyMessages, triggerMessage.getId()), contextWindowLimit, "群聊");
        }

        if (!"mock".equalsIgnoreCase(cfg.getMode()) && provider != null && workspaceService.isProviderReady(provider)) {
            BuiltPrompt built = buildGroupMessages(provider, group, bot, triggerMessage, historyMessages, true);
            return executeChatCompletion(provider, built, ToolMode.GROUP_ROLE, group.getId(), bot.getName(), triggerMessage.getId(),
                stripBotMention(triggerMessage.getContent(), bot.getName()), countValidGroupHistory(historyMessages, triggerMessage.getId()), contextWindowLimit, "群聊");
        }

        return runSmartMock(group, bot, triggerMessage, historyMessages);
    }

    // ==================== 1对1 私聊回复 ====================

    public String generatePrivateReply(
        User user,
        AiBot bot,
        PrivateMessage triggerMessage,
        List<PrivateMessage> historyMessages,
        int contextWindowLimit
    ) {
        AiConfig cfg = workspaceService.getRawConfig();
        AiProvider provider = workspaceService.resolveProviderForBot(bot);
        boolean isDirectProviderBot = "provider".equalsIgnoreCase(bot.getBotType());
        int actualHistoryCount = historyMessages != null ? historyMessages.size() : 0;

        if (isDirectProviderBot) {
            if (provider == null || !workspaceService.isProviderReady(provider)) {
                String pName = provider != null ? provider.getName() : bot.getName();
                String pModel = provider != null ? provider.getModel() : "-";
                return String.format(
                    "⚠️ [%s · %s | 未调用外部 API]\n该服务商尚未配置有效 API Key 或未启用。\n请前往左侧「设置 → AI 助手配置」为「%s」填入 API Key、开启启用开关并点击「测试连通」。",
                    pName, pModel, pName
                );
            }
            BuiltPrompt built = buildPrivateMessages(provider, user, bot, triggerMessage, historyMessages, false);
            return executeChatCompletion(provider, built, ToolMode.DIRECT_WEB, 0L, bot.getName(), triggerMessage.getId(),
                MessageType.TEXT.code().equals(triggerMessage.getType()) ? StrUtil.blankToDefault(triggerMessage.getContent(), "") : "",
                actualHistoryCount, contextWindowLimit, "私聊");
        }

        boolean explicitBound = StrUtil.isNotBlank(bot.getProviderCode());
        if (explicitBound) {
            if (provider == null || !workspaceService.isProviderReady(provider)) {
                String pName = provider != null ? provider.getName() : bot.getProviderCode();
                return String.format(
                    "⚠️ [%s 绑定的服务商「%s」未就绪]\n请前往「设置 → AI 助手配置」启用并配置「%s」的 API Key，或将该角色改回跟随默认服务商。",
                    bot.getName(), pName, pName
                );
            }
            BuiltPrompt built = buildPrivateMessages(provider, user, bot, triggerMessage, historyMessages, true);
            return executeChatCompletion(provider, built, ToolMode.PRIVATE_ROLE, 0L, bot.getName(), triggerMessage.getId(),
                MessageType.TEXT.code().equals(triggerMessage.getType()) ? StrUtil.blankToDefault(triggerMessage.getContent(), "") : "",
                actualHistoryCount, contextWindowLimit, "私聊");
        }

        if (!"mock".equalsIgnoreCase(cfg.getMode()) && provider != null && workspaceService.isProviderReady(provider)) {
            BuiltPrompt built = buildPrivateMessages(provider, user, bot, triggerMessage, historyMessages, true);
            return executeChatCompletion(provider, built, ToolMode.PRIVATE_ROLE, 0L, bot.getName(), triggerMessage.getId(),
                MessageType.TEXT.code().equals(triggerMessage.getType()) ? StrUtil.blankToDefault(triggerMessage.getContent(), "") : "",
                actualHistoryCount, contextWindowLimit, "私聊");
        }

        return runPrivateMock(user, bot, triggerMessage, actualHistoryCount, contextWindowLimit);
    }

    // ==================== 独立服务商连通测试 ====================

    public AiConfigTestVO testProviderConnection(Long providerId, AiProviderSaveDTO overrideDto) {
        AiProvider saved = providerId != null ? workspaceService.getProviderById(providerId) : null;
        String pCode = saved != null ? saved.getCode() : StrUtil.blankToDefault(overrideDto != null ? overrideDto.getCode() : null, "custom");
        String pName = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getName()))
            ? overrideDto.getName().trim()
            : (saved != null ? saved.getName() : "自定义模型");
        String baseUrl = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getBaseUrl()))
            ? overrideDto.getBaseUrl().trim()
            : (saved != null ? saved.getBaseUrl() : "");
        String apiKey = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getApiKey()))
            ? overrideDto.getApiKey().trim()
            : (saved != null ? saved.getApiKey() : "");
        String model = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getModel()))
            ? overrideDto.getModel().trim()
            : (saved != null ? saved.getModel() : "");
        String thinkingEffort = (overrideDto != null && overrideDto.getThinkingEffort() != null)
            ? AiWorkspaceService.normalizeThinkingEffort(overrideDto.getThinkingEffort())
            : (saved != null ? AiWorkspaceService.normalizeThinkingEffort(saved.getThinkingEffort()) : "");

        AiConfigTestVO vo = probeEndpoint(pCode, pName, baseUrl, apiKey, model, thinkingEffort);
        if (providerId != null) {
            String thinkingPart = StrUtil.isBlank(thinkingEffort)
                ? ""
                : (Boolean.TRUE.equals(vo.getThinkingFallback())
                    ? String.format(" · 思考:%s(已自动回退默认)", thinkingEffort)
                    : String.format(" · 思考:%s", thinkingEffort));
            String summary = Boolean.TRUE.equals(vo.getOk())
                ? String.format("HTTP %d · %dms · 返回模型 %s%s · %d tokens",
                    vo.getStatusCode(), vo.getLatencyMs(), StrUtil.blankToDefault(vo.getReturnedModel(), model),
                    thinkingPart, vo.getTotalTokens() != null ? vo.getTotalTokens() : 0)
                : StrUtil.blankToDefault(vo.getErrorMessage(), "连通失败");
            workspaceService.recordProviderTestResult(providerId, Boolean.TRUE.equals(vo.getOk()), summary);
        }
        return vo;
    }

    public AiConfigTestVO testConnection(AiConfigUpdateDTO overrideDto) {
        AiProvider def = workspaceService.getDefaultReadyProvider();
        if (def == null) {
            List<AiProvider> all = workspaceService.listAllProviderEntities();
            def = all.isEmpty() ? null : all.get(0);
        }
        String baseUrl = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getBaseUrl()))
            ? overrideDto.getBaseUrl().trim()
            : (def != null ? def.getBaseUrl() : "");
        String apiKey = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getApiKey()))
            ? overrideDto.getApiKey().trim()
            : (def != null ? def.getApiKey() : "");
        String model = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getModel()))
            ? overrideDto.getModel().trim()
            : (def != null ? def.getModel() : "");
        String effort = def != null ? AiWorkspaceService.normalizeThinkingEffort(def.getThinkingEffort()) : "";
        return probeEndpoint(
            def != null ? def.getCode() : "default",
            def != null ? def.getName() : "默认服务商",
            baseUrl, apiKey, model, effort
        );
    }

    private AiConfigTestVO probeEndpoint(
        String code,
        String name,
        String baseUrl,
        String apiKey,
        String model,
        String thinkingEffort
    ) {
        AiConfigTestVO vo = new AiConfigTestVO();
        vo.setMode("llm");
        vo.setProviderCode(code);
        vo.setProviderName(name);
        vo.setRequestModel(model);
        vo.setThinkingEffort(thinkingEffort);
        vo.setThinkingFallback(false);

        if (StrUtil.isBlank(baseUrl) || StrUtil.isBlank(model)) {
            vo.setOk(false);
            vo.setErrorMessage("请填写完整的 API Base URL 和模型名称");
            return vo;
        }
        String urlLower = baseUrl.toLowerCase();
        if (!urlLower.contains("127.0.0.1") && !urlLower.contains("localhost") && StrUtil.isBlank(apiKey)) {
            vo.setOk(false);
            vo.setErrorMessage("尚未填写 API Key，请先配置 API Key");
            return vo;
        }

        String endpoint = normalizeChatUrl(baseUrl);
        boolean tryThinking = StrUtil.isNotBlank(thinkingEffort);
        boolean tryTemperature = !isStrictReasoningModel(model);
        int timeoutSec = tryThinking && !"off".equals(thinkingEffort) ? 45 : 25;

        long start = System.currentTimeMillis();
        try {
            HttpResponse<String> resp = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                JSONObject reqBody = new JSONObject();
                reqBody.put("model", model);
                if (tryTemperature) {
                    reqBody.put("temperature", 0);
                }
                reqBody.put("max_tokens", tryThinking && !"off".equals(thinkingEffort) ? 256 : 64);
                reqBody.put("stream", false);
                boolean thinkingApplied = tryThinking && applyThinkingEffort(reqBody, code, baseUrl, model, thinkingEffort);

                JSONArray msgs = new JSONArray();
                JSONObject userMsg = new JSONObject();
                userMsg.put("role", "user");
                userMsg.put("content", "请简短回复：连通测试成功");
                msgs.add(userMsg);
                reqBody.put("messages", msgs);

                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + StrUtil.blankToDefault(apiKey, "ollama"))
                    .POST(HttpRequest.BodyPublishers.ofString(reqBody.toJSONString()))
                    .build();

                resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 400) {
                    if (thinkingApplied) {
                        log.warn("服务商 [{}] 模型 {} 测试连通不支持 thinking 参数({})，回退默认重试: {}",
                            name, model, thinkingEffort, StrUtil.sub(resp.body(), 0, 180));
                        tryThinking = false;
                        vo.setThinkingFallback(true);
                        continue;
                    }
                    if (tryTemperature) {
                        tryTemperature = false;
                        continue;
                    }
                }
                break;
            }

            long latency = System.currentTimeMillis() - start;
            vo.setLatencyMs(latency);
            if (resp == null) {
                vo.setOk(false);
                vo.setErrorMessage("未收到上游 HTTP 响应");
                return vo;
            }
            vo.setStatusCode(resp.statusCode());

            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JSONObject root = JSON.parseObject(resp.body());
                vo.setOk(true);
                vo.setReturnedModel(root.getString("model"));
                JSONObject usage = root.getJSONObject("usage");
                if (usage != null) {
                    vo.setTotalTokens(usage.getInteger("total_tokens"));
                    vo.setReasoningTokens(extractReasoningTokens(usage));
                }
                JSONArray choices = root.getJSONArray("choices");
                if (choices != null && !choices.isEmpty()) {
                    JSONObject msg = choices.getJSONObject(0).getJSONObject("message");
                    String content = msg != null ? StrUtil.blankToDefault(msg.getString("content"), "").trim() : "";
                    if (content.isEmpty() && msg != null) {
                        String rc = StrUtil.blankToDefault(msg.getString("reasoning_content"), "").trim();
                        if (!rc.isEmpty()) {
                            content = "[思考输出] " + rc;
                        }
                    }
                    vo.setReplyPreview(StrUtil.isNotBlank(content) ? StrUtil.sub(content, 0, 120) : "OK");
                }
                log.info("服务商 [{}] 连通性测试成功: model={}, retModel={}, thinking={}, fallback={}, latency={}ms, tokens={}",
                    name, model, vo.getReturnedModel(), thinkingEffort, vo.getThinkingFallback(), latency, vo.getTotalTokens());
            } else {
                vo.setOk(false);
                vo.setErrorMessage("HTTP " + resp.statusCode() + ": " + StrUtil.sub(resp.body(), 0, 260));
                log.warn("服务商 [{}] 连通性测试失败: status={}, body={}", name, resp.statusCode(), StrUtil.sub(resp.body(), 0, 200));
            }
        } catch (Exception e) {
            vo.setOk(false);
            vo.setLatencyMs(System.currentTimeMillis() - start);
            vo.setErrorMessage("连接异常（" + e.getClass().getSimpleName() + "）：" + e.getMessage());
            log.warn("服务商 [{}] 连通性测试异常: {}", name, e.getMessage());
        }
        return vo;
    }

    // ==================== 核心 OpenAI 兼容执行器 ====================

    private String executeChatCompletion(
        AiProvider provider,
        BuiltPrompt built,
        ToolMode toolMode,
        Long groupIdForTools,
        String botName,
        Long triggerMsgId,
        String rawQuestion,
        int actualHistoryCount,
        int contextWindowLimit,
        String sceneLabel
    ) {
        JSONArray messages = built.getMessages();
        AttachmentStats stats = built.getAttachmentStats();

        JSONArray tools = switch (toolMode) {
            case DIRECT_WEB -> toolService.buildDirectChatToolSchemas();
            case PRIVATE_ROLE -> toolService.buildPrivateToolSchemas();
            case GROUP_ROLE -> toolService.buildToolSchemas();
        };
        List<String> toolLogs = new ArrayList<>();
        boolean enableTools = !tools.isEmpty();
        boolean fallbackWebInjected = false;

        String effort = AiWorkspaceService.normalizeThinkingEffort(provider.getThinkingEffort());
        boolean enableThinkingParam = StrUtil.isNotBlank(effort);
        boolean thinkingFallback = false;
        boolean enableTemperature = !isStrictReasoningModel(provider.getModel());
        int timeoutSeconds = ("medium".equals(effort) || "high".equals(effort)) ? 150 : 90;

        String endpoint = normalizeChatUrl(provider.getBaseUrl());
        String apiKey = StrUtil.blankToDefault(provider.getApiKey(), "ollama");
        long t0 = System.currentTimeMillis();

        try {
            int fallbackRetries = 0;
            for (int step = 0; step < 4; step++) {
                JSONObject reqBody = new JSONObject();
                reqBody.put("model", provider.getModel());
                reqBody.put("messages", messages);
                if (enableTemperature) {
                    reqBody.put("temperature", provider.getTemperature() != null ? provider.getTemperature() : 0.4);
                }
                reqBody.put("stream", false);

                boolean thinkingApplied = enableThinkingParam
                    && applyThinkingEffort(reqBody, provider.getCode(), provider.getBaseUrl(), provider.getModel(), effort);

                if (enableTools) {
                    reqBody.put("tools", tools);
                    reqBody.put("tool_choice", "auto");
                }

                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(reqBody.toJSONString()))
                    .build();

                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

                // HTTP 400 智能分步回退（multimodal image -> tools -> thinking -> temperature）
                if (resp.statusCode() == 400 && fallbackRetries < 4) {
                    String errBody = StrUtil.sub(resp.body(), 0, 260);
                    String errLower = errBody.toLowerCase();
                    if (stats.getImagesAttached() > 0 && !stats.isImageFallback()
                        && (errLower.contains("image") || errLower.contains("multimodal") || errLower.contains("vision")
                            || errLower.contains("content") || errLower.contains("deserialize") || errLower.contains("unknown variant"))) {
                        log.warn("服务商 [{}] 模型 {} 不支持图片多模态，自动降级纯文本重试: {}", provider.getName(), provider.getModel(), errBody);
                        flattenMultimodalImagesToText(messages);
                        stats.setImageFallback(true);
                        fallbackRetries++;
                        step--;
                        continue;
                    }
                    if (enableTools && step == 0 && (errLower.contains("tool") || !thinkingApplied)) {
                        log.warn("服务商 [{}] 模型 {} 返回 400，关闭 tools 并尝试联网兜底重试: {}", provider.getName(), provider.getModel(), errBody);
                        enableTools = false;
                        if (!fallbackWebInjected) {
                            fallbackWebInjected = true;
                            injectFallbackWebContextIfNeeded(messages, rawQuestion, toolLogs);
                        }
                        fallbackRetries++;
                        step--;
                        continue;
                    }
                    if (thinkingApplied) {
                        log.warn("服务商 [{}] 模型 {} 不支持 thinking 参数({})，回退默认模式重试: {}",
                            provider.getName(), provider.getModel(), effort, errBody);
                        enableThinkingParam = false;
                        thinkingFallback = true;
                        fallbackRetries++;
                        step--;
                        continue;
                    }
                    if (stats.getImagesAttached() > 0 && !stats.isImageFallback()) {
                        log.warn("服务商 [{}] 模型 {} 返回 400，兜底降级图片多模态为纯文本重试: {}", provider.getName(), provider.getModel(), errBody);
                        flattenMultimodalImagesToText(messages);
                        stats.setImageFallback(true);
                        fallbackRetries++;
                        step--;
                        continue;
                    }
                    if (enableTemperature) {
                        log.warn("服务商 [{}] 模型 {} 返回 400，移除 temperature 重试: {}", provider.getName(), provider.getModel(), errBody);
                        enableTemperature = false;
                        fallbackRetries++;
                        step--;
                        continue;
                    }
                }

                long elapsed = System.currentTimeMillis() - t0;
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    log.error("服务商 [{}] LLM 调用失败 status={}, body={}", provider.getName(), resp.statusCode(), StrUtil.sub(resp.body(), 0, 300));
                    return String.format(
                        "❌ [%s · %s | API 调用失败]\nHTTP %d（耗时 %dms）：%s\n请前往「设置 → AI 助手配置」点击该服务商的「测试连通」排查。",
                        provider.getName(), provider.getModel(), resp.statusCode(), elapsed, StrUtil.sub(resp.body(), 0, 220)
                    );
                }

                JSONObject root = JSON.parseObject(resp.body());
                JSONArray choices = root.getJSONArray("choices");
                if (choices == null || choices.isEmpty()) {
                    return String.format("⚠️ [%s · %s] API 返回成功但 choices 为空。", provider.getName(), provider.getModel());
                }
                JSONObject assistantMsg = choices.getJSONObject(0).getJSONObject("message");
                if (assistantMsg == null) {
                    return String.format("⚠️ [%s · %s] API 响应结构异常。", provider.getName(), provider.getModel());
                }

                JSONArray toolCalls = assistantMsg.getJSONArray("tool_calls");
                if (toolCalls != null && !toolCalls.isEmpty()) {
                    messages.add(assistantMsg);
                    for (int i = 0; i < toolCalls.size(); i++) {
                        JSONObject tc = toolCalls.getJSONObject(i);
                        String callId = tc.getString("id");
                        JSONObject fn = tc.getJSONObject("function");
                        String fnName = fn != null ? fn.getString("name") : "";
                        String rawArgs = fn != null ? fn.getString("arguments") : "{}";
                        JSONObject parsedArgs;
                        try {
                            parsedArgs = StrUtil.isNotBlank(rawArgs) ? JSON.parseObject(rawArgs) : new JSONObject();
                        } catch (Exception e) {
                            parsedArgs = new JSONObject();
                        }

                        AiToolService.ToolExecResult execRes = toolService.execute(
                            groupIdForTools,
                            botName,
                            triggerMsgId,
                            fnName,
                            parsedArgs
                        );
                        toolLogs.add("• " + execRes.getSummary());

                        JSONObject toolMsg = new JSONObject();
                        toolMsg.put("role", "tool");
                        toolMsg.put("tool_call_id", callId);
                        toolMsg.put("content", execRes.getData().toJSONString());
                        messages.add(toolMsg);
                    }
                    continue;
                }

                String content = StrUtil.blankToDefault(assistantMsg.getString("content"), "").trim();
                String reasoningContent = StrUtil.blankToDefault(assistantMsg.getString("reasoning_content"), "").trim();
                if (content.isEmpty()) {
                    content = !reasoningContent.isEmpty() ? reasoningContent : "已完成处理。";
                }
                String retModel = StrUtil.blankToDefault(root.getString("model"), provider.getModel());
                JSONObject usage = root.getJSONObject("usage");
                Integer totalTokens = usage != null ? usage.getInteger("total_tokens") : null;
                Integer reasoningTokens = extractReasoningTokens(usage);

                log.info("真实 LLM {}回复成功: provider={}, bot={}, reqModel={}, retModel={}, thinking={}, fallback={}, ctx={}/{}, attach={}, latency={}ms, tokens={}",
                    sceneLabel, provider.getName(), botName, provider.getModel(), retModel, effort, thinkingFallback,
                    actualHistoryCount, contextWindowLimit, stats.formatSummary(), elapsed, totalTokens);

                String modelTrace = retModel.equals(provider.getModel())
                    ? provider.getModel()
                    : provider.getModel() + " → " + retModel;
                String thinkingTrace = formatThinkingLabel(effort, thinkingFallback, reasoningTokens, reasoningContent.length());
                String ctxTrace = contextWindowLimit <= 0
                    ? "0/0条(单轮)"
                    : String.format("%d/%d条", actualHistoryCount, contextWindowLimit);
                String attachTrace = stats.hasAny() ? (" | 附件：" + stats.formatSummary()) : "";

                String footer = String.format(
                    "%s%s | 模型：%s | 思考：%s | 上下文：%s%s | HTTP 200 | %dms%s",
                    RECEIPT_MARKER,
                    provider.getName(),
                    modelTrace,
                    thinkingTrace,
                    ctxTrace,
                    attachTrace,
                    elapsed,
                    totalTokens != null ? (" | " + totalTokens + " tokens") : ""
                );
                return decorateWithToolLogs(content, toolLogs) + footer;
            }
            return decorateWithToolLogs("已完成多步协作处理。", toolLogs);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            log.error("服务商 [{}] LLM 连接异常", provider.getName(), e);
            return String.format(
                "❌ [%s · %s | API 连接异常]\n耗时 %dms：%s - %s\n请前往「设置 → AI 助手配置」检查该服务商网络连通性与 Base URL（国内服务器无法直连海外官方域名需用中转/反代）。",
                provider.getName(), provider.getModel(), elapsed, e.getClass().getSimpleName(), e.getMessage()
            );
        }
    }

    private void flattenMultimodalImagesToText(JSONArray messages) {
        for (int i = 0; i < messages.size(); i++) {
            JSONObject msg = messages.getJSONObject(i);
            Object contentObj = msg.get("content");
            if (contentObj instanceof JSONArray parts) {
                StringBuilder sb = new StringBuilder();
                int imgCount = 0;
                for (int j = 0; j < parts.size(); j++) {
                    JSONObject part = parts.getJSONObject(j);
                    if ("text".equals(part.getString("type"))) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(StrUtil.blankToDefault(part.getString("text"), ""));
                    } else if ("image_url".equals(part.getString("type"))) {
                        imgCount++;
                    }
                }
                if (imgCount > 0) {
                    sb.append(String.format("\n[附带 %d 张图片，当前调用的是纯文本模型暂不支持直接识图，请如实向用户说明可切换 Gemini / GPT-4o / Qwen-VL 等视觉模型识图]", imgCount));
                }
                msg.put("content", sb.toString());
            }
        }
    }

    // ==================== 多厂商 Thinking Effort 协议适配 ====================

    private boolean applyThinkingEffort(
        JSONObject reqBody,
        String providerCode,
        String baseUrl,
        String model,
        String effort
    ) {
        if (StrUtil.isBlank(effort)) {
            return false;
        }
        String codeLower = StrUtil.blankToDefault(providerCode, "").toLowerCase();
        String urlLower = StrUtil.blankToDefault(baseUrl, "").toLowerCase();
        String modelLower = StrUtil.blankToDefault(model, "").toLowerCase();

        if ("qwen".equals(codeLower) || urlLower.contains("dashscope") || modelLower.contains("qwen") || modelLower.contains("qwq")) {
            if ("off".equals(effort)) {
                reqBody.put("enable_thinking", false);
            } else {
                reqBody.put("enable_thinking", true);
                int budget = "low".equals(effort) ? 1024 : ("high".equals(effort) ? 12288 : 4096);
                reqBody.put("thinking_budget", budget);
            }
            return true;
        }

        if ("deepseek".equals(codeLower) || urlLower.contains("deepseek") || modelLower.contains("deepseek")) {
            JSONObject thinkingObj = new JSONObject();
            thinkingObj.put("type", "off".equals(effort) ? "disabled" : "enabled");
            reqBody.put("thinking", thinkingObj);
            return true;
        }

        if ("zhipu".equals(codeLower) || urlLower.contains("bigmodel") || modelLower.contains("glm")) {
            JSONObject thinkingObj = new JSONObject();
            thinkingObj.put("type", "off".equals(effort) ? "disabled" : "enabled");
            reqBody.put("thinking", thinkingObj);
            return true;
        }

        String mapped = "off".equals(effort) ? "none" : effort;
        reqBody.put("reasoning_effort", mapped);
        return true;
    }

    private boolean isStrictReasoningModel(String model) {
        String m = StrUtil.blankToDefault(model, "").toLowerCase();
        return m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") || m.contains("deepseek-reasoner");
    }

    private Integer extractReasoningTokens(JSONObject usage) {
        if (usage == null) {
            return null;
        }
        JSONObject details = usage.getJSONObject("completion_tokens_details");
        if (details != null && details.getInteger("reasoning_tokens") != null) {
            return details.getInteger("reasoning_tokens");
        }
        return usage.getInteger("reasoning_tokens");
    }

    private String formatThinkingLabel(String effort, boolean fallback, Integer reasoningTokens, int reasoningChars) {
        String base = StrUtil.isBlank(effort) ? "默认" : effort;
        if (fallback) {
            return base + "(模型不支持，已按默认执行)";
        }
        if (reasoningTokens != null && reasoningTokens > 0) {
            return base + "(思考 " + reasoningTokens + " tokens)";
        }
        if (reasoningChars > 0) {
            return base + "(已思考)";
        }
        return base;
    }

    // ==================== 群聊 / 私聊上下文构建（含文件正文与图片多模态） ====================

    private BuiltPrompt buildGroupMessages(
        AiProvider provider,
        Group group,
        AiBot bot,
        GroupMessage triggerMessage,
        List<GroupMessage> historyMessages,
        boolean includeWorkspaceSnapshot
    ) {
        AttachmentStats stats = new AttachmentStats();
        StringBuilder sysSb = new StringBuilder();
        sysSb.append(bot.getSystemPrompt());
        sysSb.append("\n\n=== 运行环境 ===");
        sysSb.append("\n当前模式：群聊协同（已接入实时联网搜索、实时天气、网页读取、群内文件正文解析与图片多模态）");
        sysSb.append("\n当前系统时间：").append(nowCnTimeString());
        sysSb.append("\n当前服务商：").append(provider.getName());
        sysSb.append("\n当前调用模型：").append(provider.getModel());
        String effort = AiWorkspaceService.normalizeThinkingEffort(provider.getThinkingEffort());
        sysSb.append("\n思考强度配置：").append(StrUtil.isBlank(effort) ? "模型默认" : effort);
        sysSb.append("\n可用实时联网工具：get_weather（查实时天气与未来预报）、web_search（联网搜索最新资讯/新闻/事实）、fetch_webpage（读取公开网页正文）。");
        sysSb.append("\n重要原则：凡涉及任何城市天气、今天新闻、实时信息、最新动态或网页链接，必须直接调用上述工具查询真实数据后作答，绝不要直接声称“无法联网”。");
        sysSb.append("\n（如成员询问你当前接入的服务商和模型，请如实回答为 ")
            .append(provider.getName()).append(" / ").append(provider.getModel()).append("）");
        sysSb.append("\n群名称：").append(StrUtil.blankToDefault(group.getName(), "工作群"));

        if (includeWorkspaceSnapshot) {
            List<AiTask> openTasks = workspaceService.listGroupTasks(group.getId(), "all").stream()
                .filter(t -> !"done".equals(t.getStatus()))
                .limit(8)
                .collect(Collectors.toList());
            String taskSnapshot = openTasks.isEmpty()
                ? "（暂无未完成待办）"
                : openTasks.stream()
                    .map(t -> String.format("- #%d [%s][%s] %s（负责人：%s）", t.getId(), t.getPriority(), t.getStatus(), t.getTitle(), t.getAssignee()))
                    .collect(Collectors.joining("\n"));
            sysSb.append("\n当前群公告：").append(StrUtil.blankToDefault(group.getNotice(), "（暂无）"));
            sysSb.append("\n当前未完成群待办：\n").append(taskSnapshot);
        }
        sysSb.append("\n================");
        sysSb.append("\n输出要求：使用简体中文，结论先行、清晰精炼，适合群聊阅读。如果群聊上下文中包含已解析的文件附件正文，请直接基于文件真实内容作答。");

        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm");
        List<GroupMessage> validHist = new ArrayList<>();
        if (historyMessages != null) {
            for (GroupMessage m : historyMessages) {
                if (m.getId() != null && m.getId().equals(triggerMessage.getId())) {
                    continue;
                }
                validHist.add(m);
            }
        }

        // 从最新往旧预分配附件字数预算与图片名额：
        // - 最近 3 条内的文件，或用户提问明显涉及文档/文件/附件/总结/文件名时，100% 附带全文；
        // - 更早的历史文件且当前只是普通闲聊/查天气时，仅保留文件名摘要避免浪费上万 Token 与延迟。
        String triggerLower = StrUtil.blankToDefault(triggerMessage.getContent(), "").toLowerCase();
        boolean questionMentionsFile = mentionsDocumentIntent(triggerLower);
        Map<Integer, String> renderedLines = new HashMap<>();
        List<String> imageDataUrlsReversed = new ArrayList<>();
        int remainingAttachChars = MAX_TOTAL_ATTACHMENT_CHARS;

        for (int i = validHist.size() - 1; i >= 0; i--) {
            GroupMessage m = validHist.get(i);
            boolean isRecentMessage = (validHist.size() - 1 - i) < 3;
            String time = m.getSendTime() != null ? sdf.format(m.getSendTime()) : "--:--";
            String sender = StrUtil.blankToDefault(m.getSendNickName(), "群成员");

            if (MessageType.FILE.code().equals(m.getType())) {
                AiAttachmentService.FileAttachment fa = attachmentService.extractFileAttachment(m.getContent());
                boolean nameMatched = StrUtil.isNotBlank(fa.getName()) && triggerLower.contains(fa.getName().toLowerCase().replaceFirst("\\.[^.]+$", ""));
                boolean shouldIncludeBody = isRecentMessage || questionMentionsFile || nameMatched;
                if (!shouldIncludeBody) {
                    renderedLines.put(i, String.format(
                        "[%s] %s 曾发送文件附件《%s》(%s)（较早历史附件，当前提问未提及故未展开正文）\n",
                        time, sender, fa.getName(), attachmentService.formatFileSize(fa.getSize())
                    ));
                    continue;
                }
                stats.setFilesMentioned(stats.getFilesMentioned() + 1);
                if (fa.isParsed() && remainingAttachChars > 200) {
                    stats.setFilesParsed(stats.getFilesParsed() + 1);
                    String body = fa.getExtractedText();
                    if (body.length() > remainingAttachChars) {
                        body = body.substring(0, remainingAttachChars) + "\n...[多文件总上下文达到上限，此处截断]";
                    }
                    remainingAttachChars -= body.length();
                    renderedLines.put(i, String.format(
                        "[%s] %s 发送了文件附件《%s》(%s)：\n--- 附件正文开始 ---\n%s\n--- 附件正文结束 ---\n",
                        time, sender, fa.getName(), attachmentService.formatFileSize(fa.getSize()), body
                    ));
                } else {
                    String reason = fa.isParsed() ? "（历史较早，附件正文已省略以节省上下文）" : ("（" + fa.getNote() + "）");
                    renderedLines.put(i, String.format(
                        "[%s] %s 发送了文件附件《%s》(%s) %s\n",
                        time, sender, fa.getName(), attachmentService.formatFileSize(fa.getSize()), reason
                    ));
                }
            } else if (MessageType.IMAGE.code().equals(m.getType())) {
                if (imageDataUrlsReversed.size() < MAX_INLINE_IMAGES) {
                    AiAttachmentService.ImageAttachment img = attachmentService.extractImageAttachment(m.getContent());
                    if (StrUtil.isNotBlank(img.getDataUrl())) {
                        imageDataUrlsReversed.add(img.getDataUrl());
                        stats.setImagesAttached(stats.getImagesAttached() + 1);
                        renderedLines.put(i, String.format("[%s] %s 发送了一张图片（已附带在本次多模态输入中）\n", time, sender));
                    } else {
                        renderedLines.put(i, String.format("[%s] %s 发送了一张图片（读取失败：%s）\n", time, sender, img.getNote()));
                    }
                } else {
                    renderedLines.put(i, String.format("[%s] %s 发送了一张更早的图片\n", time, sender));
                }
            } else {
                String cleanText = stripReceiptFooter(StrUtil.blankToDefault(m.getContent(), ""));
                renderedLines.put(i, String.format("[%s] %s: %s\n", time, sender, cleanText));
            }
        }

        StringBuilder transcript = new StringBuilder();
        for (int i = 0; i < validHist.size(); i++) {
            transcript.append(renderedLines.getOrDefault(i, ""));
        }

        String userPrompt = "【最近群聊上下文（含同步的文件与图片记录）】\n"
            + (transcript.length() > 0 ? transcript : "（暂无更早发言或已设为单轮模式）\n")
            + "\n【当前向你提问的最新发言】\n"
            + StrUtil.blankToDefault(triggerMessage.getSendNickName(), "群成员")
            + ": " + StrUtil.blankToDefault(triggerMessage.getContent(), "")
            + "\n\n请直接回复。";

        JSONArray arr = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", sysSb.toString());
        arr.add(sys);

        JSONObject usr = new JSONObject();
        usr.put("role", "user");
        if (!imageDataUrlsReversed.isEmpty()) {
            Collections.reverse(imageDataUrlsReversed);
            JSONArray parts = new JSONArray();
            parts.add(new JSONObject().fluentPut("type", "text").fluentPut("text", userPrompt));
            for (String dataUrl : imageDataUrlsReversed) {
                parts.add(new JSONObject()
                    .fluentPut("type", "image_url")
                    .fluentPut("image_url", new JSONObject().fluentPut("url", dataUrl)));
            }
            usr.put("content", parts);
        } else {
            usr.put("content", userPrompt);
        }
        arr.add(usr);
        return new BuiltPrompt(arr, stats);
    }

    private BuiltPrompt buildPrivateMessages(
        AiProvider provider,
        User user,
        AiBot bot,
        PrivateMessage triggerMessage,
        List<PrivateMessage> historyMessages,
        boolean isRoleBot
    ) {
        AttachmentStats stats = new AttachmentStats();
        StringBuilder sysSb = new StringBuilder();
        if (isRoleBot) {
            sysSb.append(bot.getSystemPrompt());
            sysSb.append("\n\n注意：当前是一对一私聊对话场景，无需处理群公告或群待办；如需查阅团队规范可调用 search_knowledge_base 工具。");
        } else {
            sysSb.append("你是直连 ").append(provider.getName())
                .append("（").append(provider.getModel()).append("）的一对一智能对话助手。请直接、准确、有条理地回答用户的问题。");
        }
        sysSb.append("\n\n=== 运行环境 ===");
        sysSb.append("\n当前模式：一对一私聊（已接入实时联网搜索、实时天气、网页读取、文件附件正文解析与图片多模态识图）");
        sysSb.append("\n当前系统时间：").append(nowCnTimeString());
        sysSb.append("\n当前服务商：").append(provider.getName());
        sysSb.append("\n当前调用模型：").append(provider.getModel());
        String effort = AiWorkspaceService.normalizeThinkingEffort(provider.getThinkingEffort());
        sysSb.append("\n思考强度配置：").append(StrUtil.isBlank(effort) ? "模型默认" : effort);
        sysSb.append("\n可用实时联网工具：get_weather（查实时天气与未来预报）、web_search（联网搜索最新资讯/新闻/事实）、fetch_webpage（读取公开网页正文）。");
        sysSb.append("\n重要原则：凡涉及任何城市天气、今天新闻、实时信息、最新动态或网页链接，必须直接调用上述工具查询真实数据后作答，绝不要直接声称“无法联网”。");
        if (user != null && StrUtil.isNotBlank(user.getNickName())) {
            sysSb.append("\n当前对话用户：").append(user.getNickName());
        }
        sysSb.append("\n（如用户询问你当前接入的服务商和模型，请如实回答为 ")
            .append(provider.getName()).append(" / ").append(provider.getModel()).append("）");
        sysSb.append("\n================");
        sysSb.append("\n输出要求：默认使用简体中文，回复末尾不要自行伪造 API 回执（系统会自动附加真实回执）。");

        List<PrivateMessage> timeline = new ArrayList<>();
        if (historyMessages != null) {
            for (PrivateMessage m : historyMessages) {
                if (m.getId() != null && m.getId().equals(triggerMessage.getId())) {
                    continue;
                }
                timeline.add(m);
            }
        }
        timeline.add(triggerMessage);

        // 从最新到最旧分配附件字数与多模态图片额度
        Map<Integer, JSONObject> builtTurns = new HashMap<>();
        int remainingAttachChars = MAX_TOTAL_ATTACHMENT_CHARS;
        int attachedImgCount = 0;

        for (int i = timeline.size() - 1; i >= 0; i--) {
            PrivateMessage m = timeline.get(i);
            boolean isTrigger = (i == timeline.size() - 1);
            boolean fromBot = bot.getUserId().equals(m.getSendId());
            String role = fromBot ? "assistant" : "user";

            if (MessageType.FILE.code().equals(m.getType())) {
                stats.setFilesMentioned(stats.getFilesMentioned() + 1);
                AiAttachmentService.FileAttachment fa = attachmentService.extractFileAttachment(m.getContent());
                String text;
                if (fa.isParsed() && remainingAttachChars > 200) {
                    stats.setFilesParsed(stats.getFilesParsed() + 1);
                    String body = fa.getExtractedText();
                    if (body.length() > remainingAttachChars) {
                        body = body.substring(0, remainingAttachChars) + "\n...[多文件总上下文达到上限，此处截断]";
                    }
                    remainingAttachChars -= body.length();
                    text = String.format(
                        "我发送了文件附件《%s》(%s)：\n--- 附件正文开始 ---\n%s\n--- 附件正文结束 ---%s",
                        fa.getName(),
                        attachmentService.formatFileSize(fa.getSize()),
                        body,
                        isTrigger ? "\n\n请先阅读并简要概括这份文件的核心要点，然后告知我可以针对文件继续提问。" : ""
                    );
                } else {
                    String reason = fa.isParsed() ? "历史较早，正文已省略" : fa.getNote();
                    text = String.format(
                        "我发送了文件附件《%s》(%s)（%s）。%s",
                        fa.getName(),
                        attachmentService.formatFileSize(fa.getSize()),
                        reason,
                        isTrigger ? "请告知用户当前文件解析状态并给出建议。" : ""
                    );
                }
                builtTurns.put(i, new JSONObject().fluentPut("role", role).fluentPut("content", text));
            } else if (MessageType.IMAGE.code().equals(m.getType())) {
                if (!fromBot && attachedImgCount < MAX_INLINE_IMAGES) {
                    AiAttachmentService.ImageAttachment img = attachmentService.extractImageAttachment(m.getContent());
                    if (StrUtil.isNotBlank(img.getDataUrl())) {
                        attachedImgCount++;
                        stats.setImagesAttached(stats.getImagesAttached() + 1);
                        JSONArray parts = new JSONArray();
                        parts.add(new JSONObject().fluentPut("type", "text").fluentPut("text",
                            isTrigger ? "我发送了这张图片，请查看并简明解读图片内容。" : "我发送了一张图片："));
                        parts.add(new JSONObject()
                            .fluentPut("type", "image_url")
                            .fluentPut("image_url", new JSONObject().fluentPut("url", img.getDataUrl())));
                        builtTurns.put(i, new JSONObject().fluentPut("role", "user").fluentPut("content", parts));
                    } else {
                        builtTurns.put(i, new JSONObject().fluentPut("role", role)
                            .fluentPut("content", "我发送了一张图片（读取失败：" + img.getNote() + "）"));
                    }
                } else {
                    builtTurns.put(i, new JSONObject().fluentPut("role", role).fluentPut("content", "[图片消息]"));
                }
            } else {
                String text = stripReceiptFooter(StrUtil.blankToDefault(m.getContent(), "")).trim();
                if (!text.isEmpty()) {
                    builtTurns.put(i, new JSONObject().fluentPut("role", role).fluentPut("content", text));
                }
            }
        }

        JSONArray arr = new JSONArray();
        arr.add(new JSONObject().fluentPut("role", "system").fluentPut("content", sysSb.toString()));
        for (int i = 0; i < timeline.size(); i++) {
            JSONObject turn = builtTurns.get(i);
            if (turn != null) {
                arr.add(turn);
            }
        }
        return new BuiltPrompt(arr, stats);
    }

    private int countValidGroupHistory(List<GroupMessage> historyMessages, Long triggerId) {
        if (historyMessages == null || historyMessages.isEmpty()) {
            return 0;
        }
        int cnt = 0;
        for (GroupMessage m : historyMessages) {
            if (m.getId() != null && m.getId().equals(triggerId)) {
                continue;
            }
            if (StrUtil.isNotBlank(m.getContent())) {
                cnt++;
            }
        }
        return cnt;
    }

    public static String stripReceiptFooter(String content) {
        if (StrUtil.isBlank(content)) {
            return "";
        }
        int idx = content.indexOf(RECEIPT_MARKER);
        if (idx >= 0) {
            return content.substring(0, idx).trim();
        }
        idx = content.indexOf(MOCK_MARKER);
        if (idx >= 0) {
            return content.substring(0, idx).trim();
        }
        return content;
    }

    private String normalizeChatUrl(String baseUrl) {
        String u = StrUtil.blankToDefault(baseUrl, "https://api.openai.com/v1").trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        if (u.endsWith("/chat/completions")) {
            return u;
        }
        return u + "/chat/completions";
    }

    private String decorateWithToolLogs(String content, List<String> toolLogs) {
        if (toolLogs.isEmpty()) {
            return content;
        }
        return "【AI 协作动作】\n" + String.join("\n", toolLogs) + "\n\n" + content;
    }

    // ==================== 内置演示引擎（仅非直连协作角色在 Mock 模式下兜底） ====================

    private String runPrivateMock(
        User user,
        AiBot bot,
        PrivateMessage triggerMessage,
        int actualHistoryCount,
        int contextWindowLimit
    ) {
        String sender = user != null && StrUtil.isNotBlank(user.getNickName()) ? user.getNickName() : "你";
        String query;
        if (MessageType.FILE.code().equals(triggerMessage.getType())) {
            AiAttachmentService.FileAttachment fa = attachmentService.extractFileAttachment(triggerMessage.getContent());
            query = "文件《" + fa.getName() + "》" + (fa.isParsed() ? "（已提取 " + fa.getExtractedText().length() + " 字）" : "（" + fa.getNote() + "）");
        } else if (MessageType.IMAGE.code().equals(triggerMessage.getType())) {
            query = "[图片附件]";
        } else {
            query = StrUtil.blankToDefault(triggerMessage.getContent(), "").trim();
        }
        String mockFooter = String.format(
            "%s内置演示引擎 (Mock，上下文 %d/%d 条；未调用外部大模型 API；前往「设置 → AI 助手配置」启用任意服务商即可切换真实大模型)",
            MOCK_MARKER, actualHistoryCount, contextWindowLimit
        );
        AiToolService.ToolExecResult kbRes = toolService.execute(0L, bot.getName(), triggerMessage.getId(),
            "search_knowledge_base", new JSONObject().fluentPut("query", StrUtil.blankToDefault(query, "指南")));
        String reply = String.format("你好 %s！我是「%s」，当前处于 1 对 1 私聊模式。已收到你的消息：%s\n（输入 /new 可随时开启新对话清空上下文）",
            sender, bot.getName(), StrUtil.sub(query, 0, 120));
        return decorateWithToolLogs(reply, List.of("• " + kbRes.getSummary())) + mockFooter;
    }

    private String runSmartMock(
        Group group,
        AiBot bot,
        GroupMessage triggerMessage,
        List<GroupMessage> historyMessages
    ) {
        String raw = StrUtil.blankToDefault(triggerMessage.getContent(), "");
        String intent = cleanIntent(raw);
        String sender = StrUtil.blankToDefault(triggerMessage.getSendNickName(), "群成员");
        List<String> toolLogs = new ArrayList<>();

        Set<String> recentSpeakers = new LinkedHashSet<>();
        if (historyMessages != null) {
            for (GroupMessage m : historyMessages) {
                if (m.getId() != null && m.getId().equals(triggerMessage.getId())) continue;
                if (StrUtil.isBlank(m.getContent())) continue;
                recentSpeakers.add(StrUtil.blankToDefault(m.getSendNickName(), "成员"));
            }
        }
        if (recentSpeakers.isEmpty()) {
            recentSpeakers.add(sender);
        }

        String code = StrUtil.blankToDefault(bot.getCode(), "general");
        String mockFooter = MOCK_MARKER + "内置演示引擎 (Mock，未调用外部大模型 API；前往「设置 → AI 助手配置」启用任意服务商即可切换真实大模型)";

        if ("secretary".equals(code)) {
            AiToolService.ToolExecResult listRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "list_group_tasks", new JSONObject());
            toolLogs.add("• " + listRes.getSummary());

            String title = StrUtil.isNotBlank(intent)
                ? "跟进落实：" + StrUtil.sub(intent, 0, 32)
                : "整理本群「" + group.getName() + "」阶段讨论结论并确认分工";
            JSONObject createArgs = new JSONObject();
            createArgs.put("title", title);
            createArgs.put("description", "由 " + sender + " 触发 @AI纪要 自动拆解；讨论参与人：" + String.join("、", recentSpeakers));
            createArgs.put("assignee", sender);
            createArgs.put("priority", "P1");
            AiToolService.ToolExecResult createRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "create_group_task", createArgs);
            toolLogs.add("• " + createRes.getSummary());

            String reply = "【群聊阶段纪要】\n参与成员：" + String.join("、", recentSpeakers)
                + "\n\n已自动将行动项写入群右上角「AI协作 → 群待办」：\n- [P1] " + title + "（负责人：" + sender + "）";
            return decorateWithToolLogs(reply, toolLogs) + mockFooter;
        }

        if ("pm".equals(code)) {
            JSONObject kbArgs = new JSONObject();
            kbArgs.put("query", StrUtil.isNotBlank(intent) ? intent : "需求 评审 验收");
            AiToolService.ToolExecResult kbRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "search_knowledge_base", kbArgs);
            toolLogs.add("• " + kbRes.getSummary());

            String summaryTopic = StrUtil.isNotBlank(intent) ? intent : "结合近期群聊明确核心方案与验收标准";
            JSONObject noticeArgs = new JSONObject();
            noticeArgs.put("notice", "【群协作共识更新】\n• 核心事项：" + StrUtil.sub(summaryTopic, 0, 200) + "\n• 发起人：" + sender + "（由 AI产品 同步）");
            AiToolService.ToolExecResult noticeRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "update_group_notice", noticeArgs);
            toolLogs.add("• " + noticeRes.getSummary());

            return decorateWithToolLogs("已整理讨论要点并同步更新本群公告，可在右侧群信息查看。", toolLogs) + mockFooter;
        }

        if ("dev".equals(code)) {
            JSONObject kbArgs = new JSONObject();
            kbArgs.put("query", StrUtil.isNotBlank(intent) ? intent : "幂等 超时 规范");
            AiToolService.ToolExecResult kbRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "search_knowledge_base", kbArgs);
            toolLogs.add("• " + kbRes.getSummary());
            return decorateWithToolLogs("已检索团队知识库并整理研发建议：关键写接口补充幂等键、同步超时控制在 3s 内并采用灰度发布。", toolLogs) + mockFooter;
        }

        AiToolService.ToolExecResult taskRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "list_group_tasks", new JSONObject());
        toolLogs.add("• " + taskRes.getSummary());
        String reply = "收到 " + sender + " 的消息！当前群待办共 " + taskRes.getData().getIntValue("count") + " 项。";
        return decorateWithToolLogs(reply, toolLogs) + mockFooter;
    }

    private String stripBotMention(String raw, String botName) {
        if (StrUtil.isBlank(raw)) {
            return "";
        }
        String s = raw.trim();
        if (StrUtil.isNotBlank(botName)) {
            s = s.replace("@" + botName, " ");
        }
        return s.replaceAll("\\s+", " ").trim();
    }

    private String cleanIntent(String raw) {
        if (StrUtil.isBlank(raw)) {
            return "";
        }
        String cleaned = raw.replaceAll("@[A-Za-z0-9_\\u4e00-\\u9fff-]+", "");
        cleaned = cleaned.replaceFirst("^/\\S+\\s*", "");
        return cleaned.trim();
    }

    private String nowCnTimeString() {
        return ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).format(CN_TIME_FMT);
    }

    private boolean mentionsDocumentIntent(String textLower) {
        if (StrUtil.isBlank(textLower)) {
            return false;
        }
        String[] kws = {
            "文件", "文档", "附件", "表格", "报告", "方案", "合同", "纪要", "代码", "日志",
            "pdf", "word", "docx", "excel", "xlsx", "ppt", "pptx", "txt", "csv", "md",
            "总结", "概括", "提炼", "分析", "核对", "评审", "对比", "提取", "翻译", "修改",
            "上面", "刚才", "这份", "那个", "里写", "里面", "内容"
        };
        for (String kw : kws) {
            if (textLower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 当上游模型或中转站不支持 Function Calling（返回 400 被迫关闭 tools）时，
     * 针对天气、网址链接与明显实时搜索问题自动在服务端执行联网查询并注入上下文。
     */
    private void injectFallbackWebContextIfNeeded(JSONArray messages, String rawQuestion, List<String> toolLogs) {
        String q = StrUtil.blankToDefault(rawQuestion, "").trim();
        if (q.isEmpty() || messages == null || messages.isEmpty()) {
            return;
        }
        StringBuilder extra = new StringBuilder();

        // 1. 网页链接抓取
        Matcher um = URL_PATTERN.matcher(q);
        if (um.find()) {
            String url = um.group();
            JSONObject res = webService.fetchWebpage(url);
            if (Boolean.TRUE.equals(res.getBoolean("ok"))) {
                toolLogs.add("• 读取网页正文「" + StrUtil.blankToDefault(res.getString("title"), url) + "」");
                extra.append("\n\n【系统已实时读取网页内容】\n").append(res.toJSONString());
            }
        }

        // 2. 城市实时天气查询
        Matcher wm = WEATHER_CITY_PATTERN.matcher(q);
        if (wm.find()) {
            String city = wm.group(1).replaceAll("^(帮我查|查一下|查询|请问|看看|今天|明天)", "").trim();
            if (StrUtil.isNotBlank(city)) {
                JSONObject wRes = webService.getWeather(city);
                if (Boolean.TRUE.equals(wRes.getBoolean("ok"))) {
                    toolLogs.add("• 联网查询「" + StrUtil.blankToDefault(wRes.getString("location"), city) + "」实时天气与预报");
                    extra.append("\n\n【系统已实时联网查得天气数据】\n").append(wRes.toJSONString());
                }
            }
        }

        // 3. 通用实时搜索兜底
        if (extra.length() == 0 && (q.contains("最新") || q.contains("今天") || q.contains("新闻")
            || q.contains("热搜") || q.contains("实时") || q.contains("股价") || q.contains("汇率")
            || q.contains("联网") || q.contains("搜一下") || q.contains("查一下"))) {
            JSONObject sRes = webService.webSearch(q, 5);
            if (Boolean.TRUE.equals(sRes.getBoolean("ok"))) {
                toolLogs.add("• 实时联网搜索「" + StrUtil.sub(q, 0, 24) + "」命中 " + sRes.getIntValue("count") + " 条结果");
                extra.append("\n\n【系统已实时联网搜索到以下资料】\n").append(sRes.toJSONString());
            }
        }

        if (extra.length() > 0) {
            JSONObject last = messages.getJSONObject(messages.size() - 1);
            Object contentObj = last.get("content");
            String appendNote = extra + "\n\n请基于以上实时联网获取的数据直接回答用户问题。";
            if (contentObj instanceof String s) {
                last.put("content", s + appendNote);
            } else if (contentObj instanceof JSONArray parts) {
                parts.add(new JSONObject().fluentPut("type", "text").fluentPut("text", appendNote));
            }
        }
    }
}
