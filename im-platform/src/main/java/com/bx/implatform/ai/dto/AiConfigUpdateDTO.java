package com.bx.implatform.ai.dto;

import lombok.Data;

@Data
public class AiConfigUpdateDTO {
    private String mode;
    private String baseUrl;
    private String apiKey;
    private Boolean clearApiKey;
    private String model;
    private Double temperature;
    private Integer contextWindow;
    private Boolean autoJoinNewGroup;
}
