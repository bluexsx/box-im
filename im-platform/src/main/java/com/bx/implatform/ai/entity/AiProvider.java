package com.bx.implatform.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("im_ai_provider")
public class AiProvider {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String code;

    private String name;

    private String baseUrl;

    private String apiKey;

    private String model;

    private Double temperature;

    private Boolean enabled;

    private Boolean isDefault;

    private Long botUserId;

    private Boolean lastTestOk;

    private String lastTestMsg;

    private Date lastTestTime;

    private Integer sortOrder;

    private Date updatedTime;
}
