package com.bx.implatform.ai.dto;

import lombok.Data;

@Data
public class AiKnowledgeDTO {
    private Long groupId;
    private String title;
    private String category;
    private String tags;
    private String content;
}
