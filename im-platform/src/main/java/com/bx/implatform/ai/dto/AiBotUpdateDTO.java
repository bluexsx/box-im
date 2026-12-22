package com.bx.implatform.ai.dto;

import lombok.Data;

@Data
public class AiBotUpdateDTO {
    private String name;
    private String badge;
    private String description;
    private String systemPrompt;
    private String triggerKeywords;
    private String providerCode;
    private Boolean enabled;
    private Boolean autoJoin;
}
