<template>
  <div class="sandbox-console form-section" v-loading="loading">
    <div class="section-head">
      <div>
        <h4 class="section-title">
          <el-icon><DataBoard /></el-icon>
          <span>沙盒空间与动态服务管控台（全服务器透明可视化 · 一键关停与自动休眠）</span>
        </h4>
        <div class="section-sub">
          实时监控所有群聊的工作区磁盘占用、HTML 预览页、常驻 Harness 进程与 AI 启动的托管动态后端服务，随时一键关闭或清理废弃群空间。
        </div>
      </div>
      <div class="console-head-actions">
        <el-button size="small" plain :loading="loading" @click="refresh">刷新状态</el-button>
        <el-button size="small" plain @click="openPolicyDialog">自动回收策略</el-button>
        <el-button
          size="small"
          type="danger"
          plain
          :loading="stoppingAll"
          :disabled="totalActiveCount === 0"
          @click="onStopAllGlobal">
          一键停止全部运行服务
        </el-button>
      </div>
    </div>

    <el-alert
      v-if="overview && !overview.ok"
      type="error"
      show-icon
      :closable="false"
      :title="`无法读取沙盒管控数据：${overview.error || '请检查 boxim-dsh-bridge 状态'}`"
      style="margin-bottom: 12px" />

    <template v-if="overview && overview.ok && overview.host">
      <!-- 1. 服务器资源与并发红线仪表盘 -->
      <div class="meter-grid">
        <div class="meter-card">
          <div class="meter-label">宿主机内存</div>
          <div class="meter-value">
            可用 <strong>{{ overview.host.memAvailMb }} MB</strong>
            <span class="meter-sub">/ {{ overview.host.memTotalMb }} MB</span>
          </div>
          <el-progress
            :percentage="overview.host.memUsedPct"
            :status="overview.host.memUsedPct >= 85 ? 'exception' : overview.host.memUsedPct >= 72 ? 'warning' : undefined"
            :stroke-width="6"
            :show-text="false" />
          <div class="meter-foot">已用 {{ overview.host.memUsedPct }}% · 负载 {{ overview.host.loadAvg1m }} · Bridge {{ overview.host.bridgeRssMb }}MB</div>
        </div>

        <div class="meter-card">
          <div class="meter-label">宿主机磁盘</div>
          <div class="meter-value">
            可用 <strong>{{ overview.host.diskAvailGb }} GB</strong>
            <span class="meter-sub">/ {{ overview.host.diskTotalGb }} GB</span>
          </div>
          <el-progress
            :percentage="overview.host.diskUsedPct"
            :status="overview.host.diskUsedPct >= 85 ? 'exception' : undefined"
            :stroke-width="6"
            :show-text="false" />
          <div class="meter-foot">已用 {{ overview.host.diskUsedPct }}% · bwrap {{ overview.host.bwrapAvailable ? '内核隔离已启用' : '未就绪' }}</div>
        </div>

        <div class="meter-card">
          <div class="meter-label">托管动态后端服务</div>
          <div class="meter-value">
            <strong>{{ services.length }}</strong>
            <span class="meter-sub">/ {{ overview.policy?.maxServices ?? 3 }} 上限</span>
          </div>
          <div class="meter-foot">
            端口池 {{ overview.policy?.portStart }}-{{ overview.policy?.portEnd }} · 空闲 {{ overview.policy?.defaultTtlMinutes }} 分钟自动休眠
          </div>
        </div>

        <div class="meter-card">
          <div class="meter-label">常驻 Harness 热进程</div>
          <div class="meter-value">
            <strong>{{ warmWorkers.length }}</strong>
            <span class="meter-sub">/ {{ overview.policy?.maxWarmWorkers ?? 3 }} 上限</span>
          </div>
          <div class="meter-foot">
            空闲 {{ overview.policy?.warmIdleMinutes ?? 6 }} 分钟自动回收 · 群工作区共 {{ spaces.length }} 个
          </div>
        </div>
      </div>

      <!-- 2. 正在运行的动态后端服务 -->
      <div class="sub-block">
        <div class="sub-block-title">
          <span>🚀 正在运行的托管动态服务（{{ services.length }}）</span>
          <span class="sub-hint">单服务内存红线 {{ overview.policy?.maxServiceMemMb ?? 256 }}MB · 最长运行 {{ overview.policy?.maxRuntimeMinutes ?? 120 }} 分钟</span>
        </div>

        <div v-if="services.length" class="svc-list">
          <div v-for="svc in services" :key="svc.id" class="svc-card">
            <div class="svc-main">
              <div class="svc-title-line">
                <strong class="svc-name">{{ svc.name }}</strong>
                <el-tag size="small" type="success" effect="dark">运行中 · :{{ svc.port }}</el-tag>
                <el-tag size="small" type="info" effect="plain">群：{{ svc.groupName || `#${svc.groupId}` }}</el-tag>
                <el-tag v-if="svc.groupDissolved" size="small" type="danger" effect="light">群已解散</el-tag>
                <el-tag size="small" type="warning" effect="plain">内存 {{ svc.rssMb }} MB</el-tag>
              </div>
              <div class="svc-meta">
                <span>命令：<code>{{ svc.command }}</code></span>
                <span>已运行 {{ formatDuration(svc.uptimeSec) }}</span>
                <span>距自动休眠还有 {{ formatDuration(svc.remainTtlSec) }}</span>
              </div>
            </div>
            <div class="svc-actions">
              <a class="preview-btn" :href="svc.previewUrl" target="_blank" rel="noopener noreferrer">打开服务 ↗</a>
              <el-button size="small" plain @click="onViewLogs(svc)">日志</el-button>
              <el-button size="small" type="danger" plain :loading="busyKey === svc.id" @click="onStopService(svc)">
                停止服务
              </el-button>
            </div>
          </div>
        </div>
        <div v-else class="empty-strip">
          当前没有运行中的动态后端服务（0 占用）。当群聊中 AI 通过 <code>sandbox-service start</code> 启动 Node/Python 演示服务后，会实时出现在此处。
        </div>
      </div>

      <!-- 2.5 已休眠 / 已停止服务（支持一键重新启动） -->
      <div v-if="stoppedServices.length" class="sub-block">
        <div class="sub-block-title">
          <span>⏸️ 已休眠 / 已停止服务（{{ stoppedServices.length }} · 支持一键重新启动）</span>
          <span class="sub-hint">策略与服务清单已持久化，休眠后随时可一键原地热唤醒</span>
        </div>
        <div class="svc-list">
          <div v-for="sv in stoppedServices" :key="sv.id" class="svc-card stopped">
            <div class="svc-main">
              <div class="svc-title-line">
                <strong class="svc-name">{{ sv.name }}</strong>
                <el-tag size="small" type="info" effect="plain">已休眠</el-tag>
                <el-tag size="small" type="info" effect="plain">群：{{ sv.groupName || `#${sv.groupId}` }}</el-tag>
                <el-tag v-if="sv.groupDissolved" size="small" type="danger" effect="light">群已解散</el-tag>
              </div>
              <div class="svc-meta">
                <span>命令：<code>{{ sv.command }}</code></span>
                <span v-if="sv.lastStoppedReason">上次停止：{{ sv.lastStoppedReason }}</span>
                <span v-if="sv.lastStoppedAt">{{ formatTime(sv.lastStoppedAt) }}</span>
              </div>
            </div>
            <div class="svc-actions">
              <el-button
                v-if="!sv.groupDissolved"
                size="small"
                type="success"
                plain
                :loading="busyKey === `restart_${sv.id}`"
                @click="onRestartService(sv)">
                一键重启
              </el-button>
              <el-button
                size="small"
                type="danger"
                link
                :loading="busyKey === `del_${sv.id}`"
                @click="onDeleteStoppedService(sv)">
                移除记录
              </el-button>
            </div>
          </div>
        </div>
      </div>

      <!-- 3. 全服务器群沙盒空间总览 -->
      <div class="sub-block">
        <div class="sub-block-title">
          <span>🗂️ 全部群工作区与沙盒空间（{{ spaces.length }} 个群）</span>
          <span class="sub-hint">群聊解散时会自动清空空间；你也可以随时手动释放进程、下线 HTML 预览或彻底清空废弃群空间</span>
        </div>

        <div v-if="spaces.length" class="space-list">
          <div
            v-for="sp in spaces"
            :key="sp.groupId"
            class="space-row"
            :class="{ active: sp.runningServiceCount > 0 || sp.hasWarmWorker, dissolved: sp.groupDissolved }">
            <div class="space-info">
              <div class="space-title-line">
                <strong>{{ sp.groupName || `群 #${sp.groupId}` }}</strong>
                <span class="gid-tag">#{{ sp.groupId }}</span>
                <el-tag v-if="sp.groupDissolved" size="small" type="danger" effect="dark">群已解散 · 建议清空</el-tag>
                <el-tag v-if="sp.runningServiceCount > 0" size="small" type="success" effect="light">
                  {{ sp.runningServiceCount }} 个动态服务运行中
                </el-tag>
                <el-tag v-if="sp.hasWarmWorker" size="small" type="primary" effect="plain">
                  热进程驻留 ({{ sp.warmWorker?.rssMb ?? 0 }}MB)
                </el-tag>
                <el-tag v-if="sp.staleDays >= 14" size="small" type="warning" effect="plain">
                  已静默 {{ sp.staleDays }} 天
                </el-tag>
                <el-tag
                  v-if="sp.runningServiceCount === 0 && !sp.hasWarmWorker && !sp.groupDissolved"
                  size="small"
                  type="info"
                  effect="plain">
                  静默 (0 进程)
                </el-tag>
              </div>
              <div class="space-meta">
                <span>磁盘占用：<b>{{ formatBytes(sp.totalBytes) }}</b></span>
                <span>HTML 预览文件：<b>{{ sp.sandboxFileCount }}</b> 个（{{ formatBytes(sp.sandboxBytes) }}）</span>
                <span>工作区文件：<b>{{ sp.workspaceFileCount }}</b> 个</span>
                <span v-if="sp.totalRssMb > 0">当前内存：<b>{{ sp.totalRssMb }} MB</b></span>
                <span v-if="sp.lastActiveTime">最近活跃：{{ formatTime(sp.lastActiveTime) }}</span>
              </div>
            </div>
            <div class="space-actions">
              <el-button
                v-if="sp.runningServiceCount > 0 || sp.hasWarmWorker"
                size="small"
                type="warning"
                plain
                :loading="busyKey === `stop_${sp.groupId}`"
                @click="onStopGroupRuntime(sp)">
                释放服务/进程
              </el-button>
              <el-button
                v-if="sp.sandboxFileCount > 0"
                size="small"
                plain
                :loading="busyKey === `clear_${sp.groupId}`"
                @click="onClearGroupHtml(sp)">
                下线 HTML
              </el-button>
              <el-button
                size="small"
                type="danger"
                plain
                :loading="busyKey === `purge_${sp.groupId}`"
                @click="onPurgeGroupSpace(sp)">
                清空空间
              </el-button>
            </div>
          </div>
        </div>
        <div v-else class="empty-strip">
          服务器暂未产生任何群聊工作区或沙盒文件。
        </div>
      </div>

      <!-- 4. 最近自动休眠 / 停止日志（可折叠） -->
      <div v-if="recentStopped.length" class="stopped-bar">
        <div class="stopped-head" @click="showStopped = !showStopped">
          <span>📋 最近服务停止 / 自动休眠记录（{{ recentStopped.length }}）</span>
          <el-button link type="primary" size="small">{{ showStopped ? '收起' : '展开' }}</el-button>
        </div>
        <div v-if="showStopped" class="stopped-list">
          <div v-for="(ev, idx) in recentStopped" :key="`${ev.id}_${idx}`" class="stopped-item">
            <span><b>{{ ev.groupName || `群 #${ev.groupId}` }}</b> / <code>{{ ev.name }}</code> (:{{ ev.port }})</span>
            <span class="stopped-reason">{{ ev.reason }}</span>
            <span class="stopped-time">{{ formatTime(ev.stoppedAt) }}</span>
          </div>
        </div>
      </div>
    </template>

    <!-- 日志查看弹窗 -->
    <el-dialog v-model="logsDialogVisible" :title="`服务日志：${logsTitle}`" width="660px" destroy-on-close>
      <div v-loading="loadingLogs">
        <pre class="logs-pre">{{ logsText || '（暂无输出日志）' }}</pre>
      </div>
      <template #footer>
        <el-button size="small" @click="reloadCurrentLogs">刷新日志</el-button>
        <el-button size="small" type="primary" @click="logsDialogVisible = false">关闭</el-button>
      </template>
    </el-dialog>

    <!-- 自动回收策略弹窗 -->
    <el-dialog v-model="policyDialogVisible" title="沙盒动态服务自动回收与资源红线策略" width="500px" destroy-on-close>
      <el-form label-width="150px" size="small">
        <el-form-item label="最大并发动态服务数">
          <el-input-number v-model="policyForm.maxServices" :min="1" :max="5" />
          <span class="form-tip">超限时自动休眠最久未访问服务（2C/3.9G 推荐 3）</span>
        </el-form-item>
        <el-form-item label="空闲自动休眠(分钟)">
          <el-input-number v-model="policyForm.defaultTtlMinutes" :min="5" :max="240" :step="5" />
          <span class="form-tip">无任何访问超过此时长自动关闭</span>
        </el-form-item>
        <el-form-item label="最长连续运行(分钟)">
          <el-input-number v-model="policyForm.maxRuntimeMinutes" :min="15" :max="480" :step="15" />
        </el-form-item>
        <el-form-item label="单服务内存红线(MB)">
          <el-input-number v-model="policyForm.maxServiceMemMb" :min="128" :max="512" :step="32" />
          <span class="form-tip">超限自动熔断防主机 OOM</span>
        </el-form-item>
        <el-form-item label="热进程空闲回收(分钟)">
          <el-input-number v-model="policyForm.warmIdleMinutes" :min="1" :max="30" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="policyDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingPolicy" @click="onSavePolicy">保存策略</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { DataBoard } from '@element-plus/icons-vue';
