export interface AiConfigVO {
  mode: 'mock' | 'llm';
  effectiveMode: 'mock' | 'llm';
  baseUrl: string;
  apiKeyMasked: string;
  hasApiKey: boolean;
  model: string;
  temperature: number;
  contextWindow: number;
  autoJoinNewGroup: boolean;
  defaultDriverType?: 'harness' | 'api';
  harnessBridgeUrl?: string;
  hasHarnessBridgeToken?: boolean;
  isAdmin?: boolean;
}

export interface AiConfigUpdateDTO {
  mode?: 'mock' | 'llm';
  baseUrl?: string;
  apiKey?: string;
  clearApiKey?: boolean;
  model?: string;
  temperature?: number;
  contextWindow?: number;
  autoJoinNewGroup?: boolean;
  defaultDriverType?: 'harness' | 'api';
  harnessBridgeUrl?: string;
  harnessBridgeToken?: string;
  clearHarnessBridgeToken?: boolean;
}

export interface AiHarnessHealthVO {
  ok: boolean;
  service?: string;
  bridgeUrl?: string;
  nodeVersion?: string;
  dshVersion?: string;
  bwrapAvailable?: boolean;
  activeRunCount?: number;
  rssMb?: number;
  workspaceRoot?: string;
  sandboxPublicPrefix?: string;
  error?: string;
}

export interface AiProviderVO {
  id: number;
  code: string;
  name: string;
  baseUrl: string;
  apiKeyMasked: string;
  hasApiKey: boolean;
  model: string;
  temperature: number;
  thinkingEffort: '' | 'off' | 'low' | 'medium' | 'high';
  contextWindow: number;
  driverType?: 'harness' | 'api';
  contextLimit?: number;
  enabled: boolean;
  ready: boolean;
  isDefault: boolean;
  builtin: boolean;
  botId?: number | null;
  botUserId?: number | null;
  lastTestOk?: boolean | null;
  lastTestMsg?: string;
  lastTestTime?: string | null;
  sortOrder: number;
}

export interface AiProviderSaveDTO {
  code?: string;
  name?: string;
  baseUrl?: string;
  apiKey?: string;
  clearApiKey?: boolean;
  model?: string;
  temperature?: number;
  thinkingEffort?: '' | 'off' | 'low' | 'medium' | 'high';
  contextWindow?: number;
  driverType?: 'harness' | 'api';
  contextLimit?: number;
  enabled?: boolean;
  isDefault?: boolean;
}

export interface AiConfigTestVO {
  ok: boolean;
  mode: string;
  providerCode?: string;
  providerName?: string;
  statusCode?: number;
  latencyMs?: number;
  requestModel?: string;
  returnedModel?: string;
  thinkingEffort?: string;
  thinkingFallback?: boolean;
  reasoningTokens?: number;
  totalTokens?: number;
  replyPreview?: string;
  errorMessage?: string;
}

export interface AiBotVO {
  id: number;
  userId: number;
  code: string;
  botType: 'role' | 'provider';
  providerCode: string;
  providerId?: number | null;
  providerName: string;
  providerModel: string;
  providerThinkingEffort: '' | 'off' | 'low' | 'medium' | 'high';
  providerContextWindow: number;
  providerDriverType?: 'harness' | 'api';
  providerContextLimit?: number;
  providerReady: boolean;
  name: string;
  badge: string;
  description: string;
  systemPrompt: string;
  triggerKeywords: string;
  enabled: boolean;
  autoJoin: boolean;
  sortOrder: number;
  inGroup: boolean;
}

export interface AiGroupWorkspaceVO {
  groupId: number;
  harnessEnabled: boolean;
  allowTerminal: boolean;
  allowHtmlSandbox: boolean;
  contextMaxTokens: number;
  compactTriggerTokens: number;
  compactTargetTokens: number;
  currentTokens: number;
  compactionCount: number;
  lastCompactedTime?: string | null;
  peerCallEnabled: boolean;
  peerCallMaxHops: number;
  peerCallMaxSeconds: number;
  peerCallWhitelist?: string;
  workspaceRules?: string;
  updatedTime?: string | null;
}

export interface AiGroupWorkspaceDTO {
  harnessEnabled?: boolean;
  allowTerminal?: boolean;
  allowHtmlSandbox?: boolean;
  contextMaxTokens?: number;
  compactTriggerTokens?: number;
  compactTargetTokens?: number;
  peerCallEnabled?: boolean;
  peerCallMaxHops?: number;
  peerCallMaxSeconds?: number;
  peerCallWhitelist?: string;
  workspaceRules?: string;
}

export interface AiWorkspaceFileVO {
  path: string;
  name: string;
  size: number;
  updatedTime: string;
  previewUrl?: string;
}

export interface AiSandboxHostVO {
  memTotalMb: number;
  memAvailMb: number;
  memUsedMb: number;
  memUsedPct: number;
  diskTotalGb: number;
  diskAvailGb: number;
  diskUsedPct: number;
  loadAvg1m: number;
  bridgeRssMb: number;
  bwrapAvailable: boolean;
}

export interface AiSandboxPolicyVO {
  portStart: number;
  portEnd: number;
  maxServices: number;
  defaultTtlMinutes: number;
  maxRuntimeMinutes: number;
  maxServiceMemMb: number;
  maxWarmWorkers: number;
  warmIdleMinutes: number;
  minHostAvailMemMb: number;
}

