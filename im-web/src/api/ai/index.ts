import request from '@/utils/request';
import type { FriendVO } from '@/api/friend/types';
import type {
  AiAdminGroupVO,
  AiAdminOverviewVO,
  AiAdminUserVO,
  AiBotUpdateDTO,
  AiBotVO,
  AiCompactionResultVO,
  AiConfigTestVO,
  AiConfigUpdateDTO,
  AiConfigVO,
  AiGroupWorkspaceDetailVO,
  AiGroupWorkspaceDTO,
  AiGroupWorkspaceVO,
  AiHarnessHealthVO,
  AiKnowledgeDTO,
  AiKnowledgeVO,
  AiProviderSaveDTO,
  AiProviderVO,
  AiSandboxOverviewVO,
  AiSandboxPolicyVO,
  AiSandboxServiceVO,
  AiSharedContextPanelVO,
  AiTaskDTO,
  AiTaskVO
} from './types';

export const getAiConfig = () =>
  request<AiConfigVO>({
    url: '/ai/config',
    method: 'get'
  });

export const updateAiConfig = (data: AiConfigUpdateDTO) =>
  request<AiConfigVO>({
    url: '/ai/config',
    method: 'put',
    data
  });

export const testAiConfig = (data?: AiConfigUpdateDTO) =>
  request<AiConfigTestVO>({
    url: '/ai/config/test',
    method: 'post',
    data: data || {}
  });

export const getAiHarnessHealth = () =>
  request<AiHarnessHealthVO>({
    url: '/ai/harness/health',
    method: 'get'
  });

export const getGroupAiWorkspace = (groupId: number) =>
  request<AiGroupWorkspaceDetailVO>({
    url: `/ai/group/${groupId}/workspace`,
    method: 'get'
  });

export const updateGroupAiWorkspace = (groupId: number, data: AiGroupWorkspaceDTO) =>
  request<AiGroupWorkspaceVO>({
    url: `/ai/group/${groupId}/workspace`,
    method: 'put',
    data
  });

export const getGroupAiSharedContext = (groupId: number, includeArchived = false, limit = 80) =>
  request<AiSharedContextPanelVO>({
    url: `/ai/group/${groupId}/shared-context`,
    method: 'get',
    params: { includeArchived, limit }
  });

export const compactGroupAiSharedContext = (groupId: number) =>
  request<AiCompactionResultVO>({
    url: `/ai/group/${groupId}/shared-context/compact`,
    method: 'post'
  });

export const resetGroupAiSharedContext = (groupId: number) =>
  request<void>({
    url: `/ai/group/${groupId}/shared-context/reset`,
    method: 'post'
  });

export const stopGroupAiRun = (groupId: number) =>
  request<void>({
    url: `/ai/group/${groupId}/stop`,
    method: 'post'
  });

export const getAiSandboxOverview = () =>
  request<AiSandboxOverviewVO>({
    url: '/ai/sandbox/overview',
    method: 'get'
  });

export const updateAiSandboxPolicy = (data: Partial<AiSandboxPolicyVO>) =>
  request<{ ok: boolean; policy: AiSandboxPolicyVO }>({
    url: '/ai/sandbox/policy',
    method: 'put',
    data
  });

export const stopAllAiSandboxRuntimes = () =>
  request<{ ok: boolean; stoppedServices: number; releasedWorkers: number }>({
    url: '/ai/sandbox/stop-all',
    method: 'post'
  });

export const stopAiSandboxService = (serviceId: string) =>
  request<{ ok: boolean; stopped: boolean }>({
    url: `/ai/sandbox/services/${encodeURIComponent(serviceId)}/stop`,
    method: 'post'
  });

export const restartAiSandboxService = (serviceId: string) =>
  request<{ ok: boolean; service?: AiSandboxServiceVO; error?: string; logs?: string }>({
    url: `/ai/sandbox/services/${encodeURIComponent(serviceId)}/restart`,
    method: 'post'
  });

export const deleteAiSandboxService = (serviceId: string) =>
  request<{ ok: boolean; deleted: boolean }>({
    url: `/ai/sandbox/services/${encodeURIComponent(serviceId)}`,
    method: 'delete'
  });

export const getAiAdminOverview = () =>
  request<AiAdminOverviewVO>({
    url: '/ai/admin/overview',
    method: 'get'
  });

export const listAiAdminUsers = (keyword = '') =>
  request<AiAdminUserVO[]>({
    url: '/ai/admin/users',
    method: 'get',
    params: keyword ? { keyword } : undefined
  });

export const setAiAdminUserRole = (userId: number, isAdmin: boolean) =>
  request<number[]>({
    url: `/ai/admin/users/${userId}/admin`,
    method: 'put',
    data: { isAdmin }
  });

