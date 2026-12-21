package com.bx.implatform.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("im_ai_bot")
public class AiBot {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String code;

    private String name;

    private String badge;

    private String description;

    private String systemPrompt;

    private String triggerKeywords;

    private Boolean enabled;

    private Boolean autoJoin;

    private Integer sortOrder;

    private Date updatedTime;
}
