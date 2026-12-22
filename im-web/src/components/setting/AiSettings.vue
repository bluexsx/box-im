<template>
  <div class="ai-settings" v-loading="loading">
    <!-- 1. 独立大模型服务商（每家一个独立直连对话 AI） -->
    <div class="form-section">
      <div class="section-head">
        <div>
          <h4 class="section-title">
            <el-icon><Cpu /></el-icon>
            <span>大模型服务商（各家独立配置 · 启用后群里直接 @服务商名 对话）</span>
          </h4>
          <div class="section-sub">
            每个服务商拥有独立的 API Key、模型与专属直连 AI 机器人（如 @DeepSeek、@通义千问、@Gemini），回复末尾均附真实 HTTP 溯源回执。
          </div>
        </div>
        <el-button type="primary" size="small" @click="openNewProvider">+ 新增自定义模型 AI</el-button>
      </div>

      <div class="provider-grid">
        <div v-for="p in providers" :key="p.id" class="provider-card" :class="{ ready: p.ready, 'is-default': p.isDefault }">
          <div class="provider-head">
            <div class="provider-title">
              <strong class="provider-name">@{{ p.name }}</strong>
              <el-tag v-if="p.isDefault" size="small" type="primary" effect="dark">默认引擎</el-tag>
              <el-tag v-if="p.ready" size="small" type="success" effect="light">已就绪 · 可直接@</el-tag>
              <el-tag v-else-if="p.enabled" size="small" type="danger" effect="light">缺少 Key</el-tag>
              <el-tag v-else size="small" type="info" effect="plain">未启用</el-tag>
            </div>
            <el-switch
              :model-value="p.enabled"
              size="small"
              :loading="togglingProviderId === p.id"
              @change="(val: string | number | boolean) => onToggleProviderEnabled(p, Boolean(val))" />
          </div>

          <div class="provider-meta">
            <div><span class="meta-k">模型：</span><code>{{ p.model }}</code></div>
            <div class="meta-inline">
              <span><span class="meta-k">思考强度：</span><el-tag size="small" effect="plain" type="info">{{ formatThinkingEffort(p.thinkingEffort) }}</el-tag></span>
              <span><span class="meta-k">上下文：</span><el-tag size="small" effect="plain" type="info">{{ formatContextWindow(p.contextWindow) }}</el-tag></span>
            </div>
            <div class="ellipsis" :title="p.baseUrl"><span class="meta-k">接口：</span>{{ p.baseUrl }}</div>
            <div>
              <span class="meta-k">密钥：</span>
              <span v-if="p.hasApiKey" class="key-ok">{{ p.apiKeyMasked }}</span>
              <span v-else class="key-empty">未填写</span>
            </div>
          </div>

          <div v-if="p.lastTestOk !== null && p.lastTestOk !== undefined" class="provider-test-bar" :class="p.lastTestOk ? 'ok' : 'fail'">
            <span>{{ p.lastTestOk ? '✅ 实测连通：' : '❌ 实测失败：' }}{{ p.lastTestMsg }}</span>
          </div>

          <div class="provider-actions">
            <el-button size="small" type="primary" plain @click="openEditProvider(p)">配置</el-button>
            <el-button size="small" type="success" plain :loading="testingProviderId === p.id" @click="onQuickTestProvider(p)">测试连通</el-button>
            <el-button
              v-if="p.enabled && p.botId"
              size="small"
              type="primary"
              :loading="startingChatBotId === p.botId"
              @click="onStartPrivateChat(p.botId)">
              单独私聊
            </el-button>
            <el-button v-if="!p.isDefault && p.ready" size="small" plain @click="onSetDefaultProvider(p)">设为默认</el-button>
            <el-button v-if="!p.builtin" size="small" type="danger" link @click="onDeleteProvider(p)">删除</el-button>
          </div>
        </div>
      </div>
    </div>

    <!-- 2. 默认协作角色与通用参数 -->
    <div class="form-section">
      <div class="section-head">
        <div>
          <h4 class="section-title">
            <el-icon><MagicStick /></el-icon>
            <span>默认协作角色（支持为每个角色指定绑定不同服务商）</span>
          </h4>
          <div class="section-sub">角色负责总结待办、改群公告、查知识库等协作任务；未绑定特定服务商时跟随上方「默认引擎」。</div>
        </div>
      </div>

      <div class="global-bar">
        <div class="global-item">
          <span>协作角色引擎：</span>
          <el-radio-group v-model="globalForm.mode" size="small" @change="onSaveGlobal">
            <el-radio-button value="llm">调用已配置真实大模型</el-radio-button>
            <el-radio-button value="mock">强制内置演示引擎 (Mock)</el-radio-button>
          </el-radio-group>
        </div>
        <div class="global-item">
          <span>默认兜底上下文条数：</span>
          <el-input-number v-model="globalForm.contextWindow" :min="0" :max="100" size="small" controls-position="right" @change="onSaveGlobal" />
        </div>
        <div class="global-item">
          <span>建群自动入群：</span>
          <el-switch v-model="globalForm.autoJoinNewGroup" size="small" @change="onSaveGlobal" />
        </div>
      </div>

      <div class="bot-grid">
        <div v-for="bot in roleBots" :key="bot.id" class="bot-card">
          <div class="bot-card-top">
            <div class="bot-title-wrap">
              <span class="bot-name">@{{ bot.name }}</span>
              <el-tag size="small" effect="plain">{{ bot.badge }}</el-tag>
              <el-tag size="small" :type="bot.providerReady ? 'success' : 'warning'" effect="light">
                {{ bot.providerName }} · {{ bot.providerModel }}
              </el-tag>
            </div>
            <div class="bot-actions">
              <el-switch v-model="bot.enabled" size="small" @change="onToggleBotEnabled(bot)" />
              <el-button
                v-if="bot.enabled"
                link
                type="success"
                size="small"
                :loading="startingChatBotId === bot.id"
                @click="onStartPrivateChat(bot.id)">
                私聊
              </el-button>
              <el-button link type="primary" size="small" @click="openEditBot(bot)">编辑</el-button>
            </div>
          </div>
          <div class="bot-desc">{{ bot.description }}</div>
          <div class="bot-bind-row">
            <span class="meta-k">绑定服务商：</span>
            <el-select
              :model-value="bot.providerCode || ''"
              size="small"
              style="width: 210px"
              @change="(val: string) => onChangeBotProvider(bot, val)">
              <el-option value="" label="跟随默认服务商" />
              <el-option
                v-for="p in providers"
                :key="p.code"
                :value="p.code"
                :label="`${p.name} (${p.model})${p.ready ? '' : ' [未就绪]'}`" />
            </el-select>
          </div>
        </div>
      </div>
    </div>

    <!-- 3. 全团队共享知识库 -->
    <div class="form-section">
      <div class="section-head">
        <h4 class="section-title">
          <el-icon><Collection /></el-icon>
          <span>全团队共享知识库（协作角色回答时自动检索）</span>
        </h4>
        <el-button type="primary" plain size="small" @click="kbDialogVisible = true">+ 新增知识条目</el-button>
      </div>
      <div v-if="knowledgeList.length" class="kb-list">
        <div v-for="kb in knowledgeList" :key="kb.id" class="kb-item">
          <div class="kb-head">
            <div class="kb-title-line">
              <strong>{{ kb.title }}</strong>
              <el-tag size="small" type="info">{{ kb.category }}</el-tag>
            </div>
            <el-button link type="danger" size="small" @click="onDeleteKb(kb.id)">删除</el-button>
          </div>
          <div class="kb-content">{{ kb.content }}</div>
          <div v-if="kb.tags" class="kb-tags">关键词：{{ kb.tags }}</div>
        </div>
      </div>
      <el-empty v-else description="暂无团队知识库" :image-size="60" />
    </div>

    <!-- 新增 / 编辑服务商弹窗 -->
    <el-dialog
      v-model="providerDialogVisible"
      :title="editingProviderId ? `配置服务商：@${providerForm.name}` : '新增自定义大模型 AI'"
      width="560px"
      destroy-on-close>
      <el-form label-width="115px">
        <el-form-item label="群内 @ 名称">
          <el-input v-model="providerForm.name" maxlength="24" placeholder="例如 DeepSeek / 通义千问 / Gemini / 豆包" />
        </el-form-item>
        <el-form-item label="API Base URL">
          <el-input v-model="providerForm.baseUrl" placeholder="例如 https://api.deepseek.com/v1" />
        </el-form-item>
        <el-form-item label="API Key">
          <el-input
            v-model="providerForm.apiKey"
            type="password"
            show-password
            :placeholder="editingProviderHasKey ? `已保存密钥（${editingProviderKeyMask}），留空保持不变` : '填入该服务商 API Key（本地 Ollama 可留空）'" />
        </el-form-item>
        <el-form-item label="模型名称">
          <el-input v-model="providerForm.model" placeholder="例如 deepseek-chat / qwen-plus / gemini-4-neon" />
        </el-form-item>
        <el-form-item label="思考强度">
          <el-select v-model="providerForm.thinkingEffort" style="width: 100%">
            <el-option v-for="opt in THINKING_EFFORT_OPTIONS" :key="opt.value" :value="opt.value" :label="opt.label" />
          </el-select>
          <div class="form-tip-block">
            Thinking Effort 自动适配 OpenAI/Gemini（<code>reasoning_effort</code>）、通义千问（<code>enable_thinking</code>）、DeepSeek/智谱（<code>thinking</code>）；不支持的模型将自动回退默认并在回执提示。
          </div>
        </el-form-item>
        <el-form-item label="上下文条数">
          <el-input-number v-model="providerForm.contextWindow" :min="0" :max="100" :step="2" />
          <span class="form-tip">群聊/私聊每次携带的历史消息条数（默认 20，填 0 表示单轮无记忆）</span>
        </el-form-item>
        <el-form-item label="采样温度">
          <el-input-number v-model="providerForm.temperature" :min="0" :max="1.5" :step="0.1" :precision="1" />
        </el-form-item>
        <el-form-item label="启用并自动进群">
          <el-switch v-model="providerForm.enabled" />
          <span class="form-tip">启用后自动创建/激活专属 @{{ providerForm.name || '模型' }} 机器人并拉入群聊</span>
        </el-form-item>
        <el-form-item label="设为默认引擎">
          <el-switch v-model="providerForm.isDefault" />
          <span class="form-tip">默认协作角色（@AI助手/@AI纪要等）未单独指定时使用此服务商</span>
        </el-form-item>
        <el-form-item v-if="dialogTestResult">
          <el-alert
            :type="dialogTestResult.ok ? 'success' : 'error'"
            show-icon
            :closable="false"
            :title="dialogTestResult.ok
              ? `实测成功（HTTP ${dialogTestResult.statusCode} · ${dialogTestResult.latencyMs}ms · 返回模型 ${dialogTestResult.returnedModel || dialogTestResult.requestModel}${dialogTestResult.thinkingFallback ? ' · 思考参数已回退默认' : ''}${dialogTestResult.reasoningTokens ? ` · 思考 ${dialogTestResult.reasoningTokens} tokens` : ''} · 总计 ${dialogTestResult.totalTokens ?? 0} tokens）`
              : `实测失败（${dialogTestResult.latencyMs || 0}ms）`"
            :description="dialogTestResult.ok ? `模型回复：${dialogTestResult.replyPreview}` : dialogTestResult.errorMessage" />
        </el-form-item>
      </el-form>
      <template #footer>
        <div class="dialog-footer-spread">
          <div>
            <el-button v-if="editingProviderId" type="success" plain :loading="testingDialogProvider" @click="onTestInDialog">
              先测试连通性
            </el-button>
            <el-button v-if="editingProviderId && editingProviderHasKey" type="danger" plain @click="onClearProviderKey">
              清空 Key
            </el-button>
          </div>
          <div>
            <el-button @click="providerDialogVisible = false">取消</el-button>
            <el-button type="primary" :loading="savingProvider" @click="onSaveProvider">保存并生效</el-button>
          </div>
        </div>
      </template>
    </el-dialog>

    <!-- 编辑角色提示词弹窗 -->
    <el-dialog v-model="botDialogVisible" :title="`编辑角色：@${editingBot.name}`" width="560px" destroy-on-close>
      <el-form label-width="105px">
        <el-form-item label="机器人昵称">
          <el-input v-model="editingBot.name" maxlength="20" />
        </el-form-item>
        <el-form-item label="绑定服务商">
          <el-select v-model="editingBot.providerCode" style="width: 100%">
            <el-option value="" label="跟随默认服务商" />
            <el-option
              v-for="p in providers"
              :key="p.code"
              :value="p.code"
              :label="`${p.name} (${p.model})${p.ready ? '' : ' [未就绪]'}`" />
          </el-select>
        </el-form-item>
        <el-form-item label="角色标签">
          <el-input v-model="editingBot.badge" maxlength="20" />
        </el-form-item>
        <el-form-item label="能力简介">
          <el-input v-model="editingBot.description" type="textarea" :rows="2" />
        </el-form-item>
        <el-form-item label="快捷触发词">
          <el-input v-model="editingBot.triggerKeywords" placeholder="逗号分隔，例如 纪要,总结,/总结" />
        </el-form-item>
        <el-form-item label="系统提示词">
          <el-input v-model="editingBot.systemPrompt" type="textarea" :rows="6" />
        </el-form-item>
        <el-form-item label="建群默认加入">
          <el-switch v-model="editingBot.autoJoin" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="botDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingBot" @click="onSaveBot">保存角色</el-button>
      </template>
    </el-dialog>

    <!-- 新增知识库弹窗 -->
    <el-dialog v-model="kbDialogVisible" title="新增全团队知识库条目" width="540px" destroy-on-close>
      <el-form label-width="85px">
        <el-form-item label="标题">
          <el-input v-model="newKb.title" placeholder="例如：订单接口幂等与重试规范" />
        </el-form-item>
        <el-form-item label="分类">
          <el-input v-model="newKb.category" placeholder="研发规范 / 产品规范 / 运维手册" />
        </el-form-item>
        <el-form-item label="关键词">
          <el-input v-model="newKb.tags" placeholder="逗号分隔，便于 AI 精准命中" />
        </el-form-item>
        <el-form-item label="正文">
          <el-input v-model="newKb.content" type="textarea" :rows="6" placeholder="填写规范、文档或常见问答内容..." />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="kbDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingKb" @click="onAddKb">保存至知识库</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Collection, Cpu, MagicStick } from '@element-plus/icons-vue';
