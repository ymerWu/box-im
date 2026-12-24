<template>
  <div class="admin-console" v-loading="loading">
    <!-- 顶部概览头 -->
    <div class="section-card header-card">
      <div class="section-head">
        <div>
          <h4 class="section-title">
            <el-icon><Odometer /></el-icon>
            <span>系统管理控制台（管理员专属）</span>
            <el-tag size="small" type="danger" effect="dark">管理员权限</el-tag>
          </h4>
          <div class="section-sub">
            查看全站注册人数、实时在线用户、群聊活跃度，并对用户授予/撤销管理员权限或执行封禁/解封操作。
          </div>
        </div>
        <el-button size="small" type="primary" plain :loading="loading" @click="refreshAll">刷新全部数据</el-button>
      </div>

      <!-- 6 格核心统计仪表盘 -->
      <div v-if="overview" class="stat-grid">
        <div class="stat-card primary">
          <div class="stat-label">总注册用户（真人）</div>
          <div class="stat-value">{{ overview.totalHumanUsers }}</div>
          <div class="stat-foot">已封禁 {{ overview.bannedUsers }} 人 · AI 机器人 {{ overview.totalBots }} 个</div>
        </div>
        <div class="stat-card success">
          <div class="stat-label">当前在线人数</div>
          <div class="stat-value">{{ overview.onlineHumanUsers }}</div>
          <div class="stat-foot">
            在线率 {{ overview.totalHumanUsers > 0 ? Math.round((overview.onlineHumanUsers / overview.totalHumanUsers) * 100) : 0 }}%
          </div>
        </div>
        <div class="stat-card info">
          <div class="stat-label">今日新增注册</div>
          <div class="stat-value">{{ overview.todayNewUsers }}</div>
          <div class="stat-foot">近 7 天累计新增 {{ overview.last7DaysNewUsers }} 人</div>
        </div>
        <div class="stat-card warning">
          <div class="stat-label">活跃群聊数</div>
          <div class="stat-value">{{ overview.activeGroups }}</div>
          <div class="stat-foot">历史已解散群 {{ overview.dissolvedGroups }} 个</div>
        </div>
        <div class="stat-card">
          <div class="stat-label">群聊累计消息</div>
          <div class="stat-value">{{ overview.totalGroupMessages }}</div>
          <div class="stat-foot">私聊累计消息 {{ overview.totalPrivateMessages }} 条</div>
        </div>
        <div class="stat-card">
          <div class="stat-label">全站总消息量</div>
          <div class="stat-value">{{ (overview.totalGroupMessages || 0) + (overview.totalPrivateMessages || 0) }}</div>
          <div class="stat-foot">包含 AI 协同回复与文件消息</div>
        </div>
      </div>
    </div>

    <!-- 用户管理与群聊总览切换 -->
    <div class="section-card">
      <el-tabs v-model="activeSubTab">
        <!-- 子 Tab 1：注册用户管理 -->
        <el-tab-pane :label="`注册用户管理 (${users.length})`" name="users">
          <div class="toolbar-row">
            <el-input
              v-model="userKeyword"
              size="small"
              clearable
              placeholder="按用户名或昵称搜索..."
              style="width: 240px"
              @keyup.enter="loadUsers"
              @clear="loadUsers" />
            <el-button size="small" type="primary" plain @click="loadUsers">搜索</el-button>
            <el-radio-group v-model="userFilter" size="small" style="margin-left: auto">
              <el-radio-button value="all">全部 ({{ users.length }})</el-radio-button>
              <el-radio-button value="online">在线 ({{ onlineUserCount }})</el-radio-button>
              <el-radio-button value="admin">管理员 ({{ adminUserCount }})</el-radio-button>
              <el-radio-button value="banned">已封禁 ({{ bannedUserCount }})</el-radio-button>
            </el-radio-group>
          </div>

          <el-table :data="filteredUsers" stripe size="small" style="width: 100%" empty-text="暂无匹配用户">
            <el-table-column prop="id" label="ID" width="70" />
            <el-table-column label="用户" min-width="170">
              <template #default="{ row }">
                <div class="user-cell">
                  <span class="online-dot" :class="{ on: row.online }" :title="row.online ? '当前在线' : '离线'" />
                  <div class="user-names">
                    <strong>{{ row.nickName || row.userName }}</strong>
                    <span class="uname">@{{ row.userName }}</span>
                    <el-tag v-if="row.id === currentUserId" size="small" type="info" effect="plain">我</el-tag>
                  </div>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="角色" width="110">
              <template #default="{ row }">
                <el-tag v-if="row.isAdmin" size="small" type="danger" effect="dark">系统管理员</el-tag>
                <el-tag v-else size="small" type="info" effect="plain">普通成员</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="140">
              <template #default="{ row }">
                <template v-if="row.isBanned">
                  <el-tag size="small" type="danger" effect="light">已封禁</el-tag>
                  <div v-if="row.reason" class="ban-reason" :title="row.reason">{{ row.reason }}</div>
                </template>
                <el-tag v-else-if="row.online" size="small" type="success" effect="light">在线</el-tag>
                <el-tag v-else size="small" type="info" effect="plain">正常 · 离线</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="注册时间" width="145">
              <template #default="{ row }">{{ formatDateTime(row.createdTime) }}</template>
            </el-table-column>
            <el-table-column label="最后登录" width="145">
              <template #default="{ row }">{{ formatDateTime(row.lastLoginTime) }}</template>
            </el-table-column>
            <el-table-column label="管理操作" width="215" fixed="right">
              <template #default="{ row }">
                <div class="op-btns">
                  <el-button
                    v-if="!row.isAdmin"
                    size="small"
                    type="primary"
                    link
                    :disabled="row.isBanned"
                    :loading="busyUserId === row.id"
                    @click="onToggleAdmin(row, true)">
                    设为管理员
                  </el-button>
                  <el-button
                    v-else
                    size="small"
                    type="warning"
                    link
                    :disabled="row.id === currentUserId"
                    :loading="busyUserId === row.id"
                    @click="onToggleAdmin(row, false)">
                    取消管理员
                  </el-button>
                  <el-divider direction="vertical" />
                  <el-button
                    v-if="!row.isBanned"
                    size="small"
                    type="danger"
                    link
                    :disabled="row.id === currentUserId || row.isAdmin"
                    :loading="busyUserId === row.id"
                    @click="onBanUser(row)">
                    封禁
                  </el-button>
                  <el-button
                    v-else
                    size="small"
                    type="success"
                    link
                    :loading="busyUserId === row.id"
                    @click="onUnbanUser(row)">
                    解封
                  </el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <!-- 子 Tab 2：全站群聊总览 -->
        <el-tab-pane :label="`全站群聊总览 (${groups.length})`" name="groups">
          <div class="toolbar-row">
            <el-input
              v-model="groupKeyword"
              size="small"
              clearable
              placeholder="按群名称或群主搜索..."
              style="width: 240px" />
            <el-radio-group v-model="groupFilter" size="small" style="margin-left: auto">
              <el-radio-button value="all">全部 ({{ groups.length }})</el-radio-button>
              <el-radio-button value="active">正常 ({{ activeGroupCount }})</el-radio-button>
              <el-radio-button value="dissolved">已解散 ({{ dissolvedGroupCount }})</el-radio-button>
            </el-radio-group>
          </div>

          <el-table :data="filteredGroups" stripe size="small" style="width: 100%" empty-text="暂无群聊记录">
            <el-table-column prop="id" label="群 ID" width="75" />
            <el-table-column prop="name" label="群名称" min-width="170">
              <template #default="{ row }">
                <strong>{{ row.name }}</strong>
              </template>
            </el-table-column>
            <el-table-column label="群主" width="130">
              <template #default="{ row }">{{ row.ownerNickName }} (#{{ row.ownerId }})</template>
            </el-table-column>
            <el-table-column label="成员构成" width="150">
              <template #default="{ row }">
                <span>真人 <b>{{ row.humanMemberCount }}</b></span>
                <span class="member-sep">/</span>
                <span>AI <b>{{ row.botMemberCount }}</b></span>
              </template>
            </el-table-column>
            <el-table-column prop="messageCount" label="群消息数" width="100" />
            <el-table-column label="状态" width="95">
              <template #default="{ row }">
                <el-tag v-if="row.dissolve" size="small" type="danger" effect="light">已解散</el-tag>
                <el-tag v-else size="small" type="success" effect="light">正常</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="创建时间" width="150">
              <template #default="{ row }">{{ formatDateTime(row.createdTime) }}</template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
      </el-tabs>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Odometer } from '@element-plus/icons-vue';
