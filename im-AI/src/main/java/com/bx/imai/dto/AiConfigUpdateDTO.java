package com.bx.imai.dto;

import lombok.Data;

@Data
public class AiConfigUpdateDTO {
    private String mode;
    private String baseUrl;
    private String apiKey;
    private Boolean clearApiKey;
    private String model;
    private Double temperature;
    private Integer contextWindow;
    private Boolean autoJoinNewGroup;
    private String defaultDriverType;
    private String harnessBridgeUrl;
    private String harnessBridgeToken;
    private Boolean clearHarnessBridgeToken;
}
