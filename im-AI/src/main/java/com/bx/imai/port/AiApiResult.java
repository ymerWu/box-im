package com.bx.imai.port;

import lombok.Data;

/**
 * 与 Box-IM 平台 Result 保持 100% 一致的 JSON 响应包壳
 */
@Data
public class AiApiResult<T> {
    private int code;
    private String message;
    private T data;

    public static <T> AiApiResult<T> success(T data) {
        AiApiResult<T> r = new AiApiResult<>();
        r.setCode(200);
        r.setMessage("成功");
        r.setData(data);
        return r;
    }

    public static <T> AiApiResult<T> success() {
        return success(null);
    }
}
