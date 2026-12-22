<template>
  <el-drawer v-model="visible" title="群聊 AI 协同工作台" size="430px" destroy-on-close>
    <div class="ai-drawer" v-loading="loading">
      <div class="mode-strip">
        <el-tag :type="aiConfig?.effectiveMode === 'llm' ? 'success' : 'warning'" size="small">
          {{ aiConfig?.effectiveMode === 'llm' ? `默认引擎 · ${aiConfig.model}` : '演示引擎 (Mock)' }}
        </el-tag>
        <el-button link type="primary" size="small" @click="goAiSetting">管理各服务商 / API Key</el-button>
      </div>

      <el-tabs v-model="activeTab" class="drawer-tabs">
        <!-- Tab 1: 群内 AI（分“直连大模型 AI”与“协作角色 AI”） -->
        <el-tab-pane label="AI 成员" name="bots">
          <div class="tip-box">
            <div>开启开关即可把 AI 拉入本群；每条真实 AI 回复末尾均附真实 HTTP 溯源回执（服务商/模型/耗时/Token）。</div>
            <el-button
              v-if="hasUnjoinedBot"
              type="primary"
              size="small"
              :loading="joiningAll"
              style="margin-top: 8px"
              @click="onJoinAllBots">
              一键将全部已启用 AI 拉入本群
            </el-button>
          </div>

          <!-- 分组 1：服务商直连对话模型 -->
          <div class="group-heading">直连大模型 AI（各服务商独立对话）</div>
          <div class="bot-list">
            <div v-for="bot in providerBots" :key="bot.id" class="bot-row" :class="{ disabled: !bot.enabled }">
              <div class="bot-row-head">
                <div class="bot-row-title">
                  <strong>@{{ bot.name }}</strong>
                  <el-tag size="small" :type="bot.providerReady ? 'success' : 'info'" effect="light">
                    {{ bot.providerModel }}
                  </el-tag>
                  <el-tag v-if="bot.enabled" size="small" type="info" effect="plain">
                    思考:{{ formatThinkingEffort(bot.providerThinkingEffort) }} · 上下文:{{ formatContextWindow(bot.providerContextWindow) }}
                  </el-tag>
                </div>
                <el-switch
                  v-if="bot.enabled"
                  :model-value="bot.inGroup"
                  :loading="togglingBotId === bot.id"
                  @change="(val: string | number | boolean) => onToggleBot(bot, Boolean(val))" />
                <el-button v-else link type="primary" size="small" @click="goAiSetting">去配置启用</el-button>
              </div>
              <div class="bot-row-desc">
                {{ bot.providerReady ? `直连 ${bot.providerName} API（${bot.providerModel}），可群内 @${bot.name} 或 1 对 1 单独私聊` : '尚未在设置页配置 API Key 或未启用' }}
              </div>
              <div v-if="bot.enabled" class="bot-row-footer">
                <el-button v-if="bot.inGroup" type="primary" plain size="small" @click="onQuickAt(bot)">在群里 @{{ bot.name }}</el-button>
                <el-button
                  type="success"
                  plain
                  size="small"
                  :loading="startingChatBotId === bot.id"
                  @click="onStartPrivate(bot)">
                  单独私聊
                </el-button>
              </div>
            </div>
          </div>

          <!-- 分组 2：默认协作角色 -->
          <div class="group-heading" style="margin-top: 14px">默认协作角色 AI（工具/待办/知识库）</div>
          <div class="bot-list">
            <div v-for="bot in roleBots" :key="bot.id" class="bot-row">
              <div class="bot-row-head">
                <div class="bot-row-title">
                  <strong>@{{ bot.name }}</strong>
                  <el-tag size="small" effect="plain">{{ bot.badge }}</el-tag>
                  <el-tag size="small" :type="bot.providerReady ? 'success' : 'warning'" effect="light">
                    {{ bot.providerName }}
                  </el-tag>
                </div>
                <el-switch
                  :model-value="bot.inGroup"
                  :disabled="!bot.enabled"
                  :loading="togglingBotId === bot.id"
                  @change="(val: string | number | boolean) => onToggleBot(bot, Boolean(val))" />
              </div>
              <div class="bot-row-desc">{{ bot.description }}</div>
              <div v-if="bot.enabled" class="bot-row-footer">
                <el-button v-if="bot.inGroup" type="primary" plain size="small" @click="onQuickAt(bot)">在群里 @{{ bot.name }}</el-button>
                <el-button
                  type="success"
                  plain
                  size="small"
                  :loading="startingChatBotId === bot.id"
                  @click="onStartPrivate(bot)">
                  单独私聊
                </el-button>
              </div>
            </div>
          </div>
        </el-tab-pane>

        <!-- Tab 2: 群待办看板 -->
        <el-tab-pane :label="`群待办 (${openTaskCount})`" name="tasks">
          <div class="tab-toolbar">
            <el-radio-group v-model="taskFilter" size="small">
              <el-radio-button value="all">全部</el-radio-button>
              <el-radio-button value="todo">待办</el-radio-button>
              <el-radio-button value="in_progress">进行中</el-radio-button>
              <el-radio-button value="done">已完成</el-radio-button>
            </el-radio-group>
            <el-button type="primary" size="small" plain @click="showNewTask = !showNewTask">+ 新建</el-button>
          </div>

          <div v-if="showNewTask" class="quick-form">
            <el-input v-model="newTask.title" size="small" placeholder="待办标题（必填）" />
            <div class="row-2">
              <el-input v-model="newTask.assignee" size="small" placeholder="负责人" />
              <el-select v-model="newTask.priority" size="small" style="width: 90px">
                <el-option value="P0" label="P0" />
                <el-option value="P1" label="P1" />
                <el-option value="P2" label="P2" />
              </el-select>
            </div>
            <el-input v-model="newTask.description" size="small" type="textarea" :rows="2" placeholder="描述或验收标准（选填）" />
            <div class="form-actions">
              <el-button size="small" @click="showNewTask = false">取消</el-button>
              <el-button size="small" type="primary" @click="onCreateTask">创建</el-button>
            </div>
          </div>

          <div v-if="filteredTasks.length" class="card-list">
            <div v-for="t in filteredTasks" :key="t.id" class="task-item" :class="{ done: t.status === 'done' }">
              <div class="task-top">
                <span class="task-title">{{ t.title }}</span>
                <el-button link type="danger" size="small" @click="onDeleteTask(t.id)">删除</el-button>
              </div>
              <div v-if="t.description" class="task-desc">{{ t.description }}</div>
              <div class="task-meta">
                <div class="task-tags">
                  <el-tag size="small" :type="t.priority === 'P0' ? 'danger' : t.priority === 'P1' ? 'warning' : 'info'">
                    {{ t.priority }}
                  </el-tag>
                  <el-tag size="small" type="info" effect="plain">{{ t.assignee || '待认领' }}</el-tag>
                  <el-tag v-if="t.createdByAi" size="small" type="primary" effect="light">AI 创建</el-tag>
                </div>
                <el-button size="small" round @click="onCycleTaskStatus(t)">
                  {{ statusLabel(t.status) }}
                </el-button>
              </div>
            </div>
          </div>
          <el-empty v-else description="暂无待办，可在群里 @AI纪要 自动拆解" :image-size="60" />
        </el-tab-pane>

        <!-- Tab 3: 群与团队知识库 -->
        <el-tab-pane :label="`知识库 (${knowledgeList.length})`" name="knowledge">
          <div class="tab-toolbar">
            <span class="sub-hint">AI 在本群回答时会自动检索以下条目</span>
            <el-button type="primary" size="small" plain @click="showNewKb = !showNewKb">+ 录入</el-button>
          </div>

          <div v-if="showNewKb" class="quick-form">
            <el-input v-model="newKb.title" size="small" placeholder="规范/文档标题（必填）" />
            <div class="row-2">
              <el-input v-model="newKb.category" size="small" placeholder="分类（如 研发规范）" />
              <el-input v-model="newKb.tags" size="small" placeholder="关键词（逗号分隔）" />
            </div>
            <el-input v-model="newKb.content" size="small" type="textarea" :rows="3" placeholder="知识库正文（必填）" />
            <div class="form-actions">
              <el-button size="small" @click="showNewKb = false">取消</el-button>
              <el-button size="small" type="primary" @click="onAddKb">保存到本群知识库</el-button>
            </div>
          </div>

          <div v-if="knowledgeList.length" class="card-list">
            <div v-for="kb in knowledgeList" :key="kb.id" class="kb-card">
              <div class="kb-head">
                <div class="kb-title-wrap">
                  <strong>{{ kb.title }}</strong>
                  <el-tag size="small" type="info">{{ kb.groupId === 0 ? '全团队' : '本群' }}</el-tag>
                  <el-tag size="small" effect="plain">{{ kb.category }}</el-tag>
                </div>
                <el-button v-if="kb.groupId !== 0" link type="danger" size="small" @click="onDeleteKb(kb.id)">删除</el-button>
              </div>
              <div class="kb-body">{{ kb.content }}</div>
            </div>
          </div>
          <el-empty v-else description="暂无知识库条目" :image-size="60" />
        </el-tab-pane>
      </el-tabs>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import {
  addAiKnowledge,
  createGroupAiTask,
  deleteAiKnowledge,
  deleteAiTask,
  getAiConfig,
  joinAllGroupAiBots,
  listAiBots,
  listAiKnowledge,
  listGroupAiTasks,
  toggleGroupAiBot,
  updateAiTask
} from '@/api/ai';
import type { AiBotVO, AiConfigVO, AiKnowledgeVO, AiTaskVO } from '@/api/ai/types';
import { formatContextWindow, formatThinkingEffort, openAiPrivateChat } from '@/utils/aiChat';