import {
  addAiKnowledge,
  createAiProvider,
  deleteAiKnowledge,
  deleteAiProvider,
  getAiConfig,
  listAiBots,
  listAiKnowledge,
  listAiProviders,
  testAiProvider,
  updateAiBot,
  updateAiConfig,
  updateAiProvider
} from '@/api/ai';
import type { AiBotVO, AiConfigTestVO, AiKnowledgeVO, AiProviderVO } from '@/api/ai/types';
import {
  formatContextWindow,
  formatThinkingEffort,
  openAiPrivateChat,
  THINKING_EFFORT_OPTIONS,
  type ThinkingEffortValue
} from '@/utils/aiChat';

const router = useRouter();
const loading = ref(false);
const providers = ref<AiProviderVO[]>([]);
const bots = ref<AiBotVO[]>([]);
const knowledgeList = ref<AiKnowledgeVO[]>([]);

const togglingProviderId = ref<number | null>(null);
const testingProviderId = ref<number | null>(null);
const startingChatBotId = ref<number | null>(null);

const globalForm = reactive({
  mode: 'llm' as 'mock' | 'llm',
  contextWindow: 20,
  autoJoinNewGroup: true
});

const roleBots = computed(() => bots.value.filter((b) => b.botType !== 'provider'));

// 服务商编辑弹窗状态
const providerDialogVisible = ref(false);
const editingProviderId = ref<number | null>(null);
const editingProviderHasKey = ref(false);
const editingProviderKeyMask = ref('');
const savingProvider = ref(false);
const testingDialogProvider = ref(false);
const dialogTestResult = ref<AiConfigTestVO | null>(null);

