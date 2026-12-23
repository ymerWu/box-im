<template>
  <div class="ai-progress-row">
    <div class="avatar">
      <HeadImage :name="item.botName" :size="38" url="" :id="item.botUserId || 0" :is-show-user-info="false" />
    </div>
    <div class="progress-body">
      <div class="progress-name-row">
        <span class="bot-name">{{ item.botName }}</span>
        <el-tag v-if="item.driver" size="small" effect="plain" type="primary">{{ item.driver }}</el-tag>
        <el-tag v-if="item.model" size="small" effect="plain" type="info">{{ item.model }}</el-tag>
        <el-tag v-if="item.hopIndex && item.maxHops" size="small" effect="light" type="warning">
          接力第 {{ item.hopIndex }}/{{ item.maxHops }} 跳
        </el-tag>
      </div>

      <div class="progress-card">
        <!-- 顶部实时状态与计时器 -->
        <div class="progress-head">
          <div class="status-left">
            <span class="pulse-dot" :class="`stage-${item.stage}`" />
            <span class="status-text">{{ item.statusText || '智能体正在思考中...' }}</span>
          </div>
          <div class="status-right">
            <span class="elapsed-badge">已耗时 {{ elapsedSecText }}</span>
            <el-button
              v-if="hasThoughtDetails"
              link
              type="primary"
              size="small"
              @click="expanded = !expanded">
              {{ expanded ? '收起过程' : '查看思考' }}
            </el-button>
            <el-button
              v-if="groupId"
              link
              type="danger"
              size="small"
              :loading="stopping"
              @click="onStop">
              停止
            </el-button>
          </div>
        </div>

        <!-- 实时思考过程 & 工具/沙盒终端步骤轨迹 -->
        <div v-if="hasThoughtDetails && expanded" class="thought-panel">
          <div v-if="item.steps && item.steps.length" class="steps-list">
            <div v-for="st in item.steps" :key="st.id" class="step-row" :class="`st-${st.status}`">
              <span class="step-icon">
                <el-icon v-if="st.status === 'running'" class="is-loading"><Loading /></el-icon>
                <span v-else-if="st.status === 'done'">✓</span>
                <span v-else>✕</span>
              </span>
              <span class="step-label">{{ st.label }}</span>
            </div>
          </div>

          <div v-if="item.thinking" ref="thinkingBoxRef" class="thinking-stream">
            {{ item.thinking }}
          </div>
        </div>

        <!-- 流式正文打字机预览 -->
        <div v-if="item.preview" class="preview-stream">
          <div class="preview-body" v-html="previewHtml" />
          <span class="typing-cursor" />
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { Loading } from '@element-plus/icons-vue';
import HeadImage from '@/components/common/HeadImage.vue';
import { stopGroupAiRun } from '@/api/ai';
import type { AiProgressItem } from '@/stores/chat';
import { renderAiMarkdown } from '@/utils/markdown';

const props = defineProps<{
  item: AiProgressItem;
  groupId?: number;
}>();

const expanded = ref(true);
const stopping = ref(false);
const nowMs = ref(Date.now());
const thinkingBoxRef = ref<HTMLElement>();
let timer: ReturnType<typeof setInterval> | null = null;

const hasThoughtDetails = computed(() => Boolean(props.item.thinking || (props.item.steps && props.item.steps.length > 0)));

const elapsedSecText = computed(() => {
  const base = props.item.startedAt || nowMs.value;
  const sec = Math.max(0, (nowMs.value - base) / 1000);
  return `${sec.toFixed(1)}s`;
});

const previewHtml = computed(() => {
  if (!props.item.preview) return '';
  return renderAiMarkdown(props.item.preview);
});

watch(
  () => props.item.thinking,
  async () => {
    await nextTick();
    if (thinkingBoxRef.value) {
      thinkingBoxRef.value.scrollTop = thinkingBoxRef.value.scrollHeight;
    }
  }
);

const onStop = async () => {
  if (!props.groupId) return;
  stopping.value = true;
  try {
    await stopGroupAiRun(props.groupId);
    ElMessage.success('已发送中止指令');
  } finally {
    stopping.value = false;
  }
};

