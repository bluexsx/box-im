package com.bx.implatform.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("im_ai_task")
public class AiTask {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    private String title;

    private String description;

    private String assignee;

    private String priority;

    private String status;

    private String createdBy;

    private Boolean createdByAi;

    private Long sourceMsgId;

    private Date createdTime;

    private Date updatedTime;
}
