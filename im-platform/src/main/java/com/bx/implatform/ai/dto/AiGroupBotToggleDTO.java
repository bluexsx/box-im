package com.bx.implatform.ai.dto;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
public class AiGroupBotToggleDTO {
    @NotNull(message = "群聊 ID 不能为空")
    private Long groupId;

    @NotNull(message = "机器人 ID 不能为空")
    private Long botId;

    @NotNull(message = "操作类型不能为空")
    private Boolean joined;
}
