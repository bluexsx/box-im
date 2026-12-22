-- Box-IM AI-bot v4.3：支持每服务商独立 Thinking Effort（思考强度）与 Context Window（上下文条数）
-- 本脚本与后端 AiBotBootstrapRunner 启动幂等逻辑保持一致，可安全重复检查执行

ALTER TABLE `im_ai_provider`
    ADD COLUMN `thinking_effort` VARCHAR(16) NOT NULL DEFAULT '' COMMENT '思考强度: 空=模型默认, off, low, medium, high' AFTER `temperature`,
    ADD COLUMN `context_window` INT NOT NULL DEFAULT 20 COMMENT '上下文历史消息条数(0-100, 0=单轮无历史)' AFTER `thinking_effort`;