import {
  clearGroupAiSandboxHtml,
  deleteAiSandboxService,
  getAiSandboxOverview,
  getAiSandboxServiceLogs,
  purgeGroupAiSandboxSpace,
  restartAiSandboxService,
  stopAiSandboxService,
  stopAllAiSandboxRuntimes,
  stopGroupAiSandboxRuntime,
  updateAiSandboxPolicy
} from '@/api/ai';
import type { AiSandboxOverviewVO, AiSandboxServiceVO, AiSandboxSpaceVO, AiSandboxStoppedServiceVO } from '@/api/ai/types';
import { formatBytes } from '@/utils/aiChat';

const loading = ref(false);
const stoppingAll = ref(false);
const busyKey = ref('');
const showStopped = ref(false);
const overview = ref<AiSandboxOverviewVO | null>(null);

const logsDialogVisible = ref(false);
const loadingLogs = ref(false);
const logsTitle = ref('');
const logsServiceId = ref('');
const logsText = ref('');

const policyDialogVisible = ref(false);
const savingPolicy = ref(false);
const policyForm = reactive({
  maxServices: 3,
  defaultTtlMinutes: 30,
  maxRuntimeMinutes: 120,
  maxServiceMemMb: 256,
  warmIdleMinutes: 6
});

const services = computed(() => overview.value?.services || []);
const stoppedServices = computed(() => overview.value?.stoppedServices || []);
const warmWorkers = computed(() => overview.value?.warmWorkers || []);
const spaces = computed(() => overview.value?.spaces || []);
const recentStopped = computed(() => overview.value?.recentStopped || []);
const totalActiveCount = computed(() => services.value.length + warmWorkers.value.length);

