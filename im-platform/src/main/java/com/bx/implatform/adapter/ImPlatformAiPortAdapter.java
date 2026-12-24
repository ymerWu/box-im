package com.bx.implatform.adapter;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bx.imclient.IMClient;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.enums.IMForceLogoutType;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMGroupMessage;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imai.port.*;
import com.bx.imai.service.AiBotBootstrapRunner;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.*;
import com.bx.implatform.enums.ChatType;
import com.bx.implatform.enums.DeleteType;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.mapper.GroupMapper;
import com.bx.implatform.mapper.GroupMemberMapper;
import com.bx.implatform.mapper.GroupMessageMapper;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.service.*;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.thirdparty.storage.FileStorageAPI;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.util.ConvUtil;
import com.bx.implatform.vo.FriendVO;
import com.bx.implatform.vo.GroupMessageVO;
import com.bx.implatform.vo.PrivateMessageVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/**
 * im-platform 对 im-AI 端口接口（AiPlatformPort）的唯一薄适配器。
 * 将 AI 模块的跨模块访问与实时思考进度广播收口于此，保持 im-platform 核心业务纯净。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ImPlatformAiPortAdapter implements AiPlatformPort {

    private final UserMapper userMapper;
    private final GroupMapper groupMapper;
    private final GroupMemberMapper groupMemberMapper;
    private final GroupMessageMapper groupMessageMapper;
    private final PrivateMessageMapper privateMessageMapper;
    private final GroupMemberService groupMemberService;
    private final MessageDeletionService messageDeletionService;
    private final FileStorageAPI fileStorageAPI;
    private final IMClient imClient;
    private final RedisTemplate<String, Object> redisTemplate;

    @Lazy
    @Autowired
    private GroupMessageService groupMessageService;

    @Lazy
    @Autowired
    private PrivateMessageService privateMessageService;

    @Lazy
    @Autowired
    private FriendService friendService;

    @Override
    public PlatformSession getCurrentSession() {
        UserSession session = SessionContext.getSession();
        return new PlatformSession(session.getUserId(), session.getNickName());
    }

    @Override
    public boolean isUserInGroup(Long groupId, Long userId) {
        GroupMember member = groupMemberService.findByGroupAndUserId(groupId, userId);
        return member != null && !Boolean.TRUE.equals(member.getQuit());
    }

    @Override
    public PlatformUser findUserById(Long userId) {
        if (userId == null) return null;
        User u = userMapper.selectById(userId);
        return u == null ? null : new PlatformUser(u.getId(), u.getUserName(), u.getNickName(), u.getSignature());
    }

    @Override
    public PlatformUser findUserByUserName(String userName) {
        if (StrUtil.isBlank(userName)) return null;
        LambdaQueryWrapper<User> q = Wrappers.lambdaQuery();
        q.eq(User::getUserName, userName).last("limit 1");
        User u = userMapper.selectOne(q);
        return u == null ? null : new PlatformUser(u.getId(), u.getUserName(), u.getNickName(), u.getSignature());
    }

    @Override
    public Long createBotUser(String userName, String nickName, String signature, String encodedPassword) {
        User botUser = new User();
        botUser.setUserName(userName);
        botUser.setNickName(nickName);
        botUser.setHeadImage("");
        botUser.setHeadImageThumb("");
        botUser.setPassword(encodedPassword);
        botUser.setSex(0);
        botUser.setIsBanned(false);
        botUser.setReason("");
        botUser.setType(AiBotBootstrapRunner.USER_TYPE_AI_BOT);
        botUser.setSignature(StrUtil.sub(signature, 0, 200));
        botUser.setCreatedTime(new Date());
        userMapper.insert(botUser);
        return botUser.getId();
    }

    @Override
    public void updateBotUserProfile(Long userId, String nickName, String signature, boolean syncGroupAndFriendName) {
        User botUser = userMapper.selectById(userId);
        if (botUser != null) {
            botUser.setNickName(nickName);
            botUser.setSignature(StrUtil.sub(signature, 0, 200));
            userMapper.updateById(botUser);
        }
        if (syncGroupAndFriendName) {
            LambdaUpdateWrapper<GroupMember> gmUpdate = Wrappers.lambdaUpdate();
            gmUpdate.eq(GroupMember::getUserId, userId)
                .set(GroupMember::getUserNickName, nickName)
                .set(GroupMember::getVersion, groupMemberService.getNextVersion());
            groupMemberService.update(gmUpdate);

            LambdaUpdateWrapper<Friend> fUpdate = Wrappers.lambdaUpdate();
            fUpdate.eq(Friend::getFriendId, userId)
                .set(Friend::getFriendNickName, nickName)
                .set(Friend::getVersion, friendService.getNextVersion());
            friendService.update(fUpdate);
        }
    }

    @Override
    public void ensureMutualFriendship(Long userId, Long botUserId) {
        if (!Boolean.TRUE.equals(friendService.isFriend(userId, botUserId))) {
            friendService.bindFriend(userId, botUserId);
        }
        if (!Boolean.TRUE.equals(friendService.isFriend(botUserId, userId))) {
            friendService.bindFriend(botUserId, userId);
        }
    }

    @Override
    public PlatformFriend findFriendVO(Long targetFriendUserId) {
        FriendVO vo = friendService.findFriend(targetFriendUserId);
        if (vo == null) return null;
        PlatformFriend pf = new PlatformFriend();
        pf.setId(vo.getId());
        pf.setNickName(vo.getNickName());
        pf.setHeadImage(vo.getHeadImage());
        pf.setIsDnd(vo.getIsDnd());
        pf.setIsTop(vo.getIsTop());
        pf.setDeleted(vo.getDeleted());
        pf.setVersion(vo.getVersion());
        return pf;
    }

    @Override
    public PlatformGroup findGroupById(Long groupId) {
        if (groupId == null) return null;
        Group g = groupMapper.selectById(groupId);
        return g == null ? null : new PlatformGroup(g.getId(), g.getName(), g.getNotice(), g.getDissolve());
    }

    @Override
    public List<PlatformGroup> listActiveGroups() {
        LambdaQueryWrapper<Group> gq = Wrappers.lambdaQuery();
        gq.eq(Group::getDissolve, false);
        return groupMapper.selectList(gq).stream()
            .map(g -> new PlatformGroup(g.getId(), g.getName(), g.getNotice(), g.getDissolve()))
            .collect(Collectors.toList());
    }

    @Override
    public List<Long> findGroupMemberUserIds(Long groupId) {
        return groupMemberService.findUserIdsByGroupId(groupId);
    }

    @Override
    public boolean isMemberActiveInGroup(Long groupId, Long userId) {
        GroupMember gm = groupMemberService.findByGroupAndUserId(groupId, userId);
        return gm != null && !Boolean.TRUE.equals(gm.getQuit());
    }

    @Override
    public void upsertBotMemberInGroup(Long groupId, Long botUserId, String botNickName) {
        GroupMember existing = groupMemberService.findByGroupAndUserId(groupId, botUserId);
        GroupMember gm = existing != null ? existing : new GroupMember();
        gm.setGroupId(groupId);
        gm.setUserId(botUserId);
        gm.setUserNickName(botNickName);
        gm.setHeadImage("");
        gm.setQuit(false);
        gm.setQuitTime(null);
        gm.setCreatedTime(new Date());
        if (gm.getIsDnd() == null) gm.setIsDnd(false);
        if (gm.getIsTop() == null) gm.setIsTop(false);
        groupMemberService.saveOrUpdateBatch(groupId, List.of(gm));
    }

    @Override
    public void ensureBotMemberIfNeverJoined(Long groupId, Long botUserId, String botNickName) {
        GroupMember existing = groupMemberService.findByGroupAndUserId(groupId, botUserId);
        if (existing != null) {
            return;
        }
        upsertBotMemberInGroup(groupId, botUserId, botNickName);
    }

    @Override
    public void removeBotMemberFromGroup(Long groupId, Long botUserId) {
        groupMemberService.removeByGroupAndUserId(groupId, botUserId);
    }

    @Override
    public void updateGroupNotice(Long groupId, String notice) {
        Group g = groupMapper.selectById(groupId);
        if (g != null) {
            g.setNotice(notice);
            groupMapper.updateById(g);
            redisTemplate.delete(RedisKey.IM_CACHE_GROUP + "::" + groupId);
        }
    }

    @Override
    public List<PlatformChatMessage> loadRecentGroupMessages(Long groupId, int limit, Long excludeBeforeId) {
        int safeLimit = Math.max(0, Math.min(100, limit));
        if (safeLimit == 0) return Collections.emptyList();
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(GroupMessage::getGroupId, groupId)
            .in(GroupMessage::getType, List.of(MessageType.TEXT.code(), MessageType.IMAGE.code(), MessageType.FILE.code()))
            .ne(GroupMessage::getStatus, MessageStatus.RECALL.code());
        if (excludeBeforeId != null) {
            wrapper.lt(GroupMessage::getId, excludeBeforeId);
        }
        wrapper.orderByDesc(GroupMessage::getId).last("limit " + safeLimit);
        List<GroupMessage> list = groupMessageMapper.selectList(wrapper);
        Collections.reverse(list);
        return list.stream().map(ImPlatformAiPortAdapter::toPlatformGroupMsg).collect(Collectors.toList());
    }

    @Override
    public List<PlatformChatMessage> loadRecentPrivateMessages(
        Long userId, Long botUserId, Long triggerMsgId, int limit, String resetMarker
    ) {
        int safeLimit = Math.max(0, Math.min(100, limit));
        if (safeLimit == 0) return Collections.emptyList();
        String convKey = ConvUtil.buildConvKey(userId, botUserId);

        long minValidId = 0L;
        Set<Long> deletedMsgIds = new HashSet<>();
        List<MessageDeletion> deletions = messageDeletionService.findByChatIdAndType(userId, ChatType.PRIVATE.getCode(), botUserId);
        if (deletions != null) {
            for (MessageDeletion d : deletions) {
                if (DeleteType.BY_CHAT.getCode().equals(d.getDeleteType()) && d.getMessageId() != null) {
                    minValidId = Math.max(minValidId, d.getMessageId());
                } else if (DeleteType.BY_MESSAGE.getCode().equals(d.getDeleteType()) && d.getMessageId() != null) {
                    deletedMsgIds.add(d.getMessageId());
                }
            }
        }

        LambdaQueryWrapper<PrivateMessage> resetQ = Wrappers.lambdaQuery();
        resetQ.eq(PrivateMessage::getConvKey, convKey)
            .eq(PrivateMessage::getType, MessageType.TIP_TEXT.code())
            .like(PrivateMessage::getContent, resetMarker);
        if (triggerMsgId != null) {
            resetQ.lt(PrivateMessage::getId, triggerMsgId);
        }
        resetQ.orderByDesc(PrivateMessage::getId).last("limit 1");
        PrivateMessage lastReset = privateMessageMapper.selectOne(resetQ);
        if (lastReset != null && lastReset.getId() != null) {
            minValidId = Math.max(minValidId, lastReset.getId());
        }

        int fetchLimit = Math.min(150, safeLimit + deletedMsgIds.size());
        LambdaQueryWrapper<PrivateMessage> q = Wrappers.lambdaQuery();
        q.eq(PrivateMessage::getConvKey, convKey)
            .in(PrivateMessage::getType, List.of(MessageType.TEXT.code(), MessageType.IMAGE.code(), MessageType.FILE.code()))
            .ne(PrivateMessage::getStatus, MessageStatus.RECALL.code());
        if (minValidId > 0) q.gt(PrivateMessage::getId, minValidId);
        if (triggerMsgId != null) q.lt(PrivateMessage::getId, triggerMsgId);
        q.orderByDesc(PrivateMessage::getId).last("limit " + fetchLimit);

        List<PrivateMessage> raw = privateMessageMapper.selectList(q);
        List<PrivateMessage> filtered = raw.stream()
            .filter(m -> !deletedMsgIds.contains(m.getId()))
            .limit(safeLimit)
            .collect(Collectors.toList());
        Collections.reverse(filtered);
        return filtered.stream().map(ImPlatformAiPortAdapter::toPlatformPrivateMsg).collect(Collectors.toList());
    }

    @Override
    public boolean hasNewerPrivateUserMessage(Long userId, Long botUserId, Long afterMsgId) {
        if (afterMsgId == null) return false;
        LambdaQueryWrapper<PrivateMessage> q = Wrappers.lambdaQuery();
        q.eq(PrivateMessage::getConvKey, ConvUtil.buildConvKey(userId, botUserId))
            .eq(PrivateMessage::getSendId, userId)
            .gt(PrivateMessage::getId, afterMsgId)
            .in(PrivateMessage::getType, List.of(MessageType.TEXT.code(), MessageType.IMAGE.code(), MessageType.FILE.code()))
            .last("limit 1");
        return privateMessageMapper.selectCount(q) > 0;
    }

    @Override
    public Long sendGroupBotMessage(
        Long groupId, Long botUserId, String botNickName, String content, Long atUserId, Set<Long> allBotUserIds
    ) {
        GroupMessage message = new GroupMessage();
        message.setLocalId(IdWorker.getIdStr());
        message.setGroupId(groupId);
        message.setSendId(botUserId);
        message.setSendNickName(botNickName);
        message.setSendTime(new Date());
        message.setContent(content);
        message.setType(MessageType.TEXT.code());
        message.setStatus(MessageStatus.PENDING.code());
        message.setReceipt(false);
        message.setReceiptOk(false);
        if (atUserId != null && atUserId > 0) {
            message.setAtUserIds(String.valueOf(atUserId));
        }
        groupMessageService.saveMessage(message);

        Set<Long> botIds = allBotUserIds != null ? allBotUserIds : Collections.emptySet();
        List<Long> recvIds = groupMemberService.findUserIdsByGroupId(groupId).stream()
            .filter(id -> !botIds.contains(id))
            .collect(Collectors.toList());

        GroupMessageVO vo = BeanUtils.copyProperties(message, GroupMessageVO.class);
        if (atUserId != null && atUserId > 0) {
            vo.setAtUserIds(List.of(atUserId));
        }
        IMGroupMessage<GroupMessageVO> sendMessage = new IMGroupMessage<>();
        sendMessage.setSender(new IMUserInfo(botUserId, IMTerminalType.WEB.code()));
        sendMessage.setRecvIds(recvIds);
        sendMessage.setSendToSelf(false);
        sendMessage.setSendResult(false);
        sendMessage.setData(vo);
        imClient.sendGroupMessage(sendMessage);
        log.info("AI 机器人发送群回复, botId:{}, groupId:{}, len:{}", botUserId, groupId, content.length());
        return message.getId();
    }

    @Override
    public void sendGroupSystemTip(Long groupId, Long operatorId, String tipText, Set<Long> allBotUserIds) {
        try {
            GroupMessage msg = new GroupMessage();
            msg.setLocalId(IdWorker.getIdStr());
            msg.setGroupId(groupId);
            msg.setSendId(operatorId);
            msg.setSendNickName("");
            msg.setContent(tipText);
            msg.setType(MessageType.TIP_TEXT.code());
            msg.setStatus(MessageStatus.PENDING.code());
            msg.setReceipt(false);
            msg.setReceiptOk(false);
            msg.setSendTime(new Date());
            groupMessageService.saveMessage(msg);

            Set<Long> botIds = allBotUserIds != null ? allBotUserIds : Collections.emptySet();
            List<Long> recvIds = groupMemberService.findUserIdsByGroupId(groupId).stream()
                .filter(id -> !botIds.contains(id))
                .collect(Collectors.toList());

            GroupMessageVO vo = new GroupMessageVO();
            vo.setId(msg.getId());
            vo.setSeqNo(msg.getSeqNo());
            vo.setLocalId(msg.getLocalId());
            vo.setGroupId(groupId);
            vo.setSendId(operatorId);
            vo.setContent(tipText);
            vo.setType(MessageType.TIP_TEXT.code());
            vo.setStatus(MessageStatus.PENDING.code());
            vo.setSendTime(msg.getSendTime());

            IMGroupMessage<GroupMessageVO> push = new IMGroupMessage<>();
            push.setSender(new IMUserInfo(operatorId, IMTerminalType.UNKNOW.code()));
            push.setRecvIds(recvIds);
            push.setSendToSelf(false);
            push.setSendResult(false);
            push.setData(vo);
            imClient.sendGroupMessage(push);
        } catch (Exception e) {
            log.warn("发送群系统提示失败: {}", e.getMessage());
        }
    }

    @Override
    public void sendPrivateBotMessage(Long botUserId, Long recvUserId, String content) {
        sendPrivateBotRaw(botUserId, recvUserId, content, MessageType.TEXT.code());
    }

    @Override
    public void sendPrivateBotTip(Long botUserId, Long recvUserId, String tipText) {
        sendPrivateBotRaw(botUserId, recvUserId, tipText, MessageType.TIP_TEXT.code());
    }

    private void sendPrivateBotRaw(Long botUserId, Long recvUserId, String content, Integer msgType) {
        PrivateMessage message = new PrivateMessage();
        message.setLocalId(IdWorker.getIdStr());
        message.setConvKey(ConvUtil.buildConvKey(botUserId, recvUserId));
        message.setSendId(botUserId);
        message.setRecvId(recvUserId);
        message.setContent(content);
        message.setType(msgType);
        message.setStatus(MessageStatus.PENDING.code());
        message.setSendTime(new Date());
        privateMessageService.saveMessage(message);

        PrivateMessageVO vo = BeanUtils.copyProperties(message, PrivateMessageVO.class);
        IMPrivateMessage<PrivateMessageVO> push = new IMPrivateMessage<>();
        push.setSender(new IMUserInfo(botUserId, IMTerminalType.WEB.code()));
        push.setRecvId(recvUserId);
        push.setSendToSelf(false);
        push.setSendResult(false);
        push.setData(vo);
        imClient.sendPrivateMessage(push);
    }

    @Override
    public void pushGroupAiProgress(
        Long groupId, Long botUserId, String botNickName, String progressJson, Set<Long> allBotUserIds
    ) {
        Set<Long> botIds = allBotUserIds != null ? allBotUserIds : Collections.emptySet();
        List<Long> recvIds = groupMemberService.findUserIdsByGroupId(groupId).stream()
            .filter(id -> !botIds.contains(id))
            .collect(Collectors.toList());
        if (recvIds.isEmpty()) return;

        GroupMessageVO vo = new GroupMessageVO();
        vo.setId(0L);
        vo.setLocalId("ai_prog_" + groupId + "_" + botUserId);
        vo.setGroupId(groupId);
        vo.setSendId(botUserId);
        vo.setSendNickName(botNickName);
        vo.setContent(progressJson);
        vo.setType(MessageType.AI_PROGRESS.code());
        vo.setStatus(MessageStatus.PENDING.code());
        vo.setSendTime(new Date());

        IMGroupMessage<GroupMessageVO> push = new IMGroupMessage<>();
        push.setSender(new IMUserInfo(botUserId, IMTerminalType.WEB.code()));
        push.setRecvIds(recvIds);
        push.setSendToSelf(false);
        push.setSendResult(false);
        push.setData(vo);
        imClient.sendGroupMessage(push);
    }

    @Override
    public void pushPrivateAiProgress(Long botUserId, Long recvUserId, String progressJson) {
        PrivateMessageVO vo = new PrivateMessageVO();
        vo.setId(0L);
        vo.setLocalId("ai_prog_p_" + botUserId);
        vo.setSendId(botUserId);
        vo.setRecvId(recvUserId);
        vo.setContent(progressJson);
        vo.setType(MessageType.AI_PROGRESS.code());
        vo.setStatus(MessageStatus.PENDING.code());
        vo.setSendTime(new Date());

        IMPrivateMessage<PrivateMessageVO> push = new IMPrivateMessage<>();
        push.setSender(new IMUserInfo(botUserId, IMTerminalType.WEB.code()));
        push.setRecvId(recvUserId);
        push.setSendToSelf(false);
        push.setSendResult(false);
        push.setData(vo);
        imClient.sendPrivateMessage(push);
    }

    @Override
    public byte[] readStorageFileByUrl(String fileUrl) {
        if (StrUtil.isBlank(fileUrl)) return null;
        String objectKey = fileStorageAPI.resolveObjectKey(fileUrl);
        if (StrUtil.isBlank(objectKey)) return null;
        return fileStorageAPI.getObject(objectKey);
    }

    // ==================== 管理员系统总览、用户与群聊管理 ====================

    @Override
    public PlatformUser findFirstHumanUser() {
        LambdaQueryWrapper<User> q = Wrappers.lambdaQuery();
        q.and(w -> w.isNull(User::getType).or().ne(User::getType, AiBotBootstrapRunner.USER_TYPE_AI_BOT))
            .orderByAsc(User::getId)
            .last("limit 1");
        User u = userMapper.selectOne(q);
        return u == null ? null : new PlatformUser(u.getId(), u.getUserName(), u.getNickName(), u.getSignature());
    }

    @Override
    public PlatformAdminOverview getPlatformAdminOverview() {
        List<User> allUsers = userMapper.selectList(null);
        List<User> humans = new ArrayList<>();
        long totalBots = 0;
        long bannedUsers = 0;
        long todayNew = 0;
        long last7dNew = 0;

        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        long todayStartMs = cal.getTimeInMillis();
        long sevenDaysAgoMs = System.currentTimeMillis() - 7L * 24 * 3600 * 1000L;

        for (User u : allUsers) {
            if (Objects.equals(u.getType(), AiBotBootstrapRunner.USER_TYPE_AI_BOT)) {
                totalBots++;
                continue;
            }
            humans.add(u);
            if (Boolean.TRUE.equals(u.getIsBanned())) {
                bannedUsers++;
            }
            if (u.getCreatedTime() != null) {
                long ts = u.getCreatedTime().getTime();
                if (ts >= todayStartMs) todayNew++;
                if (ts >= sevenDaysAgoMs) last7dNew++;
            }
        }

        List<Long> humanIds = humans.stream().map(User::getId).collect(Collectors.toList());
        long onlineCount = 0;
        if (!humanIds.isEmpty()) {
            List<Long> onlineIds = imClient.getOnlineUser(humanIds);
            onlineCount = onlineIds != null ? onlineIds.size() : 0;
        }

        List<Group> allGroups = groupMapper.selectList(null);
        long activeGroups = allGroups.stream().filter(g -> !Boolean.TRUE.equals(g.getDissolve())).count();
        long dissolvedGroups = allGroups.size() - activeGroups;

        Long groupMsgCount = groupMessageMapper.selectCount(null);
        Long privateMsgCount = privateMessageMapper.selectCount(null);

        PlatformAdminOverview ov = new PlatformAdminOverview();
        ov.setTotalHumanUsers((long) humans.size());
        ov.setOnlineHumanUsers(onlineCount);
        ov.setTodayNewUsers(todayNew);
        ov.setLast7DaysNewUsers(last7dNew);
        ov.setBannedUsers(bannedUsers);
        ov.setTotalBots(totalBots);
        ov.setActiveGroups(activeGroups);
        ov.setDissolvedGroups(dissolvedGroups);
        ov.setTotalGroupMessages(groupMsgCount != null ? groupMsgCount : 0L);
        ov.setTotalPrivateMessages(privateMsgCount != null ? privateMsgCount : 0L);
        return ov;
    }

    @Override
    public List<PlatformAdminUser> listAllHumanUsers(String keyword) {
        LambdaQueryWrapper<User> q = Wrappers.lambdaQuery();
        q.and(w -> w.isNull(User::getType).or().ne(User::getType, AiBotBootstrapRunner.USER_TYPE_AI_BOT));
        if (StrUtil.isNotBlank(keyword)) {
            String kw = keyword.trim();
            q.and(w -> w.like(User::getUserName, kw).or().like(User::getNickName, kw));
        }
        q.orderByDesc(User::getId);
        List<User> users = userMapper.selectList(q);
        List<Long> ids = users.stream().map(User::getId).collect(Collectors.toList());
        Set<Long> onlineSet = ids.isEmpty()
            ? Collections.emptySet()
            : new HashSet<>(Optional.ofNullable(imClient.getOnlineUser(ids)).orElse(Collections.emptyList()));

        List<PlatformAdminUser> result = new ArrayList<>(users.size());
        for (User u : users) {
            PlatformAdminUser vo = new PlatformAdminUser();
            vo.setId(u.getId());
            vo.setUserName(u.getUserName());
            vo.setNickName(u.getNickName());
            vo.setHeadImage(u.getHeadImageThumb());
            vo.setType(u.getType());
            vo.setIsBanned(Boolean.TRUE.equals(u.getIsBanned()));
            vo.setReason(StrUtil.blankToDefault(u.getReason(), ""));
            vo.setLastLoginTime(u.getLastLoginTime());
            vo.setCreatedTime(u.getCreatedTime());
            vo.setOnline(onlineSet.contains(u.getId()));
            vo.setIsAdmin(false);
            result.add(vo);
        }
        return result;
    }

    @Override
    public List<PlatformAdminGroup> listAllGroupsForAdmin() {
        List<Group> groups = groupMapper.selectList(Wrappers.<Group>lambdaQuery().orderByDesc(Group::getId));
        if (groups.isEmpty()) {
            return Collections.emptyList();
        }
        List<User> allUsers = userMapper.selectList(null);
        Map<Long, User> userMap = allUsers.stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
        Set<Long> botUserIds = allUsers.stream()
            .filter(u -> Objects.equals(u.getType(), AiBotBootstrapRunner.USER_TYPE_AI_BOT))
            .map(User::getId)
            .collect(Collectors.toSet());

        List<GroupMember> activeMembers = groupMemberMapper.selectList(
            Wrappers.<GroupMember>lambdaQuery().eq(GroupMember::getQuit, false)
        );
        Map<Long, List<GroupMember>> membersByGroup = activeMembers.stream()
            .collect(Collectors.groupingBy(GroupMember::getGroupId));

        List<PlatformAdminGroup> result = new ArrayList<>(groups.size());
        for (Group g : groups) {
            PlatformAdminGroup vo = new PlatformAdminGroup();
            vo.setId(g.getId());
            vo.setName(g.getName());
            vo.setOwnerId(g.getOwnerId());
            User owner = g.getOwnerId() != null ? userMap.get(g.getOwnerId()) : null;
            vo.setOwnerNickName(owner != null ? owner.getNickName() : ("#" + g.getOwnerId()));
            vo.setDissolve(Boolean.TRUE.equals(g.getDissolve()));
            vo.setCreatedTime(g.getCreatedTime());

            List<GroupMember> gms = membersByGroup.getOrDefault(g.getId(), Collections.emptyList());
            int humanCnt = 0;
            int botCnt = 0;
            for (GroupMember gm : gms) {
                if (botUserIds.contains(gm.getUserId())) {
                    botCnt++;
                } else {
                    humanCnt++;
                }
            }
            vo.setHumanMemberCount(humanCnt);
            vo.setBotMemberCount(botCnt);

            Long msgCnt = groupMessageMapper.selectCount(
                Wrappers.<GroupMessage>lambdaQuery().eq(GroupMessage::getGroupId, g.getId())
            );
            vo.setMessageCount(msgCnt != null ? msgCnt : 0L);
            result.add(vo);
        }
        return result;
    }

    @Override
    public void setUserBanned(Long userId, boolean banned, String reason) {
        User u = userMapper.selectById(userId);
        if (u == null) {
            throw new AiHostException("目标用户不存在");
        }
        u.setIsBanned(banned);
        u.setReason(banned ? StrUtil.blankToDefault(reason, "违反系统使用规范") : "");
        userMapper.updateById(u);

        String deniedKey = StrUtil.join(":", IMRedisKey.IM_USER_DENIED, userId);
        if (banned) {
            redisTemplate.opsForValue().set(deniedKey, IMForceLogoutType.BANNED.code());
            try {
                imClient.forceLogout(userId, IMForceLogoutType.BANNED.code(), u.getReason());
            } catch (Exception e) {
                log.warn("强制踢下线被封禁用户 {} 失败: {}", userId, e.getMessage());
            }
        } else {
            redisTemplate.delete(deniedKey);
        }
    }

    public static PlatformChatMessage toPlatformGroupMsg(GroupMessage m) {
        if (m == null) return null;
        return new PlatformChatMessage(
            m.getId(), m.getGroupId(), m.getSendId(), null,
            m.getSendNickName(), m.getContent(), m.getType(), m.getStatus(), m.getSendTime()
        );
    }

    public static PlatformChatMessage toPlatformPrivateMsg(PrivateMessage m) {
        if (m == null) return null;
        return new PlatformChatMessage(
            m.getId(), null, m.getSendId(), m.getRecvId(),
            null, m.getContent(), m.getType(), m.getStatus(), m.getSendTime()
        );
    }
}