import {
  getAiAdminOverview,
  listAiAdminGroups,
  listAiAdminUsers,
  setAiAdminUserBan,
  setAiAdminUserRole
} from '@/api/ai';
import type { AiAdminGroupVO, AiAdminOverviewVO, AiAdminUserVO } from '@/api/ai/types';
import { useUserStore } from '@/stores/user';

const userStore = useUserStore();
const loading = ref(false);
const activeSubTab = ref('users');
const overview = ref<AiAdminOverviewVO | null>(null);
const users = ref<AiAdminUserVO[]>([]);
const groups = ref<AiAdminGroupVO[]>([]);

const userKeyword = ref('');
const userFilter = ref<'all' | 'online' | 'admin' | 'banned'>('all');
const groupKeyword = ref('');
const groupFilter = ref<'all' | 'active' | 'dissolved'>('all');
const busyUserId = ref<number | null>(null);

const currentUserId = computed(() => userStore.userInfo?.id || 0);
const onlineUserCount = computed(() => users.value.filter((u) => u.online).length);
const adminUserCount = computed(() => users.value.filter((u) => u.isAdmin).length);
const bannedUserCount = computed(() => users.value.filter((u) => u.isBanned).length);

const activeGroupCount = computed(() => groups.value.filter((g) => !g.dissolve).length);
const dissolvedGroupCount = computed(() => groups.value.filter((g) => g.dissolve).length);

