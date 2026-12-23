package com.bx.imai.service;

import cn.hutool.core.util.StrUtil;
import com.bx.imcommon.util.ThreadPoolExecutorFactory;
import com.bx.imai.entity.AiBot;
import com.bx.imai.entity.AiProvider;
import com.bx.imai.port.AiMsgTypes;
import com.bx.imai.port.AiPlatformPort;
import com.bx.imai.port.PlatformChatMessage;
import com.bx.imai.port.PlatformUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 1 对 1 私聊 AI 异步编排器（独立于 im-AI 模块）：
 * - 用户给任意 AI 机器人发送私聊消息即自动回复（无需 @），全程实时推送思考与流式进度，回复后思考自动收起不留痕迹；
 * - 支持独立上下文条数、附件/图片识别、以及 /new /clear /重置 快捷开启新对话。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiPrivateOrchestrator {

    private static final ScheduledThreadPoolExecutor EXECUTOR = ThreadPoolExecutorFactory.getThreadPoolExecutor();
    private static final Set<String> RESET_COMMANDS = Set.of("/new", "/clear", "/reset", "/重置", "/新对话");
    private static final Set<Integer> SUPPORTED_TYPES = Set.of(AiMsgTypes.TEXT, AiMsgTypes.IMAGE, AiMsgTypes.FILE);

    private final AiPlatformPort platformPort;
    private final AiWorkspaceService workspaceService;
    private final AiProgressBroadcaster progressBroadcaster;
    private final AiLlmClient llmClient;
    private final RedissonClient redissonClient;

    public void onPrivateMessageSent(PlatformChatMessage message) {
        if (message == null || message.getType() == null || !SUPPORTED_TYPES.contains(message.getType())) {
            return;
        }
        if (workspaceService.isBotUserId(message.getSendId())) {
            return;
        }
        AiBot bot = workspaceService.findBotByUserId(message.getRecvId());
        if (bot == null) {
            return;
        }
        if (AiMsgTypes.TEXT != message.getType()) {
            EXECUTOR.schedule(() -> handlePrivateTurn(message, bot, true), 1200, TimeUnit.MILLISECONDS);
        } else {
            EXECUTOR.execute(() -> handlePrivateTurn(message, bot, false));
        }
    }

    private void handlePrivateTurn(PlatformChatMessage triggerMessage, AiBot bot, boolean skipIfFollowedByUserMsg) {
        Long userId = triggerMessage.getSendId();
        Long botUserId = bot.getUserId();
        RLock lock = redissonClient.getLock("im:lock:ai:private:" + userId + ":" + botUserId);
        boolean locked = false;
        try {
            locked = lock.tryLock(60, 180, TimeUnit.SECONDS);

            if (skipIfFollowedByUserMsg && platformPort.hasNewerPrivateUserMessage(userId, botUserId, triggerMessage.getId())) {
                log.info("用户 {} 在发送附件消息 {} 后紧接着发送了新消息，合并由后续消息统一回复", userId, triggerMessage.getId());
                return;
            }

            if (!Boolean.TRUE.equals(bot.getEnabled())) {
                platformPort.sendPrivateBotMessage(
                    botUserId,
                    userId,
                    String.format("⚠️ 「%s」当前处于停用状态，请前往左侧「设置 → AI 助手配置」重新启用后再对话。", bot.getName())
                );
                return;
            }

            if (AiMsgTypes.TEXT == triggerMessage.getType()) {
                String rawText = StrUtil.blankToDefault(triggerMessage.getContent(), "").trim();
                if (RESET_COMMANDS.contains(rawText.toLowerCase())) {
                    platformPort.sendPrivateBotTip(
                        botUserId,
                        userId,
                        "——— " + AiWorkspaceService.PRIVATE_NEW_SESSION_MARKER + " ———"
                    );
                    return;
                }
            }

            int window = workspaceService.resolveContextWindowForBot(bot);
            List<PlatformChatMessage> history = window > 0
                ? platformPort.loadRecentPrivateMessages(userId, botUserId, triggerMessage.getId(), window, AiWorkspaceService.PRIVATE_NEW_SESSION_MARKER)
                : Collections.emptyList();

            PlatformUser user = platformPort.findUserById(userId);
            AiProvider provider = workspaceService.resolveProviderForBot(bot);
            String modelLabel = provider != null ? provider.getModel() : "Mock";

            AiProgressBroadcaster.Tracker tracker = progressBroadcaster.startPrivateTracker(
                userId,
                botUserId,
                bot.getName(),
                modelLabel,
                "私聊直连"
            );

            String reply;
            try {
                reply = llmClient.generatePrivateReply(user, bot, triggerMessage, history, window, tracker);
            } finally {
                // 生成完成后立即清除临时思考卡片，不留痕迹
                tracker.done();
            }

            if (StrUtil.isNotBlank(reply)) {
                String finalContent = reply.length() > 6000 ? reply.substring(0, 5990) + "\n...(已截断)" : reply;
                platformPort.sendPrivateBotMessage(botUserId, userId, finalContent);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("AI 机器人 {} 私聊回复用户 {} 失败", bot.getName(), userId, e);
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
