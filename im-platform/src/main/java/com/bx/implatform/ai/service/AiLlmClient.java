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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 多服务商大模型执行器：
 * - 服务商直连 AI（botType=provider）：严格调用绑定的独立服务商 API，绝不静默降级 Mock；
 * - 协作角色 AI（botType=role）：调用绑定/默认服务商 API，若无可用真实服务商或切为 mock 则走演示引擎；
 * - 所有回复均由服务端附带真实 API 调用溯源回执（服务商、模型、HTTP 状态码、耗时、Token 消耗）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiLlmClient {

    private final AiWorkspaceService workspaceService;
    private final AiToolService toolService;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .build();

    public String generateReply(
        Group group,
        AiBot bot,
        GroupMessage triggerMessage,
        List<GroupMessage> historyMessages
    ) {
        AiConfig cfg = workspaceService.getRawConfig();
        AiProvider provider = workspaceService.resolveProviderForBot(bot);
        boolean isDirectProviderBot = "provider".equalsIgnoreCase(bot.getBotType());

        // 1. 直连模型机器人：严格校验所绑定服务商是否就绪，绝不默默降级 Mock
        if (isDirectProviderBot) {
            if (provider == null || !workspaceService.isProviderReady(provider)) {
                String pName = provider != null ? provider.getName() : bot.getName();
                String pModel = provider != null ? provider.getModel() : "-";
                return String.format(
                    "⚠️ [%s · %s | 未调用外部 API]\n该服务商尚未配置有效 API Key 或未启用，无法直连调用。\n请前往左侧「设置 → AI 助手配置」为「%s」填入 API Key、开启启用开关并点击「测试连通」。",
                    pName, pModel, pName
                );
            }
            return runLiveLlm(provider, group, bot, triggerMessage, historyMessages, false);
        }

        // 2. 默认协作角色机器人：若绑定了具体服务商或全局为 llm 模式且有默认就绪服务商，走真实大模型
        boolean explicitBound = StrUtil.isNotBlank(bot.getProviderCode());
        if (explicitBound) {
            if (provider == null || !workspaceService.isProviderReady(provider)) {
                String pName = provider != null ? provider.getName() : bot.getProviderCode();
                return String.format(
                    "⚠️ [%s 绑定的服务商「%s」未就绪]\n请前往「设置 → AI 助手配置」启用并配置「%s」的 API Key，或将该角色改回跟随默认服务商。",
                    bot.getName(), pName, pName
                );
            }
            return runLiveLlm(provider, group, bot, triggerMessage, historyMessages, true);
        }

        if (!"mock".equalsIgnoreCase(cfg.getMode()) && provider != null && workspaceService.isProviderReady(provider)) {
            return runLiveLlm(provider, group, bot, triggerMessage, historyMessages, true);
        }

        return runSmartMock(group, bot, triggerMessage, historyMessages);
    }

    /**
     * 独立测试指定服务商的真实 API 连通性，并持久化测试结果
     */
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

        AiConfigTestVO vo = probeEndpoint(pCode, pName, baseUrl, apiKey, model);
        if (providerId != null) {
            String summary = Boolean.TRUE.equals(vo.getOk())
                ? String.format("HTTP %d · %dms · 返回模型 %s · %d tokens",
                    vo.getStatusCode(), vo.getLatencyMs(), StrUtil.blankToDefault(vo.getReturnedModel(), model),
                    vo.getTotalTokens() != null ? vo.getTotalTokens() : 0)
                : StrUtil.blankToDefault(vo.getErrorMessage(), "连通失败");
            workspaceService.recordProviderTestResult(providerId, Boolean.TRUE.equals(vo.getOk()), summary);
        }
        return vo;
    }

    /**
     * 兼容旧版 /ai/config/test 入口：自动测试默认服务商
     */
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
        return probeEndpoint(
            def != null ? def.getCode() : "default",
            def != null ? def.getName() : "默认服务商",
            baseUrl, apiKey, model
        );
    }

    private AiConfigTestVO probeEndpoint(String code, String name, String baseUrl, String apiKey, String model) {
        AiConfigTestVO vo = new AiConfigTestVO();
        vo.setMode("llm");
        vo.setProviderCode(code);
        vo.setProviderName(name);
        vo.setRequestModel(model);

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
        JSONObject reqBody = new JSONObject();
        reqBody.put("model", model);
        reqBody.put("temperature", 0);
        reqBody.put("max_tokens", 48);
        reqBody.put("stream", false);
        JSONArray msgs = new JSONArray();
        JSONObject userMsg = new JSONObject();
        userMsg.put("role", "user");
        userMsg.put("content", "请简短回复：连通测试成功");
        msgs.add(userMsg);
        reqBody.put("messages", msgs);

        long start = System.currentTimeMillis();
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(25))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + StrUtil.blankToDefault(apiKey, "ollama"))
                .POST(HttpRequest.BodyPublishers.ofString(reqBody.toJSONString()))
                .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            long latency = System.currentTimeMillis() - start;
            vo.setLatencyMs(latency);
            vo.setStatusCode(resp.statusCode());

            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JSONObject root = JSON.parseObject(resp.body());
                vo.setOk(true);
                vo.setReturnedModel(root.getString("model"));
                JSONObject usage = root.getJSONObject("usage");
                if (usage != null) {
                    vo.setTotalTokens(usage.getInteger("total_tokens"));
                }
                JSONArray choices = root.getJSONArray("choices");
                if (choices != null && !choices.isEmpty()) {
                    JSONObject msg = choices.getJSONObject(0).getJSONObject("message");
                    vo.setReplyPreview(msg != null ? StrUtil.sub(StrUtil.blankToDefault(msg.getString("content"), "").trim(), 0, 120) : "OK");
                }
                log.info("服务商 [{}] 连通性测试成功: model={}, retModel={}, latency={}ms, tokens={}",
                    name, model, vo.getReturnedModel(), latency, vo.getTotalTokens());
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

    private String runLiveLlm(
        AiProvider provider,
        Group group,
        AiBot bot,
        GroupMessage triggerMessage,
        List<GroupMessage> historyMessages,
        boolean allowTools
    ) {
        JSONArray messages = buildMessages(provider, group, bot, triggerMessage, historyMessages, allowTools);
        JSONArray tools = allowTools ? toolService.buildToolSchemas() : new JSONArray();
        List<String> toolLogs = new ArrayList<>();
        boolean enableTools = allowTools && !tools.isEmpty();

        String endpoint = normalizeChatUrl(provider.getBaseUrl());
        String apiKey = StrUtil.blankToDefault(provider.getApiKey(), "ollama");
        long t0 = System.currentTimeMillis();

        try {
            for (int step = 0; step < 3; step++) {
                JSONObject reqBody = new JSONObject();
                reqBody.put("model", provider.getModel());
                reqBody.put("messages", messages);
                reqBody.put("temperature", provider.getTemperature() != null ? provider.getTemperature() : 0.4);
                reqBody.put("stream", false);
                if (enableTools) {
                    reqBody.put("tools", tools);
                    reqBody.put("tool_choice", "auto");
                }

                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(90))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(reqBody.toJSONString()))
                    .build();

                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

                if (resp.statusCode() == 400 && enableTools && step == 0) {
                    log.warn("服务商 [{}] 模型 {} 返回 400，关闭 tools 自动重试: {}", provider.getName(), provider.getModel(), StrUtil.sub(resp.body(), 0, 200));
                    enableTools = false;
                    step--;
                    continue;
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
                            group.getId(),
                            bot.getName(),
                            triggerMessage.getId(),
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
                if (content.isEmpty()) {
                    content = "已完成处理。";
                }
                String retModel = StrUtil.blankToDefault(root.getString("model"), provider.getModel());
                JSONObject usage = root.getJSONObject("usage");
                Integer totalTokens = usage != null ? usage.getInteger("total_tokens") : null;

                log.info("真实 LLM 回复成功: provider={}, bot={}, groupId={}, reqModel={}, retModel={}, latency={}ms, tokens={}",
                    provider.getName(), bot.getName(), group.getId(), provider.getModel(), retModel, elapsed, totalTokens);

                String modelTrace = retModel.equals(provider.getModel())
                    ? provider.getModel()
                    : provider.getModel() + " → " + retModel;
                String footer = String.format(
                    "\n\n—— ✅ API回执：%s | 模型：%s | HTTP 200 | %dms%s",
                    provider.getName(),
                    modelTrace,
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

    private JSONArray buildMessages(
        AiProvider provider,
        Group group,
        AiBot bot,
        GroupMessage triggerMessage,
        List<GroupMessage> historyMessages,
        boolean includeWorkspaceSnapshot
    ) {
        StringBuilder sysSb = new StringBuilder();
        sysSb.append(bot.getSystemPrompt());
        sysSb.append("\n\n=== 运行环境 ===");
        sysSb.append("\n当前服务商：").append(provider.getName());
        sysSb.append("\n当前调用模型：").append(provider.getModel());
        sysSb.append("\n（如群成员询问你当前接入的服务商和模型，请如实回答为 ")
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
        sysSb.append("\n输出要求：使用简体中文，结论先行、清晰精炼，适合群聊阅读。");

        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm");
        StringBuilder transcript = new StringBuilder();
        for (GroupMessage m : historyMessages) {
            if (m.getId() != null && m.getId().equals(triggerMessage.getId())) {
                continue;
            }
            String time = m.getSendTime() != null ? sdf.format(m.getSendTime()) : "--:--";
            String sender = StrUtil.blankToDefault(m.getSendNickName(), "群成员");
            transcript.append(String.format("[%s] %s: %s\n", time, sender, StrUtil.blankToDefault(m.getContent(), "")));
        }

        String userPrompt = "【最近群聊上下文】\n"
            + (transcript.length() > 0 ? transcript : "（暂无更早发言）\n")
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
        usr.put("content", userPrompt);
        arr.add(usr);
        return arr;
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
        List<GroupMessage> validHist = new ArrayList<>();
        for (GroupMessage m : historyMessages) {
            if (m.getId() != null && m.getId().equals(triggerMessage.getId())) continue;
            if (StrUtil.isBlank(m.getContent())) continue;
            validHist.add(m);
            recentSpeakers.add(StrUtil.blankToDefault(m.getSendNickName(), "成员"));
        }
        if (recentSpeakers.isEmpty()) {
            recentSpeakers.add(sender);
        }

        String code = StrUtil.blankToDefault(bot.getCode(), "general");
        String mockFooter = "\n\n—— 🧪 运行模式：内置演示引擎 (Mock，未调用外部大模型 API；前往「设置 → AI 助手配置」启用任意服务商即可切换真实大模型)";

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

    private String cleanIntent(String raw) {
        if (StrUtil.isBlank(raw)) {
            return "";
        }
        String cleaned = raw.replaceAll("@[A-Za-z0-9_\\u4e00-\\u9fff-]+", "");
        cleaned = cleaned.replaceFirst("^/\\S+\\s*", "");
        return cleaned.trim();
    }
}
