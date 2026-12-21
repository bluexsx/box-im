package com.bx.implatform.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("im_ai_knowledge")
public class AiKnowledge {

    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 0 表示全团队共享，>0 表示专属群知识库
     */
    private Long groupId;

    private String title;

    private String category;

    private String tags;

    private String content;

    private String creatorName;

    private Date updatedTime;
}
