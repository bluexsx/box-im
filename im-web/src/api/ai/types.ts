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