const providerForm = reactive({
  name: '',
  baseUrl: '',
  apiKey: '',
  model: '',
  temperature: 0.4,
  thinkingEffort: '' as ThinkingEffortValue,
  contextWindow: 20,
  enabled: true,
  isDefault: false
});

// 角色编辑弹窗
const botDialogVisible = ref(false);
const savingBot = ref(false);
const editingBotId = ref<number>(0);
const editingBot = reactive({
  name: '',
  badge: '',
  description: '',
  triggerKeywords: '',
  systemPrompt: '',
  providerCode: '',
  autoJoin: true
});

// 知识库弹窗
const kbDialogVisible = ref(false);
const savingKb = ref(false);
const newKb = reactive({
  title: '',
  category: '团队规范',
  tags: '',
  content: ''
});

const refreshAll = async () => {
  const [cfg, provs, botList, kbs] = await Promise.all([
    getAiConfig(),
    listAiProviders(),
    listAiBots(),
    listAiKnowledge()
  ]);
  globalForm.mode = cfg.mode;
  globalForm.contextWindow = cfg.contextWindow ?? 20;
  globalForm.autoJoinNewGroup = cfg.autoJoinNewGroup;
  providers.value = provs;
  bots.value = botList;
  knowledgeList.value = kbs;
};

const init = async () => {
  loading.value = true;
  try {
    await refreshAll();
  } finally {
    loading.value = false;
  }
};

