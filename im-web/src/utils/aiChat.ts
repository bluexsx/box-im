import type { Router } from 'vue-router';
import { startAiPrivateChat } from '@/api/ai';
import { getDB } from '@/db';
import { useChatStore } from '@/stores/chat';
import { useFriendStore } from '@/stores/friend';
import { CONVERSATION_TYPE } from '@/utils/enums';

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
