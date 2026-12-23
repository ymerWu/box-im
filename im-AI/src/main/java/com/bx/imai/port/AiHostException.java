package com.bx.imai.port;

/**
 * im-AI 模块业务异常（由宿主平台 GlobalExceptionHandler 统一拦截返回友好提示）
 */
public class AiHostException extends RuntimeException {
    private final int code;

    public AiHostException(String message) {
        super(message);
        this.code = 500;
    }

    public AiHostException(int code, String message) {
        super(message);
        this.code = code;
    }

    public int getCode() {
        return code;
    }
}
