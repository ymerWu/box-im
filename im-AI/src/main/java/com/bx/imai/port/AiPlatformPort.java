package com.bx.imai.port;

import java.util.List;
import java.util.Set;

/**
 * im-AI 与宿主 IM 平台（im-platform）之间的唯一解耦端口。
 * 所有跨模块对用户、群组、好友、消息、文件存储及 WebSocket 推送的访问均经由此接口，
 * 从而使 im-AI 独立成顶级 Maven 子模块，与 im-platform 核心业务零循环依赖。
 */
public interface AiPlatformPort {

    // ==================== 会话与鉴权 ====================

    PlatformSession getCurrentSession();

    boolean isUserInGroup(Long groupId, Long userId);

    // ==================== 用户与机器人系统账号 ====================

    PlatformUser findUserById(Long userId);

    PlatformUser findUserByUserName(String userName);

    Long createBotUser(String userName, String nickName, String signature, String encodedPassword);

    void updateBotUserProfile(Long userId, String nickName, String signature, boolean syncGroupAndFriendName);

    // ==================== 好友与私聊关系 ====================

    void ensureMutualFriendship(Long userId, Long botUserId);

    PlatformFriend findFriendVO(Long targetFriendUserId);

    // ==================== 群聊与成员管理 ====================

    PlatformGroup findGroupById(Long groupId);

    List<PlatformGroup> listActiveGroups();

    List<Long> findGroupMemberUserIds(Long groupId);

    boolean isMemberActiveInGroup(Long groupId, Long userId);

    void upsertBotMemberInGroup(Long groupId, Long botUserId, String botNickName);

    void ensureBotMemberIfNeverJoined(Long groupId, Long botUserId, String botNickName);

    void removeBotMemberFromGroup(Long groupId, Long botUserId);

    void updateGroupNotice(Long groupId, String notice);

    // ==================== 群聊与私聊消息查询与发送 ====================

    List<PlatformChatMessage> loadRecentGroupMessages(Long groupId, int limit, Long excludeBeforeId);

    List<PlatformChatMessage> loadRecentPrivateMessages(Long userId, Long botUserId, Long triggerMsgId, int limit, String resetMarker);

    boolean hasNewerPrivateUserMessage(Long userId, Long botUserId, Long afterMsgId);

    Long sendGroupBotMessage(Long groupId, Long botUserId, String botNickName, String content, Long atUserId, Set<Long> allBotUserIds);

    void sendGroupSystemTip(Long groupId, Long operatorId, String tipText, Set<Long> allBotUserIds);

    void sendPrivateBotMessage(Long botUserId, Long recvUserId, String content);

    void sendPrivateBotTip(Long botUserId, Long recvUserId, String tipText);

    // ==================== 不落库实时 AI 思考/流式进度广播（MessageType = 31） ====================

    void pushGroupAiProgress(Long groupId, Long botUserId, String botNickName, String progressJson, Set<Long> allBotUserIds);

    void pushPrivateAiProgress(Long botUserId, Long recvUserId, String progressJson);

    // ==================== 对象存储（MinIO / OSS 等）附件读取 ====================

    byte[] readStorageFileByUrl(String fileUrl);

    // ==================== 管理员系统总览、用户与群聊管理 ====================

    PlatformUser findFirstHumanUser();

    PlatformAdminOverview getPlatformAdminOverview();

    List<PlatformAdminUser> listAllHumanUsers(String keyword);

    List<PlatformAdminGroup> listAllGroupsForAdmin();

    void setUserBanned(Long userId, boolean banned, String reason);
}
