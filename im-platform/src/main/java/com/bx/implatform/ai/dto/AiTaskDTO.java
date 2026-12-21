package com.bx.implatform.ai.dto;

import lombok.Data;

@Data
public class AiTaskDTO {
    private String title;
    private String description;
    private String assignee;
    private String priority;
    private String status;
}
