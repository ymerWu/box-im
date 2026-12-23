import { ref } from 'vue';
import type { Router } from 'vue-router';
import { startAiPrivateChat } from '@/api/ai';
import { getDB } from '@/db';
import { useChatStore } from '@/stores/chat';
import { useFriendStore } from '@/stores/friend';
import { CONVERSATION_TYPE } from '@/utils/enums';

const aiBotUserIds = ref<Set<number>>(new Set());

export const registerAiBotUserIds = (ids: number[]) => {
  const next = new Set(aiBotUserIds.value);
  ids.forEach((id) => {
    if (id) next.add(id);
  });
  aiBotUserIds.value = next;
};

export const isKnownAiBotUserId = (userId?: number): boolean => {
  return !!(userId && aiBotUserIds.value.has(userId));
};

export type ThinkingEffortValue = '' | 'off' | 'low' | 'medium' | 'high';

export const THINKING_EFFORT_OPTIONS: Array<{ value: ThinkingEffortValue; label: string; short: string }> = [
  { value: '', label: '模型默认（不显式传参）', short: '默认' },
  { value: 'off', label: '关闭思考 (off / none)', short: '关闭' },
  { value: 'low', label: '轻度思考 (low)', short: '低' },
  { value: 'medium', label: '中度思考 (medium)', short: '中' },
  { value: 'high', label: '深度思考 (high)', short: '高' }
];

export const formatThinkingEffort = (effort?: string | null): string => {
  const hit = THINKING_EFFORT_OPTIONS.find((item) => item.value === (effort || ''));
  return hit ? hit.short : effort || '默认';
};

export const formatContextWindow = (ctx?: number | null): string => {
  const n = ctx ?? 20;
  return n <= 0 ? '单轮(0条)' : `${n}条`;
};

export type AiDriverType = 'harness' | 'api';

export const DRIVER_TYPE_OPTIONS: Array<{ value: AiDriverType; label: string; short: string }> = [
  { value: 'harness', label: 'DeepSeek Harness 工作区驱动（终端/文件/HTML沙盒/长上下文）', short: 'Harness 驱动' },
  { value: 'api', label: '轻量直连 API 驱动（纯对话 + 天气/搜索/网页抓取）', short: '轻量 API' }
];

export const CONTEXT_LIMIT_PRESETS: Array<{ value: number; label: string }> = [
  { value: 1000000, label: '100w (1,000,000 · DeepSeek 1M 推荐)' },
  { value: 200000, label: '20w (200,000 · Claude / GPT 高窗)' },
  { value: 128000, label: '12.8w (128,000 · 常见通用模型)' },
  { value: 64000, label: '6.4w (64,000 · 标准窗口)' },
  { value: 32000, label: '3.2w (32,000 · 紧凑窗口)' }
];

export const formatDriverType = (driver?: string | null): string => {
  return driver === 'api' ? '轻量 API' : 'Harness 驱动';
};

export const formatTokenCount = (tokens?: number | null): string => {
  const n = Math.max(0, Number(tokens || 0));
  if (n >= 10000) {
    const w = n / 10000;
    return Number.isInteger(w) ? `${w}w` : `${w.toFixed(1)}w`;
  }
  if (n >= 1000) {
    return `${(n / 1000).toFixed(1)}k`;
  }
  return `${n}`;
};

export const formatBytes = (bytes?: number | null): string => {
  const b = Math.max(0, Number(bytes || 0));
  if (b < 1024) return `${b} B`;
  if (b < 1024 * 1024) return `${(b / 1024).toFixed(1)} KB`;
  return `${(b / (1024 * 1024)).toFixed(2)} MB`;
};

/**
 * 一键建立与指定 AI 机器人的 1 对 1 私聊并跳转打开会话窗口
 */
export const openAiPrivateChat = async (botId: number, router: Router) => {
  const friendStore = useFriendStore();
  const chatStore = useChatStore();
  const friendVo = await startAiPrivateChat(botId);
  await friendStore.addFriend({
    ...friendVo,
    deleted: false
  });
  const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.PRIVATE, friendVo.id);
  await chatStore.openChat({
    type: CONVERSATION_TYPE.PRIVATE,
    targetId: friendVo.id,
    showName: friendVo.nickName,
    headImage: friendVo.headImage,
    isDnd: friendVo.isDnd,
    isTop: friendVo.isTop
  });
  await chatStore.moveTop(convKey);
  chatStore.setActive(convKey);
  await router.push('/home/chat');
};
