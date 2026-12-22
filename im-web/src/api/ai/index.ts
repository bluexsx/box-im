import request from '@/utils/request';
import type { FriendVO } from '@/api/friend/types';
import type {
  AiBotUpdateDTO,
  AiBotVO,
  AiConfigTestVO,
  AiConfigUpdateDTO,
  AiConfigVO,
  AiKnowledgeDTO,
  AiKnowledgeVO,
  AiProviderSaveDTO,
  AiProviderVO,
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
