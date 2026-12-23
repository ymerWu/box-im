package com.bx.imai.port;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class PlatformGroup {
    private Long id;
    private String name;
    private String notice;
    private Boolean dissolve;
}
