package com.bx.imai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("im_ai_shared_context")
public class AiSharedContext {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    /**
     * message | file | compaction_summary | tool
     */
    private String entryType;

    /**
     * human | ai | system
     */
    private String speakerType;

    private String speakerName;

    private String botCode;

    private String content;

    private Integer tokenCount;

    private Boolean compacted;

    private Long compactionBatchId;

    private Long sourceMsgId;

    private Date createdTime;
}