export interface AiSandboxServiceVO {
  id: string;
  groupId: number;
  groupName?: string;
  groupDissolved?: boolean;
  name: string;
  port: number;
  pid: number;
  command: string;
  status: string;
  rssMb: number;
  uptimeSec: number;
  idleSec: number;
  ttlMinutes: number;
  remainTtlSec: number;
  startedAt: string;
  lastAccessAt: string;
  previewUrl: string;
  logLines: number;
}

export interface AiSandboxWarmWorkerVO {
  groupId?: number;
  groupName?: string;
  pid: number;
  modelId: string;
  busy: boolean;
  rssMb: number;
  idleSec: number;
  startedAt?: string;
}

export interface AiSandboxSpaceVO {
  groupId: number;
  groupName?: string;
  groupDissolved?: boolean;
  workspaceBytes: number;
  sandboxBytes: number;
  totalBytes: number;
  workspaceFileCount: number;
  sandboxFileCount: number;
  runningServiceCount: number;
  services: AiSandboxServiceVO[];
  hasWarmWorker: boolean;
  warmWorker?: AiSandboxWarmWorkerVO | null;
  totalRssMb: number;
  lastActiveTime?: string | null;
  staleDays: number;
}

export interface AiSandboxStoppedServiceVO {
  id: string;
  groupId: number;
  groupName?: string;
  groupDissolved?: boolean;
  name: string;
  command: string;
  ttlMinutes: number;
  previewUrl?: string;
  status: 'stopped' | string;
  lastStoppedReason?: string;
  lastStoppedAt?: string | null;
  updatedAt?: string;
}

export interface AiSandboxStoppedEventVO {
  id: string;
  groupId: number;
  groupName?: string;
  name: string;
  port: number;
  reason: string;
  stoppedAt: string;
}

export interface AiSandboxOverviewVO {
  ok: boolean;
  error?: string;
  host?: AiSandboxHostVO;
  policy?: AiSandboxPolicyVO;
  services?: AiSandboxServiceVO[];
  stoppedServices?: AiSandboxStoppedServiceVO[];
  warmWorkers?: AiSandboxWarmWorkerVO[];
  spaces?: AiSandboxSpaceVO[];
  recentStopped?: AiSandboxStoppedEventVO[];
}

export interface AiGroupWorkspaceDetailVO {
  workspace: AiGroupWorkspaceVO;
  workspaceFiles: AiWorkspaceFileVO[];
  sandboxFiles: AiWorkspaceFileVO[];
  services?: AiSandboxServiceVO[];
  stoppedServices?: AiSandboxStoppedServiceVO[];
  warmWorker?: AiSandboxWarmWorkerVO | null;
}

export interface AiAdminOverviewVO {
  totalHumanUsers: number;
  onlineHumanUsers: number;
  todayNewUsers: number;
  last7DaysNewUsers: number;
  bannedUsers: number;
  totalBots: number;
  activeGroups: number;
  dissolvedGroups: number;
  totalGroupMessages: number;
  totalPrivateMessages: number;
}

export interface AiAdminUserVO {
  id: number;
  userName: string;
  nickName: string;
  headImage?: string;
  type?: number;
  isBanned: boolean;
  reason?: string;
  lastLoginTime?: string | null;
  createdTime?: string | null;
  online: boolean;
  isAdmin: boolean;
}

export interface AiAdminGroupVO {
  id: number;
  name: string;
  ownerId: number;
  ownerNickName: string;
  dissolve: boolean;
  humanMemberCount: number;
  botMemberCount: number;
  messageCount: number;
  createdTime?: string | null;
}

export interface AiSharedContextEntryVO {
  id: number;
  groupId: number;
  entryType: 'message' | 'file' | 'compaction_summary' | 'tool' | string;
  speakerType: 'human' | 'ai' | 'system' | string;
  speakerName: string;
  botCode?: string;
  content: string;
  tokenCount: number;
  compacted: boolean;
  compactionBatchId?: number | null;
  sourceMsgId?: number | null;
  createdTime?: string | null;
}

export interface AiSharedContextPanelVO {
  workspace: AiGroupWorkspaceVO;
  activeCount: number;
  archivedCount: number;
  entries: AiSharedContextEntryVO[];
}

export interface AiCompactionResultVO {
  compacted: boolean;
  tokensBefore: number;
  tokensAfter: number;
  archivedEntries: number;
  summaryPreview?: string;
  message: string;
}

export interface AiBotUpdateDTO {
  name?: string;
  badge?: string;
  description?: string;
  systemPrompt?: string;
  triggerKeywords?: string;
  providerCode?: string;
  enabled?: boolean;
  autoJoin?: boolean;
}

export interface AiTaskVO {
  id: number;
  groupId: number;
  title: string;
  description: string;
  assignee: string;
  priority: 'P0' | 'P1' | 'P2';
  status: 'todo' | 'in_progress' | 'done';
  createdBy: string;
  createdByAi: boolean;
  sourceMsgId?: number | null;
  createdTime: string;
  updatedTime: string;
}

export interface AiTaskDTO {
  title?: string;
  description?: string;
  assignee?: string;
  priority?: 'P0' | 'P1' | 'P2';
  status?: 'todo' | 'in_progress' | 'done';
}

export interface AiKnowledgeVO {
  id: number;
  groupId: number;
  title: string;
  category: string;
  tags: string;
  content: string;
  creatorName: string;
  updatedTime: string;
}

export interface AiKnowledgeDTO {
  groupId?: number;
  title: string;
  category?: string;
  tags?: string;
  content: string;
}
