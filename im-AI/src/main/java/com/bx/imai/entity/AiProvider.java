package com.bx.imai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("im_ai_provider")
public class AiProvider {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String code;

    private String name;

    private String baseUrl;

    private String apiKey;

    private String model;

    private Double temperature;

    /**
     * 思考强度：""(默认不传) / off / low / medium / high
     */
    private String thinkingEffort;

    /**
     * 独立上下文历史消息条数（0-100，0表示仅当前单轮）
     */
    private Integer contextWindow;

    /**
     * 运行驱动模式：harness（DeepSeek Harness 工作区驱动）| api（轻量直连 API）
     */
    private String driverType;

    /**
     * 该模型支持的最大上下文 Token 上限（如 DeepSeek 1000000）
     */
    private Integer contextLimit;

    private Boolean enabled;

    private Boolean isDefault;

    private Long botUserId;

    private Boolean lastTestOk;

    private String lastTestMsg;

    private Date lastTestTime;

    private Integer sortOrder;

    private Date updatedTime;
}