export const setAiAdminUserBan = (userId: number, banned: boolean, reason = '') =>
  request<void>({
    url: `/ai/admin/users/${userId}/ban`,
    method: 'put',
    data: { banned, reason }
  });

export const listAiAdminGroups = () =>
  request<AiAdminGroupVO[]>({
    url: '/ai/admin/groups',
    method: 'get'
  });

export const getAiSandboxServiceLogs = (serviceId: string) =>
  request<{ ok: boolean; service?: AiSandboxServiceVO; logs?: string; error?: string }>({
    url: `/ai/sandbox/services/${encodeURIComponent(serviceId)}/logs`,
    method: 'get'
  });

export const stopGroupAiSandboxRuntime = (groupId: number) =>
  request<{ ok: boolean; stoppedServices: number; releasedWorker: boolean }>({
    url: `/ai/sandbox/groups/${groupId}/stop-all`,
    method: 'post'
  });

export const deleteGroupAiSandboxFile = (groupId: number, path: string) =>
  request<{ ok: boolean; deleted: string }>({
    url: `/ai/sandbox/groups/${groupId}/sandbox-file`,
    method: 'delete',
    params: { path }
  });

export const clearGroupAiSandboxHtml = (groupId: number) =>
  request<{ ok: boolean }>({
    url: `/ai/sandbox/groups/${groupId}/clear-sandbox`,
    method: 'post'
  });

export const purgeGroupAiSandboxSpace = (groupId: number) =>
  request<{ ok: boolean; stoppedServices: number; releasedWorker: boolean }>({
    url: `/ai/sandbox/groups/${groupId}/purge`,
    method: 'post'
  });

export const listAiProviders = () =>
  request<AiProviderVO[]>({
    url: '/ai/providers',
    method: 'get'
  });

export const createAiProvider = (data: AiProviderSaveDTO) =>
  request<AiProviderVO>({
    url: '/ai/providers',
    method: 'post',
    data
  });

export const updateAiProvider = (id: number, data: AiProviderSaveDTO) =>
  request<AiProviderVO>({
    url: `/ai/providers/${id}`,
    method: 'put',
    data
  });

export const deleteAiProvider = (id: number) =>
  request<void>({
    url: `/ai/providers/${id}`,
    method: 'delete'
  });

export const testAiProvider = (id: number, data?: AiProviderSaveDTO) =>
  request<AiConfigTestVO>({
    url: `/ai/providers/${id}/test`,
    method: 'post',
    data: data || {}
  });

export const listAiBots = (groupId?: number) =>
  request<AiBotVO[]>({
    url: '/ai/bots',
    method: 'get',
    params: groupId ? { groupId } : undefined
  });

export const updateAiBot = (id: number, data: AiBotUpdateDTO) =>
  request<AiBotVO>({
    url: `/ai/bots/${id}`,
    method: 'put',
    data
  });

export const toggleGroupAiBot = (groupId: number, botId: number, joined: boolean) =>
  request<AiBotVO[]>({
    url: '/ai/group/toggle-bot',
    method: 'post',
    data: { groupId, botId, joined }
  });

export const joinAllGroupAiBots = (groupId: number) =>
  request<AiBotVO[]>({
    url: `/ai/group/${groupId}/join-all-bots`,
    method: 'post'
  });

export const startAiPrivateChat = (botId: number) =>
  request<FriendVO>({
    url: `/ai/bots/${botId}/start-chat`,
    method: 'post'
  });

export const resetAiPrivateContext = (botUserId: number) =>
  request<void>({
    url: `/ai/private/${botUserId}/reset`,
    method: 'post'
  });

export const listGroupAiTasks = (groupId: number, status = 'all') =>
  request<AiTaskVO[]>({
    url: `/ai/group/${groupId}/tasks`,
    method: 'get',
    params: { status }
  });

export const createGroupAiTask = (groupId: number, data: AiTaskDTO) =>
  request<AiTaskVO>({
    url: `/ai/group/${groupId}/tasks`,
    method: 'post',
    data
  });

export const updateAiTask = (id: number, data: AiTaskDTO) =>
  request<AiTaskVO>({
    url: `/ai/tasks/${id}`,
    method: 'put',
    data
  });

export const deleteAiTask = (id: number) =>
  request<void>({
    url: `/ai/tasks/${id}`,
    method: 'delete'
  });

export const listAiKnowledge = (groupId?: number) =>
  request<AiKnowledgeVO[]>({
    url: '/ai/knowledge',
    method: 'get',
    params: groupId ? { groupId } : undefined
  });

export const addAiKnowledge = (data: AiKnowledgeDTO) =>
  request<AiKnowledgeVO>({
    url: '/ai/knowledge',
    method: 'post',
    data
  });

export const deleteAiKnowledge = (id: number) =>
  request<void>({
    url: `/ai/knowledge/${id}`,
    method: 'delete'
  });
