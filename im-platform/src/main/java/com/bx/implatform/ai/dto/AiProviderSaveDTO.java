package com.bx.implatform.ai.dto;

import lombok.Data;

@Data
public class AiProviderSaveDTO {
    private String code;
    private String name;
    private String baseUrl;
    private String apiKey;
    private Boolean clearApiKey;
    private String model;
    private Double temperature;
    private String thinkingEffort;
    private Integer contextWindow;
    private Boolean enabled;
    private Boolean isDefault;
}
