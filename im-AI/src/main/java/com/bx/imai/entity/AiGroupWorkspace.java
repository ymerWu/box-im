package com.bx.imai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("im_ai_group_workspace")
public class AiGroupWorkspace {

    @TableId(type = IdType.INPUT)
    private Long groupId;

    private Boolean harnessEnabled;

    private Boolean allowTerminal;

    private Boolean allowHtmlSandbox;

    private Integer contextMaxTokens;

    private Integer compactTriggerTokens;

    private Integer compactTargetTokens;

    private Integer currentTokens;

    private Integer compactionCount;

    private Date lastCompactedTime;

    private Boolean peerCallEnabled;

    private Integer peerCallMaxHops;

    private Integer peerCallMaxSeconds;

    private String peerCallWhitelist;

    private String workspaceRules;

    private Date updatedTime;
}
