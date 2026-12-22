package com.bx.implatform.ai.controller;

import com.bx.implatform.ai.dto.*;
import com.bx.implatform.ai.entity.AiKnowledge;
import com.bx.implatform.ai.entity.AiTask;
import com.bx.implatform.ai.service.AiLlmClient;
import com.bx.implatform.ai.service.AiWorkspaceService;
import com.bx.implatform.ai.vo.AiBotVO;
import com.bx.implatform.ai.vo.AiConfigTestVO;
import com.bx.implatform.ai.vo.AiConfigVO;
import com.bx.implatform.ai.vo.AiProviderVO;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.vo.FriendVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Tag(name = "AI 群聊助手")
@RestController
@RequestMapping("/ai")
@RequiredArgsConstructor
public class AiBotController {

    private final AiWorkspaceService workspaceService;
    private final AiLlmClient llmClient;

    // ==================== 全局通用参数 ====================

    @GetMapping("/config")
    @Operation(summary = "获取 AI 全局配置")
    public Result<AiConfigVO> getConfig() {
        return ResultUtils.success(workspaceService.getPublicConfig());
    }

    @PutMapping("/config")
    @Operation(summary = "更新 AI 全局通用配置（上下文条数、建群自动入群、模式）")
    public Result<AiConfigVO> updateConfig(@RequestBody AiConfigUpdateDTO dto) {
        return ResultUtils.success(workspaceService.updateConfig(dto));
    }

    @PostMapping("/config/test")
    @Operation(summary = "测试默认大模型连通性")
    public Result<AiConfigTestVO> testConfig(@RequestBody(required = false) AiConfigUpdateDTO dto) {
        return ResultUtils.success(llmClient.testConnection(dto));
    }

    // ==================== 独立大模型服务商管理 ====================

    @GetMapping("/providers")
    @Operation(summary = "获取全部大模型服务商独立配置列表")
    public Result<List<AiProviderVO>> listProviders() {
        return ResultUtils.success(workspaceService.listProviders());
    }

    @PostMapping("/providers")
    @Operation(summary = "新增自定义大模型服务商并自动生成专属直连 AI")
    public Result<AiProviderVO> createProvider(@RequestBody AiProviderSaveDTO dto) {
        return ResultUtils.success(workspaceService.createProvider(dto));
    }

    @PutMapping("/providers/{id}")
    @Operation(summary = "更新指定服务商配置（启用后自动激活专属直连 AI 进群）")
    public Result<AiProviderVO> updateProvider(@PathVariable Long id, @RequestBody AiProviderSaveDTO dto) {
        return ResultUtils.success(workspaceService.updateProvider(id, dto));
    }

    @DeleteMapping("/providers/{id}")
    @Operation(summary = "删除自定义服务商")
    public Result<Void> deleteProvider(@PathVariable Long id) {
        workspaceService.deleteProvider(id);
        return ResultUtils.success();
    }

    @PostMapping("/providers/{id}/test")
    @Operation(summary = "独立测试指定服务商真实 API 连通性并记录结果")
    public Result<AiConfigTestVO> testProvider(@PathVariable Long id, @RequestBody(required = false) AiProviderSaveDTO dto) {
        return ResultUtils.success(llmClient.testProviderConnection(id, dto));
    }

    // ==================== AI 机器人与群管理 ====================

    @GetMapping("/bots")
    @Operation(summary = "获取全部 AI 机器人（含协作角色与各服务商直连 AI）")
    public Result<List<AiBotVO>> listBots(@RequestParam(required = false) Long groupId) {
        return ResultUtils.success(workspaceService.listBots(groupId));
    }

    @PutMapping("/bots/{id}")
    @Operation(summary = "编辑指定 AI 机器人配置、绑定服务商与系统提示词")
    public Result<AiBotVO> updateBot(@PathVariable Long id, @RequestBody AiBotUpdateDTO dto) {
        return ResultUtils.success(workspaceService.updateBot(id, dto));
    }

