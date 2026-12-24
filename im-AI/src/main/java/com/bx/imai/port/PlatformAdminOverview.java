package com.bx.imai.port;

import lombok.Data;

@Data
public class PlatformAdminOverview {
    private Long totalHumanUsers;
    private Long onlineHumanUsers;
    private Long todayNewUsers;
    private Long last7DaysNewUsers;
    private Long bannedUsers;
    private Long totalBots;
    private Long activeGroups;
    private Long dissolvedGroups;
    private Long totalGroupMessages;
    private Long totalPrivateMessages;
}
