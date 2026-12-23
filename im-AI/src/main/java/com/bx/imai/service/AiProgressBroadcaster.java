package com.bx.imai.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.bx.imai.port.AiPlatformPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 智能体实时思考过程与流式进度广播器：
 * - 通过不落库的 AI_PROGRESS (code=31) 消息实时经 WebSocket 推送至群聊或私聊前端；
 * - 实时透出阶段（准备/思考中/执行工具/生成回复/多AI接力）、思考正文、工具步骤轨迹、流式预览与已耗时；
 * - 内置 180ms 节流合并，避免高频 token 洪峰冲击 WebSocket；
 * - 在生成完成或异常退出时推送 stage="done"，前端立即平滑清除进度气泡，正式回复后不留痕迹。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiProgressBroadcaster {

    private static final long MIN_PUSH_INTERVAL_MS = 180L;
    private static final int MAX_THINKING_CHARS = 2400;
    private static final int MAX_PREVIEW_CHARS = 3500;
    private static final int MAX_STEPS = 16;

    private final AiPlatformPort platformPort;

    public static class ProgressStep {
        public final String id;
        public volatile String label;
        public volatile String status; // running | done | error

        public ProgressStep(String id, String label, String status) {
            this.id = id;
            this.label = label;
            this.status = status;
        }
    }

    public class Tracker {
        private final String runId;
        private final boolean isGroup;
        private final Long groupId;
        private final Long recvUserId;
        private final Long botUserId;
        private final String botName;
        private final String modelLabel;
        private final String driverLabel;
        private final int hopIndex;
        private final int maxHops;
        private final Set<Long> allBotUserIds;
        private final long startedAt;

        private final StringBuilder thinkingBuf = new StringBuilder();
        private final StringBuilder previewBuf = new StringBuilder();
        private final List<ProgressStep> steps = new CopyOnWriteArrayList<>();
        private final AtomicLong lastPushAt = new AtomicLong(0L);
        private volatile String stage = "preparing"; // preparing | thinking | tool | streaming | done
        private volatile String statusText = "正在读取上下文并准备回复...";
        private volatile boolean finished = false;

        Tracker(
            boolean isGroup,
            Long groupId,
            Long recvUserId,
            Long botUserId,
            String botName,
            String modelLabel,
            String driverLabel,
            int hopIndex,
            int maxHops,
            Set<Long> allBotUserIds
        ) {
            this.runId = "run_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 6);
            this.isGroup = isGroup;
            this.groupId = groupId;
            this.recvUserId = recvUserId;
            this.botUserId = botUserId;
            this.botName = botName;
            this.modelLabel = StrUtil.blankToDefault(modelLabel, "");
            this.driverLabel = StrUtil.blankToDefault(driverLabel, "");
            this.hopIndex = hopIndex;
            this.maxHops = maxHops;
            this.allBotUserIds = allBotUserIds != null ? allBotUserIds : Collections.emptySet();
            this.startedAt = System.currentTimeMillis();
        }

        public String getRunId() {
            return runId;
        }

        public void emitStatus(String newStage, String text) {
            if (finished) return;
            this.stage = StrUtil.blankToDefault(newStage, "thinking");
            this.statusText = StrUtil.blankToDefault(text, "正在思考...");
            pushNow(true);
        }

        public synchronized void appendThinking(String delta) {
            if (finished || StrUtil.isEmpty(delta)) return;
            this.stage = "thinking";
            if (StrUtil.isBlank(this.statusText) || this.statusText.contains("准备")) {
                this.statusText = "正在深度思考...";
            }
            thinkingBuf.append(delta);
            if (thinkingBuf.length() > MAX_THINKING_CHARS) {
                thinkingBuf.delete(0, thinkingBuf.length() - MAX_THINKING_CHARS);
            }
            pushNow(false);
        }

        public synchronized void appendPreview(String delta) {
            if (finished || StrUtil.isEmpty(delta)) return;
            this.stage = "streaming";
            this.statusText = "正在生成回复...";
            previewBuf.append(delta);
            if (previewBuf.length() > MAX_PREVIEW_CHARS) {
                previewBuf.delete(0, previewBuf.length() - MAX_PREVIEW_CHARS);
            }
            pushNow(false);
        }

        public String startStep(String label) {
            if (finished) return "";
            String id = "s" + (steps.size() + 1);
            if (steps.size() >= MAX_STEPS) {
                steps.remove(0);
            }
            steps.add(new ProgressStep(id, StrUtil.sub(StrUtil.blankToDefault(label, "执行工具"), 0, 120), "running"));
            this.stage = "tool";
            this.statusText = StrUtil.sub(StrUtil.blankToDefault(label, "正在执行工具..."), 0, 64);
            pushNow(true);
            return id;
        }

        public void finishStep(String stepId, String updatedLabel, boolean ok) {
            if (finished) return;
            for (int i = steps.size() - 1; i >= 0; i--) {
                ProgressStep st = steps.get(i);
                if (StrUtil.isBlank(stepId) ? "running".equals(st.status) : stepId.equals(st.id)) {
                    if (StrUtil.isNotBlank(updatedLabel)) {
                        st.label = StrUtil.sub(updatedLabel, 0, 120);
                    }
                    st.status = ok ? "done" : "error";
                    break;
                }
            }
            this.stage = "thinking";
            this.statusText = "正在整合结果并继续思考...";
            pushNow(true);
        }

        public void finishLastRunningStep(boolean ok) {
            finishStep("", null, ok);
        }

        public void done() {
            if (finished) return;
            finished = true;
            this.stage = "done";
            this.statusText = "";
            pushNow(true);
        }

        private void pushNow(boolean force) {
            long now = System.currentTimeMillis();
            long prev = lastPushAt.get();
            if (!force && (now - prev) < MIN_PUSH_INTERVAL_MS) {
                return;
            }
            if (!force && !lastPushAt.compareAndSet(prev, now)) {
                return;
            }
            if (force) {
                lastPushAt.set(now);
            }
            try {
                JSONObject payload = new JSONObject();
                payload.put("runId", runId);
                payload.put("botUserId", botUserId);
                payload.put("botName", botName);
                payload.put("model", modelLabel);
                payload.put("driver", driverLabel);
                payload.put("stage", stage);
                payload.put("statusText", statusText);
                payload.put("startedAt", startedAt);
                payload.put("elapsedMs", Math.max(0L, now - startedAt));
                if (hopIndex > 0 && maxHops > 0) {
                    payload.put("hopIndex", hopIndex);
                    payload.put("maxHops", maxHops);
                }
                if (!"done".equals(stage)) {
                    synchronized (this) {
                        if (thinkingBuf.length() > 0) {
                            payload.put("thinking", thinkingBuf.toString());
                        }
                        if (previewBuf.length() > 0) {
                            payload.put("preview", previewBuf.toString());
                        }
                    }
                    if (!steps.isEmpty()) {
                        JSONArray arr = new JSONArray();
                        for (ProgressStep st : steps) {
                            arr.add(new JSONObject()
                                .fluentPut("id", st.id)
                                .fluentPut("label", st.label)
                                .fluentPut("status", st.status));
                        }
                        payload.put("steps", arr);
                    }
                }
                String json = payload.toJSONString();
                if (isGroup) {
                    platformPort.pushGroupAiProgress(groupId, botUserId, botName, json, allBotUserIds);
                } else {
                    platformPort.pushPrivateAiProgress(botUserId, recvUserId, json);
                }
            } catch (Exception e) {
                log.debug("推送 AI 实时思考进度异常: {}", e.getMessage());
            }
        }
    }

    public Tracker startGroupTracker(
        Long groupId,
        Long botUserId,
        String botName,
        String modelLabel,
        String driverLabel,
        int hopIndex,
        int maxHops,
        Set<Long> allBotUserIds
    ) {
        Tracker t = new Tracker(true, groupId, null, botUserId, botName, modelLabel, driverLabel, hopIndex, maxHops, allBotUserIds);
        t.emitStatus("preparing", hopIndex > 0
            ? String.format("接力第 %d/%d 跳 · 正在读取群公共上下文...", hopIndex, maxHops)
            : "正在读取群公共上下文...");
        return t;
    }

    public Tracker startPrivateTracker(
        Long recvUserId,
        Long botUserId,
        String botName,
        String modelLabel,
        String driverLabel
    ) {
        Tracker t = new Tracker(false, null, recvUserId, botUserId, botName, modelLabel, driverLabel, 0, 0, Collections.emptySet());
        t.emitStatus("preparing", "正在整理上下文并连接模型...");
        return t;
    }
}
