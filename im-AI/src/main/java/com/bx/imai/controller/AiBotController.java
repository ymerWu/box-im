package com.bx.imai.controller;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.bx.imai.dto.*;
import com.bx.imai.entity.AiGroupWorkspace;
import com.bx.imai.entity.AiKnowledge;
import com.bx.imai.entity.AiTask;
import com.bx.imai.port.*;
import com.bx.imai.service.*;
import com.bx.imai.vo.AiBotVO;
import com.bx.imai.vo.AiConfigTestVO;
import com.bx.imai.vo.AiConfigVO;
import com.bx.imai.vo.AiProviderVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Tag(name = "AI 群聊助手")
@RestController
@RequestMapping("/ai")
@RequiredArgsConstructor
public class AiBotController {

    private static final Pattern SERVICE_ID_GROUP_PATTERN = Pattern.compile("^g(\\d+)_");
    private static final Set<String> LOOPBACK_ADDRS = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

    private final AiPlatformPort platformPort;
    private final AiWorkspaceService workspaceService;
    private final AiLlmClient llmClient;
    private final AiHarnessBridgeClient harnessBridgeClient;
    private final AiSharedContextService sharedContextService;
    private final AiGroupOrchestrator groupOrchestrator;

    // ==================== 全局通用参数 ====================

    @GetMapping("/config")
    @Operation(summary = "获取 AI 全局配置")
    public AiApiResult<AiConfigVO> getConfig() {
        return AiApiResult.success(workspaceService.getPublicConfig());
    }

    @PutMapping("/config")
    @Operation(summary = "更新 AI 全局通用配置（驱动、上下文条数、建群自动入群、模式）")
    public AiApiResult<AiConfigVO> updateConfig(@RequestBody AiConfigUpdateDTO dto) {
        workspaceService.requireAdmin();
        return AiApiResult.success(workspaceService.updateConfig(dto));
    }

    @PostMapping("/config/test")
    @Operation(summary = "测试默认大模型连通性")
    public AiApiResult<AiConfigTestVO> testConfig(@RequestBody(required = false) AiConfigUpdateDTO dto) {
        workspaceService.requireAdmin();
        return AiApiResult.success(llmClient.testConnection(dto));
    }

    @GetMapping("/harness/health")
    @Operation(summary = "检测 DeepSeek Harness 驱动服务健康状态")
    public AiApiResult<JSONObject> checkHarnessHealth() {
        return AiApiResult.success(harnessBridgeClient.checkHealth());
    }

    // ==================== 群工作区、HTML 沙盒与公共上下文（80w->40w） ====================

