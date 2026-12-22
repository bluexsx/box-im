package com.bx.implatform.ai.vo;

import lombok.Data;

@Data
public class AiBotVO {
    private Long id;
    private Long userId;
    private String code;
    private String botType;
    private String providerCode;
    private String providerName;
    private String providerModel;
    private Boolean providerReady;
    private String name;
    private String badge;
    private String description;
    private String systemPrompt;
    private String triggerKeywords;
    private Boolean enabled;
    private Boolean autoJoin;
    private Integer sortOrder;
    /**
     * 在查询指定群时标记该机器人是否已在群内
     */
    private Boolean inGroup;
}
