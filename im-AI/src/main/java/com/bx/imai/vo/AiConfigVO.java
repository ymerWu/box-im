package com.bx.imai.vo;

import lombok.Data;

@Data
public class AiConfigVO {
    private String mode;
    private String effectiveMode;
    private String baseUrl;
    private String apiKeyMasked;
    private Boolean hasApiKey;
    private String model;
    private Double temperature;
    private Integer contextWindow;
    private Boolean autoJoinNewGroup;
    private String defaultDriverType;
    private String harnessBridgeUrl;
    private Boolean hasHarnessBridgeToken;
    private Boolean isAdmin;
}
