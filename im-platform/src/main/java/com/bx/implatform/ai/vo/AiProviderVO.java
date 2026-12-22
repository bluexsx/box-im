package com.bx.implatform.ai.vo;

import lombok.Data;

import java.util.Date;

@Data
public class AiProviderVO {
    private Long id;
    private String code;
    private String name;
    private String baseUrl;
    private String apiKeyMasked;
    private Boolean hasApiKey;
    private String model;
    private Double temperature;
    private String thinkingEffort;
    private Integer contextWindow;
    private Boolean enabled;
    private Boolean ready;
    private Boolean isDefault;
    private Boolean builtin;
    private Long botId;
    private Long botUserId;
    private Boolean lastTestOk;
    private String lastTestMsg;
    private Date lastTestTime;
    private Integer sortOrder;
}