    @GetMapping("/group/{groupId}/workspace")
    @Operation(summary = "获取群工作区配置、公共上下文水位及沙盒 HTML 产物列表")
    public AiApiResult<Map<String, Object>> getGroupWorkspace(@PathVariable Long groupId) {
        PlatformSession session = platformPort.getCurrentSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
        AiGroupWorkspace ws = sharedContextService.getOrCreateWorkspace(groupId);
        JSONObject files = harnessBridgeClient.listWorkspaceFiles(groupId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("workspace", ws);
        data.put("workspaceFiles", files.getJSONArray("workspaceFiles"));
        data.put("sandboxFiles", files.getJSONArray("sandboxFiles"));
        data.put("services", files.getJSONArray("services"));
        data.put("stoppedServices", files.getJSONArray("stoppedServices"));
        data.put("warmWorker", files.getJSONObject("warmWorker"));
        return AiApiResult.success(data);
    }

    // ==================== 全局与单群沙盒空间及动态服务管控台 ====================

    @GetMapping("/sandbox/overview")
    @Operation(summary = "获取全服务器沙盒资源水位、运行中动态服务、已休眠服务、常驻热进程及各群空间清单（仅管理员）")
    public AiApiResult<JSONObject> getSandboxOverview() {
        workspaceService.requireAdmin();
        JSONObject overview = harnessBridgeClient.getSandboxOverview();
        if (Boolean.TRUE.equals(overview.getBoolean("ok"))) {
            enrichGroupMeta(overview.getJSONArray("spaces"));
            enrichGroupMeta(overview.getJSONArray("services"));
            enrichGroupMeta(overview.getJSONArray("stoppedServices"));
            enrichGroupMeta(overview.getJSONArray("warmWorkers"));
            enrichGroupMeta(overview.getJSONArray("recentStopped"));
        }
        return AiApiResult.success(overview);
    }

    @PutMapping("/sandbox/policy")
    @Operation(summary = "更新全局动态沙盒服务并发上限、空闲自动休眠时间与内存红线策略（仅管理员）")
    public AiApiResult<JSONObject> updateSandboxPolicy(@RequestBody JSONObject policy) {
        workspaceService.requireAdmin();
        return AiApiResult.success(harnessBridgeClient.updateSandboxPolicy(policy));
    }

    @PostMapping("/sandbox/stop-all")
    @Operation(summary = "全局紧急刹车：一键停止全部动态沙盒服务并释放全部常驻热进程（仅管理员）")
    public AiApiResult<JSONObject> stopAllSandboxRuntimes() {
        workspaceService.requireAdmin();
        return AiApiResult.success(harnessBridgeClient.stopAllSandboxRuntimes());
    }

    @PostMapping("/sandbox/services/{serviceId}/stop")
    @Operation(summary = "停止指定动态沙盒服务并回收端口与进程组（管理员全服 / 普通成员仅限本群）")
    public AiApiResult<JSONObject> stopSandboxService(@PathVariable String serviceId) {
        checkAdminOrServiceGroupMember(serviceId);
        return AiApiResult.success(harnessBridgeClient.stopSandboxService(serviceId));
    }

    @PostMapping("/sandbox/services/{serviceId}/restart")
    @Operation(summary = "一键重新启动已休眠或已停止的动态沙盒服务（管理员全服 / 普通成员仅限本群）")
    public AiApiResult<JSONObject> restartSandboxService(@PathVariable String serviceId) {
        PlatformSession session = platformPort.getCurrentSession();
        Long gid = checkAdminOrServiceGroupMember(serviceId);
        JSONObject res = harnessBridgeClient.restartSandboxService(serviceId);
        if (Boolean.TRUE.equals(res.getBoolean("ok")) && gid != null && platformPort.isUserInGroup(gid, session.getUserId())) {
            JSONObject svc = res.getJSONObject("service");
            String name = svc != null ? svc.getString("name") : serviceId;
            String url = svc != null ? svc.getString("previewUrl") : "";
            workspaceService.sendGroupSystemTip(gid, session.getUserId(),
                String.format("▶️ %s 重新启动了本群动态服务「%s」%s",
                    session.getNickName(), name, url != null && !url.isEmpty() ? "：" + url : ""));
        }
        return AiApiResult.success(res);
    }

    @DeleteMapping("/sandbox/services/{serviceId}")
    @Operation(summary = "从历史记录中移除已停止动态服务条目（管理员全服 / 普通成员仅限本群）")
    public AiApiResult<JSONObject> deleteSandboxServiceCatalog(@PathVariable String serviceId) {
        checkAdminOrServiceGroupMember(serviceId);
        return AiApiResult.success(harnessBridgeClient.deleteSandboxServiceCatalog(serviceId));
    }

    @GetMapping("/sandbox/services/{serviceId}/logs")
    @Operation(summary = "查看指定运行中动态沙盒服务的实时输出日志（管理员全服 / 普通成员仅限本群）")
    public AiApiResult<JSONObject> getSandboxServiceLogs(@PathVariable String serviceId) {
        checkAdminOrServiceGroupMember(serviceId);
        return AiApiResult.success(harnessBridgeClient.getSandboxServiceLogs(serviceId));
    }

    @PostMapping("/sandbox/groups/{groupId}/stop-all")
    @Operation(summary = "停止指定群的全部动态沙盒服务并释放该群热进程（管理员全服 / 普通成员仅限本群）")
    public AiApiResult<JSONObject> stopGroupSandboxRuntime(@PathVariable Long groupId) {
        PlatformSession session = platformPort.getCurrentSession();
        checkAdminOrGroupMember(groupId);
        JSONObject res = harnessBridgeClient.stopGroupSandboxRuntime(groupId);
        if (Boolean.TRUE.equals(res.getBoolean("ok")) && platformPort.isUserInGroup(groupId, session.getUserId())) {
            int cnt = res.getIntValue("stoppedServices");
            boolean rel = Boolean.TRUE.equals(res.getBoolean("releasedWorker"));
            if (cnt > 0 || rel) {
                workspaceService.sendGroupSystemTip(groupId, session.getUserId(),
                    String.format("🛑 %s 已在管控台释放本群沙盒运行环境（停止 %d 个动态服务%s）",
                        session.getNickName(), cnt, rel ? "，释放热进程" : ""));
            }
        }
        return AiApiResult.success(res);
    }

    @DeleteMapping("/sandbox/groups/{groupId}/sandbox-file")
    @Operation(summary = "删除指定群的单个 HTML 沙盒文件并立即下线外链（管理员全服 / 普通成员仅限本群）")
    public AiApiResult<JSONObject> deleteGroupSandboxFile(
        @PathVariable Long groupId,
        @RequestParam String path
    ) {
        checkAdminOrGroupMember(groupId);
        return AiApiResult.success(harnessBridgeClient.deleteGroupSandboxFile(groupId, path));
    }

    @PostMapping("/sandbox/groups/{groupId}/clear-sandbox")
    @Operation(summary = "下线并清空指定群的全部 HTML 沙盒预览文件（管理员全服 / 普通成员仅限本群）")
    public AiApiResult<JSONObject> clearGroupSandboxHtml(@PathVariable Long groupId) {
        checkAdminOrGroupMember(groupId);
        return AiApiResult.success(harnessBridgeClient.clearGroupSandboxHtml(groupId));
    }

    @PostMapping("/sandbox/groups/{groupId}/purge")
    @Operation(summary = "彻底清空废弃群的工作区、HTML 沙盒、热进程、动态服务及公共上下文（仅管理员）")
    public AiApiResult<JSONObject> purgeGroupSandboxSpace(@PathVariable Long groupId) {
        workspaceService.requireAdmin();
        JSONObject res = harnessBridgeClient.purgeGroupSandboxSpace(groupId);
        sharedContextService.resetSharedContext(groupId);
        return AiApiResult.success(res);
    }

    // ==================== 管理员专属系统管理控制台 ====================

    @GetMapping("/admin/overview")
    @Operation(summary = "获取全站注册用户、在线人数、群聊与消息总览统计（仅管理员）")
    public AiApiResult<PlatformAdminOverview> getAdminOverview() {
        return AiApiResult.success(workspaceService.getAdminOverview());
    }

    @GetMapping("/admin/users")
    @Operation(summary = "获取注册用户列表（含在线状态、角色与封禁态，支持用户名/昵称筛选，仅管理员）")
    public AiApiResult<List<PlatformAdminUser>> listAdminUsers(
        @RequestParam(required = false, defaultValue = "") String keyword
    ) {
        return AiApiResult.success(workspaceService.listAdminUsers(keyword));
    }

    @PutMapping("/admin/users/{userId}/admin")
    @Operation(summary = "授予或取消指定用户的系统管理员权限（仅管理员）")
    public AiApiResult<Set<Long>> setAdminUserRole(
        @PathVariable Long userId,
        @RequestBody JSONObject body
    ) {
        boolean makeAdmin = body != null && Boolean.TRUE.equals(body.getBoolean("isAdmin"));
        return AiApiResult.success(workspaceService.setUserAdminRole(userId, makeAdmin));
    }

    @PutMapping("/admin/users/{userId}/ban")
    @Operation(summary = "封禁或解封指定用户账号（封禁时自动强制踢下线，仅管理员）")
    public AiApiResult<Void> setAdminUserBan(
        @PathVariable Long userId,
        @RequestBody JSONObject body
    ) {
        boolean banned = body != null && Boolean.TRUE.equals(body.getBoolean("banned"));
        String reason = body != null ? body.getString("reason") : "";
        workspaceService.setUserBannedByAdmin(userId, banned, reason);
        return AiApiResult.success();
    }

    @GetMapping("/admin/groups")
    @Operation(summary = "获取全站群聊总览列表（含群主、人类/AI成员数、消息数与状态，仅管理员）")
    public AiApiResult<List<PlatformAdminGroup>> listAdminGroups() {
        return AiApiResult.success(workspaceService.listAdminGroups());
    }

    // ==================== 本机 Bridge 受保护内部事件回调 ====================

    @PostMapping("/internal/sandbox-event")
    @Operation(summary = "本机 dsh-bridge 自动休眠/回收事件内部回调（仅限 127.0.0.1 + X-Bridge-Token）")
    public AiApiResult<Map<String, Object>> handleInternalSandboxEvent(
        HttpServletRequest request,
        @RequestHeader(value = "X-Bridge-Token", required = false) String bridgeToken,
        @RequestBody JSONObject body
    ) {
        String remoteAddr = request != null ? request.getRemoteAddr() : "";
        if (!LOOPBACK_ADDRS.contains(remoteAddr)) {
            throw new AiHostException(403, "仅允许本机回环访问内部回调接口");
        }
        if (!harnessBridgeClient.verifyInternalBridgeToken(bridgeToken)) {
            throw new AiHostException(403, "内部回调凭证校验失败");
        }
        String event = body != null ? body.getString("event") : "";
        Long groupId = body != null ? body.getLong("groupId") : null;
        if ("auto_sleep".equals(event) && groupId != null && groupId > 0) {
            PlatformGroup group = platformPort.findGroupById(groupId);
            if (group != null && !Boolean.TRUE.equals(group.getDissolve())) {
                String svcName = body.getString("serviceName");
                String reason = body.getString("reason");
                String tip = String.format(
                    "⏸️ 本群动态服务「%s」已自动休眠释放内存（原因：%s）；如需继续使用，可在群右上角「AI 协同 → 工作区 & 沙盒」一键重新启动。",
                    svcName != null ? svcName : "未命名服务",
                    reason != null && !reason.isEmpty() ? reason : "空闲超时"
                );
                workspaceService.sendGroupSystemTip(groupId, 0L, tip);
                return AiApiResult.success(Map.of("notified", true, "groupId", groupId));
            }
        }
        return AiApiResult.success(Map.of("notified", false));
    }

    private void checkAdminOrGroupMember(Long groupId) {
        if (workspaceService.isCurrentUserAdmin()) {
            return;
        }
        PlatformSession session = platformPort.getCurrentSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
    }

    private Long checkAdminOrServiceGroupMember(String serviceId) {
        Long gid = extractGroupIdFromServiceId(serviceId);
        if (workspaceService.isCurrentUserAdmin()) {
            return gid;
        }
        if (gid == null) {
            throw new AiHostException(403, "仅系统管理员可操作该动态服务");
        }
        PlatformSession session = platformPort.getCurrentSession();
        workspaceService.checkUserInGroup(gid, session.getUserId());
        return gid;
    }

    private Long extractGroupIdFromServiceId(String serviceId) {
        if (serviceId == null) return null;
        Matcher m = SERVICE_ID_GROUP_PATTERN.matcher(serviceId.trim());
        if (m.find()) {
            try {
                return Long.parseLong(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private void enrichGroupMeta(JSONArray arr) {
        if (arr == null || arr.isEmpty()) return;
        for (int i = 0; i < arr.size(); i++) {
            JSONObject obj = arr.getJSONObject(i);
            if (obj == null) continue;
            Long gid = obj.getLong("groupId");
            if (gid == null) continue;
            PlatformGroup g = platformPort.findGroupById(gid);
            if (g != null) {
                obj.put("groupName", g.getName());
                obj.put("groupDissolved", Boolean.TRUE.equals(g.getDissolve()));
            } else {
                obj.put("groupName", "未知/已删除群 #" + gid);
                obj.put("groupDissolved", true);
            }
        }
    }

    @PutMapping("/group/{groupId}/workspace")
    @Operation(summary = "更新群工作区驱动、80w->40w 压缩阈值、沙盒权限与多 AI 防循环规则")
    public AiApiResult<AiGroupWorkspace> updateGroupWorkspace(
        @PathVariable Long groupId,
        @RequestBody AiGroupWorkspaceDTO dto
    ) {
        PlatformSession session = platformPort.getCurrentSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
        return AiApiResult.success(sharedContextService.updateWorkspace(groupId, dto));
    }

    @GetMapping("/group/{groupId}/shared-context")
    @Operation(summary = "透明查看本群公共上下文（所有人类与AI共享）")
    public AiApiResult<Map<String, Object>> getGroupSharedContext(
        @PathVariable Long groupId,
        @RequestParam(required = false, defaultValue = "false") boolean includeArchived,
        @RequestParam(required = false, defaultValue = "80") int limit
    ) {
        PlatformSession session = platformPort.getCurrentSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
        return AiApiResult.success(sharedContextService.getSharedContextPanelData(groupId, includeArchived, limit));
    }

    @PostMapping("/group/{groupId}/shared-context/compact")
    @Operation(summary = "手动触发本群公共上下文压缩")
    public AiApiResult<AiSharedContextService.CompactionResult> compactGroupSharedContext(@PathVariable Long groupId) {
        PlatformSession session = platformPort.getCurrentSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
        AiSharedContextService.CompactionResult res = sharedContextService.compactIfNeeded(groupId, true);
        if (res.isCompacted()) {
            workspaceService.sendGroupSystemTip(groupId, session.getUserId(),
                "🗜️ " + session.getNickName() + " 手动压缩了本群公共上下文：" + res.getMessage());
        }
        return AiApiResult.success(res);
    }

    @PostMapping("/group/{groupId}/shared-context/reset")
    @Operation(summary = "重置本群公共上下文与 Harness 会话")
    public AiApiResult<Void> resetGroupSharedContext(@PathVariable Long groupId) {
        PlatformSession session = platformPort.getCurrentSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
        sharedContextService.resetSharedContext(groupId);
        workspaceService.sendGroupSystemTip(groupId, session.getUserId(),
            "🧹 " + session.getNickName() + " 已清空重置本群公共上下文");
        return AiApiResult.success();
    }

    @PostMapping("/group/{groupId}/stop")
    @Operation(summary = "人工中止当前群正在进行的 AI 协作与 Harness 任务")
    public AiApiResult<Void> stopGroupAiRun(@PathVariable Long groupId) {
        PlatformSession session = platformPort.getCurrentSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
        groupOrchestrator.requestAbortGroup(groupId, session.getUserId(), session.getNickName());
        return AiApiResult.success();
    }

    // ==================== 独立大模型服务商管理 ====================

    @GetMapping("/providers")
    @Operation(summary = "获取全部大模型服务商独立配置列表")
    public AiApiResult<List<AiProviderVO>> listProviders() {
        return AiApiResult.success(workspaceService.listProviders());
    }

    @PostMapping("/providers")
    @Operation(summary = "新增自定义大模型服务商并自动生成专属直连 AI（仅管理员）")
    public AiApiResult<AiProviderVO> createProvider(@RequestBody AiProviderSaveDTO dto) {
        workspaceService.requireAdmin();
        return AiApiResult.success(workspaceService.createProvider(dto));
    }

    @PutMapping("/providers/{id}")
    @Operation(summary = "更新指定服务商配置（启用后自动激活专属直连 AI 进群，仅管理员）")
    public AiApiResult<AiProviderVO> updateProvider(@PathVariable Long id, @RequestBody AiProviderSaveDTO dto) {
        workspaceService.requireAdmin();
        return AiApiResult.success(workspaceService.updateProvider(id, dto));
    }

    @DeleteMapping("/providers/{id}")
    @Operation(summary = "删除自定义服务商（仅管理员）")
    public AiApiResult<Void> deleteProvider(@PathVariable Long id) {
        workspaceService.requireAdmin();
        workspaceService.deleteProvider(id);
        return AiApiResult.success();
    }

    @PostMapping("/providers/{id}/test")
    @Operation(summary = "独立测试指定服务商真实 API 连通性并记录结果（仅管理员）")
    public AiApiResult<AiConfigTestVO> testProvider(@PathVariable Long id, @RequestBody(required = false) AiProviderSaveDTO dto) {
        workspaceService.requireAdmin();
        return AiApiResult.success(llmClient.testProviderConnection(id, dto));
    }

    // ==================== AI 机器人与群管理 ====================

    @GetMapping("/bots")
    @Operation(summary = "获取全部 AI 机器人（含协作角色与各服务商直连 AI）")
    public AiApiResult<List<AiBotVO>> listBots(@RequestParam(required = false) Long groupId) {
        return AiApiResult.success(workspaceService.listBots(groupId));
    }

    @PutMapping("/bots/{id}")
    @Operation(summary = "编辑指定 AI 机器人配置、绑定服务商与系统提示词（仅管理员）")
    public AiApiResult<AiBotVO> updateBot(@PathVariable Long id, @RequestBody AiBotUpdateDTO dto) {
        workspaceService.requireAdmin();
        return AiApiResult.success(workspaceService.updateBot(id, dto));
    }

    @PostMapping("/group/toggle-bot")
    @Operation(summary = "一键邀请或移出群内指定 AI")
    public AiApiResult<List<AiBotVO>> toggleGroupBot(@Valid @RequestBody AiGroupBotToggleDTO dto) {
        return AiApiResult.success(workspaceService.toggleGroupBot(dto));
    }

    @PostMapping("/group/{groupId}/join-all-bots")
    @Operation(summary = "一键将全部启用的 AI（含直连模型与协作角色）拉入群聊")
    public AiApiResult<List<AiBotVO>> joinAllBots(@PathVariable Long groupId) {
        return AiApiResult.success(workspaceService.joinAllEnabledBots(groupId));
    }

    @PostMapping("/bots/{botId}/start-chat")
    @Operation(summary = "一键开启与指定 AI（直连大模型或协作角色）的 1 对 1 私聊")
    public AiApiResult<PlatformFriend> startPrivateChat(@PathVariable Long botId) {
        return AiApiResult.success(workspaceService.startPrivateChatWithBot(botId));
    }

    @PostMapping("/private/{botUserId}/reset")
    @Operation(summary = "清空与指定 AI 私聊的当前上下文，开启新对话")
    public AiApiResult<Void> resetPrivateContext(@PathVariable Long botUserId) {
        workspaceService.resetPrivateContext(botUserId);
        return AiApiResult.success();
    }

    // ==================== 群待办与知识库 ====================

    @GetMapping("/group/{groupId}/tasks")
    @Operation(summary = "获取群待办任务看板")
    public AiApiResult<List<AiTask>> listGroupTasks(
        @PathVariable Long groupId,
        @RequestParam(required = false, defaultValue = "all") String status
    ) {
        PlatformSession session = platformPort.getCurrentSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
        return AiApiResult.success(workspaceService.listGroupTasks(groupId, status));
    }

    @PostMapping("/group/{groupId}/tasks")
    @Operation(summary = "新建群待办任务")
    public AiApiResult<AiTask> createGroupTask(@PathVariable Long groupId, @RequestBody AiTaskDTO dto) {
        PlatformSession session = platformPort.getCurrentSession();
        workspaceService.checkUserInGroup(groupId, session.getUserId());
        return AiApiResult.success(workspaceService.createTask(groupId, dto, session.getNickName(), false, null));
    }

    @PutMapping("/tasks/{id}")
    @Operation(summary = "更新群待办任务")
    public AiApiResult<AiTask> updateTask(@PathVariable Long id, @RequestBody AiTaskDTO dto) {
        return AiApiResult.success(workspaceService.updateTask(id, dto));
    }

    @DeleteMapping("/tasks/{id}")
    @Operation(summary = "删除群待办任务")
    public AiApiResult<Void> deleteTask(@PathVariable Long id) {
        workspaceService.deleteTask(id);
        return AiApiResult.success();
    }

    @GetMapping("/knowledge")
    @Operation(summary = "获取知识库列表")
    public AiApiResult<List<AiKnowledge>> listKnowledge(@RequestParam(required = false) Long groupId) {
        if (groupId != null && groupId > 0) {
            PlatformSession session = platformPort.getCurrentSession();
            workspaceService.checkUserInGroup(groupId, session.getUserId());
        }
        return AiApiResult.success(workspaceService.listKnowledge(groupId));
    }

    @PostMapping("/knowledge")
    @Operation(summary = "新增知识库条目（全局知识库仅管理员，群知识库本群成员可用）")
    public AiApiResult<AiKnowledge> addKnowledge(@RequestBody AiKnowledgeDTO dto) {
        PlatformSession session = platformPort.getCurrentSession();
        if (dto.getGroupId() != null && dto.getGroupId() > 0) {
            if (!workspaceService.isCurrentUserAdmin()) {
                workspaceService.checkUserInGroup(dto.getGroupId(), session.getUserId());
            }
        } else {
            workspaceService.requireAdmin();
        }
        return AiApiResult.success(workspaceService.addKnowledge(dto, session.getNickName()));
    }

    @DeleteMapping("/knowledge/{id}")
    @Operation(summary = "删除知识库条目")
    public AiApiResult<Void> deleteKnowledge(@PathVariable Long id) {
        workspaceService.deleteKnowledge(id);
        return AiApiResult.success();
    }
}
