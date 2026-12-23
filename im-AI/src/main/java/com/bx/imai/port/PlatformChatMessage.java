package com.bx.imai.port;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class PlatformChatMessage {
    private Long id;
    private Long groupId;
    private Long sendId;
    private Long recvId;
    private String sendNickName;
    private String content;
    private Integer type;
    private Integer status;
    private Date sendTime;
}