const props = defineProps<{
  groupId: number;
}>();

const emit = defineEmits<{
  reloadGroup: [];
  atBot: [bot: { userId: number; showNickName: string }];
}>();

const router = useRouter();
const visible = ref(false);
const loading = ref(false);
const activeTab = ref('bots');
const togglingBotId = ref<number | null>(null);
const joiningAll = ref(false);
const startingChatBotId = ref<number | null>(null);

const aiConfig = ref<AiConfigVO | null>(null);
const bots = ref<AiBotVO[]>([]);
const tasks = ref<AiTaskVO[]>([]);
const knowledgeList = ref<AiKnowledgeVO[]>([]);

const taskFilter = ref('all');
const showNewTask = ref(false);
const newTask = reactive({
  title: '',
  assignee: '',
  priority: 'P1' as 'P0' | 'P1' | 'P2',
  description: ''
});

const showNewKb = ref(false);
const newKb = reactive({
  title: '',
  category: '项目文档',
  tags: '',
  content: ''
});

const providerBots = computed(() => bots.value.filter((b) => b.botType === 'provider'));
const roleBots = computed(() => bots.value.filter((b) => b.botType !== 'provider'));
const openTaskCount = computed(() => tasks.value.filter((t) => t.status !== 'done').length);
const hasUnjoinedBot = computed(() => bots.value.some((b) => b.enabled && !b.inGroup));
const filteredTasks = computed(() =>
  taskFilter.value === 'all' ? tasks.value : tasks.value.filter((t) => t.status === taskFilter.value)
);

