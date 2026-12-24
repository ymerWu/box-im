package com.bx.imai.port;

import lombok.Data;

import java.util.Date;

@Data
public class PlatformAdminUser {
    private Long id;
    private String userName;
    private String nickName;
    private String headImage;
    private Integer type;
    private Boolean isBanned;
    private String reason;
    private Date lastLoginTime;
    private Date createdTime;
    private Boolean online;
    private Boolean isAdmin;
}
