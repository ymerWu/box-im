package com.bx.implatform.ai.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.bx.implatform.ai.entity.AiConfig;
import com.bx.implatform.ai.entity.AiGroupWorkspace;
import com.bx.implatform.ai.entity.AiProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

/**
 * 与本机 DeepSeek Harness Bridge (boxim-dsh-bridge) 通信的客户端。
 * 地址与 Token 均可在 IM 端「设置 → AI 助手配置」动态调整，实时生效。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiHarnessBridgeClient {

    private final AiWorkspaceService workspaceService;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(8))
        .build();

    private String resolveBridgeUrl() {
        AiConfig cfg = workspaceService.getRawConfig();
        String url = StrUtil.blankToDefault(cfg.getHarnessBridgeUrl(), "http://127.0.0.1:8899").trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private String resolveBridgeToken() {
        AiConfig cfg = workspaceService.getRawConfig();
        if (StrUtil.isNotBlank(cfg.getHarnessBridgeToken())) {
            return cfg.getHarnessBridgeToken().trim();
        }
        String env = System.getenv("DSH_BRIDGE_TOKEN");
        if (StrUtil.isNotBlank(env)) {
            return env.trim();
        }
        // 自动读取服务器受保护的 bridge.env（仅本机部署兜底，不暴露给前端）
        try {
            Path p = Path.of("/etc/boxim-dsh-bridge/bridge.env");
            if (Files.isReadable(p)) {
                for (String line : Files.readAllLines(p)) {
                    if (line.startsWith("BRIDGE_TOKEN=")) {
                        return line.substring("BRIDGE_TOKEN=".length()).trim();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    public JSONObject checkHealth() {
        String url = resolveBridgeUrl() + "/health";
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(6))
                .GET()
                .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JSONObject obj = JSON.parseObject(resp.body());
                obj.put("bridgeUrl", resolveBridgeUrl());
                return obj;
            }
            return new JSONObject()
                .fluentPut("ok", false)
                .fluentPut("bridgeUrl", resolveBridgeUrl())
                .fluentPut("error", "HTTP " + resp.statusCode());
        } catch (Exception e) {
            return new JSONObject()
                .fluentPut("ok", false)
                .fluentPut("bridgeUrl", resolveBridgeUrl())
                .fluentPut("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    public JSONObject runWorkspaceTurn(
        Long groupId,
        AiGroupWorkspace ws,
        AiProvider provider,
        String prompt,
        JSONArray peerBotsJson,
        JSONArray encodedImages,
        int timeoutSec
    ) {
        String url = resolveBridgeUrl() + "/api/workspace/run";
        int maxTok = ws.getContextMaxTokens() != null && ws.getContextMaxTokens() > 0 ? ws.getContextMaxTokens() : 1000000;
        int trigTok = ws.getCompactTriggerTokens() != null && ws.getCompactTriggerTokens() > 0 ? ws.getCompactTriggerTokens() : 800000;
        int targTok = ws.getCompactTargetTokens() != null && ws.getCompactTargetTokens() > 0 ? ws.getCompactTargetTokens() : 400000;
        double thresholdRatio = Math.max(0.25, Math.min(0.92, (double) trigTok / maxTok));
        double retainRatio = Math.max(0.10, Math.min(thresholdRatio - 0.05, (double) targTok / maxTok));

        JSONObject body = new JSONObject();
        body.put("groupId", groupId);
        body.put("sessionId", "boxim_g_" + groupId + "_" + System.currentTimeMillis());
        body.put("providerCode", provider.getCode());
        body.put("providerName", provider.getName());
        body.put("baseUrl", provider.getBaseUrl());
        body.put("apiKey", StrUtil.blankToDefault(provider.getApiKey(), ""));
        body.put("model", provider.getModel());
        body.put("thinkingEffort", AiWorkspaceService.normalizeThinkingEffort(provider.getThinkingEffort()));
        body.put("contextLimit", provider.getContextLimit() != null ? provider.getContextLimit() : 1000000);
        body.put("allowTerminal", !Boolean.FALSE.equals(ws.getAllowTerminal()));
        body.put("workspaceRules", StrUtil.blankToDefault(ws.getWorkspaceRules(), ""));
        body.put("compactThresholdRatio", thresholdRatio);
        body.put("compactRetainRatio", retainRatio);
        body.put("timeoutSec", Math.max(30, Math.min(240, timeoutSec)));
        body.put("peerBots", peerBotsJson != null ? peerBotsJson : new JSONArray());
        body.put("prompt", prompt);
        if (encodedImages != null && !encodedImages.isEmpty()) {
            body.put("images", encodedImages);
        }

        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(45, timeoutSec + 15)))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toJSONString()));
            String token = resolveBridgeToken();
            if (StrUtil.isNotBlank(token)) {
                rb.header("X-Bridge-Token", token);
            }
            HttpResponse<String> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                return JSON.parseObject(resp.body());
            }
            return new JSONObject()
                .fluentPut("ok", false)
                .fluentPut("error", "Harness Bridge 返回 HTTP " + resp.statusCode() + ": " + StrUtil.sub(resp.body(), 0, 260));
        } catch (Exception e) {
            log.error("调用 DeepSeek Harness Bridge 失败 groupId={}: {}", groupId, e.getMessage());
            return new JSONObject()
                .fluentPut("ok", false)
                .fluentPut("error", "无法连接 Harness 驱动服务（" + resolveBridgeUrl() + "）：" + e.getMessage());
        }
    }

    public JSONObject syncFileToWorkspace(Long groupId, String fileName, byte[] data) {
        if (data == null || data.length == 0 || data.length > 15 * 1024 * 1024) {
            return new JSONObject().fluentPut("ok", false).fluentPut("error", "文件为空或超过 15MB 同步上限");
        }
        String url = resolveBridgeUrl() + "/api/workspace/sync-file";
        JSONObject body = new JSONObject();
        body.put("groupId", groupId);
        body.put("fileName", fileName);
        body.put("contentBase64", Base64.getEncoder().encodeToString(data));
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toJSONString()));
            String token = resolveBridgeToken();
            if (StrUtil.isNotBlank(token)) rb.header("X-Bridge-Token", token);
            HttpResponse<String> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() >= 200 && resp.statusCode() < 300
                ? JSON.parseObject(resp.body())
                : new JSONObject().fluentPut("ok", false).fluentPut("error", "HTTP " + resp.statusCode());
        } catch (Exception e) {
            log.warn("同步群文件至 Harness 工作区失败 groupId={}, file={}: {}", groupId, fileName, e.getMessage());
            return new JSONObject().fluentPut("ok", false).fluentPut("error", e.getMessage());
        }
    }

    public JSONObject listWorkspaceFiles(Long groupId) {
        String url = resolveBridgeUrl() + "/api/workspace/" + groupId + "/files";
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .GET();
            String token = resolveBridgeToken();
            if (StrUtil.isNotBlank(token)) rb.header("X-Bridge-Token", token);
            HttpResponse<String> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                return JSON.parseObject(resp.body());
            }
        } catch (Exception e) {
            log.warn("列取群工作区文件失败 groupId={}: {}", groupId, e.getMessage());
        }
        return new JSONObject()
            .fluentPut("ok", false)
            .fluentPut("workspaceFiles", List.of())
            .fluentPut("sandboxFiles", List.of());
    }

    public boolean abortGroupRun(Long groupId) {
        return postEmpty("/api/workspace/" + groupId + "/abort");
    }

    public boolean resetWorkspaceSession(Long groupId) {
        return postEmpty("/api/workspace/" + groupId + "/reset");
    }

    private boolean postEmpty(String path) {
        String url = resolveBridgeUrl() + path;
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"));
            String token = resolveBridgeToken();
            if (StrUtil.isNotBlank(token)) rb.header("X-Bridge-Token", token);
            HttpResponse<String> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() >= 200 && resp.statusCode() < 300;
        } catch (Exception e) {
            return false;
        }
    }
}