const formatDuration = (sec?: number) => {
  const s = Math.max(0, Number(sec || 0));
  if (s < 60) return `${s}秒`;
  const m = Math.floor(s / 60);
  const rem = s % 60;
  if (m < 60) return rem > 0 ? `${m}分${rem}秒` : `${m}分钟`;
  const h = Math.floor(m / 60);
  return `${h}小时${m % 60}分`;
};

const formatTime = (raw?: string | null) => {
  if (!raw) return '-';
  const d = new Date(raw);
  if (Number.isNaN(d.getTime())) return String(raw).slice(0, 16);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

const refresh = async () => {
  loading.value = true;
  try {
    overview.value = await getAiSandboxOverview();
  } catch (e: unknown) {
    overview.value = { ok: false, error: e instanceof Error ? e.message : '请求失败' };
  } finally {
    loading.value = false;
  }
};

const openPolicyDialog = () => {
  const p = overview.value?.policy;
  if (p) {
    policyForm.maxServices = p.maxServices;
    policyForm.defaultTtlMinutes = p.defaultTtlMinutes;
    policyForm.maxRuntimeMinutes = p.maxRuntimeMinutes;
    policyForm.maxServiceMemMb = p.maxServiceMemMb;
    policyForm.warmIdleMinutes = p.warmIdleMinutes;
  }
  policyDialogVisible.value = true;
};

const onSavePolicy = async () => {
  savingPolicy.value = true;
  try {
    await updateAiSandboxPolicy({ ...policyForm });
    policyDialogVisible.value = false;
    ElMessage.success('沙盒自动回收策略已更新并生效');
    await refresh();
  } finally {
    savingPolicy.value = false;
  }
};

const onStopAllGlobal = async () => {
  await ElMessageBox.confirm(
    '确认一键停止服务器上所有群正在运行的动态沙盒服务并释放全部常驻热进程吗？（不会删除群聊文件与 HTML 页面）',
    '一键停止全部服务',
    { type: 'warning' }
  );
  stoppingAll.value = true;
  try {
    const res = await stopAllAiSandboxRuntimes();
    ElMessage.success(`已停止 ${res.stoppedServices} 个动态服务，释放 ${res.releasedWorkers} 个热进程`);
    await refresh();
  } finally {
    stoppingAll.value = false;
  }
};

const onStopService = async (svc: AiSandboxServiceVO) => {
  busyKey.value = svc.id;
  try {
    await stopAiSandboxService(svc.id);
    ElMessage.success(`已停止服务「${svc.name}」（端口 ${svc.port} 已释放）`);
    await refresh();
  } finally {
    busyKey.value = '';
  }
};

const onRestartService = async (sv: AiSandboxStoppedServiceVO) => {
  busyKey.value = `restart_${sv.id}`;
  try {
    const res = await restartAiSandboxService(sv.id);
    if (res.ok && res.service) {
      ElMessage.success(`已重启服务「${sv.name}」（端口 :${res.service.port}）`);
    } else {
      ElMessage.error(`重启失败：${res.error || '请检查工作区文件'}`);
    }
    await refresh();
  } finally {
    busyKey.value = '';
  }
};

const onDeleteStoppedService = async (sv: AiSandboxStoppedServiceVO) => {
  busyKey.value = `del_${sv.id}`;
  try {
    await deleteAiSandboxService(sv.id);
    ElMessage.success(`已移除「${sv.name}」的休眠记录`);
    await refresh();
  } finally {
    busyKey.value = '';
  }
};

const reloadCurrentLogs = async () => {
  if (!logsServiceId.value) return;
  loadingLogs.value = true;
  try {
    const res = await getAiSandboxServiceLogs(logsServiceId.value);
    logsText.value = res.logs || res.error || '';
  } finally {
    loadingLogs.value = false;
  }
};

const onViewLogs = async (svc: AiSandboxServiceVO) => {
  logsServiceId.value = svc.id;
  logsTitle.value = `${svc.groupName || `群 #${svc.groupId}`} / ${svc.name} (:${svc.port})`;
  logsDialogVisible.value = true;
  await reloadCurrentLogs();
};

const onStopGroupRuntime = async (sp: AiSandboxSpaceVO) => {
  busyKey.value = `stop_${sp.groupId}`;
  try {
    const res = await stopGroupAiSandboxRuntime(sp.groupId);
    ElMessage.success(`已释放「${sp.groupName || `群 #${sp.groupId}`}」运行环境（停 ${res.stoppedServices} 个服务）`);
    await refresh();
  } finally {
    busyKey.value = '';
  }
};

const onClearGroupHtml = async (sp: AiSandboxSpaceVO) => {
  await ElMessageBox.confirm(
    `确认下线并清空「${sp.groupName || `群 #${sp.groupId}`}」的全部 ${sp.sandboxFileCount} 个 HTML 沙盒预览页吗？下线后外部预览链接将立即失效。`,
    '下线 HTML 预览',
    { type: 'warning' }
  );
  busyKey.value = `clear_${sp.groupId}`;
  try {
    await clearGroupAiSandboxHtml(sp.groupId);
    ElMessage.success('已下线并清空该群 HTML 沙盒预览区');
    await refresh();
  } finally {
    busyKey.value = '';
  }
};

const onPurgeGroupSpace = async (sp: AiSandboxSpaceVO) => {
  await ElMessageBox.confirm(
    `确认彻底清空「${sp.groupName || `群 #${sp.groupId}`}」的整个沙盒空间吗？将停止该群全部服务、释放热进程、删除所有工作区文件/HTML 预览页并清空公共上下文（不影响群聊原始聊天记录）。`,
    '彻底清空群沙盒空间',
    { type: 'warning', confirmButtonText: '确认彻底清空' }
  );
  busyKey.value = `purge_${sp.groupId}`;
  try {
    await purgeGroupAiSandboxSpace(sp.groupId);
    ElMessage.success(`已彻底清空「${sp.groupName || `群 #${sp.groupId}`}」的沙盒空间`);
    await refresh();
  } finally {
    busyKey.value = '';
  }
};

defineExpose({ refresh });
</script>

<style scoped lang="scss">
.sandbox-console {
  border-color: #fed7aa !important;
  background: linear-gradient(180deg, #fffdf9 0%, #ffffff 100%) !important;

  .console-head-actions {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
    flex-shrink: 0;
  }

  .meter-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(195px, 1fr));
    gap: 10px;
    margin-bottom: 14px;
  }

  .meter-card {
    background: #f8fafc;
    border: 1px solid #e5e7eb;
    border-radius: 10px;
    padding: 10px 12px;
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .meter-label {
    font-size: 12px;
    color: #6b7280;
    font-weight: 600;
  }

  .meter-value {
    font-size: 15px;
    color: #111827;

    strong {
      font-size: 18px;
      color: #1d4ed8;
    }

    .meter-sub {
      font-size: 12px;
      color: #6b7280;
      margin-left: 4px;
    }
  }

  .meter-foot {
    font-size: 11px;
    color: #6b7280;
  }

  .sub-block {
    margin-top: 12px;
  }

  .sub-block-title {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    flex-wrap: wrap;
    font-size: 13px;
    font-weight: 700;
    color: #1f2937;
    margin-bottom: 8px;

    .sub-hint {
      font-size: 11.5px;
      font-weight: 400;
      color: #6b7280;
    }
  }

  .empty-strip {
    font-size: 12px;
    color: #6b7280;
    background: #f8fafc;
    border: 1px dashed #d1d5db;
    border-radius: 8px;
    padding: 10px 12px;

    code {
      background: #e2e8f0;
      padding: 1px 5px;
      border-radius: 4px;
      color: #1e3a8a;
    }
  }

  .svc-list,
  .space-list {
    display: flex;
    flex-direction: column;
    gap: 8px;
  }

  .svc-card {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    flex-wrap: wrap;
    padding: 10px 12px;
    border-radius: 9px;
    background: #ecfdf5;
    border: 1px solid #a7f3d0;

    &.stopped {
      background: #f8fafc;
      border-color: #e2e8f0;
    }
  }

  .svc-title-line,
  .space-title-line {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
    font-size: 13px;
    color: #111827;
  }

  .svc-meta,
  .space-meta {
    margin-top: 4px;
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
    font-size: 11.5px;
    color: #4b5563;

    code {
      background: rgba(255, 255, 255, 0.8);
      padding: 1px 5px;
      border-radius: 4px;
      color: #065f46;
    }
  }

  .svc-actions,
  .space-actions {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
  }

  .preview-btn {
    font-size: 12px;
    font-weight: 600;
    color: #ffffff;
    background: #059669;
    padding: 4px 10px;
    border-radius: 6px;
    text-decoration: none;

    &:hover {
      background: #047857;
    }
  }

  .space-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    flex-wrap: wrap;
    padding: 10px 12px;
    border-radius: 9px;
    border: 1px solid #e5e7eb;
    background: #ffffff;

    &.active {
      border-color: #93c5fd;
      background: #f8fbff;
    }

    &.dissolved {
      border-color: #fecaca;
      background: #fff8f8;
    }
  }

  .gid-tag {
    font-size: 11.5px;
    color: #9ca3af;
    font-family: monospace;
  }

  .stopped-bar {
    margin-top: 12px;
    padding: 8px 12px;
    background: #f8fafc;
    border-radius: 8px;
    border: 1px solid #e5e7eb;
  }

  .stopped-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    font-size: 12px;
    color: #4b5563;
    cursor: pointer;
  }

  .stopped-list {
    margin-top: 8px;
    display: flex;
    flex-direction: column;
    gap: 5px;
  }

  .stopped-item {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    flex-wrap: wrap;
    font-size: 11.5px;
    color: #4b5563;
    padding-top: 4px;
    border-top: 1px dashed #e5e7eb;

    .stopped-reason {
      color: #b45309;
    }

    .stopped-time {
      color: #9ca3af;
    }
  }

  .logs-pre {
    margin: 0;
    max-height: 380px;
    overflow: auto;
    background: #0f172a;
    color: #e2e8f0;
    padding: 12px;
    border-radius: 8px;
    font-size: 12px;
    line-height: 1.5;
    white-space: pre-wrap;
    word-break: break-all;
  }

  .form-tip {
    margin-left: 10px;
    font-size: 11.5px;
    color: #6b7280;
  }
}
</style>