const openNewProvider = () => {
  editingProviderId.value = null;
  editingProviderHasKey.value = false;
  editingProviderKeyMask.value = '';
  dialogTestResult.value = null;
  providerForm.name = '';
  providerForm.baseUrl = 'https://api.openai.com/v1';
  providerForm.apiKey = '';
  providerForm.model = '';
  providerForm.temperature = 0.4;
  providerForm.thinkingEffort = '';
  providerForm.contextWindow = globalForm.contextWindow ?? 20;
  providerForm.enabled = true;
  providerForm.isDefault = false;
  providerDialogVisible.value = true;
};

const openEditProvider = (p: AiProviderVO) => {
  editingProviderId.value = p.id;
  editingProviderHasKey.value = p.hasApiKey;
  editingProviderKeyMask.value = p.apiKeyMasked;
  dialogTestResult.value = null;
  providerForm.name = p.name;
  providerForm.baseUrl = p.baseUrl;
  providerForm.apiKey = '';
  providerForm.model = p.model;
  providerForm.temperature = p.temperature ?? 0.4;
  providerForm.thinkingEffort = (p.thinkingEffort || '') as ThinkingEffortValue;
  providerForm.contextWindow = p.contextWindow ?? 20;
  providerForm.enabled = p.enabled;
  providerForm.isDefault = p.isDefault;
  providerDialogVisible.value = true;
};

