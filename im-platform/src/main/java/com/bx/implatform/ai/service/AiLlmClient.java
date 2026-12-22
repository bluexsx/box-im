package com.bx.implatform.ai.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.bx.implatform.ai.dto.AiConfigUpdateDTO;
import com.bx.implatform.ai.entity.AiBot;
import com.bx.implatform.ai.entity.AiConfig;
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
 * 双引擎大模型执行器：
 * 1. mode=llm 且配置有效时，调用标准 OpenAI 兼容 /chat/completions 接口（支持多轮 Function Calling + 优雅降级）
 * 2. 未配置 Key 或 mode=mock 时，使用内置智能演示引擎（同样真实执行工具：查知识库、建待办、改群公告）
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
        if (workspaceService.isLiveLlmReady(cfg)) {
            return runLiveLlm(cfg, group, bot, triggerMessage, historyMessages);
        }
        return runSmartMock(group, bot, triggerMessage, historyMessages);
    }

    /**
     * 实测大模型真实 API 连通性（支持使用当前已保存配置，或前端表单中临时填写的参数覆盖测试）
     */
    public AiConfigTestVO testConnection(AiConfigUpdateDTO overrideDto) {
        AiConfig saved = workspaceService.getRawConfig();
        String mode = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getMode()))
            ? overrideDto.getMode().trim().toLowerCase()
            : saved.getMode();
        String baseUrl = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getBaseUrl()))
            ? overrideDto.getBaseUrl().trim()
            : saved.getBaseUrl();
        String apiKey = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getApiKey()))
            ? overrideDto.getApiKey().trim()
            : saved.getApiKey();
        String model = (overrideDto != null && StrUtil.isNotBlank(overrideDto.getModel()))
            ? overrideDto.getModel().trim()
            : saved.getModel();

        AiConfigTestVO vo = new AiConfigTestVO();
        vo.setMode(mode);
        vo.setRequestModel(model);

        if (!"llm".equalsIgnoreCase(mode)) {
            vo.setOk(true);
            vo.setStatusCode(200);
            vo.setLatencyMs(1L);
            vo.setReturnedModel("built-in-mock");
            vo.setTotalTokens(0);
            vo.setReplyPreview("当前选择的是「内置演示引擎 (Mock)」，不会请求外部大模型 API。切到「真实大模型」模式即可实测真实接口连通性。");
            return vo;
        }
        if (StrUtil.isBlank(baseUrl) || StrUtil.isBlank(model)) {
            vo.setOk(false);
            vo.setErrorMessage("请填写完整的 API Base URL 和模型名称");
            return vo;
        }
        String urlLower = baseUrl.toLowerCase();
        if (!urlLower.contains("127.0.0.1") && !urlLower.contains("localhost") && StrUtil.isBlank(apiKey)) {
            vo.setOk(false);
            vo.setErrorMessage("未检测到 API Key，请先填写 API Key 再测试连通性");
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
                log.info("AI 连通性测试成功: endpoint={}, model={}, returnedModel={}, latency={}ms, tokens={}",
                    endpoint, model, vo.getReturnedModel(), latency, vo.getTotalTokens());
            } else {
                vo.setOk(false);
                vo.setErrorMessage("HTTP " + resp.statusCode() + ": " + StrUtil.sub(resp.body(), 0, 260));
                log.warn("AI 连通性测试失败: endpoint={}, status={}, body={}", endpoint, resp.statusCode(), StrUtil.sub(resp.body(), 0, 200));
            }
        } catch (Exception e) {
            vo.setOk(false);
            vo.setLatencyMs(System.currentTimeMillis() - start);
            vo.setErrorMessage("连接异常：" + e.getClass().getSimpleName() + " - " + e.getMessage());
            log.warn("AI 连通性测试异常: endpoint={}, err={}", endpoint, e.getMessage());
        }
        return vo;
    }

    private String runLiveLlm(
        AiConfig cfg,
        Group group,
        AiBot bot,
        GroupMessage triggerMessage,
        List<GroupMessage> historyMessages
    ) {
        JSONArray messages = buildMessages(cfg, group, bot, triggerMessage, historyMessages);
        JSONArray tools = toolService.buildToolSchemas();
        List<String> toolLogs = new ArrayList<>();
        boolean enableTools = true;

        String endpoint = normalizeChatUrl(cfg.getBaseUrl());
        String apiKey = StrUtil.blankToDefault(cfg.getApiKey(), "ollama");
        long t0 = System.currentTimeMillis();

        try {
            for (int step = 0; step < 3; step++) {
                JSONObject reqBody = new JSONObject();
                reqBody.put("model", cfg.getModel());
                reqBody.put("messages", messages);
                reqBody.put("temperature", cfg.getTemperature() != null ? cfg.getTemperature() : 0.4);
                reqBody.put("stream", false);
                if (enableTools && !tools.isEmpty()) {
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

                // 部分小模型或网关不支持 tools 参数返回 400 时，自动降级为纯文本对话重试
                if (resp.statusCode() == 400 && enableTools && step == 0) {
                    log.warn("模型 {} 返回 400，降级关闭 tools 重试: {}", cfg.getModel(), StrUtil.sub(resp.body(), 0, 200));
                    enableTools = false;
                    step--;
                    continue;
                }

                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    log.error("LLM 请求失败 status={}, body={}", resp.statusCode(), StrUtil.sub(resp.body(), 0, 300));
                    return "⚠️ 大模型接口调用失败（HTTP " + resp.statusCode() + "），请前往「设置 -> AI 助手配置」检查 BaseURL、API Key 与模型名，或临时切回内置演示模式。";
                }

                JSONObject root = JSON.parseObject(resp.body());
                JSONArray choices = root.getJSONArray("choices");
                if (choices == null || choices.isEmpty()) {
                    return "⚠️ 大模型未返回有效内容，请稍后重试。";
                }
                JSONObject assistantMsg = choices.getJSONObject(0).getJSONObject("message");
                if (assistantMsg == null) {
                    return "⚠️ 大模型响应格式异常。";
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
                    content = "已完成协作处理，请在群右上角「AI协作」面板查看最新待办或群公告。";
                }
                JSONObject usage = root.getJSONObject("usage");
                log.info("真实 LLM 群聊回复完成: bot={}, groupId={}, reqModel={}, retModel={}, latency={}ms, tokens={}",
                    bot.getName(), group.getId(), cfg.getModel(), root.getString("model"),
                    System.currentTimeMillis() - t0, usage != null ? usage.getInteger("total_tokens") : -1);
                return decorateWithToolLogs(content, toolLogs);
            }
            return decorateWithToolLogs("已完成多步协作工具执行，请在群右上角「AI协作」面板查看结果。", toolLogs);
        } catch (Exception e) {
            log.error("调用大模型接口异常", e);
            return "⚠️ 大模型连接异常：" + e.getMessage() + "\n请在「设置 -> AI 助手配置」确认网络连通性与配置，或切回内置演示模式体验。";
        }
    }

    private JSONArray buildMessages(
        AiConfig cfg,
        Group group,
        AiBot bot,
        GroupMessage triggerMessage,
        List<GroupMessage> historyMessages
    ) {
        List<AiTask> openTasks = workspaceService.listGroupTasks(group.getId(), "all").stream()
            .filter(t -> !"done".equals(t.getStatus()))
            .limit(8)
            .collect(Collectors.toList());

        String taskSnapshot = openTasks.isEmpty()
            ? "（暂无未完成待办）"
            : openTasks.stream()
                .map(t -> String.format("- #%d [%s][%s] %s（负责人：%s）", t.getId(), t.getPriority(), t.getStatus(), t.getTitle(), t.getAssignee()))
                .collect(Collectors.joining("\n"));

        String sysPrompt = bot.getSystemPrompt()
            + "\n\n=== 运行环境与群聊快照 ==="
            + "\n当前接入的真实在线模型：" + StrUtil.blankToDefault(cfg.getModel(), "unknown")
            + "（如群成员询问你的底层模型或验证是否已接入真实大模型，请如实告知当前配置模型名，无需回避）"
            + "\n群名称：" + StrUtil.blankToDefault(group.getName(), "工作群")
            + "\n当前群公告：" + StrUtil.blankToDefault(group.getNotice(), "（暂无）")
            + "\n当前未完成群待办：\n" + taskSnapshot
            + "\n==================="
            + "\n输出要求：使用简体中文，结论先行、结构清晰，字数尽量精炼在 800 字以内以便群聊阅读。";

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
            + "\n【当前触发你的最新发言】\n"
            + StrUtil.blankToDefault(triggerMessage.getSendNickName(), "群成员")
            + ": " + StrUtil.blankToDefault(triggerMessage.getContent(), "")
            + "\n\n请以「" + bot.getName() + "」的身份直接回复并按需调用工具推进工作。";

        JSONArray arr = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", sysPrompt);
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

    /**
     * 内置零配置智能演示引擎：真实读写数据库中的知识库、群待办与群公告，便于无 Key 时完整验证端到端闭环。
     */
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

        // 1. AI纪要：总结群聊上下文 + 真实创建待办写入 im_ai_task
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

            StringBuilder points = new StringBuilder();
            int start = Math.max(0, validHist.size() - 4);
            for (int i = start; i < validHist.size(); i++) {
                GroupMessage m = validHist.get(i);
                points.append(String.format("- %s：%s\n", StrUtil.blankToDefault(m.getSendNickName(), "成员"), StrUtil.sub(m.getContent(), 0, 60)));
            }
            if (points.length() == 0) {
                points.append(String.format("- %s：%s\n", sender, StrUtil.blankToDefault(intent, raw)));
            }

            String reply = "【群聊阶段纪要】\n"
                + "参与成员：" + String.join("、", recentSpeakers) + "\n\n"
                + "1. 讨论要点：\n" + points
                + "\n2. 下一步行动（已自动写入群右上角「AI协作 -> 群待办」）：\n"
                + "- [P1] " + title + "（负责人：" + sender + "）\n\n"
                + "提示：当前处于「内置演示模式」，可在「设置 -> AI 助手配置」接入 DeepSeek/通义千问/OpenAI 获取深度总结。";
            return decorateWithToolLogs(reply, toolLogs);
        }

        // 2. AI产品：查知识库 + 更新群公告
        if ("pm".equals(code)) {
            JSONObject kbArgs = new JSONObject();
            kbArgs.put("query", StrUtil.isNotBlank(intent) ? intent : "需求 评审 验收");
            AiToolService.ToolExecResult kbRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "search_knowledge_base", kbArgs);
            toolLogs.add("• " + kbRes.getSummary());

            String summaryTopic = StrUtil.isNotBlank(intent) ? intent : "结合近期群聊明确核心方案、异常兜底与上线验收标准";
            String newNotice = "【群协作共识更新】\n"
                + "• 核心事项：" + StrUtil.sub(summaryTopic, 0, 200) + "\n"
                + "• 关键验收：明确正常流/异常降级交互、幂等防重与监控告警阈值。\n"
                + "• 发起人：" + sender + "（由 AI产品 整理同步）";

            JSONObject noticeArgs = new JSONObject();
            noticeArgs.put("notice", newNotice);
            AiToolService.ToolExecResult noticeRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "update_group_notice", noticeArgs);
            toolLogs.add("• " + noticeRes.getSummary());

            String reply = "已结合团队规范与群内讨论完成方案梳理，并同步更新了本群公告：\n\n"
                + "1. 边界条件补齐：建议覆盖超时兜底、并发重复提交提示与权限边界。\n"
                + "2. 验收检查项：上线前核对核心指标基线与回滚方案。\n"
                + "3. 群公告已刷新，可在右侧群信息面板直接查看；如需拆解待办可继续 @AI纪要。";
            return decorateWithToolLogs(reply, toolLogs);
        }

        // 3. AI研发：查知识库给出架构与代码落地建议
        if ("dev".equals(code)) {
            JSONObject kbArgs = new JSONObject();
            kbArgs.put("query", StrUtil.isNotBlank(intent) ? intent : "幂等 超时 规范");
            AiToolService.ToolExecResult kbRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "search_knowledge_base", kbArgs);
            toolLogs.add("• " + kbRes.getSummary());

            JSONArray articles = kbRes.getData().getJSONArray("articles");
            StringBuilder kbText = new StringBuilder();
            if (articles != null && !articles.isEmpty()) {
                for (int i = 0; i < Math.min(2, articles.size()); i++) {
                    JSONObject art = articles.getJSONObject(i);
                    kbText.append(String.format("- 《%s》：%s\n", art.getString("title"), StrUtil.sub(art.getString("content"), 0, 120)));
                }
            } else {
                kbText.append("- 暂未命中特定规范条目，建议在右上角「AI协作 -> 知识库」补充团队研发规范。\n");
            }

            String reply = "针对 " + sender + " 提到的技术问题，结合团队知识库给出建议：\n\n"
                + "1. 命中团队规范：\n" + kbText
                + "\n2. 推荐落地要点：\n"
                + "- 接口层：关键写操作携带 Idempotency-Key，Redis 分布式锁 + 数据库唯一索引双重防重。\n"
                + "- 稳定性：外部依赖超时收口到 3s 内，长尾异步化并补齐补偿任务。\n"
                + "- 发布策略：按 5% -> 20% -> 50% -> 100% 灰度观察核心错误率与 P99。";
            return decorateWithToolLogs(reply, toolLogs);
        }

        // 4. AI助手（通用）
        JSONObject kbArgs = new JSONObject();
        kbArgs.put("query", StrUtil.isNotBlank(intent) ? intent : "AI 群聊 规范");
        AiToolService.ToolExecResult kbRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "search_knowledge_base", kbArgs);
        toolLogs.add("• " + kbRes.getSummary());

        AiToolService.ToolExecResult taskRes = toolService.execute(group.getId(), bot.getName(), triggerMessage.getId(), "list_group_tasks", new JSONObject());
        toolLogs.add("• " + taskRes.getSummary());

        int taskCount = taskRes.getData().getIntValue("count");
        JSONArray articles = kbRes.getData().getJSONArray("articles");
        String kbHint = (articles != null && !articles.isEmpty())
            ? "命中知识库《" + articles.getJSONObject(0).getString("title") + "》"
            : "暂未命中特定知识库条目";

        String reply = "收到 " + sender + " 的召唤！（当前为内置演示引擎，已实时联动本群上下文与工具）\n\n"
            + "• 问题要点：" + StrUtil.blankToDefault(intent, "群聊协同协助") + "\n"
            + "• 知识库检索：" + kbHint + "\n"
            + "• 本群待办看板：当前共 " + taskCount + " 条任务（点击右上角「AI协作」可随时管理）\n\n"
            + "小贴士：可以继续 @AI纪要 拆解待办、@AI产品 同步群公告、@AI研发 查规范给方案；如需接入 DeepSeek / 通义千问 / OpenAI 真实大模型，前往左侧「设置 -> AI 助手配置」填入 API Key 即可立即生效。";
        return decorateWithToolLogs(reply, toolLogs);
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