const filteredUsers = computed(() => {
  if (userFilter.value === 'online') return users.value.filter((u) => u.online);
  if (userFilter.value === 'admin') return users.value.filter((u) => u.isAdmin);
  if (userFilter.value === 'banned') return users.value.filter((u) => u.isBanned);
  return users.value;
});

const filteredGroups = computed(() => {
  const kw = groupKeyword.value.trim().toLowerCase();
  return groups.value.filter((g) => {
    if (groupFilter.value === 'active' && g.dissolve) return false;
    if (groupFilter.value === 'dissolved' && !g.dissolve) return false;
    if (kw) {
      const hit = (g.name || '').toLowerCase().includes(kw)
        || (g.ownerNickName || '').toLowerCase().includes(kw)
        || String(g.id).includes(kw);
      if (!hit) return false;
    }
    return true;
  });
});

const formatDateTime = (raw?: string | null) => {
  if (!raw) return '-';
  const d = new Date(raw);
  if (Number.isNaN(d.getTime())) return String(raw).slice(0, 16);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

const loadUsers = async () => {
  users.value = await listAiAdminUsers(userKeyword.value.trim());
};

const refreshAll = async () => {
  loading.value = true;
  try {
    const [ov, userList, groupList] = await Promise.all([
      getAiAdminOverview(),
      listAiAdminUsers(userKeyword.value.trim()),
      listAiAdminGroups()
    ]);
    overview.value = ov;
    users.value = userList;
    groups.value = groupList;
  } finally {
    loading.value = false;
  }
};

const onToggleAdmin = async (u: AiAdminUserVO, makeAdmin: boolean) => {
  await ElMessageBox.confirm(
    makeAdmin
      ? `确认将用户「${u.nickName || u.userName}」设为系统管理员吗？设为管理员后其可管理所有大模型 API Key、全局沙盒与系统用户。`
      : `确认取消用户「${u.nickName || u.userName}」的系统管理员权限吗？`,
    makeAdmin ? '授予管理员权限' : '取消管理员权限',
    { type: 'warning' }
  );
  busyUserId.value = u.id;
  try {
    await setAiAdminUserRole(u.id, makeAdmin);
    ElMessage.success(makeAdmin ? `已授予「${u.nickName || u.userName}」管理员权限` : `已取消「${u.nickName || u.userName}」的管理员权限`);
    await refreshAll();
  } finally {
    busyUserId.value = null;
  }
};

const onBanUser = async (u: AiAdminUserVO) => {
  const { value } = await ElMessageBox.prompt(
    `请输入封禁「${u.nickName || u.userName}」的原因（封禁后将立即强制踢下线且禁止登录）：`,
    '封禁账号',
    {
      confirmButtonText: '确认封禁',
      cancelButtonText: '取消',
      inputValue: '违反系统使用规范',
      inputPlaceholder: '填写封禁原因'
    }
  );
  busyUserId.value = u.id;
  try {
    await setAiAdminUserBan(u.id, true, value || '违反系统使用规范');
    ElMessage.success(`已封禁账号「${u.nickName || u.userName}」并强制下线`);
    await refreshAll();
  } finally {
    busyUserId.value = null;
  }
};

const onUnbanUser = async (u: AiAdminUserVO) => {
  await ElMessageBox.confirm(`确认解除对「${u.nickName || u.userName}」的封禁限制吗？`, '解除封禁', { type: 'info' });
  busyUserId.value = u.id;
  try {
    await setAiAdminUserBan(u.id, false, '');
    ElMessage.success(`已解封账号「${u.nickName || u.userName}」`);
    await refreshAll();
  } finally {
    busyUserId.value = null;
  }
};

const init = () => {
  void refreshAll();
};

defineExpose({ init });
</script>

<style scoped lang="scss">
.admin-console {
  padding: 16px;
  max-width: 1060px;

  .section-card {
    background: #fff;
    border-radius: 12px;
    padding: 18px 20px;
    margin-bottom: 16px;
    border: 1px solid #eef0f4;
  }

  .header-card {
    border-color: #dbeafe;
    background: linear-gradient(180deg, #f8fbff 0%, #ffffff 100%);
  }

  .section-head {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 14px;
  }

  .section-title {
    display: flex;
    align-items: center;
    gap: 8px;
    margin: 0;
    font-size: 15.5px;
    color: #1f2937;

    .el-icon {
      color: var(--im-color-primary);
      font-size: 18px;
    }
  }

  .section-sub {
    margin-top: 4px;
    font-size: 12px;
    color: #6b7280;
  }

  .stat-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
    gap: 10px;
  }

  .stat-card {
    background: #f8fafc;
    border: 1px solid #e5e7eb;
    border-radius: 10px;
    padding: 12px 14px;

    &.primary {
      background: #eff6ff;
      border-color: #bfdbfe;
      .stat-value { color: #1d4ed8; }
    }

    &.success {
      background: #ecfdf5;
      border-color: #a7f3d0;
      .stat-value { color: #047857; }
    }

    &.warning {
      background: #fffbeb;
      border-color: #fde68a;
      .stat-value { color: #b45309; }
    }

    &.info {
      background: #f5f3ff;
      border-color: #ddd6fe;
      .stat-value { color: #6d28d9; }
    }
  }

  .stat-label {
    font-size: 12px;
    color: #6b7280;
    font-weight: 600;
  }

  .stat-value {
    margin: 6px 0 4px;
    font-size: 24px;
    font-weight: 700;
    color: #111827;
    line-height: 1.1;
  }

  .stat-foot {
    font-size: 11.5px;
    color: #6b7280;
  }

  .toolbar-row {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
    margin-bottom: 12px;
  }

  .user-cell {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  .online-dot {
    width: 8px;
    height: 8px;
    border-radius: 50%;
    background: #d1d5db;
    flex-shrink: 0;

    &.on {
      background: #10b981;
      box-shadow: 0 0 0 3px rgba(16, 185, 129, 0.2);
    }
  }

  .user-names {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;

    .uname {
      font-size: 12px;
      color: #6b7280;
      font-family: monospace;
    }
  }

  .ban-reason {
    margin-top: 2px;
    font-size: 11px;
    color: #b91c1c;
    max-width: 125px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .op-btns {
    display: flex;
    align-items: center;
  }

  .member-sep {
    margin: 0 6px;
    color: #9ca3af;
  }
}
</style>