const onStartPrivateChat = async (botId: number) => {
  startingChatBotId.value = botId;
  try {
    await openAiPrivateChat(botId, router);
  } finally {
    startingChatBotId.value = null;
  }
};

const onTestInDialog = async () => {
  if (!editingProviderId.value) return;
  testingDialogProvider.value = true;
  dialogTestResult.value = null;
  try {
    const res = await testAiProvider(editingProviderId.value, {
      name: providerForm.name,
      baseUrl: providerForm.baseUrl,
      apiKey: providerForm.apiKey || undefined,
      model: providerForm.model,
      thinkingEffort: providerForm.thinkingEffort
    });
    dialogTestResult.value = res;
    await refreshAll();
  } finally {
    testingDialogProvider.value = false;
  }
};

const onQuickTestProvider = async (p: AiProviderVO) => {
  testingProviderId.value = p.id;
  try {
    const res = await testAiProvider(p.id);
    await refreshAll();
    if (res.ok) {
      ElMessage.success(`${p.name} 实测连通（HTTP ${res.statusCode} · ${res.latencyMs}ms · 返回 ${res.returnedModel || res.requestModel}）`);
    } else {
      ElMessage.error(`${p.name} 实测失败：${res.errorMessage}`);
    }
  } finally {
    testingProviderId.value = null;
  }
};

const onSaveProvider = async () => {
  if (!providerForm.name.trim() || !providerForm.baseUrl.trim() || !providerForm.model.trim()) {
    ElMessage.warning('请填写完整名称、API Base URL 和模型名');
    return;
  }
  savingProvider.value = true;
  try {
    const payload = {
      name: providerForm.name.trim(),
      baseUrl: providerForm.baseUrl.trim(),
      apiKey: providerForm.apiKey || undefined,
      model: providerForm.model.trim(),
      temperature: providerForm.temperature,
      thinkingEffort: providerForm.thinkingEffort,
      contextWindow: providerForm.contextWindow,
      enabled: providerForm.enabled,
      isDefault: providerForm.isDefault
    };
    if (editingProviderId.value) {
      await updateAiProvider(editingProviderId.value, payload);
      ElMessage.success(`已保存 @${payload.name} 配置${payload.enabled ? '，可在群内直接 @对话' : ''}`);
    } else {
      await createAiProvider(payload);
      ElMessage.success(`已创建专属直连 AI @${payload.name} 并加入活跃群聊`);
    }
    providerDialogVisible.value = false;
    await refreshAll();
  } finally {
    savingProvider.value = false;
  }
};

