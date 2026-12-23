package com.bx.imai.port;

/**
 * 与 Box-IM 对齐的消息类型常量，避免 im-AI 直接依赖 im-platform 枚举包
 */
public final class AiMsgTypes {
    public static final int TEXT = 0;
    public static final int IMAGE = 1;
    public static final int FILE = 2;
    public static final int TIP_TEXT = 21;
    public static final int AI_PROGRESS = 31;

    private AiMsgTypes() {}
}