const statusLabel = (s: string) => {
  if (s === 'in_progress') return '进行中';
  if (s === 'done') return '已完成';
  return '待处理';
};

const loadAll = async () => {
  if (!props.groupId) return;
  loading.value = true;
  try {
    const [cfg, botList, taskList, kbs] = await Promise.all([
      getAiConfig(),
      listAiBots(props.groupId),
      listGroupAiTasks(props.groupId),
      listAiKnowledge(props.groupId)
    ]);
    aiConfig.value = cfg;
    bots.value = botList;
    tasks.value = taskList;
    knowledgeList.value = kbs;
  } finally {
    loading.value = false;
  }
};

const open = (tab = 'bots') => {
  activeTab.value = tab;
  visible.value = true;
  void loadAll();
};

const onToggleBot = async (bot: AiBotVO, joined: boolean) => {
  togglingBotId.value = bot.id;
  try {
    bots.value = await toggleGroupAiBot(props.groupId, bot.id, joined);
    emit('reloadGroup');
    ElMessage.success(joined ? `已邀请 @${bot.name} 入群` : `已将 @${bot.name} 移出本群`);
  } finally {
    togglingBotId.value = null;
  }
};

const onJoinAllBots = async () => {
  joiningAll.value = true;
  try {
    bots.value = await joinAllGroupAiBots(props.groupId);
    emit('reloadGroup');
    ElMessage.success('已将全部已启用的 AI 拉入本群，现在输入 @ 即可选择');
  } finally {
    joiningAll.value = false;
  }
};

const onQuickAt = (bot: AiBotVO) => {
  visible.value = false;
  setTimeout(() => {
    emit('atBot', { userId: bot.userId, showNickName: bot.name });
  }, 80);
};

const onStartPrivate = async (bot: AiBotVO) => {
  startingChatBotId.value = bot.id;
  try {
    visible.value = false;
    await openAiPrivateChat(bot.id, router);
  } finally {
    startingChatBotId.value = null;
  }
};

