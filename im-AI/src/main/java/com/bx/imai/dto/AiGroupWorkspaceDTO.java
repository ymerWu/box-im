package com.bx.imai.dto;

import lombok.Data;

@Data
public class AiGroupWorkspaceDTO {
    private Boolean harnessEnabled;
    private Boolean allowTerminal;
    private Boolean allowHtmlSandbox;
    private Integer contextMaxTokens;
    private Integer compactTriggerTokens;
    private Integer compactTargetTokens;
    private Boolean peerCallEnabled;
    private Integer peerCallMaxHops;
    private Integer peerCallMaxSeconds;
    private String peerCallWhitelist;
    private String workspaceRules;
}
