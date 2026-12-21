package com.bx.implatform.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("im_ai_config")
public class AiConfig {

    @TableId(type = IdType.INPUT)
    private Long id;

    /**
     * mock | llm
     */
    private String mode;

    private String baseUrl;

    private String apiKey;

    private String model;

    private Double temperature;

    private Integer contextWindow;

    private Boolean autoJoinNewGroup;

    private Date updatedTime;
}
