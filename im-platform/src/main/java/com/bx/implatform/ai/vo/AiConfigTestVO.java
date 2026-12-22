package com.bx.implatform.ai.vo;

import lombok.Data;

@Data
public class AiConfigTestVO {
    private Boolean ok;
    private String mode;
    private String providerCode;
    private String providerName;
    private Integer statusCode;
    private Long latencyMs;
    private String requestModel;
    private String returnedModel;
    private String thinkingEffort;
    private Boolean thinkingFallback;
    private Integer reasoningTokens;
    private Integer totalTokens;
    private String replyPreview;
    private String errorMessage;
}