onMounted(() => {
  timer = setInterval(() => {
    nowMs.value = Date.now();
  }, 200);
});

onUnmounted(() => {
  if (timer) {
    clearInterval(timer);
    timer = null;
  }
});
</script>

<style scoped lang="scss">
.ai-progress-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 6px 14px 12px;
  animation: fadeInRow 0.2s ease-out;

  .avatar {
    flex-shrink: 0;
  }

  .progress-body {
    max-width: 78%;
    min-width: 320px;
  }

  .progress-name-row {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
    margin-bottom: 5px;

    .bot-name {
      font-size: 12.5px;
      color: #4b5563;
      font-weight: 600;
    }
  }

  .progress-card {
    background: linear-gradient(180deg, #f8fbff 0%, #ffffff 100%);
    border: 1px solid #dbeafe;
    border-radius: 12px;
    padding: 10px 13px;
    box-shadow: 0 2px 10px rgba(37, 99, 235, 0.06);
  }

  .progress-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    flex-wrap: wrap;
  }

  .status-left {
    display: flex;
    align-items: center;
    gap: 8px;
    font-size: 13px;
    font-weight: 600;
    color: #1e3a8a;
  }

  .status-right {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  .elapsed-badge {
    font-size: 11.5px;
    color: #6b7280;
    font-variant-numeric: tabular-nums;
    background: #eff6ff;
    padding: 1px 7px;
    border-radius: 999px;
  }

  .pulse-dot {
    width: 8px;
    height: 8px;
    border-radius: 50%;
    background: #2563eb;
    box-shadow: 0 0 0 0 rgba(37, 99, 235, 0.45);
    animation: pulseRing 1.3s infinite;

    &.stage-tool {
      background: #d97706;
    }

    &.stage-streaming {
      background: #059669;
    }
  }

  .thought-panel {
    margin-top: 9px;
    padding-top: 8px;
    border-top: 1px dashed #e2e8f0;
  }

  .steps-list {
    display: flex;
    flex-direction: column;
    gap: 5px;
    margin-bottom: 8px;
  }

  .step-row {
    display: flex;
    align-items: center;
    gap: 6px;
    font-size: 12px;
    line-height: 1.45;
    padding: 4px 8px;
    border-radius: 6px;

    &.st-running {
      background: #fffbeb;
      color: #92400e;
    }

    &.st-done {
      background: #ecfdf5;
      color: #065f46;
    }

    &.st-error {
      background: #fef2f2;
      color: #b91c1c;
    }

    .step-icon {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      width: 14px;
      font-weight: 700;
      flex-shrink: 0;
    }
  }

  .thinking-stream {
    max-height: 180px;
    overflow-y: auto;
    font-size: 12px;
    line-height: 1.55;
    color: #4b5563;
    background: #f8fafc;
    border-left: 3px solid #93c5fd;
    padding: 7px 10px;
    border-radius: 4px 8px 8px 4px;
    white-space: pre-wrap;
    word-break: break-word;
  }

  .preview-stream {
    margin-top: 9px;
    padding-top: 9px;
    border-top: 1px solid #eef2f7;
    font-size: 13.5px;
    color: #1f2937;
    line-height: 1.6;

    .preview-body :deep(p) {
      margin: 4px 0;
    }
  }

  .typing-cursor {
    display: inline-block;
    width: 7px;
    height: 14px;
    margin-left: 2px;
    background: #2563eb;
    vertical-align: middle;
    animation: blinkCursor 0.9s steps(2, start) infinite;
  }
}

@keyframes pulseRing {
  0% {
    box-shadow: 0 0 0 0 rgba(37, 99, 235, 0.55);
  }
  70% {
    box-shadow: 0 0 0 7px rgba(37, 99, 235, 0);
  }
  100% {
    box-shadow: 0 0 0 0 rgba(37, 99, 235, 0);
  }
}

@keyframes blinkCursor {
  to {
    visibility: hidden;
  }
}

@keyframes fadeInRow {
  from {
    opacity: 0;
    transform: translateY(4px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}
</style>
