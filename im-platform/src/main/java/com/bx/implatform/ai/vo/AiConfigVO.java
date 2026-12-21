package com.bx.implatform.ai.vo;

import lombok.Data;

@Data
public class AiConfigVO {
    private String mode;
    private String effectiveMode;
    private String baseUrl;
    private String apiKeyMasked;
    private Boolean hasApiKey;
    private String model;
    private Double temperature;
    private Integer contextWindow;
    private Boolean autoJoinNewGroup;
}
