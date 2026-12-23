package com.bx.imai.dto;

import lombok.Data;

@Data
public class AiProviderSaveDTO {
    private String code;
    private String name;
    private String baseUrl;
    private String apiKey;
    private Boolean clearApiKey;
    private String model;
    private Double temperature;
    private String thinkingEffort;
    private Integer contextWindow;
    private String driverType;
    private Integer contextLimit;
    private Boolean enabled;
    private Boolean isDefault;
}
