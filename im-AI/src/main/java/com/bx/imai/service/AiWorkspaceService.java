package com.bx.imai.service;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bx.imai.dto.*;
import com.bx.imai.entity.*;
import com.bx.imai.mapper.*;
import com.bx.imai.port.*;
import com.bx.imai.vo.AiBotVO;
import com.bx.imai.vo.AiConfigVO;
import com.bx.imai.vo.AiProviderVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class AiWorkspaceService {

    public static final Set<String> BUILTIN_PROVIDER_CODES = Set.of(
        "deepseek", "qwen", "gemini", "openai", "zhipu", "ollama"
    );

    private final AiConfigMapper aiConfigMapper;
    private final AiBotMapper aiBotMapper;
    private final AiProviderMapper aiProviderMapper;
    private final AiTaskMapper aiTaskMapper;
    private final AiKnowledgeMapper aiKnowledgeMapper;
    private final AiPlatformPort platformPort;
    private final PasswordEncoder passwordEncoder;

    public static final String PRIVATE_NEW_SESSION_MARKER = "已开启新对话，以上消息不再计入上下文";
    public static final Set<String> VALID_THINKING_EFFORTS = Set.of("", "off", "low", "medium", "high");

    public static String normalizeThinkingEffort(String raw) {
        if (StrUtil.isBlank(raw)) {
            return "";
        }
        String v = raw.trim().toLowerCase();
        if ("default".equals(v) || "auto".equals(v)) {
            return "";
        }
        if ("none".equals(v) || "disabled".equals(v)) {
            return "off";
        }
        return VALID_THINKING_EFFORTS.contains(v) ? v : "";
    }

    public static int clampContextWindow(Integer raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        return Math.max(0, Math.min(100, raw));
    }

    public static String normalizeDriverType(String raw, String fallback) {
        if (StrUtil.isBlank(raw)) {
            return fallback;
        }
        String v = raw.trim().toLowerCase();
        if ("api".equals(v) || "harness".equals(v)) {
            return v;
        }
        return fallback;
    }

    public static int clampContextLimit(Integer raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        return Math.max(8_000, Math.min(1_000_000, raw));
    }

    // ==================== 全局配置 ====================

    public AiConfig getRawConfig() {
        AiConfig cfg = aiConfigMapper.selectById(1L);
        if (cfg == null) {
            cfg = new AiConfig();
            cfg.setId(1L);
            cfg.setMode("mock");
            cfg.setBaseUrl("https://api.deepseek.com/v1");
            cfg.setApiKey("");
            cfg.setModel("deepseek-chat");
            cfg.setTemperature(0.4);
            cfg.setContextWindow(20);
            cfg.setAutoJoinNewGroup(true);
            cfg.setAdminUserIds("");
            cfg.setUpdatedTime(new Date());
            aiConfigMapper.insert(cfg);
        }
        return cfg;
    }

    // ==================== 系统管理员身份与管理端服务 ====================

    public Set<Long> getAdminUserIds() {
        AiConfig cfg = getRawConfig();
        Set<Long> result = new LinkedHashSet<>();
        String raw = cfg.getAdminUserIds();
        if (StrUtil.isNotBlank(raw)) {
            for (String part : raw.split(",")) {
                String trimmed = part.trim();
                if (trimmed.isEmpty()) continue;
                try {
                    result.add(Long.parseLong(trimmed));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        // 新环境兜底：若首次注册用户晚于应用启动，首次访问时自动将 wxm 或最早注册的人类用户设为初始管理员
        if (result.isEmpty()) {
            PlatformUser fallback = platformPort.findUserByUserName("wxm");
            if (fallback == null) {
                fallback = platformPort.findFirstHumanUser();
            }
            if (fallback != null && fallback.getId() != null) {
                result.add(fallback.getId());
                cfg.setAdminUserIds(String.valueOf(fallback.getId()));
                cfg.setUpdatedTime(new Date());
                aiConfigMapper.updateById(cfg);
            }
        }
        return result;
    }

    public boolean isAdminUser(Long userId) {
        if (userId == null) {
            return false;
        }
        return getAdminUserIds().contains(userId);
    }

    public boolean isCurrentUserAdmin() {
        PlatformSession session = platformPort.getCurrentSession();
        return session != null && isAdminUser(session.getUserId());
    }

    public void requireAdmin() {
        if (!isCurrentUserAdmin()) {
            throw new AiHostException(403, "仅系统管理员可执行此操作");
        }
    }

    public PlatformAdminOverview getAdminOverview() {
        requireAdmin();
        return platformPort.getPlatformAdminOverview();
    }

    public List<PlatformAdminUser> listAdminUsers(String keyword) {
        requireAdmin();
        Set<Long> admins = getAdminUserIds();
        List<PlatformAdminUser> users = platformPort.listAllHumanUsers(keyword);
        for (PlatformAdminUser u : users) {
            u.setIsAdmin(admins.contains(u.getId()));
        }
        return users;
    }

    public List<PlatformAdminGroup> listAdminGroups() {
        requireAdmin();
        return platformPort.listAllGroupsForAdmin();
    }

    public Set<Long> setUserAdminRole(Long targetUserId, boolean makeAdmin) {
        requireAdmin();
        PlatformSession session = platformPort.getCurrentSession();
        if (targetUserId == null || targetUserId <= 0) {
            throw new AiHostException("目标用户 ID 无效");
        }
        if (isBotUserId(targetUserId)) {
            throw new AiHostException("不能将 AI 机器人设为系统管理员");
        }
        PlatformUser target = platformPort.findUserById(targetUserId);
        if (target == null) {
            throw new AiHostException("目标用户不存在");
        }
        Set<Long> admins = new LinkedHashSet<>(getAdminUserIds());
        if (makeAdmin) {
            admins.add(targetUserId);
        } else {
            if (Objects.equals(session.getUserId(), targetUserId)) {
                throw new AiHostException("为防止误锁管理端，不能取消自己的管理员权限");
            }
            if (admins.size() <= 1 && admins.contains(targetUserId)) {
                throw new AiHostException("系统至少需要保留一名管理员");
            }
            admins.remove(targetUserId);
        }
        AiConfig cfg = getRawConfig();
        String joined = admins.stream().map(String::valueOf).collect(Collectors.joining(","));
        cfg.setAdminUserIds(joined);
        cfg.setUpdatedTime(new Date());
        aiConfigMapper.updateById(cfg);
        log.info("管理员 {}({}) 修改用户 {}({}) 管理员权限为 {}",
            session.getNickName(), session.getUserId(), target.getNickName(), targetUserId, makeAdmin);
        return admins;
    }

    public void setUserBannedByAdmin(Long targetUserId, boolean banned, String reason) {
        requireAdmin();
        PlatformSession session = platformPort.getCurrentSession();
        if (targetUserId == null || targetUserId <= 0) {
            throw new AiHostException("目标用户 ID 无效");
        }
        if (Objects.equals(session.getUserId(), targetUserId)) {
            throw new AiHostException("不能封禁当前登录的管理员账号");
        }
        if (isBotUserId(targetUserId)) {
            throw new AiHostException("AI 机器人账号请在 AI 助手配置中停用，不支持封禁");
        }
        if (banned && isAdminUser(targetUserId)) {
            throw new AiHostException("请先取消该用户的管理员权限，再执行封禁操作");
        }
        String finalReason = banned
            ? StrUtil.blankToDefault(StrUtil.trim(reason), "违反系统使用规范")
            : "";
        platformPort.setUserBanned(targetUserId, banned, finalReason);
        log.info("管理员 {}({}) {} 用户 {}，原因={}",
            session.getNickName(), session.getUserId(), banned ? "封禁" : "解封", targetUserId, finalReason);
    }

    public boolean isProviderReady(AiProvider p) {
        if (p == null || !Boolean.TRUE.equals(p.getEnabled())) {
            return false;
        }
        if (StrUtil.isBlank(p.getBaseUrl()) || StrUtil.isBlank(p.getModel())) {
            return false;
        }
        String url = p.getBaseUrl().toLowerCase();
        if (url.contains("127.0.0.1") || url.contains("localhost")) {
            return true;
        }
        return StrUtil.isNotBlank(p.getApiKey());
    }

    public AiProvider getDefaultReadyProvider() {
        List<AiProvider> all = listAllProviderEntities();
        // 优先取 isDefault 且已启用就绪的
        for (AiProvider p : all) {
            if (Boolean.TRUE.equals(p.getIsDefault()) && isProviderReady(p)) {
                return p;
            }
        }
        // 其次任意已启用就绪的服务商
        for (AiProvider p : all) {
            if (isProviderReady(p)) {
                return p;
            }
        }
        return null;
    }

    public AiProvider findProviderByCode(String code) {
        if (StrUtil.isBlank(code)) {
            return null;
        }
        LambdaQueryWrapper<AiProvider> q = Wrappers.lambdaQuery();
        q.eq(AiProvider::getCode, code.trim());
        return aiProviderMapper.selectOne(q);
    }

    /**
     * 解析指定机器人应当调用的大模型服务商：
     * - 直连服务商机器人（botType=provider）：严格只返回其绑定的对应服务商，绝不串台
     * - 协作角色机器人（botType=role）：若显式绑定 providerCode 则返回它；否则返回默认就绪服务商
     */
    public AiProvider resolveProviderForBot(AiBot bot) {
        if (bot == null) {
            return getDefaultReadyProvider();
        }
        if ("provider".equalsIgnoreCase(bot.getBotType())) {
            return findProviderByCode(bot.getProviderCode());
        }
        if (StrUtil.isNotBlank(bot.getProviderCode())) {
            return findProviderByCode(bot.getProviderCode());
        }
        return getDefaultReadyProvider();
    }

    public int resolveContextWindowForBot(AiBot bot) {
        AiProvider provider = resolveProviderForBot(bot);
        if (provider != null && provider.getContextWindow() != null) {
            return clampContextWindow(provider.getContextWindow(), 20);
        }
        AiConfig cfg = getRawConfig();
        return clampContextWindow(cfg.getContextWindow(), 20);
    }

    public AiBot findBotByUserId(Long userId) {
        if (userId == null) {
            return null;
        }
        LambdaQueryWrapper<AiBot> q = Wrappers.lambdaQuery();
        q.eq(AiBot::getUserId, userId).last("limit 1");
        return aiBotMapper.selectOne(q);
    }

    /**
     * 静默建立用户与 AI 机器人的双向好友关系（无冗余系统打扰消息），使 1 对 1 私聊原生支持离线同步与推送
     */
    public void ensureBotFriendshipSilent(Long userId, Long botUserId) {
        if (userId == null || botUserId == null || userId.equals(botUserId)) {
            return;
        }
        platformPort.ensureMutualFriendship(userId, botUserId);
    }

    /**
     * 一键开启与指定 AI 机器人的 1 对 1 私聊
     */
    public PlatformFriend startPrivateChatWithBot(Long botId) {
        PlatformSession session = platformPort.getCurrentSession();
        AiBot bot = aiBotMapper.selectById(botId);
        if (bot == null) {
            throw new AiHostException("AI 机器人不存在");
        }
        if (!Boolean.TRUE.equals(bot.getEnabled())) {
            throw new AiHostException("该 AI 尚未启用，请先在「设置 → AI 助手配置」开启后再私聊");
        }
        ensureBotFriendshipSilent(session.getUserId(), bot.getUserId());
        return platformPort.findFriendVO(bot.getUserId());
    }

    /**
     * 重置当前用户与指定 AI 机器人的 1 对 1 私聊上下文（发送分割线，之后提问只携带该线之后的新消息）
     */
    public void resetPrivateContext(Long botUserId) {
        PlatformSession session = platformPort.getCurrentSession();
        AiBot bot = findBotByUserId(botUserId);
        if (bot == null) {
            throw new AiHostException("目标用户不是 AI 机器人");
        }
        ensureBotFriendshipSilent(session.getUserId(), bot.getUserId());
        platformPort.sendPrivateBotTip(
            bot.getUserId(),
            session.getUserId(),
            "——— " + PRIVATE_NEW_SESSION_MARKER + " ———"
        );
    }

    public AiConfigVO getPublicConfig() {
        AiConfig cfg = getRawConfig();
        AiProvider def = getDefaultReadyProvider();
        boolean isAdmin = isCurrentUserAdmin();
        AiConfigVO vo = new AiConfigVO();
        vo.setIsAdmin(isAdmin);
        vo.setMode(cfg.getMode());
        vo.setEffectiveMode(def != null && !"mock".equalsIgnoreCase(cfg.getMode()) ? "llm" : "mock");
        vo.setBaseUrl(isAdmin ? (def != null ? def.getBaseUrl() : cfg.getBaseUrl()) : "");
        vo.setHasApiKey(def != null ? StrUtil.isNotBlank(def.getApiKey()) : StrUtil.isNotBlank(cfg.getApiKey()));
        vo.setApiKeyMasked(isAdmin ? maskKey(def != null ? def.getApiKey() : cfg.getApiKey()) : "");
        vo.setModel(def != null ? (def.getName() + " · " + def.getModel()) : cfg.getModel());
        vo.setTemperature(cfg.getTemperature());
        vo.setContextWindow(cfg.getContextWindow());
        vo.setAutoJoinNewGroup(Boolean.TRUE.equals(cfg.getAutoJoinNewGroup()));
        vo.setDefaultDriverType(normalizeDriverType(cfg.getDefaultDriverType(), "harness"));
        vo.setHarnessBridgeUrl(isAdmin ? StrUtil.blankToDefault(cfg.getHarnessBridgeUrl(), "http://127.0.0.1:8899") : "");
        vo.setHasHarnessBridgeToken(isAdmin && StrUtil.isNotBlank(cfg.getHarnessBridgeToken()));
        return vo;
    }

    public AiConfigVO updateConfig(AiConfigUpdateDTO dto) {
        AiConfig cfg = getRawConfig();
        if ("mock".equalsIgnoreCase(dto.getMode()) || "llm".equalsIgnoreCase(dto.getMode())) {
            cfg.setMode(dto.getMode().toLowerCase());
        }
        if (dto.getTemperature() != null) {
            cfg.setTemperature(Math.max(0.0, Math.min(1.5, dto.getTemperature())));
        }
        if (dto.getContextWindow() != null) {
            cfg.setContextWindow(clampContextWindow(dto.getContextWindow(), 20));
        }
        if (dto.getAutoJoinNewGroup() != null) {
            cfg.setAutoJoinNewGroup(dto.getAutoJoinNewGroup());
        }
        if (StrUtil.isNotBlank(dto.getDefaultDriverType())) {
            cfg.setDefaultDriverType(normalizeDriverType(dto.getDefaultDriverType(), "harness"));
        }
        if (StrUtil.isNotBlank(dto.getHarnessBridgeUrl())) {
            cfg.setHarnessBridgeUrl(dto.getHarnessBridgeUrl().trim());
        }
        if (Boolean.TRUE.equals(dto.getClearHarnessBridgeToken())) {
            cfg.setHarnessBridgeToken("");
        } else if (StrUtil.isNotBlank(dto.getHarnessBridgeToken())) {
            cfg.setHarnessBridgeToken(dto.getHarnessBridgeToken().trim());
        }
        cfg.setUpdatedTime(new Date());
        aiConfigMapper.updateById(cfg);
        return getPublicConfig();
    }

    private String maskKey(String key) {
        if (StrUtil.isBlank(key)) {
            return "";
        }
        if (key.length() <= 8) {
            return "****";
        }
        return key.substring(0, 4) + "..." + key.substring(key.length() - 4);
    }

    // ==================== 独立大模型服务商管理 ====================

    public List<AiProvider> listAllProviderEntities() {
        LambdaQueryWrapper<AiProvider> q = Wrappers.lambdaQuery();
        q.orderByAsc(AiProvider::getSortOrder).orderByAsc(AiProvider::getId);
        return aiProviderMapper.selectList(q);
    }

    public List<AiProviderVO> listProviders() {
        boolean isAdmin = isCurrentUserAdmin();
        List<AiProvider> providers = listAllProviderEntities();
        Map<String, AiBot> botByProviderCode = listAllBotEntities().stream()
            .filter(b -> "provider".equalsIgnoreCase(b.getBotType()))
            .collect(Collectors.toMap(AiBot::getProviderCode, b -> b, (a, b) -> a));

        return providers.stream()
            .map(p -> {
                AiProviderVO vo = toProviderVO(p, botByProviderCode.get(p.getCode()));
                if (!isAdmin) {
                    vo.setApiKeyMasked("");
                    vo.setBaseUrl("");
                }
                return vo;
            })
            .collect(Collectors.toList());
    }

    public AiProvider getProviderById(Long id) {
        AiProvider p = aiProviderMapper.selectById(id);
        if (p == null) {
            throw new AiHostException("服务商配置不存在");
        }
        return p;
    }

    public AiProviderVO createProvider(AiProviderSaveDTO dto) {
        if (StrUtil.isBlank(dto.getName())) {
            throw new AiHostException("服务商/AI 名称不能为空");
        }
        if (StrUtil.isBlank(dto.getBaseUrl()) || StrUtil.isBlank(dto.getModel())) {
            throw new AiHostException("API Base URL 和模型名称不能为空");
        }
        String code = StrUtil.isNotBlank(dto.getCode())
            ? dto.getCode().trim().toLowerCase().replaceAll("[^a-z0-9_-]", "")
            : "custom_" + UUID.randomUUID().toString().substring(0, 6);
        if (findProviderByCode(code) != null) {
            code = code + "_" + UUID.randomUUID().toString().substring(0, 4);
        }

        AiProvider p = new AiProvider();
        p.setCode(code);
        p.setName(dto.getName().trim());
        p.setBaseUrl(dto.getBaseUrl().trim());
        p.setApiKey(StrUtil.blankToDefault(dto.getApiKey(), "").trim());
        p.setModel(dto.getModel().trim());
        p.setTemperature(dto.getTemperature() != null ? Math.max(0.0, Math.min(1.5, dto.getTemperature())) : 0.4);
        p.setThinkingEffort(normalizeThinkingEffort(dto.getThinkingEffort()));
        AiConfig globalCfg = getRawConfig();
        int defaultWin = clampContextWindow(globalCfg.getContextWindow(), 20);
        p.setContextWindow(clampContextWindow(dto.getContextWindow(), defaultWin));
        String defDriver = normalizeDriverType(globalCfg.getDefaultDriverType(), "harness");
        p.setDriverType(normalizeDriverType(dto.getDriverType(), defDriver));
        p.setContextLimit(clampContextLimit(dto.getContextLimit(), 200_000));
        boolean enabled = dto.getEnabled() == null || Boolean.TRUE.equals(dto.getEnabled());
        p.setEnabled(enabled);
        p.setIsDefault(Boolean.TRUE.equals(dto.getIsDefault()));
        p.setLastTestMsg("");
        p.setSortOrder(200);
        p.setUpdatedTime(new Date());
        aiProviderMapper.insert(p);

        if (Boolean.TRUE.equals(p.getIsDefault())) {
            markOnlyDefaultProvider(p.getId());
        }
        AiBot directBot = syncDirectBotForProvider(p, true);
        ensureConfigModeLlmIfAnyReady();
        return toProviderVO(aiProviderMapper.selectById(p.getId()), directBot);
    }

    public AiProviderVO updateProvider(Long id, AiProviderSaveDTO dto) {
        AiProvider p = getProviderById(id);
        boolean wasEnabled = Boolean.TRUE.equals(p.getEnabled());

        if (StrUtil.isNotBlank(dto.getName())) {
            p.setName(dto.getName().trim());
        }
        if (StrUtil.isNotBlank(dto.getBaseUrl())) {
            p.setBaseUrl(dto.getBaseUrl().trim());
        }
        if (Boolean.TRUE.equals(dto.getClearApiKey())) {
            p.setApiKey("");
        } else if (StrUtil.isNotBlank(dto.getApiKey())) {
            p.setApiKey(dto.getApiKey().trim());
        }
        if (StrUtil.isNotBlank(dto.getModel())) {
            p.setModel(dto.getModel().trim());
        }
        if (dto.getTemperature() != null) {
            p.setTemperature(Math.max(0.0, Math.min(1.5, dto.getTemperature())));
        }
        if (dto.getThinkingEffort() != null) {
            p.setThinkingEffort(normalizeThinkingEffort(dto.getThinkingEffort()));
        }
        if (dto.getContextWindow() != null) {
            p.setContextWindow(clampContextWindow(dto.getContextWindow(), 20));
        }
        if (dto.getDriverType() != null) {
            p.setDriverType(normalizeDriverType(dto.getDriverType(), "harness"));
        }
        if (dto.getContextLimit() != null) {
            p.setContextLimit(clampContextLimit(dto.getContextLimit(), 200_000));
        }
        if (dto.getEnabled() != null) {
            p.setEnabled(dto.getEnabled());
        }
        if (dto.getIsDefault() != null) {
            p.setIsDefault(dto.getIsDefault());
        }
        p.setUpdatedTime(new Date());
        aiProviderMapper.updateById(p);

        if (Boolean.TRUE.equals(p.getIsDefault())) {
            markOnlyDefaultProvider(p.getId());
        }

        boolean newlyEnabled = !wasEnabled && Boolean.TRUE.equals(p.getEnabled());
        AiBot directBot = syncDirectBotForProvider(p, newlyEnabled || Boolean.TRUE.equals(p.getEnabled()));
        ensureConfigModeLlmIfAnyReady();
        return toProviderVO(aiProviderMapper.selectById(p.getId()), directBot);
    }

    public void deleteProvider(Long id) {
        AiProvider p = getProviderById(id);
        if (BUILTIN_PROVIDER_CODES.contains(p.getCode())) {
            throw new AiHostException("内置服务商不可删除，可点击停用");
        }
        LambdaQueryWrapper<AiBot> bq = Wrappers.lambdaQuery();
        bq.eq(AiBot::getCode, "provider_" + p.getCode());
        AiBot bot = aiBotMapper.selectOne(bq);
        if (bot != null) {
            bot.setEnabled(false);
            bot.setAutoJoin(false);
            aiBotMapper.updateById(bot);
        }
        aiProviderMapper.deleteById(id);
    }

    public void recordProviderTestResult(Long providerId, boolean ok, String msg) {
        if (providerId == null) {
            return;
        }
        AiProvider p = aiProviderMapper.selectById(providerId);
        if (p == null) {
            return;
        }
        p.setLastTestOk(ok);
        p.setLastTestMsg(StrUtil.sub(StrUtil.blankToDefault(msg, ""), 0, 500));
        p.setLastTestTime(new Date());
        aiProviderMapper.updateById(p);
    }

    private void markOnlyDefaultProvider(Long defaultId) {
        LambdaUpdateWrapper<AiProvider> uw = Wrappers.lambdaUpdate();
        uw.ne(AiProvider::getId, defaultId).set(AiProvider::getIsDefault, false);
        aiProviderMapper.update(null, uw);

        AiProvider def = aiProviderMapper.selectById(defaultId);
        if (def != null) {
            AiConfig cfg = getRawConfig();
            cfg.setBaseUrl(def.getBaseUrl());
            cfg.setModel(def.getModel());
            if (isProviderReady(def)) {
                cfg.setMode("llm");
            }
            cfg.setUpdatedTime(new Date());
            aiConfigMapper.updateById(cfg);
        }
    }

    private void ensureConfigModeLlmIfAnyReady() {
        AiProvider ready = getDefaultReadyProvider();
        if (ready != null) {
            AiConfig cfg = getRawConfig();
            if (!"llm".equalsIgnoreCase(cfg.getMode())) {
                cfg.setMode("llm");
                cfg.setUpdatedTime(new Date());
                aiConfigMapper.updateById(cfg);
            }
            // 若当前还没有默认服务商，自动把第一个就绪的服务商设为默认
            boolean hasDef = listAllProviderEntities().stream().anyMatch(x -> Boolean.TRUE.equals(x.getIsDefault()) && isProviderReady(x));
            if (!hasDef) {
                ready.setIsDefault(true);
                aiProviderMapper.updateById(ready);
            }
        }
    }

    /**
     * 同步服务商与它专属的直连对话 AI 机器人；服务商启用时自动把该直连 AI 拉入所有活跃群聊！
     */
    private AiBot syncDirectBotForProvider(AiProvider p, boolean autoAddToActiveGroups) {
        String botCode = "provider_" + p.getCode();
        String userName = "ai_p_" + p.getCode();
        LambdaQueryWrapper<AiBot> q = Wrappers.lambdaQuery();
        q.eq(AiBot::getCode, botCode);
        AiBot bot = aiBotMapper.selectOne(q);
        boolean active = Boolean.TRUE.equals(p.getEnabled());

        if (bot == null) {
            Long botUserId = platformPort.createBotUser(
                userName,
                p.getName(),
                "[直连模型] " + p.getName() + " (" + p.getModel() + ")",
                passwordEncoder.encode("BOT_" + UUID.randomUUID())
            );

            bot = new AiBot();
            bot.setUserId(botUserId);
            bot.setCode(botCode);
            bot.setBotType("provider");
            bot.setProviderCode(p.getCode());
            bot.setName(p.getName());
            bot.setBadge("直连模型");
            bot.setDescription("直连 " + p.getName() + "（" + p.getModel() + "）直接对话，不走模拟引擎。");
            bot.setSystemPrompt("你是直连 " + p.getName() + " API 的群聊 AI 对话助手。请直接、准确、简洁地回应群成员的问题，充分利用群聊上下文提供有价值的帮助。");
            bot.setTriggerKeywords(p.getName() + "," + p.getCode());
            bot.setEnabled(active);
            bot.setAutoJoin(active);
            bot.setSortOrder(100 + (p.getSortOrder() != null ? p.getSortOrder() : 0));
            bot.setUpdatedTime(new Date());
            aiBotMapper.insert(bot);

            p.setBotUserId(bot.getUserId());
            aiProviderMapper.updateById(p);
        } else {
            boolean nameChanged = !p.getName().equals(bot.getName());
            bot.setName(p.getName());
            bot.setDescription("直连 " + p.getName() + "（" + p.getModel() + "）直接对话，不走模拟引擎。");
            bot.setTriggerKeywords(p.getName() + "," + p.getCode());
            bot.setEnabled(active);
            bot.setAutoJoin(active);
            bot.setUpdatedTime(new Date());
            aiBotMapper.updateById(bot);

            platformPort.updateBotUserProfile(
                bot.getUserId(),
                p.getName(),
                "[直连模型] " + p.getName() + " (" + p.getModel() + ")",
                nameChanged
            );
            if (!Objects.equals(p.getBotUserId(), bot.getUserId())) {
                p.setBotUserId(bot.getUserId());
                aiProviderMapper.updateById(p);
            }
        }

        // 服务商启用后，自动将其直连 AI 机器人拉入所有未解散群，立即可 @
        if (active && autoAddToActiveGroups) {
            addBotToAllActiveGroups(bot);
        }
        return bot;
    }

    private void addBotToAllActiveGroups(AiBot bot) {
        for (PlatformGroup g : platformPort.listActiveGroups()) {
            if (!platformPort.isMemberActiveInGroup(g.getId(), bot.getUserId())) {
                platformPort.upsertBotMemberInGroup(g.getId(), bot.getUserId(), bot.getName());
            }
        }
    }

    private AiProviderVO toProviderVO(AiProvider p, AiBot bot) {
        AiProviderVO vo = new AiProviderVO();
        vo.setId(p.getId());
        vo.setCode(p.getCode());
        vo.setName(p.getName());
        vo.setBaseUrl(p.getBaseUrl());
        vo.setHasApiKey(StrUtil.isNotBlank(p.getApiKey()));
        vo.setApiKeyMasked(maskKey(p.getApiKey()));
        vo.setModel(p.getModel());
        vo.setTemperature(p.getTemperature());
        vo.setThinkingEffort(normalizeThinkingEffort(p.getThinkingEffort()));
        vo.setContextWindow(clampContextWindow(p.getContextWindow(), 20));
        vo.setDriverType(normalizeDriverType(p.getDriverType(), "harness"));
        vo.setContextLimit(clampContextLimit(p.getContextLimit(), ("deepseek".equals(p.getCode()) || "gemini".equals(p.getCode())) ? 1_000_000 : 200_000));
        vo.setEnabled(Boolean.TRUE.equals(p.getEnabled()));
        vo.setReady(isProviderReady(p));
        vo.setIsDefault(Boolean.TRUE.equals(p.getIsDefault()));
        vo.setBuiltin(BUILTIN_PROVIDER_CODES.contains(p.getCode()));
        vo.setBotId(bot != null ? bot.getId() : null);
        vo.setBotUserId(bot != null ? bot.getUserId() : p.getBotUserId());
        vo.setLastTestOk(p.getLastTestOk());
        vo.setLastTestMsg(p.getLastTestMsg());
        vo.setLastTestTime(p.getLastTestTime());
        vo.setSortOrder(p.getSortOrder());
        return vo;
    }

    // ==================== AI 机器人角色管理 ====================

    public List<AiBot> listAllBotEntities() {
        LambdaQueryWrapper<AiBot> wrapper = Wrappers.lambdaQuery();
        wrapper.orderByAsc(AiBot::getSortOrder).orderByAsc(AiBot::getId);
        return aiBotMapper.selectList(wrapper);
    }

    public Set<Long> getAllBotUserIds() {
        return listAllBotEntities().stream().map(AiBot::getUserId).collect(Collectors.toSet());
    }

    public boolean isBotUserId(Long userId) {
        if (userId == null) {
            return false;
        }
        return getAllBotUserIds().contains(userId);
    }

    public List<AiBotVO> listBots(Long groupId) {
        Set<Long> groupUserIds = groupId != null
            ? new HashSet<>(platformPort.findGroupMemberUserIds(groupId))
            : Collections.emptySet();
        Map<String, AiProvider> providerMap = listAllProviderEntities().stream()
            .collect(Collectors.toMap(AiProvider::getCode, p -> p, (a, b) -> a));
        AiProvider defaultProvider = getDefaultReadyProvider();

        return listAllBotEntities().stream()
            .map(bot -> toBotVO(bot, groupUserIds.contains(bot.getUserId()), providerMap, defaultProvider))
            .collect(Collectors.toList());
    }

    public AiBotVO updateBot(Long botId, AiBotUpdateDTO dto) {
        AiBot bot = aiBotMapper.selectById(botId);
        if (bot == null) {
            throw new AiHostException("AI 机器人不存在");
        }
        boolean nameChanged = false;
        if (StrUtil.isNotBlank(dto.getName()) && !dto.getName().trim().equals(bot.getName())) {
            bot.setName(dto.getName().trim());
            nameChanged = true;
        }
        if (dto.getBadge() != null) {
            bot.setBadge(dto.getBadge().trim());
        }
        if (dto.getDescription() != null) {
            bot.setDescription(dto.getDescription().trim());
        }
        if (StrUtil.isNotBlank(dto.getSystemPrompt())) {
            bot.setSystemPrompt(dto.getSystemPrompt().trim());
        }
        if (dto.getTriggerKeywords() != null) {
            bot.setTriggerKeywords(dto.getTriggerKeywords().trim());
        }
        if (dto.getProviderCode() != null && !"provider".equalsIgnoreCase(bot.getBotType())) {
            bot.setProviderCode(dto.getProviderCode().trim());
        }
        if (dto.getEnabled() != null) {
            bot.setEnabled(dto.getEnabled());
        }
        if (dto.getAutoJoin() != null) {
            bot.setAutoJoin(dto.getAutoJoin());
        }
        bot.setUpdatedTime(new Date());
        aiBotMapper.updateById(bot);

        platformPort.updateBotUserProfile(
            bot.getUserId(),
            bot.getName(),
            "[" + bot.getBadge() + "] " + bot.getDescription(),
            nameChanged
        );
        Map<String, AiProvider> providerMap = listAllProviderEntities().stream()
            .collect(Collectors.toMap(AiProvider::getCode, p -> p, (a, b) -> a));
        return toBotVO(bot, false, providerMap, getDefaultReadyProvider());
    }

    public void autoJoinBotsForNewGroup(Long groupId) {
        AiConfig cfg = getRawConfig();
        if (!Boolean.TRUE.equals(cfg.getAutoJoinNewGroup())) {
            return;
        }
        List<AiBot> autoBots = listAllBotEntities().stream()
            .filter(b -> Boolean.TRUE.equals(b.getEnabled()) && Boolean.TRUE.equals(b.getAutoJoin()))
            .collect(Collectors.toList());
        if (autoBots.isEmpty()) {
            return;
        }
        for (AiBot bot : autoBots) {
            platformPort.upsertBotMemberInGroup(groupId, bot.getUserId(), bot.getName());
        }
        log.info("新建群聊 {} 自动加入 AI 成员: {}", groupId, autoBots.stream().map(AiBot::getName).collect(Collectors.joining(",")));
    }

    public List<AiBotVO> toggleGroupBot(AiGroupBotToggleDTO dto) {
        PlatformSession session = platformPort.getCurrentSession();
        checkUserInGroup(dto.getGroupId(), session.getUserId());
        PlatformGroup group = platformPort.findGroupById(dto.getGroupId());
        if (group == null || Boolean.TRUE.equals(group.getDissolve())) {
            throw new AiHostException("群聊不存在或已解散");
        }
        AiBot bot = aiBotMapper.selectById(dto.getBotId());
        if (bot == null) {
            throw new AiHostException("AI 机器人不存在");
        }

        boolean activeInGroup = platformPort.isMemberActiveInGroup(dto.getGroupId(), bot.getUserId());
        if (Boolean.TRUE.equals(dto.getJoined())) {
            platformPort.upsertBotMemberInGroup(dto.getGroupId(), bot.getUserId(), bot.getName());
            sendSystemTip(dto.getGroupId(), session.getUserId(),
                String.format("%s 邀请 AI「%s」加入了群聊，输入 @%s 即可直接对话", session.getNickName(), bot.getName(), bot.getName()));
        } else {
            if (activeInGroup) {
                platformPort.removeBotMemberFromGroup(dto.getGroupId(), bot.getUserId());
                sendSystemTip(dto.getGroupId(), session.getUserId(),
                    String.format("%s 将 AI「%s」移出了群聊", session.getNickName(), bot.getName()));
            }
        }
        return listBots(dto.getGroupId());
    }

    public List<AiBotVO> joinAllEnabledBots(Long groupId) {
        PlatformSession session = platformPort.getCurrentSession();
        checkUserInGroup(groupId, session.getUserId());
        PlatformGroup group = platformPort.findGroupById(groupId);
        if (group == null || Boolean.TRUE.equals(group.getDissolve())) {
            throw new AiHostException("群聊不存在或已解散");
        }
        List<AiBot> enabledBots = listAllBotEntities().stream()
            .filter(b -> Boolean.TRUE.equals(b.getEnabled()))
            .collect(Collectors.toList());
        List<String> newlyJoinedNames = new ArrayList<>();
        for (AiBot bot : enabledBots) {
            if (!platformPort.isMemberActiveInGroup(groupId, bot.getUserId())) {
                platformPort.upsertBotMemberInGroup(groupId, bot.getUserId(), bot.getName());
                newlyJoinedNames.add(bot.getName());
            }
        }
        if (!newlyJoinedNames.isEmpty()) {
            sendSystemTip(groupId, session.getUserId(),
                String.format("%s 一键邀请 AI（%s）加入了群聊，输入 @ 即可随时对话",
                    session.getNickName(), String.join("、", newlyJoinedNames)));
        }
        return listBots(groupId);
    }

    public void sendGroupSystemTip(Long groupId, Long operatorId, String tipText) {
        sendSystemTip(groupId, operatorId, tipText);
    }

    private void sendSystemTip(Long groupId, Long operatorId, String tipText) {
        platformPort.sendGroupSystemTip(groupId, operatorId, tipText, getAllBotUserIds());
    }

    private AiBotVO toBotVO(
        AiBot bot,
        boolean inGroup,
        Map<String, AiProvider> providerMap,
        AiProvider defaultProvider
    ) {
        AiBotVO vo = new AiBotVO();
        vo.setId(bot.getId());
        vo.setUserId(bot.getUserId());
        vo.setCode(bot.getCode());
        vo.setBotType(StrUtil.blankToDefault(bot.getBotType(), "role"));
        vo.setProviderCode(StrUtil.blankToDefault(bot.getProviderCode(), ""));
        vo.setName(bot.getName());
        vo.setBadge(bot.getBadge());
        vo.setDescription(bot.getDescription());
        vo.setSystemPrompt(bot.getSystemPrompt());
        vo.setTriggerKeywords(bot.getTriggerKeywords());
        vo.setEnabled(Boolean.TRUE.equals(bot.getEnabled()));
        vo.setAutoJoin(Boolean.TRUE.equals(bot.getAutoJoin()));
        vo.setSortOrder(bot.getSortOrder());
        vo.setInGroup(inGroup);

        AiProvider effective = StrUtil.isNotBlank(bot.getProviderCode())
            ? providerMap.get(bot.getProviderCode())
            : defaultProvider;
        if (effective != null) {
            vo.setProviderId(effective.getId());
            vo.setProviderName(effective.getName());
            vo.setProviderModel(effective.getModel());
            vo.setProviderThinkingEffort(normalizeThinkingEffort(effective.getThinkingEffort()));
            vo.setProviderContextWindow(clampContextWindow(effective.getContextWindow(), 20));
            vo.setProviderDriverType(normalizeDriverType(effective.getDriverType(), "harness"));
            vo.setProviderContextLimit(clampContextLimit(effective.getContextLimit(), 200_000));
            vo.setProviderReady(isProviderReady(effective));
        } else {
            vo.setProviderId(null);
            vo.setProviderName("内置演示引擎");
            vo.setProviderModel("Mock");
            vo.setProviderThinkingEffort("");
            vo.setProviderContextWindow(clampContextWindow(getRawConfig().getContextWindow(), 20));
            vo.setProviderDriverType("api");
            vo.setProviderContextLimit(128_000);
            vo.setProviderReady(false);
        }
        return vo;
    }

    // ==================== 群待办看板 ====================

    public void checkUserInGroup(Long groupId, Long userId) {
        if (!platformPort.isUserInGroup(groupId, userId)) {
            throw new AiHostException("您不在该群聊中，无权访问群协作数据");
        }
    }

    public List<AiTask> listGroupTasks(Long groupId, String status) {
        LambdaQueryWrapper<AiTask> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(AiTask::getGroupId, groupId);
        if (StrUtil.isNotBlank(status) && !"all".equalsIgnoreCase(status)) {
            wrapper.eq(AiTask::getStatus, status);
        }
        wrapper.orderByDesc(AiTask::getCreatedTime);
        return aiTaskMapper.selectList(wrapper);
    }

    public AiTask createTask(Long groupId, AiTaskDTO dto, String createdBy, boolean createdByAi, Long sourceMsgId) {
        if (StrUtil.isBlank(dto.getTitle())) {
            throw new AiHostException("待办标题不能为空");
        }
        String title = dto.getTitle().trim();
        LambdaQueryWrapper<AiTask> dupQ = Wrappers.lambdaQuery();
        dupQ.eq(AiTask::getGroupId, groupId)
            .eq(AiTask::getTitle, title)
            .ne(AiTask::getStatus, "done")
            .last("limit 1");
        AiTask existing = aiTaskMapper.selectOne(dupQ);
        if (existing != null) {
            return existing;
        }
        AiTask task = new AiTask();
        task.setGroupId(groupId);
        task.setTitle(title);
        task.setDescription(StrUtil.blankToDefault(dto.getDescription(), ""));
        task.setAssignee(StrUtil.blankToDefault(dto.getAssignee(), "待认领"));
        String prio = StrUtil.blankToDefault(dto.getPriority(), "P1").toUpperCase();
        if (!Set.of("P0", "P1", "P2").contains(prio)) {
            prio = "P1";
        }
        task.setPriority(prio);
        task.setStatus("todo");
        task.setCreatedBy(StrUtil.blankToDefault(createdBy, "成员"));
        task.setCreatedByAi(createdByAi);
        task.setSourceMsgId(sourceMsgId);
        Date now = new Date();
        task.setCreatedTime(now);
        task.setUpdatedTime(now);
        aiTaskMapper.insert(task);
        return task;
    }

    public AiTask updateTask(Long taskId, AiTaskDTO dto) {
        AiTask task = aiTaskMapper.selectById(taskId);
        if (task == null) {
            throw new AiHostException("待办任务不存在");
        }
        if (StrUtil.isNotBlank(dto.getTitle())) {
            task.setTitle(dto.getTitle().trim());
        }
        if (dto.getDescription() != null) {
            task.setDescription(dto.getDescription().trim());
        }
        if (dto.getAssignee() != null) {
            task.setAssignee(StrUtil.blankToDefault(dto.getAssignee().trim(), "待认领"));
        }
        if (StrUtil.isNotBlank(dto.getPriority()) && Set.of("P0", "P1", "P2").contains(dto.getPriority().toUpperCase())) {
            task.setPriority(dto.getPriority().toUpperCase());
        }
        if (StrUtil.isNotBlank(dto.getStatus()) && Set.of("todo", "in_progress", "done").contains(dto.getStatus())) {
            task.setStatus(dto.getStatus());
        }
        task.setUpdatedTime(new Date());
        aiTaskMapper.updateById(task);
        return task;
    }

    public void deleteTask(Long taskId) {
        AiTask task = aiTaskMapper.selectById(taskId);
        if (task != null) {
            PlatformSession session = platformPort.getCurrentSession();
            checkUserInGroup(task.getGroupId(), session.getUserId());
            aiTaskMapper.deleteById(taskId);
        }
    }

    // ==================== 知识库管理与检索 ====================

    public List<AiKnowledge> listKnowledge(Long groupId) {
        LambdaQueryWrapper<AiKnowledge> wrapper = Wrappers.lambdaQuery();
        if (groupId != null && groupId > 0) {
            wrapper.in(AiKnowledge::getGroupId, List.of(0L, groupId));
        } else {
            wrapper.eq(AiKnowledge::getGroupId, 0L);
        }
        wrapper.orderByDesc(AiKnowledge::getUpdatedTime);
        return aiKnowledgeMapper.selectList(wrapper);
    }

    public AiKnowledge addKnowledge(AiKnowledgeDTO dto, String creatorName) {
        if (StrUtil.isBlank(dto.getTitle()) || StrUtil.isBlank(dto.getContent())) {
            throw new AiHostException("知识库标题和正文不能为空");
        }
        AiKnowledge kb = new AiKnowledge();
        kb.setGroupId(dto.getGroupId() != null && dto.getGroupId() > 0 ? dto.getGroupId() : 0L);
        kb.setTitle(dto.getTitle().trim());
        kb.setCategory(StrUtil.blankToDefault(dto.getCategory(), "团队规范").trim());
        kb.setTags(StrUtil.blankToDefault(dto.getTags(), "").trim());
        kb.setContent(dto.getContent().trim());
        kb.setCreatorName(StrUtil.blankToDefault(creatorName, "成员"));
        kb.setUpdatedTime(new Date());
        aiKnowledgeMapper.insert(kb);
        return kb;
    }

    public void deleteKnowledge(Long id) {
        AiKnowledge kb = aiKnowledgeMapper.selectById(id);
        if (kb == null) {
            return;
        }
        if (kb.getGroupId() == null || kb.getGroupId() <= 0) {
            requireAdmin();
        } else if (!isCurrentUserAdmin()) {
            PlatformSession session = platformPort.getCurrentSession();
            checkUserInGroup(kb.getGroupId(), session.getUserId());
        }
        aiKnowledgeMapper.deleteById(id);
    }

    public List<AiKnowledge> searchKnowledge(Long groupId, String query, int limit) {
        List<AiKnowledge> all = listKnowledge(groupId);
        String q = StrUtil.blankToDefault(query, "").trim().toLowerCase();
        if (q.isEmpty()) {
            return all.stream().limit(limit).collect(Collectors.toList());
        }
        String[] rawTokens = q.replace("，", " ").replace(",", " ").replace("、", " ").split("\\s+");
        Set<String> terms = new LinkedHashSet<>();
        for (String tk : rawTokens) {
            if (tk.isEmpty()) continue;
            terms.add(tk);
            if (tk.length() >= 4) {
                for (int i = 0; i < tk.length() - 1; i++) {
                    terms.add(tk.substring(i, i + 2));
                }
            }
        }
        List<Map.Entry<Integer, AiKnowledge>> scored = new ArrayList<>();
        for (AiKnowledge item : all) {
            String title = StrUtil.blankToDefault(item.getTitle(), "").toLowerCase();
            String tags = StrUtil.blankToDefault(item.getTags(), "").toLowerCase();
            String haystack = (title + " " + StrUtil.blankToDefault(item.getCategory(), "") + " " + tags + " " + StrUtil.blankToDefault(item.getContent(), "")).toLowerCase();
            int score = 0;
            if (haystack.contains(q)) {
                score += 10;
            }
            for (String term : terms) {
                if (title.contains(term)) {
                    score += 5;
                } else if (tags.contains(term)) {
                    score += 4;
                } else if (haystack.contains(term)) {
                    score += 1;
                }
            }
            if (score > 0) {
                scored.add(Map.entry(score, item));
            }
        }
        scored.sort((a, b) -> Integer.compare(b.getKey(), a.getKey()));
        return scored.stream().limit(limit).map(Map.Entry::getValue).collect(Collectors.toList());
    }
}
