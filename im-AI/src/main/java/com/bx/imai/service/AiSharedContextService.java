package com.bx.imai.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bx.imai.dto.AiGroupWorkspaceDTO;
import com.bx.imai.entity.AiGroupWorkspace;
import com.bx.imai.entity.AiSharedContext;
import com.bx.imai.mapper.AiGroupWorkspaceMapper;
import com.bx.imai.mapper.AiSharedContextMapper;
import com.bx.imai.port.AiMsgTypes;
import com.bx.imai.port.AiPlatformPort;
import com.bx.imai.port.PlatformChatMessage;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 群组公共上下文单一真相源（所有人类与群内多个 AI 透明共享）：
 * - 实时归档群内讨论、附件（同时同步文件到 Harness 群工作区 files/）与所有 AI 发言/工具结果；
 * - 默认按 DeepSeek 100w 窗口设软上限：达到 80w Token 时自动分段滑动压缩至 40w（保留近期高保真明细 + 早期高密度结构化摘要），
 *   每群可在 IM 端自定义触发阈值与目标阈值；
 * - 异构模型访问公共上下文时自动按其 contextLimit 做安全投影（100w 模型直吃全量，小窗口模型读全部摘要 + 尾部热上下文），绝不爆窗。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiSharedContextService {

    private static final int MAX_CHUNK_TOKENS_FOR_SUMMARY = 60_000;

    private final AiGroupWorkspaceMapper groupWorkspaceMapper;
    private final AiSharedContextMapper sharedContextMapper;
    private final AiAttachmentService attachmentService;
    private final AiPlatformPort platformPort;
    private final AiHarnessBridgeClient harnessBridgeClient;

    @Lazy
    @Autowired
    private AiLlmClient llmClient;

    @Data
    @AllArgsConstructor
    public static class CompactionResult {
        private boolean compacted;
        private int tokensBefore;
        private int tokensAfter;
        private int archivedEntries;
        private String summaryPreview;
        private String message;
    }

    @Data
    @AllArgsConstructor
    public static class ProjectedContext {
        private String renderedText;
        private int activeTotalTokens;
        private int projectedTokens;
        private int triggerTokens;
        private int targetTokens;
        private int entryCount;
        private boolean truncatedForSmallModel;
    }

    // ==================== 群工作区配置管理 ====================

    public AiGroupWorkspace getOrCreateWorkspace(Long groupId) {
        AiGroupWorkspace ws = groupWorkspaceMapper.selectById(groupId);
        if (ws == null) {
            ws = new AiGroupWorkspace();
            ws.setGroupId(groupId);
            ws.setHarnessEnabled(true);
            ws.setAllowTerminal(true);
            ws.setAllowHtmlSandbox(true);
            ws.setContextMaxTokens(1_000_000);
            ws.setCompactTriggerTokens(800_000);
            ws.setCompactTargetTokens(400_000);
            ws.setCurrentTokens(0);
            ws.setCompactionCount(0);
            ws.setPeerCallEnabled(true);
            ws.setPeerCallMaxHops(3);
            ws.setPeerCallMaxSeconds(180);
            ws.setPeerCallWhitelist("");
            ws.setWorkspaceRules("");
            ws.setUpdatedTime(new Date());
            try {
                groupWorkspaceMapper.insert(ws);
            } catch (Exception e) {
                ws = groupWorkspaceMapper.selectById(groupId);
            }
        }
        return ws;
    }

    public AiGroupWorkspace updateWorkspace(Long groupId, AiGroupWorkspaceDTO dto) {
        AiGroupWorkspace ws = getOrCreateWorkspace(groupId);
        if (dto.getHarnessEnabled() != null) ws.setHarnessEnabled(dto.getHarnessEnabled());
        if (dto.getAllowTerminal() != null) ws.setAllowTerminal(dto.getAllowTerminal());
        if (dto.getAllowHtmlSandbox() != null) ws.setAllowHtmlSandbox(dto.getAllowHtmlSandbox());

        int maxTok = dto.getContextMaxTokens() != null
            ? Math.max(8_000, Math.min(1_000_000, dto.getContextMaxTokens()))
            : (ws.getContextMaxTokens() != null ? ws.getContextMaxTokens() : 1_000_000);
        int trigTok = dto.getCompactTriggerTokens() != null
            ? Math.max(1_000, Math.min(maxTok, dto.getCompactTriggerTokens()))
            : (ws.getCompactTriggerTokens() != null ? ws.getCompactTriggerTokens() : 800_000);
        int targTok = dto.getCompactTargetTokens() != null
            ? Math.max(400, Math.min(trigTok - 200, dto.getCompactTargetTokens()))
            : (ws.getCompactTargetTokens() != null ? ws.getCompactTargetTokens() : 400_000);
        if (targTok >= trigTok) {
            targTok = Math.max(400, trigTok / 2);
        }
        ws.setContextMaxTokens(maxTok);
        ws.setCompactTriggerTokens(trigTok);
        ws.setCompactTargetTokens(targTok);

        if (dto.getPeerCallEnabled() != null) ws.setPeerCallEnabled(dto.getPeerCallEnabled());
        if (dto.getPeerCallMaxHops() != null) ws.setPeerCallMaxHops(Math.max(1, Math.min(6, dto.getPeerCallMaxHops())));
        if (dto.getPeerCallMaxSeconds() != null) ws.setPeerCallMaxSeconds(Math.max(30, Math.min(600, dto.getPeerCallMaxSeconds())));
        if (dto.getPeerCallWhitelist() != null) ws.setPeerCallWhitelist(dto.getPeerCallWhitelist().trim());
        if (dto.getWorkspaceRules() != null) ws.setWorkspaceRules(dto.getWorkspaceRules().trim());
        ws.setUpdatedTime(new Date());
        groupWorkspaceMapper.updateById(ws);
        return ws;
    }

    // ==================== 公共上下文实时归档 ====================

    public int estimateTokens(String text) {
        if (StrUtil.isBlank(text)) {
            return 0;
        }
        int cjk = 0;
        int ascii = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 0x2E80 && ch <= 0x9FFF) {
                cjk++;
            } else {
                ascii++;
            }
        }
        return Math.max(1, (int) Math.ceil(cjk * 0.85 + ascii * 0.28));
    }

    /**
     * 将群聊消息实时同步进群公共上下文，并在收到文件附件时自动把原文件同步写入 Harness 群工作区 files/ 目录
     */
    public void recordGroupMessage(PlatformChatMessage msg, boolean isAiSpeaker, String botCode) {
        if (msg == null || msg.getGroupId() == null) {
            return;
        }
        // 幂等去重（同一条消息不重复入公共上下文）
        if (msg.getId() != null) {
            LambdaQueryWrapper<AiSharedContext> dup = Wrappers.lambdaQuery();
            dup.eq(AiSharedContext::getGroupId, msg.getGroupId())
                .eq(AiSharedContext::getSourceMsgId, msg.getId())
                .last("limit 1");
            if (sharedContextMapper.selectCount(dup) > 0) {
                return;
            }
        }

        String speakerName = StrUtil.blankToDefault(msg.getSendNickName(), isAiSpeaker ? "AI助手" : "群成员");
        String speakerType = isAiSpeaker ? "ai" : "human";

        if (Integer.valueOf(AiMsgTypes.FILE).equals(msg.getType())) {
            AiAttachmentService.FileAttachment fa = attachmentService.extractFileAttachment(msg.getContent());
            String workspaceRel = syncMinioFileToHarnessWorkspace(msg.getGroupId(), msg.getContent(), fa.getName());
            StringBuilder sb = new StringBuilder();
            sb.append("上传文件《").append(fa.getName()).append("》（").append(attachmentService.formatFileSize(fa.getSize())).append("）");
            if (StrUtil.isNotBlank(workspaceRel)) {
                sb.append("，已同步至群工作区路径 `").append(workspaceRel).append("`");
            }
            if (fa.isParsed() && StrUtil.isNotBlank(fa.getExtractedText())) {
                sb.append("\n--- 附件正文摘录 ---\n").append(StrUtil.sub(fa.getExtractedText(), 0, 8000));
            } else if (StrUtil.isNotBlank(fa.getNote())) {
                sb.append("\n（").append(fa.getNote()).append("）");
            }
            appendEntry(msg.getGroupId(), "file", speakerType, speakerName, StrUtil.blankToDefault(botCode, ""), sb.toString(), msg.getId());
            return;
        }

        if (Integer.valueOf(AiMsgTypes.IMAGE).equals(msg.getType())) {
            appendEntry(msg.getGroupId(), "message", speakerType, speakerName, StrUtil.blankToDefault(botCode, ""),
                "[发送了一张图片附件]", msg.getId());
            return;
        }

        if (Integer.valueOf(AiMsgTypes.TEXT).equals(msg.getType())) {
            String clean = AiLlmClient.stripReceiptFooter(StrUtil.blankToDefault(msg.getContent(), "")).trim();
            if (clean.isEmpty()) {
                return;
            }
            appendEntry(msg.getGroupId(), "message", speakerType, speakerName, StrUtil.blankToDefault(botCode, ""), clean, msg.getId());
        }
    }

    private String syncMinioFileToHarnessWorkspace(Long groupId, String fileJson, String fileName) {
        try {
            JSONObject obj = JSON.parseObject(fileJson);
            String url = obj != null ? obj.getString("url") : null;
            if (StrUtil.isBlank(url)) return "";
            byte[] bytes = platformPort.readStorageFileByUrl(url);
            if (bytes == null || bytes.length == 0) return "";
            JSONObject res = harnessBridgeClient.syncFileToWorkspace(groupId, fileName, bytes);
            if (Boolean.TRUE.equals(res.getBoolean("ok"))) {
                return StrUtil.blankToDefault(res.getString("relativePath"), "files/" + fileName);
            }
        } catch (Exception e) {
            log.warn("同步群文件到 Harness 工作区异常 groupId={}, file={}: {}", groupId, fileName, e.getMessage());
        }
        return "";
    }

    public AiSharedContext appendEntry(
        Long groupId,
        String entryType,
        String speakerType,
        String speakerName,
        String botCode,
        String content,
        Long sourceMsgId
    ) {
        getOrCreateWorkspace(groupId);
        int tokens = estimateTokens(content) + 12;
        AiSharedContext entry = new AiSharedContext();
        entry.setGroupId(groupId);
        entry.setEntryType(entryType);
        entry.setSpeakerType(speakerType);
        entry.setSpeakerName(StrUtil.sub(StrUtil.blankToDefault(speakerName, ""), 0, 64));
        entry.setBotCode(StrUtil.sub(StrUtil.blankToDefault(botCode, ""), 0, 64));
        entry.setContent(content);
        entry.setTokenCount(tokens);
        entry.setCompacted(false);
        entry.setSourceMsgId(sourceMsgId);
        entry.setCreatedTime(new Date());
        sharedContextMapper.insert(entry);
        recalculateCurrentTokens(groupId);
        return entry;
    }

    public int recalculateCurrentTokens(Long groupId) {
        List<AiSharedContext> active = listActiveEntries(groupId);
        int sum = active.stream().mapToInt(e -> e.getTokenCount() != null ? e.getTokenCount() : 0).sum();
        LambdaUpdateWrapper<AiGroupWorkspace> uw = Wrappers.lambdaUpdate();
        uw.eq(AiGroupWorkspace::getGroupId, groupId)
            .set(AiGroupWorkspace::getCurrentTokens, sum)
            .set(AiGroupWorkspace::getUpdatedTime, new Date());
        groupWorkspaceMapper.update(null, uw);
        return sum;
    }

    public List<AiSharedContext> listActiveEntries(Long groupId) {
        LambdaQueryWrapper<AiSharedContext> q = Wrappers.lambdaQuery();
        q.eq(AiSharedContext::getGroupId, groupId)
            .eq(AiSharedContext::getCompacted, false)
            .orderByAsc(AiSharedContext::getId);
        return sharedContextMapper.selectList(q);
    }

    public Map<String, Object> getSharedContextPanelData(Long groupId, boolean includeArchived, int limit) {
        AiGroupWorkspace ws = getOrCreateWorkspace(groupId);
        int safeLimit = Math.max(10, Math.min(200, limit));

        LambdaQueryWrapper<AiSharedContext> q = Wrappers.lambdaQuery();
        q.eq(AiSharedContext::getGroupId, groupId);
        if (!includeArchived) {
            q.eq(AiSharedContext::getCompacted, false);
        }
        q.orderByDesc(AiSharedContext::getId).last("limit " + safeLimit);
        List<AiSharedContext> entries = sharedContextMapper.selectList(q);
        Collections.reverse(entries);

        long activeCount = sharedContextMapper.selectCount(
            Wrappers.<AiSharedContext>lambdaQuery()
                .eq(AiSharedContext::getGroupId, groupId)
                .eq(AiSharedContext::getCompacted, false)
        );
        long archivedCount = sharedContextMapper.selectCount(
            Wrappers.<AiSharedContext>lambdaQuery()
                .eq(AiSharedContext::getGroupId, groupId)
                .eq(AiSharedContext::getCompacted, true)
        );

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("workspace", ws);
        map.put("activeCount", activeCount);
        map.put("archivedCount", archivedCount);
        map.put("entries", entries);
        return map;
    }

    public void resetSharedContext(Long groupId) {
        LambdaQueryWrapper<AiSharedContext> delQ = Wrappers.lambdaQuery();
        delQ.eq(AiSharedContext::getGroupId, groupId);
        sharedContextMapper.delete(delQ);

        AiGroupWorkspace ws = getOrCreateWorkspace(groupId);
        ws.setCurrentTokens(0);
        ws.setUpdatedTime(new Date());
        groupWorkspaceMapper.updateById(ws);

        harnessBridgeClient.resetWorkspaceSession(groupId);
    }

    // ==================== 80w -> 40w 分段滑动自动/手动压缩 ====================

    public CompactionResult compactIfNeeded(Long groupId, boolean forceManual) {
        AiGroupWorkspace ws = getOrCreateWorkspace(groupId);
        List<AiSharedContext> active = listActiveEntries(groupId);
        int totalBefore = active.stream().mapToInt(e -> e.getTokenCount() != null ? e.getTokenCount() : 0).sum();
        int trigger = ws.getCompactTriggerTokens() != null ? ws.getCompactTriggerTokens() : 800_000;
        int target = ws.getCompactTargetTokens() != null ? ws.getCompactTargetTokens() : 400_000;

        if (!forceManual && totalBefore < trigger) {
            return new CompactionResult(false, totalBefore, totalBefore, 0, "", "未达到压缩阈值");
        }
        if (active.size() < 3) {
            return new CompactionResult(false, totalBefore, totalBefore, 0, "", "当前有效上下文条目少于 3 条，暂无需压缩");
        }

        // 1. 决定保留尾部的原始高保真条目预算（默认保留目标水位的 ~75%，例如 40w 中保留最近 ~30w 原始明细，把前 ~50w 压成 ~8w-10w 结构化摘要）
        int tailKeepBudget = forceManual && totalBefore <= target
            ? Math.max(120, totalBefore / 4)
            : (int) (target * 0.72);

        int tailSum = 0;
        int splitIdx = active.size(); // [0, splitIdx) 将被压缩归档，[splitIdx, size) 原样保留
        for (int i = active.size() - 1; i >= 1; i--) {
            int tk = active.get(i).getTokenCount() != null ? active.get(i).getTokenCount() : 0;
            if (tailSum + tk > tailKeepBudget && splitIdx < active.size()) {
                break;
            }
            tailSum += tk;
            splitIdx = i;
        }
        // 至少压缩前 2 条
        if (splitIdx < 2) {
            splitIdx = Math.min(active.size() - 1, Math.max(2, active.size() / 2));
        }

        List<AiSharedContext> toCompress = active.subList(0, splitIdx);
        int summaryTokenBudget = Math.max(200, Math.min(80_000, target - tailSum));

        // 2. 按每块 <= 60,000 tokens 分段调用模型提炼高密度公共记忆摘要
        SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm");
        List<String> chunkTexts = new ArrayList<>();
        StringBuilder curChunk = new StringBuilder();
        int curTokens = 0;
        for (AiSharedContext e : toCompress) {
            String t = e.getCreatedTime() != null ? sdf.format(e.getCreatedTime()) : "--";
            String tag = "compaction_summary".equals(e.getEntryType()) ? "[历史压缩摘要]" : "[" + t + "] " + e.getSpeakerName();
            String line = tag + ": " + e.getContent() + "\n";
            int lineTok = e.getTokenCount() != null ? e.getTokenCount() : estimateTokens(line);
            if (curChunk.length() > 0 && curTokens + lineTok > MAX_CHUNK_TOKENS_FOR_SUMMARY) {
                chunkTexts.add(curChunk.toString());
                curChunk.setLength(0);
                curTokens = 0;
            }
            curChunk.append(line);
            curTokens += lineTok;
        }
        if (curChunk.length() > 0) {
            chunkTexts.add(curChunk.toString());
        }

        int perChunkMaxChars = Math.max(800, Math.min(20_000, (summaryTokenBudget * 2) / Math.max(1, chunkTexts.size())));
        List<String> partials = new ArrayList<>();
        for (int idx = 0; idx < chunkTexts.size(); idx++) {
            String summarized = llmClient.summarizeContextChunk(chunkTexts.get(idx), perChunkMaxChars);
            if (StrUtil.isNotBlank(summarized)) {
                partials.add(chunkTexts.size() > 1 ? ("### 阶段记忆 #" + (idx + 1) + "\n" + summarized) : summarized);
            }
        }
        String finalSummary = String.join("\n\n", partials).trim();
        if (finalSummary.isEmpty()) {
            finalSummary = "（已归档早期 " + toCompress.size() + " 条历史记录）";
        }
        int summaryTokens = estimateTokens(finalSummary) + 16;

        // 3. 归档旧条目（不物理删除，可审计回看），并写入新的压缩摘要条目
        long batchId = System.currentTimeMillis();
        List<Long> oldIds = toCompress.stream().map(AiSharedContext::getId).collect(Collectors.toList());
        LambdaUpdateWrapper<AiSharedContext> archiveUw = Wrappers.lambdaUpdate();
        archiveUw.in(AiSharedContext::getId, oldIds)
            .set(AiSharedContext::getCompacted, true)
            .set(AiSharedContext::getCompactionBatchId, batchId);
        sharedContextMapper.update(null, archiveUw);

        // 压缩摘要保持最早逻辑顺序：先写入一条 compaction_summary 记录（读取公共上下文时会优先把 summary 置顶）
        AiSharedContext summaryEntry = new AiSharedContext();
        summaryEntry.setGroupId(groupId);
        summaryEntry.setEntryType("compaction_summary");
        summaryEntry.setSpeakerType("system");
        summaryEntry.setSpeakerName("公共上下文压缩摘要");
        summaryEntry.setBotCode("compactor");
        summaryEntry.setContent(finalSummary);
        summaryEntry.setTokenCount(summaryTokens);
        summaryEntry.setCompacted(false);
        summaryEntry.setCompactionBatchId(batchId);
        summaryEntry.setCreatedTime(new Date());
        sharedContextMapper.insert(summaryEntry);

        int totalAfter = recalculateCurrentTokens(groupId);
        AiGroupWorkspace latestWs = getOrCreateWorkspace(groupId);
        latestWs.setCompactionCount((latestWs.getCompactionCount() != null ? latestWs.getCompactionCount() : 0) + 1);
        latestWs.setLastCompactedTime(new Date());
        latestWs.setCurrentTokens(totalAfter);
        latestWs.setUpdatedTime(new Date());
        groupWorkspaceMapper.updateById(latestWs);

        log.info("群 {} 公共上下文压缩完成: {} -> {} tokens（归档 {} 条）", groupId, totalBefore, totalAfter, oldIds.size());
        return new CompactionResult(
            true,
            totalBefore,
            totalAfter,
            oldIds.size(),
            StrUtil.sub(finalSummary, 0, 260),
            String.format("已将 %d 条早期记录压缩为高密度摘要：%s → %s tokens",
                oldIds.size(), formatTokenK(totalBefore), formatTokenK(totalAfter))
        );
    }

    // ==================== 按模型上下文上限投影公共上下文 ====================

    public ProjectedContext projectContextForModel(Long groupId, int modelContextLimit, Long excludeSourceMsgId) {
        AiGroupWorkspace ws = getOrCreateWorkspace(groupId);
        List<AiSharedContext> allActive = listActiveEntries(groupId);
        int trigger = ws.getCompactTriggerTokens() != null ? ws.getCompactTriggerTokens() : 800_000;
        int target = ws.getCompactTargetTokens() != null ? ws.getCompactTargetTokens() : 400_000;
        int wsMax = ws.getContextMaxTokens() != null ? ws.getContextMaxTokens() : 1_000_000;
        int effectiveModelCap = Math.min(wsMax, Math.max(8_000, modelContextLimit));
        // 预留输出与工具空间（取模型窗口的 72% 作为历史公共上下文预算）
        int budget = (int) (effectiveModelCap * 0.72);

        List<AiSharedContext> summaries = new ArrayList<>();
        List<AiSharedContext> regulars = new ArrayList<>();
        int activeTotalTokens = 0;

        for (AiSharedContext e : allActive) {
            int tk = e.getTokenCount() != null ? e.getTokenCount() : 0;
            activeTotalTokens += tk;
            if (excludeSourceMsgId != null && excludeSourceMsgId.equals(e.getSourceMsgId())) {
                continue;
            }
            if ("compaction_summary".equals(e.getEntryType())) {
                summaries.add(e);
            } else {
                regulars.add(e);
            }
        }

        // 先放全部压缩摘要，再从最新往旧放入常规条目直到占满当前模型安全预算
        int used = 0;
        List<AiSharedContext> selectedSummaries = new ArrayList<>();
        for (AiSharedContext s : summaries) {
            int tk = s.getTokenCount() != null ? s.getTokenCount() : 0;
            if (used + tk <= budget / 2 || selectedSummaries.isEmpty()) {
                selectedSummaries.add(s);
                used += tk;
            }
        }

        List<AiSharedContext> selectedRegularsRev = new ArrayList<>();
        boolean truncated = false;
        for (int i = regulars.size() - 1; i >= 0; i--) {
            AiSharedContext r = regulars.get(i);
            int tk = r.getTokenCount() != null ? r.getTokenCount() : 0;
            if (used + tk > budget && !selectedRegularsRev.isEmpty()) {
                truncated = true;
                break;
            }
            selectedRegularsRev.add(r);
            used += tk;
        }
        Collections.reverse(selectedRegularsRev);

        SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm");
        StringBuilder sb = new StringBuilder();
        if (!selectedSummaries.isEmpty()) {
            sb.append("【群公共上下文 · 压缩历史纪要】\n");
            for (AiSharedContext s : selectedSummaries) {
                sb.append(s.getContent()).append("\n\n");
            }
        }
        if (!selectedRegularsRev.isEmpty()) {
            sb.append("【群公共上下文 · 近期完整记录（人类与各AI共享）】\n");
            for (AiSharedContext r : selectedRegularsRev) {
                String t = r.getCreatedTime() != null ? sdf.format(r.getCreatedTime()) : "--";
                String roleMark = "ai".equals(r.getSpeakerType()) ? "[AI]" : "";
                sb.append("[").append(t).append("] ").append(roleMark).append(r.getSpeakerName())
                    .append(": ").append(r.getContent()).append("\n");
            }
        }
        if (sb.length() == 0) {
            sb.append("（本群公共上下文暂无更早记录）\n");
        }

        return new ProjectedContext(
            sb.toString(),
            activeTotalTokens,
            used,
            trigger,
            target,
            selectedSummaries.size() + selectedRegularsRev.size(),
            truncated
        );
    }

    public static String formatTokenK(int tokens) {
        if (tokens >= 10_000) {
            return String.format("%.1fw", tokens / 10_000.0);
        }
        if (tokens >= 1_000) {
            return String.format("%.1fk", tokens / 1_000.0);
        }
        return tokens + "";
    }
}