const onClearProviderKey = async () => {
  if (!editingProviderId.value) return;
  await ElMessageBox.confirm(`确认清空「${providerForm.name}」的 API Key 并停用吗？`, '提示', { type: 'warning' });
  await updateAiProvider(editingProviderId.value, { clearApiKey: true, enabled: false });
  providerDialogVisible.value = false;
  await refreshAll();
  ElMessage.success('已清空密钥并停用');
};

const onToggleProviderEnabled = async (p: AiProviderVO, enabled: boolean) => {
  togglingProviderId.value = p.id;
  try {
    await updateAiProvider(p.id, { enabled });
    await refreshAll();
    ElMessage.success(enabled ? `已启用 @${p.name} 并同步到活跃群聊` : `已停用 @${p.name}`);
  } finally {
    togglingProviderId.value = null;
  }
};

const onSetDefaultProvider = async (p: AiProviderVO) => {
  await updateAiProvider(p.id, { isDefault: true, enabled: true });
  await refreshAll();
  ElMessage.success(`已将 ${p.name}（${p.model}）设为默认协作角色引擎`);
};

const onDeleteProvider = async (p: AiProviderVO) => {
  await ElMessageBox.confirm(`确认删除自定义服务商「${p.name}」吗？`, '提示', { type: 'warning' });
  await deleteAiProvider(p.id);
  await refreshAll();
  ElMessage.success('已删除');
};

const onSaveGlobal = async () => {
  await updateAiConfig({
    mode: globalForm.mode,
    contextWindow: globalForm.contextWindow,
    autoJoinNewGroup: globalForm.autoJoinNewGroup
  });
  await refreshAll();
};

const onToggleBotEnabled = async (bot: AiBotVO) => {
  await updateAiBot(bot.id, { enabled: bot.enabled });
  ElMessage.success(`@${bot.name} 已${bot.enabled ? '启用' : '停用'}`);
};

const onChangeBotProvider = async (bot: AiBotVO, providerCode: string) => {
  await updateAiBot(bot.id, { providerCode });
  await refreshAll();
  ElMessage.success(`已更新 @${bot.name} 的绑定服务商`);
};

const openEditBot = (bot: AiBotVO) => {
  editingBotId.value = bot.id;
  editingBot.name = bot.name;
  editingBot.badge = bot.badge;
  editingBot.description = bot.description;
  editingBot.triggerKeywords = bot.triggerKeywords;
  editingBot.systemPrompt = bot.systemPrompt;
  editingBot.providerCode = bot.providerCode || '';
  editingBot.autoJoin = bot.autoJoin;
  botDialogVisible.value = true;
};

const onSaveBot = async () => {
  savingBot.value = true;
  try {
    await updateAiBot(editingBotId.value, { ...editingBot });
    botDialogVisible.value = false;
    await refreshAll();
    ElMessage.success('AI 角色配置已更新');
  } finally {
    savingBot.value = false;
  }
};

const onAddKb = async () => {
  if (!newKb.title.trim() || !newKb.content.trim()) {
    ElMessage.warning('请填写标题和正文');
    return;
  }
  savingKb.value = true;
  try {
    await addAiKnowledge({
      groupId: 0,
      title: newKb.title.trim(),
      category: newKb.category.trim() || '团队规范',
      tags: newKb.tags.trim(),
      content: newKb.content.trim()
    });
    newKb.title = '';
    newKb.tags = '';
    newKb.content = '';
    kbDialogVisible.value = false;
    knowledgeList.value = await listAiKnowledge();
    ElMessage.success('已写入团队知识库');
  } finally {
    savingKb.value = false;
  }
};

const onDeleteKb = async (id: number) => {
  await ElMessageBox.confirm('确认删除这条知识库记录？', '提示', { type: 'warning' });
  await deleteAiKnowledge(id);
  knowledgeList.value = await listAiKnowledge();
  ElMessage.success('已删除');
};

defineExpose({ init });
</script>

