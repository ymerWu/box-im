package com.bx.imai.port;

import lombok.Data;

/**
 * 与前端 FriendVO 字段 100% 一致的好友响应结构
 */
@Data
public class PlatformFriend {
    private Long id;
    private String nickName;
    private String headImage;
    private Boolean isDnd;
    private Boolean isTop;
    private Boolean deleted;
    private Long version;
}