    @PostMapping("/group/toggle-bot")
    @Operation(summary = "一键邀请或移出群内指定 AI")
    public Result<List<AiBotVO>> toggleGroupBot(@Valid @RequestBody AiGroupBotToggleDTO dto) {
        return ResultUtils.success(workspaceService.toggleGroupBot(dto));
    }

    @PostMapping("/group/{groupId}/join-all-bots")
    @Operation(summary = "一键将全部启用的 AI（含直连模型与协作角色）拉入群聊")
    public Result<List<AiBotVO>> joinAllBots(@PathVariable Long groupId) {
        return ResultUtils.success(workspaceService.joinAllEnabledBots(groupId));
    }

    @PostMapping("/bots/{botId}/start-chat")
    @Operation(summary = "一键开启与指定 AI（直连大模型或协作角色）的 1 对 1 私聊")
    public Result<FriendVO> startPrivateChat(@PathVariable Long botId) {
        return ResultUtils.success(workspaceService.startPrivateChatWithBot(botId));
    }

    @PostMapping("/private/{botUserId}/reset")
    @Operation(summary = "清空与指定 AI 私聊的当前上下文，开启新对话")
    public Result<Void> resetPrivateContext(@PathVariable Long botUserId) {
        workspaceService.resetPrivateContext(botUserId);
        return ResultUtils.success();
    }

    // ==================== 群待办与知识库 ====================

    @GetMapping("/group/{groupId}/tasks")
    @Operation(summary = "获取群待办任务看板")
    public Result<List<AiTask>> listGroupTasks(
        @PathVariable Long groupId,
        @RequestParam(required = false, defaultValue = "all") String status
    ) {
        UserSession session = SessionContext.getSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
        return ResultUtils.success(workspaceService.listGroupTasks(groupId, status));
    }

    @PostMapping("/group/{groupId}/tasks")
    @Operation(summary = "新建群待办任务")
    public Result<AiTask> createGroupTask(@PathVariable Long groupId, @RequestBody AiTaskDTO dto) {
        UserSession session = SessionContext.getSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
        return ResultUtils.success(workspaceService.createTask(groupId, dto, session.getNickName(), false, null));
    }

    @PutMapping("/tasks/{id}")
    @Operation(summary = "更新群待办任务")
    public Result<AiTask> updateTask(@PathVariable Long id, @RequestBody AiTaskDTO dto) {
        return ResultUtils.success(workspaceService.updateTask(id, dto));
    }

    @DeleteMapping("/tasks/{id}")
    @Operation(summary = "删除群待办任务")
    public Result<Void> deleteTask(@PathVariable Long id) {
        workspaceService.deleteTask(id);
        return ResultUtils.success();
    }

    @GetMapping("/knowledge")
    @Operation(summary = "获取知识库列表")
    public Result<List<AiKnowledge>> listKnowledge(@RequestParam(required = false) Long groupId) {
        if (groupId != null && groupId > 0) {
            UserSession session = SessionContext.getSession();
            workspaceService.checkUserInGroup(groupId, session.getUserId());
        }
        return ResultUtils.success(workspaceService.listKnowledge(groupId));
    }

    @PostMapping("/knowledge")
    @Operation(summary = "新增知识库条目")
    public Result<AiKnowledge> addKnowledge(@RequestBody AiKnowledgeDTO dto) {
        UserSession session = SessionContext.getSession();
        if (dto.getGroupId() != null && dto.getGroupId() > 0) {
            workspaceService.checkUserInGroup(dto.getGroupId(), session.getUserId());
        }
        return ResultUtils.success(workspaceService.addKnowledge(dto, session.getNickName()));
    }

    @DeleteMapping("/knowledge/{id}")
    @Operation(summary = "删除知识库条目")
    public Result<Void> deleteKnowledge(@PathVariable Long id) {
        workspaceService.deleteKnowledge(id);
        return ResultUtils.success();
    }
}