<style scoped lang="scss">
.ai-settings {
  padding: 16px;
  max-width: 980px;

  .form-section {
    background: #fff;
    border-radius: 12px;
    padding: 18px 20px;
    margin-bottom: 16px;
    border: 1px solid #eef0f4;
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
    gap: 6px;
    margin: 0;
    font-size: 15px;
    color: #1f2937;

    .el-icon {
      color: var(--im-color-primary);
      font-size: 17px;
    }
  }

  .section-sub {
    margin-top: 4px;
    font-size: 12px;
    color: #6b7280;
  }

  .provider-grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(290px, 1fr));
    gap: 12px;
  }

  .provider-card {
    border: 1px solid #e5e7eb;
    border-radius: 10px;
    padding: 12px 14px;
    background: #fafbfd;
    display: flex;
    flex-direction: column;
    gap: 8px;

    &.ready {
      background: #ffffff;
      border-color: #c7d9ff;
    }

    &.is-default {
      border-color: var(--im-color-primary);
      box-shadow: 0 2px 10px rgba(37, 99, 235, 0.08);
    }
  }

  .provider-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
  }

  .provider-title {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
  }

  .provider-name {
    font-size: 14.5px;
    color: #111827;
  }

  .provider-meta {
    font-size: 12px;
    color: #4b5563;
    display: flex;
    flex-direction: column;
    gap: 3px;

    code {
      background: #f1f5f9;
      padding: 1px 5px;
      border-radius: 4px;
      color: #1d4ed8;
    }

    .ellipsis {
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }

    .meta-inline {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
      margin: 2px 0;
    }
  }

  .form-tip-block {
    margin-top: 4px;
    font-size: 11.5px;
    line-height: 1.45;
    color: #6b7280;

    code {
      background: #f1f5f9;
      padding: 0 4px;
      border-radius: 3px;
      color: #1d4ed8;
    }
  }

  .meta-k {
    color: #9ca3af;
    font-size: 12px;
  }

  .key-ok {
    color: #059669;
    font-family: monospace;
  }

  .key-empty {
    color: #d97706;
  }

  .provider-test-bar {
    font-size: 11.5px;
    padding: 5px 8px;
    border-radius: 6px;
    line-height: 1.4;
    word-break: break-all;

    &.ok {
      background: #ecfdf5;
      color: #047857;
    }

    &.fail {
      background: #fef2f2;
      color: #b91c1c;
    }
  }

  .provider-actions {
    margin-top: auto;
    padding-top: 4px;
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
  }

  .global-bar {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 16px;
    padding: 10px 12px;
    background: #f8fafc;
    border-radius: 8px;
    margin-bottom: 14px;
    font-size: 12.5px;
    color: #4b5563;
  }

  .global-item {
    display: flex;
    align-items: center;
    gap: 6px;
  }

  .bot-grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(380px, 1fr));
    gap: 12px;
  }

  .bot-card {
    border: 1px solid #e5e7eb;
    border-radius: 10px;
    padding: 12px 14px;
    background: #fafbfd;
  }

  .bot-card-top {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    margin-bottom: 6px;
  }

  .bot-title-wrap {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
  }

  .bot-name {
    font-weight: 700;
    color: #111827;
  }

  .bot-actions {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  .bot-desc {
    font-size: 12.5px;
    color: #4b5563;
    line-height: 1.5;
    margin-bottom: 8px;
  }

  .bot-bind-row {
    display: flex;
    align-items: center;
    gap: 6px;
  }

  .kb-list {
    display: flex;
    flex-direction: column;
    gap: 10px;
  }

  .kb-item {
    border: 1px solid #e5e7eb;
    border-radius: 8px;
    padding: 10px 14px;
    background: #fafbfd;
  }

  .kb-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 6px;
  }

  .kb-title-line {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  .kb-content {
    font-size: 12.5px;
    color: #4b5563;
    white-space: pre-wrap;
    line-height: 1.55;
  }

  .kb-tags {
    margin-top: 6px;
    font-size: 11.5px;
    color: #9ca3af;
  }

  .form-tip {
    margin-left: 10px;
    font-size: 12px;
    color: #6b7280;
  }

  .dialog-footer-spread {
    display: flex;
    align-items: center;
    justify-content: space-between;
    width: 100%;
  }
}
</style>
