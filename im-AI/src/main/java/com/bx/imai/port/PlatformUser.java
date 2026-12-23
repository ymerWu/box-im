package com.bx.imai.port;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class PlatformUser {
    private Long id;
    private String userName;
    private String nickName;
    private String signature;
}
