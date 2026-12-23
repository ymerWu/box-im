package com.bx.imai.service;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.util.StrUtil;
import com.bx.imcommon.util.ThreadPoolExecutorFactory;
import com.bx.imai.entity.AiBot;
import com.bx.imai.entity.AiGroupWorkspace;
import com.bx.imai.entity.AiProvider;
import com.bx.imai.port.AiMsgTypes;
import com.bx.imai.port.AiPlatformPort;
import com.bx.imai.port.PlatformChatMessage;
import com.bx.imai.port.PlatformGroup;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 群聊 AI 工作区编排器（独立于 im-AI 模块）：
 * 1. 所有群内文字/文件/图片实时同步入「群公共上下文」（文件同时落盘至 Harness 工作区 files/）；
 * 2. 支持 DeepSeek Harness 工作区驱动 & 轻量 API 驱动（IM 端按服务商和群可配置）；
 * 3. 全程经 AiProgressBroadcaster 实时广播思考过程、工具进度与流式输出，完成后自动收起不留痕迹；
 * 4. 公共上下文触达 80w Token（可按群定制）时自动分段滑动压缩至 40w；
 * 5. 支持群内多 AI 受控互相调用（[[CALL_AI: 目标AI | 任务]]），内置 5 道防循环硬熔断规则；
 * 6. 支持 /stop 随时人工打断、/compact 手动立即压缩。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiGroupOrchestrator {

    private static final ScheduledThreadPoolExecutor EXECUTOR = ThreadPoolExecutorFactory.getThreadPoolExecutor();
    private static final Pattern TEXT_MENTION_PATTERN = Pattern.compile("@([A-Za-z0-9_\\u4e00-\\u9fff-]+)");
    private static final Pattern PEER_CALL_PATTERN = Pattern.compile("\\[\\[CALL_AI\\s*[:：]\\s*([^|\\]]+?)\\s*\\|\\s*([^\\]]+?)\\]\\]");
    private static final Set<Integer> RECORDABLE_TYPES = Set.of(AiMsgTypes.TEXT, AiMsgTypes.IMAGE, AiMsgTypes.FILE);
    private static final Set<String> STOP_CMDS = Set.of("/stop", "/停止", "/中止");
    private static final Set<String> COMPACT_CMDS = Set.of("/compact", "/压缩");
    private static final Set<String> SANDBOX_STOP_CMDS = Set.of("/sandbox stop", "/沙盒停止", "/关闭沙盒");

    private final Map<Long, Long> groupAbortTimestamps = new ConcurrentHashMap<>();

    private final AiPlatformPort platformPort;
    private final AiWorkspaceService workspaceService;
    private final AiSharedContextService sharedContextService;
    private final AiHarnessBridgeClient harnessBridgeClient;
    private final AiProgressBroadcaster progressBroadcaster;
    private final AiLlmClient llmClient;
    private final RedissonClient redissonClient;

    public void requestAbortGroup(Long groupId, Long operatorId, String operatorName) {
        groupAbortTimestamps.put(groupId, System.currentTimeMillis());
        harnessBridgeClient.abortGroupRun(groupId);
        workspaceService.sendGroupSystemTip(
            groupId,
            operatorId,
            String.format("⏹️ %s 已中止本群当前 AI 协作任务", StrUtil.blankToDefault(operatorName, "成员"))
        );
    }

    /**
     * 群聊解散时自动停止该群所有动态沙盒服务、释放热进程并彻底清空磁盘工作区与沙盒目录
     */
    public void onGroupDissolved(Long groupId) {
        if (groupId == null) return;
        EXECUTOR.execute(() -> {
            try {
                harnessBridgeClient.purgeGroupSandboxSpace(groupId);
                sharedContextService.resetSharedContext(groupId);
                log.info("群聊 {} 已解散，已自动释放动态服务并清空群工作区与沙盒空间", groupId);
            } catch (Exception e) {
                log.warn("群聊 {} 解散自动清理沙盒空间异常: {}", groupId, e.getMessage());
            }
        });
    }

    public void onGroupMessageSent(PlatformChatMessage message, List<Long> atUserIds) {
        if (message == null || message.getType() == null || !RECORDABLE_TYPES.contains(message.getType())) {
            return;
        }
        if (workspaceService.isBotUserId(message.getSendId())) {
            return;
        }

        if (AiMsgTypes.TEXT == message.getType()) {
            String trimmed = StrUtil.blankToDefault(message.getContent(), "").trim();
            String lower = trimmed.toLowerCase();
            if (STOP_CMDS.contains(lower)) {
                EXECUTOR.execute(() -> requestAbortGroup(message.getGroupId(), message.getSendId(), message.getSendNickName()));
                return;
            }
            if (COMPACT_CMDS.contains(lower)) {
                EXECUTOR.execute(() -> handleManualCompactCommand(message));
                return;
            }
            if (SANDBOX_STOP_CMDS.contains(lower)) {
                EXECUTOR.execute(() -> {
                    com.alibaba.fastjson.JSONObject res = harnessBridgeClient.stopGroupSandboxRuntime(message.getGroupId());
                    int svcCnt = res.getIntValue("stoppedServices");
                    boolean workerRel = Boolean.TRUE.equals(res.getBoolean("releasedWorker"));
                    workspaceService.sendGroupSystemTip(
                        message.getGroupId(),
                        message.getSendId(),
                        String.format("🛑 %s 已手动停止本群沙盒运行环境（关闭 %d 个动态服务%s）",
                            StrUtil.blankToDefault(message.getSendNickName(), "成员"),
                            svcCnt,
                            workerRel ? "，并释放了常驻工作区进程" : "")
                    );
                });
                return;
            }
        }

        List<AiBot> triggeredBots = AiMsgTypes.TEXT == message.getType()
            ? resolveTriggeredBots(message.getGroupId(), message.getContent(), atUserIds)
            : Collections.emptyList();

        EXECUTOR.execute(() -> {
            try {
                sharedContextService.recordGroupMessage(message, false, "");
            } catch (Exception e) {
                log.warn("归档群聊消息到公共上下文失败 groupId={}: {}", message.getGroupId(), e.getMessage());
            }
            if (!triggeredBots.isEmpty()) {
                executeBotsWithPeerRelay(message, triggeredBots);
            } else {
                checkAutoCompactionAndNotify(message.getGroupId(), message.getSendId());
            }
        });
    }

    private void handleManualCompactCommand(PlatformChatMessage message) {
        Long groupId = message.getGroupId();
        RLock lock = redissonClient.getLock("im:lock:ai:group:" + groupId);
        boolean locked = false;
        try {
            locked = lock.tryLock(30, 120, TimeUnit.SECONDS);
            AiSharedContextService.CompactionResult res = sharedContextService.compactIfNeeded(groupId, true);
            String tip = res.isCompacted()
                ? String.format("🗜️ 公共上下文已手动压缩：%s（可在右上角「AI 协作 → 公共上下文」查看摘要）", res.getMessage())
                : "ℹ️ " + res.getMessage();
            workspaceService.sendGroupSystemTip(groupId, message.getSendId(), tip);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked && lock.isHeldByCurrentThread()) lock.unlock();
        }
    }

    private void checkAutoCompactionAndNotify(Long groupId, Long operatorId) {
        try {
            AiSharedContextService.CompactionResult comp = sharedContextService.compactIfNeeded(groupId, false);
            if (comp.isCompacted()) {
                workspaceService.sendGroupSystemTip(
                    groupId,
                    operatorId,
                    String.format("🗜️ 本群公共上下文已触达压缩水位，自动分段压缩完成：%s → %s tokens（已归档 %d 条早期记录，可在右上角「AI 协作 → 公共上下文」查看）",
                        AiSharedContextService.formatTokenK(comp.getTokensBefore()),
                        AiSharedContextService.formatTokenK(comp.getTokensAfter()),
                        comp.getArchivedEntries())
                );
            }
        } catch (Exception e) {
            log.warn("自动检测群 {} 公共上下文压缩异常: {}", groupId, e.getMessage());
        }
    }

    // ==================== 多 AI 受控接力调度 + 5 道防循环硬熔断 ====================

    private static class QueuedTurn {
        final AiBot bot;
        final String explicitTaskPrompt;
        final String callerLabel;
        final int hopIndex;

        QueuedTurn(AiBot bot, String explicitTaskPrompt, String callerLabel, int hopIndex) {
            this.bot = bot;
            this.explicitTaskPrompt = explicitTaskPrompt;
            this.callerLabel = callerLabel;
            this.hopIndex = hopIndex;
        }
    }

    private void executeBotsWithPeerRelay(PlatformChatMessage triggerMessage, List<AiBot> initialBots) {
        Long groupId = triggerMessage.getGroupId();
        long runStartedAt = System.currentTimeMillis();
        RLock lock = redissonClient.getLock("im:lock:ai:group:" + groupId);
        boolean locked = false;
        try {
            locked = lock.tryLock(60, 240, TimeUnit.SECONDS);
            PlatformGroup group = platformPort.findGroupById(groupId);
            if (group == null || Boolean.TRUE.equals(group.getDissolve())) {
                return;
            }
            AiGroupWorkspace ws = sharedContextService.getOrCreateWorkspace(groupId);
            boolean peerEnabled = Boolean.TRUE.equals(ws.getPeerCallEnabled());
            int maxHops = ws.getPeerCallMaxHops() != null ? Math.max(1, Math.min(6, ws.getPeerCallMaxHops())) : 3;
            int maxSeconds = ws.getPeerCallMaxSeconds() != null ? Math.max(30, Math.min(600, ws.getPeerCallMaxSeconds())) : 180;
            Set<String> whitelist = parseWhitelist(ws.getPeerCallWhitelist());

            Set<Long> allBotUserIds = workspaceService.getAllBotUserIds();
            Set<Long> inGroupUserIds = new HashSet<>(platformPort.findGroupMemberUserIds(groupId));
            List<AiBot> inGroupBots = workspaceService.listAllBotEntities().stream()
                .filter(b -> Boolean.TRUE.equals(b.getEnabled()) && inGroupUserIds.contains(b.getUserId()))
                .collect(Collectors.toList());

            Deque<QueuedTurn> queue = new ArrayDeque<>();
            for (AiBot b : initialBots) {
                queue.addLast(new QueuedTurn(b, null, null, 0));
            }

            int hopsUsed = 0;
            Set<String> usedDirectedEdges = new HashSet<>();
            Map<Long, Integer> botCallCounts = new HashMap<>();

            while (!queue.isEmpty()) {
                Long abortedAt = groupAbortTimestamps.get(groupId);
                if (abortedAt != null && abortedAt >= runStartedAt) {
                    log.info("群 {} AI 协作链检测到人工中止信号，立即退出剩余 {} 个任务", groupId, queue.size());
                    break;
                }
                long elapsedSec = (System.currentTimeMillis() - runStartedAt) / 1000;
                if (elapsedSec >= maxSeconds) {
                    workspaceService.sendGroupSystemTip(groupId, triggerMessage.getSendId(),
                        String.format("🛡️ 协作超时熔断：本轮多 AI 接力已耗时 %ds（上限 %ds），已安全收口。", elapsedSec, maxSeconds));
                    break;
                }

                QueuedTurn turn = queue.pollFirst();
                AiBot currentBot = turn.bot;
                botCallCounts.merge(currentBot.getId(), 1, Integer::sum);

                List<AiBot> availablePeers = inGroupBots.stream()
                    .filter(p -> !p.getId().equals(currentBot.getId()))
                    .filter(p -> whitelist.isEmpty() || whitelist.contains(p.getCode().toLowerCase()) || whitelist.contains(p.getName().toLowerCase()))
                    .collect(Collectors.toList());

                int remainingHops = peerEnabled ? Math.max(0, maxHops - hopsUsed) : 0;
                List<PlatformChatMessage> recentRaw = platformPort.loadRecentGroupMessages(groupId, 12, triggerMessage.getId());

                AiProvider resolvedProvider = workspaceService.resolveProviderForBot(currentBot);
                String modelLabel = resolvedProvider != null ? resolvedProvider.getModel() : "Mock";
                boolean useHarness = Boolean.TRUE.equals(ws.getHarnessEnabled())
                    && resolvedProvider != null
                    && !"api".equalsIgnoreCase(resolvedProvider.getDriverType());
                String driverLabel = useHarness ? "DeepSeek Harness" : "轻量 API";

                AiProgressBroadcaster.Tracker tracker = progressBroadcaster.startGroupTracker(
                    groupId,
                    currentBot.getUserId(),
                    currentBot.getName(),
                    modelLabel,
                    driverLabel,
                    turn.hopIndex,
                    maxHops,
                    allBotUserIds
                );

                String rawReply;
                try {
                    rawReply = llmClient.generateGroupWorkspaceReply(
                        group,
                        currentBot,
                        triggerMessage,
                        turn.explicitTaskPrompt,
                        turn.callerLabel,
                        availablePeers,
                        peerEnabled && remainingHops > 0,
                        remainingHops,
                        recentRaw,
                        tracker
                    );
                } catch (Exception e) {
                    log.error("AI 机器人 {} 回复群聊 {} 失败", currentBot.getName(), groupId, e);
                    continue;
                } finally {
                    // 无论成功或异常，立刻收起前端临时思考气泡不留痕迹
                    tracker.done();
                }

                if (StrUtil.isBlank(rawReply)) {
                    continue;
                }

                Matcher callMatcher = PEER_CALL_PATTERN.matcher(rawReply);
                String targetName = null;
                String delegatedTask = null;
                if (callMatcher.find()) {
                    targetName = callMatcher.group(1).trim();
                    delegatedTask = callMatcher.group(2).trim();
                }

                String displayReply = rawReply;
                AiBot nextTargetBot = null;
                String blockReason = null;

                if (StrUtil.isNotBlank(targetName) && StrUtil.isNotBlank(delegatedTask)) {
                    nextTargetBot = findPeerBotByNameOrCode(inGroupBots, targetName);
                    if (!peerEnabled) {
                        blockReason = "本群未开启多 AI 互相调用";
                    } else if (hopsUsed >= maxHops) {
                        blockReason = "已达本轮最大接力跳数上限 (" + maxHops + " 跳)";
                    } else if (nextTargetBot == null) {
                        blockReason = "群内未找到已启用的目标 AI「" + targetName + "」";
                    } else if (nextTargetBot.getId().equals(currentBot.getId())) {
                        blockReason = "禁止 AI 自我调用";
                    } else if (!whitelist.isEmpty()
                        && !whitelist.contains(nextTargetBot.getCode().toLowerCase())
                        && !whitelist.contains(nextTargetBot.getName().toLowerCase())) {
                        blockReason = "目标 AI「" + nextTargetBot.getName() + "」不在本群互调白名单中";
                    } else if (usedDirectedEdges.contains(currentBot.getId() + "->" + nextTargetBot.getId())) {
                        blockReason = "检测到重复路径 @" + currentBot.getName() + " → @" + nextTargetBot.getName() + "（防死循环）";
                    } else if (botCallCounts.getOrDefault(nextTargetBot.getId(), 0) >= 2) {
                        blockReason = "目标 AI「" + nextTargetBot.getName() + "」本轮已参与 2 次协作（防乒乓循环）";
                    }

                    String relayBanner = blockReason == null
                        ? String.format("\n\n> 🤝 **接力委派 [第 %d/%d 跳] → @%s**：%s",
                            hopsUsed + 1, maxHops, nextTargetBot.getName(), delegatedTask)
                        : String.format("\n\n> 🛡️ **防循环规则拦截（未转派 @%s）**：%s", targetName, blockReason);
                    displayReply = PEER_CALL_PATTERN.matcher(rawReply).replaceAll(Matcher.quoteReplacement(relayBanner));
                }

                String finalContent = displayReply.length() > 8000 ? displayReply.substring(0, 7990) + "\n...(已截断)" : displayReply;
                Long atTargetUid = nextTargetBot != null && blockReason == null
                    ? nextTargetBot.getUserId()
                    : triggerMessage.getSendId();

                Long sentMsgId = platformPort.sendGroupBotMessage(
                    groupId,
                    currentBot.getUserId(),
                    currentBot.getName(),
                    finalContent,
                    atTargetUid,
                    allBotUserIds
                );

                PlatformChatMessage aiRecord = new PlatformChatMessage();
                aiRecord.setId(sentMsgId);
                aiRecord.setGroupId(groupId);
                aiRecord.setSendId(currentBot.getUserId());
                aiRecord.setSendNickName(currentBot.getName());
                aiRecord.setType(AiMsgTypes.TEXT);
                aiRecord.setContent(finalContent);
                sharedContextService.recordGroupMessage(aiRecord, true, currentBot.getCode());

                if (nextTargetBot != null && blockReason == null) {
                    hopsUsed++;
                    usedDirectedEdges.add(currentBot.getId() + "->" + nextTargetBot.getId());
                    String callerDesc = String.format("AI协作成员 @%s（接力第 %d/%d 跳，原提问人：%s）",
                        currentBot.getName(), hopsUsed, maxHops, StrUtil.blankToDefault(triggerMessage.getSendNickName(), "群成员"));
                    queue.addLast(new QueuedTurn(nextTargetBot, delegatedTask, callerDesc, hopsUsed));
                }
            }

            checkAutoCompactionAndNotify(groupId, triggerMessage.getSendId());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private Set<String> parseWhitelist(String raw) {
        if (StrUtil.isBlank(raw)) return Collections.emptySet();
        return Arrays.stream(raw.split("[,，\\s]+"))
            .map(s -> s.trim().toLowerCase())
            .filter(StrUtil::isNotBlank)
            .collect(Collectors.toSet());
    }

    private AiBot findPeerBotByNameOrCode(List<AiBot> inGroupBots, String targetRaw) {
        String key = targetRaw.replaceFirst("^@", "").trim().toLowerCase();
        for (AiBot b : inGroupBots) {
            if (b.getName().toLowerCase().equals(key) || b.getCode().toLowerCase().equals(key)) {
                return b;
            }
            if (StrUtil.isNotBlank(b.getProviderCode()) && b.getProviderCode().toLowerCase().equals(key)) {
                return b;
            }
        }
        return null;
    }

    private List<AiBot> resolveTriggeredBots(Long groupId, String content, List<Long> atUserIds) {
        List<AiBot> enabledBots = workspaceService.listAllBotEntities().stream()
            .filter(b -> Boolean.TRUE.equals(b.getEnabled()))
            .collect(Collectors.toList());
        if (enabledBots.isEmpty()) {
            return Collections.emptyList();
        }

        Set<Long> inGroupUserIds = new HashSet<>(platformPort.findGroupMemberUserIds(groupId));
        Map<Long, AiBot> botByUserId = enabledBots.stream().collect(Collectors.toMap(AiBot::getUserId, b -> b, (a, b) -> a));

        List<AiBot> matched = new ArrayList<>();
        Set<Long> seenBotIds = new HashSet<>();

        if (CollectionUtil.isNotEmpty(atUserIds)) {
            for (Long uid : atUserIds) {
                AiBot bot = botByUserId.get(uid);
                if (bot != null && inGroupUserIds.contains(bot.getUserId()) && seenBotIds.add(bot.getId())) {
                    matched.add(bot);
                }
            }
        }
        if (!matched.isEmpty()) {
            return matched;
        }

        String text = StrUtil.blankToDefault(content, "").trim();
        if (text.isEmpty()) {
            return Collections.emptyList();
        }

        List<AiBot> inGroupBots = enabledBots.stream()
            .filter(b -> inGroupUserIds.contains(b.getUserId()))
            .collect(Collectors.toList());
        if (inGroupBots.isEmpty()) {
            return Collections.emptyList();
        }

        Matcher matcher = TEXT_MENTION_PATTERN.matcher(text);
        while (matcher.find()) {
            String token = matcher.group(1).trim().toLowerCase();
            for (AiBot bot : inGroupBots) {
                if (matchesBotToken(bot, token) && seenBotIds.add(bot.getId())) {
                    matched.add(bot);
                    break;
                }
            }
        }
        if (!matched.isEmpty()) {
            return matched;
        }

        if (text.startsWith("/")) {
            String cmd = text.split("\\s+")[0].toLowerCase();
            for (AiBot bot : inGroupBots) {
                if (matchesBotToken(bot, cmd) && seenBotIds.add(bot.getId())) {
                    matched.add(bot);
                    break;
                }
            }
            if (matched.isEmpty() && Set.of("/ai", "/总结", "/待办", "/公告", "/知识库", "/方案").contains(cmd)) {
                matched.add(inGroupBots.get(0));
            }
        }
        return matched;
    }

    private boolean matchesBotToken(AiBot bot, String tokenLower) {
        if (StrUtil.isBlank(tokenLower)) {
            return false;
        }
        if (bot.getName().toLowerCase().equals(tokenLower) || bot.getCode().toLowerCase().equals(tokenLower)) {
            return true;
        }
        if (StrUtil.isNotBlank(bot.getTriggerKeywords())) {
            for (String kw : bot.getTriggerKeywords().split(",")) {
                if (kw.trim().toLowerCase().equals(tokenLower)) {
                    return true;
                }
            }
        }
        return false;
    }
}
