package com.bx.imai.port;

import lombok.Data;

import java.util.Date;

@Data
public class PlatformAdminGroup {
    private Long id;
    private String name;
    private Long ownerId;
    private String ownerNickName;
    private Boolean dissolve;
    private Integer humanMemberCount;
    private Integer botMemberCount;
    private Long messageCount;
    private Date createdTime;
}