const onCreateTask = async () => {
  if (!newTask.title.trim()) {
    ElMessage.warning('请填写待办标题');
    return;
  }
  await createGroupAiTask(props.groupId, {
    title: newTask.title.trim(),
    assignee: newTask.assignee.trim() || '待认领',
    priority: newTask.priority,
    description: newTask.description.trim()
  });
  newTask.title = '';
  newTask.assignee = '';
  newTask.description = '';
  showNewTask.value = false;
  tasks.value = await listGroupAiTasks(props.groupId);
  ElMessage.success('已创建群待办');
};

const onCycleTaskStatus = async (t: AiTaskVO) => {
  const order: Array<'todo' | 'in_progress' | 'done'> = ['todo', 'in_progress', 'done'];
  const next = order[(order.indexOf(t.status) + 1) % order.length];
  await updateAiTask(t.id, { status: next });
  tasks.value = await listGroupAiTasks(props.groupId);
};

const onDeleteTask = async (id: number) => {
  await deleteAiTask(id);
  tasks.value = await listGroupAiTasks(props.groupId);
};

const onAddKb = async () => {
  if (!newKb.title.trim() || !newKb.content.trim()) {
    ElMessage.warning('请填写标题与正文');
    return;
  }
  await addAiKnowledge({
    groupId: props.groupId,
    title: newKb.title.trim(),
    category: newKb.category.trim() || '项目文档',
    tags: newKb.tags.trim(),
    content: newKb.content.trim()
  });
  newKb.title = '';
  newKb.tags = '';
  newKb.content = '';
  showNewKb.value = false;
  knowledgeList.value = await listAiKnowledge(props.groupId);
  ElMessage.success('已添加到本群知识库');
};

const onDeleteKb = async (id: number) => {
  await deleteAiKnowledge(id);
  knowledgeList.value = await listAiKnowledge(props.groupId);
};

const goAiSetting = () => {
  visible.value = false;
  void router.push({ path: '/home/setting', query: { tab: '3' } });
};

defineExpose({ open });
</script>

<style scoped lang="scss">
.ai-drawer {
  display: flex;
  flex-direction: column;
  height: 100%;

  .mode-strip {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 8px 12px;
    background: #f5f7fb;
    border-radius: 8px;
    margin-bottom: 10px;
  }

  .tip-box {
    font-size: 12px;
    color: #6b7280;
    background: #f8fafc;
    border: 1px solid #e5e7eb;
    border-radius: 8px;
    padding: 8px 10px;
    margin-bottom: 12px;
    line-height: 1.5;
  }

  .group-heading {
    font-size: 12px;
    font-weight: 700;
    color: #6b7280;
    margin-bottom: 8px;
  }

  .bot-list,
  .card-list {
    display: flex;
    flex-direction: column;
    gap: 10px;
  }

  .bot-row,
  .task-item,
  .kb-card {
    border: 1px solid #e5e7eb;
    border-radius: 10px;
    padding: 10px 12px;
    background: #fff;
  }

  .bot-row.disabled {
    background: #f9fafb;
    opacity: 0.78;
  }

  .bot-row-head,
  .task-top,
  .kb-head,
  .tab-toolbar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
  }

  .tab-toolbar {
    margin-bottom: 10px;
  }

  .sub-hint {
    font-size: 12px;
    color: #6b7280;
  }

  .bot-row-title,
  .kb-title-wrap,
  .task-tags {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
  }

  .bot-row-desc,
  .task-desc,
  .kb-body {
    margin-top: 6px;
    font-size: 12.5px;
    color: #4b5563;
    line-height: 1.5;
    white-space: pre-wrap;
  }

  .bot-row-footer {
    margin-top: 8px;
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }

  .quick-form {
    display: flex;
    flex-direction: column;
    gap: 8px;
    padding: 10px;
    background: #f8fafc;
    border: 1px solid #e5e7eb;
    border-radius: 8px;
    margin-bottom: 12px;

    .row-2 {
      display: flex;
      gap: 8px;
    }

    .form-actions {
      display: flex;
      justify-content: flex-end;
      gap: 8px;
    }
  }

  .task-item.done {
    opacity: 0.65;
    background: #f9fafb;

    .task-title {
      text-decoration: line-through;
    }
  }

  .task-title {
    font-weight: 600;
    font-size: 13px;
    color: #111827;
  }

  .task-meta {
    margin-top: 8px;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 6px;
  }
}
</style>
