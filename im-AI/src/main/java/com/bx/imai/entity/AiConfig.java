package com.bx.imai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("im_ai_config")
public class AiConfig {

    @TableId(type = IdType.INPUT)
    private Long id;

    /**
     * mock | llm
     */
    private String mode;

    private String baseUrl;

    private String apiKey;

    private String model;

    private Double temperature;

    private Integer contextWindow;

    private Boolean autoJoinNewGroup;

    /**
     * 默认运行驱动：harness | api
     */
    private String defaultDriverType;

    /**
     * DeepSeek Harness Bridge 地址
     */
    private String harnessBridgeUrl;

    /**
     * Harness Bridge 内部鉴权 Token（可留空自动读服务器环境）
     */
    private String harnessBridgeToken;

    /**
     * 系统管理员用户 ID 列表（英文逗号分隔，如 "23,25"）
     */
    private String adminUserIds;

    private Date updatedTime;
}
