package com.bx.implatform.ai.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.bx.implatform.ai.dto.AiTaskDTO;
import com.bx.implatform.ai.entity.AiKnowledge;
import com.bx.implatform.ai.entity.AiTask;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.Group;
import com.bx.implatform.mapper.GroupMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 群聊 AI 工具注册表与执行器（标准 OpenAI Function Calling Schema）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiToolService {

    private final AiWorkspaceService workspaceService;
    private final AiWebService webService;
    private final GroupMapper groupMapper;
    private final RedisTemplate<String, Object> redisTemplate;

    @Data
    @AllArgsConstructor
    public static class ToolExecResult {
        private String toolName;
        private String summary;
        private JSONObject data;
    }

    /**
     * 直连大模型通用联网工具（群聊 / 私聊均开放）：实时天气、联网搜索、网页正文读取
     */
    public JSONArray buildDirectChatToolSchemas() {
        JSONArray tools = new JSONArray();
        appendWebToolSchemas(tools);
        return tools;
    }

    public JSONArray buildPrivateToolSchemas() {
        JSONArray tools = new JSONArray();
        tools.add(toolDef(
            "search_knowledge_base",
            "检索全团队共享知识库（研发规范、产品清单、操作流程、项目约定等）。",
            paramsObj(new String[][]{
                {"query", "string", "查询关键词，例如 '幂等 超时' 或 '需求评审'"}
            }, new String[]{"query"})
        ));
        appendWebToolSchemas(tools);
        return tools;
    }

    public JSONArray buildToolSchemas() {
        JSONArray tools = new JSONArray();
        appendWebToolSchemas(tools);
        tools.add(toolDef(
            "search_knowledge_base",
            "检索团队与本群知识库（研发规范、产品清单、操作流程、项目约定等）。",
            paramsObj(new String[][]{
                {"query", "string", "查询关键词，例如 '幂等 超时' 或 '需求评审'"}
            }, new String[]{"query"})
        ));
        tools.add(toolDef(
            "list_group_tasks",
            "查看当前群聊的待办任务看板列表，可用于了解进度或避免重复建单。",
            paramsObj(new String[][]{
                {"status", "string", "可选筛选状态: all | todo | in_progress | done"}
            }, new String[]{})
        ));
        tools.add(toolDef(
            "create_group_task",
            "在当前群聊的待办看板中创建一条新任务。",
            paramsObj(new String[][]{
                {"title", "string", "简洁明确的任务标题"},
                {"description", "string", "任务背景、具体执行要点或验收标准"},
                {"assignee", "string", "负责人昵称，不确定填 '待认领'"},
                {"priority", "string", "优先级: P0 | P1 | P2"}
            }, new String[]{"title"})
        ));
        tools.add(toolDef(
            "update_group_task",
            "更新群聊待办看板中指定任务的状态或负责人。",
            paramsObj(new String[][]{
                {"task_id", "integer", "任务 ID（通过 list_group_tasks 获取）"},
                {"status", "string", "新状态: todo | in_progress | done"},
                {"assignee", "string", "可选，新的负责人"}
            }, new String[]{"task_id", "status"})
        ));
        tools.add(toolDef(
            "get_group_notice",
            "读取当前群的名称和最新群公告内容。",
            paramsObj(new String[][]{}, new String[]{})
        ));
        tools.add(toolDef(
            "update_group_notice",
            "将群聊讨论达成的共识、方案要点或最新进度更新到当前群公告（限制 900 字内）。",
            paramsObj(new String[][]{
                {"notice", "string", "新的群公告正文"}
            }, new String[]{"notice"})
        ));
        return tools;
    }

    private void appendWebToolSchemas(JSONArray tools) {
        tools.add(toolDef(
            "get_weather",
            "联网查询指定城市的实时天气（温度、体感、湿度、风速、降水）及未来 5 天天气预报。凡用户询问任何城市天气时必须优先调用此工具。",
            paramsObj(new String[][]{
                {"city", "string", "城市名称，例如 '南京'、'北京'、'上海'、'Tokyo'"}
            }, new String[]{"city"})
        ));
        tools.add(toolDef(
            "web_search",
            "实时联网搜索最新新闻、时事热点、实时数据、技术文档、产品发布等互联网公开信息。",
            paramsObj(new String[][]{
                {"query", "string", "清晰精准的搜索关键词"},
                {"limit", "integer", "返回条数（1-8，默认 5）"}
            }, new String[]{"query"})
        ));
        tools.add(toolDef(
            "fetch_webpage",
            "读取指定公开网页 URL（http/https）的标题与正文内容，适合总结或分析用户发来的网页链接。",
            paramsObj(new String[][]{
                {"url", "string", "完整的 http:// 或 https:// 网页地址"}
            }, new String[]{"url"})
        ));
    }

    public ToolExecResult execute(
        Long groupId,
        String actorName,
        Long sourceMsgId,
        String toolName,
        JSONObject args
    ) {
        if (args == null) {
            args = new JSONObject();
        }
        try {
            switch (toolName) {
                case "get_weather" -> {
                    String city = args.getString("city");
                    JSONObject res = webService.getWeather(city);
                    String loc = StrUtil.blankToDefault(res.getString("location"), StrUtil.blankToDefault(city, "未知城市"));
                    String summary = Boolean.TRUE.equals(res.getBoolean("ok"))
                        ? String.format("联网查询「%s」实时天气与未来预报", loc)
                        : String.format("查询「%s」天气失败：%s", loc, StrUtil.blankToDefault(res.getString("error"), "未知错误"));
                    return new ToolExecResult(toolName, summary, res);
                }
                case "web_search" -> {
                    String q = args.getString("query");
                    int limit = args.getInteger("limit") != null ? args.getInteger("limit") : 5;
                    JSONObject res = webService.webSearch(q, limit);
                    int cnt = res.getIntValue("count");
                    return new ToolExecResult(toolName,
                        String.format("实时联网搜索「%s」命中 %d 条结果", StrUtil.blankToDefault(q, ""), cnt), res);
                }
                case "fetch_webpage" -> {
                    String url = args.getString("url");
                    JSONObject res = webService.fetchWebpage(url);
                    String title = StrUtil.blankToDefault(res.getString("title"), StrUtil.sub(StrUtil.blankToDefault(url, ""), 0, 60));
                    String summary = Boolean.TRUE.equals(res.getBoolean("ok"))
                        ? String.format("读取网页正文「%s」", title)
                        : String.format("读取网页失败：%s", StrUtil.blankToDefault(res.getString("error"), "无法访问"));
                    return new ToolExecResult(toolName, summary, res);
                }
                case "search_knowledge_base" -> {
                    String q = args.getString("query");
                    List<AiKnowledge> hits = workspaceService.searchKnowledge(groupId, q, 4);
                    JSONArray arr = new JSONArray();
                    for (AiKnowledge k : hits) {
                        JSONObject item = new JSONObject();
                        item.put("id", k.getId());
                        item.put("title", k.getTitle());
                        item.put("category", k.getCategory());
                        item.put("tags", k.getTags());
                        item.put("content", k.getContent());
                        arr.add(item);
                    }
                    JSONObject res = new JSONObject();
                    res.put("count", arr.size());
                    res.put("articles", arr);
                    return new ToolExecResult(toolName,
                        String.format("检索知识库「%s」命中 %d 篇", StrUtil.blankToDefault(q, "全部"), arr.size()), res);
                }
                case "list_group_tasks" -> {
                    String status = args.getString("status");
                    List<AiTask> tasks = workspaceService.listGroupTasks(groupId, status);
                    JSONArray arr = new JSONArray();
                    for (AiTask t : tasks) {
                        JSONObject o = new JSONObject();
                        o.put("id", t.getId());
                        o.put("title", t.getTitle());
                        o.put("assignee", t.getAssignee());
                        o.put("priority", t.getPriority());
                        o.put("status", t.getStatus());
                        o.put("description", t.getDescription());
                        arr.add(o);
                    }
                    JSONObject res = new JSONObject();
                    res.put("count", arr.size());
                    res.put("tasks", arr);
                    return new ToolExecResult(toolName, String.format("读取本群待办看板（共 %d 项）", arr.size()), res);
                }
                case "create_group_task" -> {
                    AiTaskDTO dto = new AiTaskDTO();
                    dto.setTitle(args.getString("title"));
                    dto.setDescription(args.getString("description"));
                    dto.setAssignee(args.getString("assignee"));
                    dto.setPriority(args.getString("priority"));
                    AiTask created = workspaceService.createTask(groupId, dto, actorName, true, sourceMsgId);
                    JSONObject res = new JSONObject();
                    res.put("id", created.getId());
                    res.put("title", created.getTitle());
                    res.put("assignee", created.getAssignee());
                    res.put("priority", created.getPriority());
                    res.put("status", created.getStatus());
                    return new ToolExecResult(toolName,
                        String.format("写入群待办 [%s] %s（负责人：%s）", created.getPriority(), created.getTitle(), created.getAssignee()), res);
                }
                case "update_group_task" -> {
                    Long taskId = args.getLong("task_id");
                    AiTaskDTO dto = new AiTaskDTO();
                    dto.setStatus(args.getString("status"));
                    dto.setAssignee(args.getString("assignee"));
                    AiTask updated = workspaceService.updateTask(taskId, dto);
                    JSONObject res = new JSONObject();
                    res.put("id", updated.getId());
                    res.put("title", updated.getTitle());
                    res.put("status", updated.getStatus());
                    return new ToolExecResult(toolName,
                        String.format("更新待办「%s」状态为 %s", updated.getTitle(), updated.getStatus()), res);
                }
                case "get_group_notice" -> {
                    Group g = groupMapper.selectById(groupId);
                    JSONObject res = new JSONObject();
                    res.put("groupName", g != null ? g.getName() : "");
                    res.put("notice", g != null ? StrUtil.blankToDefault(g.getNotice(), "") : "");
                    return new ToolExecResult(toolName, "读取当前群公告", res);
                }
                case "update_group_notice" -> {
                    String notice = StrUtil.blankToDefault(args.getString("notice"), "").trim();
                    if (notice.length() > 980) {
                        notice = notice.substring(0, 980);
                    }
                    Group g = groupMapper.selectById(groupId);
                    if (g != null && StrUtil.isNotBlank(notice)) {
                        g.setNotice(notice);
                        groupMapper.updateById(g);
                        // 清理群缓存确保前端立刻读到最新公告
                        redisTemplate.delete(RedisKey.IM_CACHE_GROUP + "::" + groupId);
                    }
                    JSONObject res = new JSONObject();
                    res.put("updated", true);
                    res.put("notice", notice);
                    return new ToolExecResult(toolName, "已更新当前群公告", res);
                }
                default -> {
                    JSONObject err = new JSONObject();
                    err.put("error", "未知工具: " + toolName);
                    return new ToolExecResult(toolName, "未知工具 " + toolName, err);
                }
            }
        } catch (Exception e) {
            log.warn("AI 工具 {} 执行异常: {}", toolName, e.getMessage());
            JSONObject err = new JSONObject();
            err.put("error", e.getMessage());
            return new ToolExecResult(toolName, "执行异常: " + e.getMessage(), err);
        }
    }

    private JSONObject toolDef(String name, String description, JSONObject parameters) {
        JSONObject fn = new JSONObject();
        fn.put("name", name);
        fn.put("description", description);
        fn.put("parameters", parameters);
        JSONObject wrap = new JSONObject();
        wrap.put("type", "function");
        wrap.put("function", fn);
        return wrap;
    }

    private JSONObject paramsObj(String[][] props, String[] required) {
        JSONObject properties = new JSONObject();
        for (String[] p : props) {
            JSONObject item = new JSONObject();
            item.put("type", p[1]);
            item.put("description", p[2]);
            properties.put(p[0], item);
        }
        JSONObject schema = new JSONObject();
        schema.put("type", "object");
        schema.put("properties", properties);
        JSONArray req = new JSONArray();
        for (String r : required) {
            req.add(r);
        }
        schema.put("required", req);
        return schema;
    }
}
