<template>
  <div class="ai-settings" v-loading="loading">
    <!-- 1. 大模型引擎配置 -->
    <div class="form-section">
      <div class="section-head">
        <h4 class="section-title">
          <el-icon><Cpu /></el-icon>
          <span>大模型引擎配置</span>
        </h4>
        <el-tag :type="config.effectiveMode === 'llm' ? 'success' : 'warning'" effect="light">
          {{ config.effectiveMode === 'llm' ? `真实大模型 · ${config.model}` : '内置演示模式 (Mock)' }}
        </el-tag>
      </div>

      <el-form label-width="125px" class="ai-form">
        <el-form-item label="运行模式">
          <el-radio-group v-model="form.mode">
            <el-radio-button value="mock">内置演示引擎（零配置体验）</el-radio-button>
            <el-radio-button value="llm">真实大模型（OpenAI 兼容接口）</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <el-form-item v-if="form.mode === 'llm'" label="快捷服务商">
          <div class="preset-btns">
            <el-button size="small" @click="applyPreset('https://api.deepseek.com/v1', 'deepseek-chat')">DeepSeek</el-button>
            <el-button size="small" @click="applyPreset('https://dashscope.aliyuncs.com/compatible-mode/v1', 'qwen-plus')">通义千问</el-button>
            <el-button size="small" @click="applyPreset('https://generativelanguage.googleapis.com/v1beta/openai', 'gemini-4-neon')">Gemini 4 Neon</el-button>
            <el-button size="small" @click="applyPreset('https://api.openai.com/v1', 'gpt-4o-mini')">OpenAI</el-button>
            <el-button size="small" @click="applyPreset('https://open.bigmodel.cn/api/paas/v4', 'glm-4-plus')">智谱 GLM</el-button>
            <el-button size="small" @click="applyPreset('http://127.0.0.1:11434/v1', 'qwen2.5:7b')">本地 Ollama</el-button>
          </div>
        </el-form-item>

        <el-form-item label="API Base URL">
          <el-input v-model="form.baseUrl" placeholder="例如 https://api.deepseek.com/v1" />
        </el-form-item>

        <el-form-item label="API Key">
          <el-input
            v-model="form.apiKey"
            type="password"
            show-password
            :placeholder="config.hasApiKey ? `已保存密钥（${config.apiKeyMasked}），留空则保持不变` : '填写对应平台 API Key（本地 Ollama 可留空）'" />
        </el-form-item>

        <el-form-item label="模型名称">
          <div class="inline-grid">
            <el-input v-model="form.model" placeholder="deepseek-chat / qwen-plus / gpt-4o-mini" />
            <div class="num-field">
              <span class="sub-label">群上下文条数</span>
              <el-input-number v-model="form.contextWindow" :min="4" :max="50" controls-position="right" />
            </div>
            <div class="num-field">
              <span class="sub-label">温度</span>
              <el-input-number v-model="form.temperature" :min="0" :max="1.5" :step="0.1" :precision="1" controls-position="right" />
            </div>
          </div>
        </el-form-item>

        <el-form-item label="建群自动入群">
          <el-switch v-model="form.autoJoinNewGroup" />
          <span class="form-tip">开启后，新建群聊时自动拉入下方勾选了「默认进群」的 AI 机器人</span>
        </el-form-item>

        <el-form-item>
          <el-button type="primary" :loading="savingConfig" @click="onSaveConfig">保存引擎配置</el-button>
          <el-button type="success" plain :loading="testingConfig" @click="onTestConfig">测试模型连通性</el-button>
          <el-button v-if="config.hasApiKey" plain type="danger" @click="onClearKey">清空已存 Key</el-button>
        </el-form-item>

        <el-form-item v-if="testResult">
          <el-alert
            :type="testResult.ok ? 'success' : 'error'"
            :closable="true"
            show-icon
            :title="testResult.ok
              ? `连通实测成功（HTTP ${testResult.statusCode || 200} · 耗时 ${testResult.latencyMs || 0}ms · 服务端返回模型：${testResult.returnedModel || testResult.requestModel} · 消耗 ${testResult.totalTokens ?? 0} tokens）`
              : `连通实测失败（耗时 ${testResult.latencyMs || 0}ms）`"
            :description="testResult.ok ? `模型实测回复：${testResult.replyPreview}` : testResult.errorMessage"
            @close="testResult = null" />
        </el-form-item>
      </el-form>
    </div>

    <!-- 2. 多角色 AI 机器人管理 -->
    <div class="form-section">
      <div class="section-head">
        <h4 class="section-title">
          <el-icon><MagicStick /></el-icon>
          <span>多角色 AI 机器人（群内可直接 @ 触发）</span>
        </h4>
      </div>
      <div class="bot-grid">
        <div v-for="bot in bots" :key="bot.id" class="bot-card">
          <div class="bot-card-top">
            <div class="bot-title-wrap">
              <span class="bot-name">@{{ bot.name }}</span>
              <el-tag size="small" effect="plain">{{ bot.badge }}</el-tag>
              <el-tag v-if="bot.autoJoin" size="small" type="success" effect="light">默认进群</el-tag>
            </div>
            <div class="bot-actions">
              <el-switch v-model="bot.enabled" size="small" @change="onToggleBotEnabled(bot)" />
              <el-button link type="primary" size="small" @click="openEditBot(bot)">编辑提示词</el-button>
            </div>
          </div>
          <div class="bot-desc">{{ bot.description }}</div>
          <div class="bot-kw">触发词：{{ bot.triggerKeywords || '原生 @ 触发' }}</div>
        </div>
      </div>
    </div>

    <!-- 3. 全团队共享知识库 -->
    <div class="form-section">
      <div class="section-head">
        <h4 class="section-title">
          <el-icon><Collection /></el-icon>
          <span>全团队共享知识库（AI 回答时自动检索）</span>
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

    <!-- 编辑角色提示词弹窗 -->
    <el-dialog v-model="botDialogVisible" :title="`编辑角色：${editingBot.name}`" width="560px" destroy-on-close>
      <el-form label-width="100px">
        <el-form-item label="机器人昵称">
          <el-input v-model="editingBot.name" maxlength="20" />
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
          <el-input v-model="editingBot.systemPrompt" type="textarea" :rows="6" placeholder="定义该 AI 角色的职责与回复风格" />
        </el-form-item>
        <el-form-item label="建群默认加入">
          <el-switch v-model="editingBot.autoJoin" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="botDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingBot" @click="onSaveBot">保存角色配置</el-button>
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
import { reactive, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Collection, Cpu, MagicStick } from '@element-plus/icons-vue';
import {
  addAiKnowledge,
  deleteAiKnowledge,
  getAiConfig,
  listAiBots,
  listAiKnowledge,
  testAiConfig,
  updateAiBot,
  updateAiConfig
} from '@/api/ai';
import type { AiBotVO, AiConfigTestVO, AiConfigVO, AiKnowledgeVO } from '@/api/ai/types';

const loading = ref(false);
const savingConfig = ref(false);
const testingConfig = ref(false);
const testResult = ref<AiConfigTestVO | null>(null);
const savingBot = ref(false);
const savingKb = ref(false);

const config = ref<AiConfigVO>({
  mode: 'mock',
  effectiveMode: 'mock',
  baseUrl: 'https://api.deepseek.com/v1',
  apiKeyMasked: '',
  hasApiKey: false,
  model: 'deepseek-chat',
  temperature: 0.4,
  contextWindow: 20,
  autoJoinNewGroup: true
});

const form = reactive({
  mode: 'mock' as 'mock' | 'llm',
  baseUrl: 'https://api.deepseek.com/v1',
  apiKey: '',
  model: 'deepseek-chat',
  temperature: 0.4,
  contextWindow: 20,
  autoJoinNewGroup: true
});

const bots = ref<AiBotVO[]>([]);
const knowledgeList = ref<AiKnowledgeVO[]>([]);

const botDialogVisible = ref(false);
const editingBotId = ref<number>(0);
const editingBot = reactive({
  name: '',
  badge: '',
  description: '',
  triggerKeywords: '',
  systemPrompt: '',
  autoJoin: false
});

const kbDialogVisible = ref(false);
const newKb = reactive({
  title: '',
  category: '团队规范',
  tags: '',
  content: ''
});

const syncFormFromConfig = (cfg: AiConfigVO) => {
  config.value = cfg;
  form.mode = cfg.mode;
  form.baseUrl = cfg.baseUrl;
  form.apiKey = '';
  form.model = cfg.model;
  form.temperature = cfg.temperature ?? 0.4;
  form.contextWindow = cfg.contextWindow ?? 20;
  form.autoJoinNewGroup = cfg.autoJoinNewGroup;
};

const init = async () => {
  loading.value = true;
  try {
    const [cfg, botList, kbs] = await Promise.all([getAiConfig(), listAiBots(), listAiKnowledge()]);
    syncFormFromConfig(cfg);
    bots.value = botList;
    knowledgeList.value = kbs;
  } finally {
    loading.value = false;
  }
};

const applyPreset = (url: string, model: string) => {
  form.mode = 'llm';
  form.baseUrl = url;
  form.model = model;
};

const onSaveConfig = async () => {
  savingConfig.value = true;
  try {
    const updated = await updateAiConfig({
      mode: form.mode,
      baseUrl: form.baseUrl,
      apiKey: form.apiKey || undefined,
      model: form.model,
      temperature: form.temperature,
      contextWindow: form.contextWindow,
      autoJoinNewGroup: form.autoJoinNewGroup
    });
    syncFormFromConfig(updated);
    ElMessage.success(
      updated.effectiveMode === 'llm'
        ? `已启用真实大模型：${updated.model}`
        : '配置已保存（当前运行于内置演示引擎）'
    );
  } finally {
    savingConfig.value = false;
  }
};

const onClearKey = async () => {
  await ElMessageBox.confirm('确定清空当前保存的大模型 API Key 吗？', '提示', { type: 'warning' });
  const updated = await updateAiConfig({ clearApiKey: true, mode: 'mock' });
  syncFormFromConfig(updated);
  testResult.value = null;
  ElMessage.success('已清空 API Key 并切回演示模式');
};

const onTestConfig = async () => {
  testingConfig.value = true;
  testResult.value = null;
  try {
    const res = await testAiConfig({
      mode: form.mode,
      baseUrl: form.baseUrl,
      apiKey: form.apiKey || undefined,
      model: form.model
    });
    testResult.value = res;
    if (res.ok) {
      ElMessage.success(`连通测试通过（${res.latencyMs}ms）`);
    } else {
      ElMessage.error('模型连通测试未通过，请查看下方详细报错');
    }
  } finally {
    testingConfig.value = false;
  }
};

const onToggleBotEnabled = async (bot: AiBotVO) => {
  await updateAiBot(bot.id, { enabled: bot.enabled });
  ElMessage.success(`${bot.name} 已${bot.enabled ? '启用' : '停用'}`);
};

const openEditBot = (bot: AiBotVO) => {
  editingBotId.value = bot.id;
  editingBot.name = bot.name;
  editingBot.badge = bot.badge;
  editingBot.description = bot.description;
  editingBot.triggerKeywords = bot.triggerKeywords;
  editingBot.systemPrompt = bot.systemPrompt;
  editingBot.autoJoin = bot.autoJoin;
  botDialogVisible.value = true;
};

const onSaveBot = async () => {
  savingBot.value = true;
  try {
    await updateAiBot(editingBotId.value, { ...editingBot });
    botDialogVisible.value = false;
    bots.value = await listAiBots();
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
    ElMessage.success('已写入团队知识库，群内 @AI 即可实时检索');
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
  max-width: 920px;

  .form-section {
    background: #fff;
    border-radius: 12px;
    padding: 18px 20px;
    margin-bottom: 16px;
    border: 1px solid #eef0f4;
  }

  .section-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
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

  .preset-btns {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
  }

  .inline-grid {
    display: flex;
    align-items: center;
    gap: 12px;
    width: 100%;
    flex-wrap: wrap;

    > .el-input {
      flex: 1;
      min-width: 220px;
    }
  }

  .num-field {
    display: flex;
    align-items: center;
    gap: 6px;

    .sub-label {
      font-size: 12.5px;
      color: #6b7280;
      white-space: nowrap;
    }
  }

  .form-tip {
    margin-left: 10px;
    font-size: 12px;
    color: #6b7280;
  }

  .bot-grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(360px, 1fr));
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
    margin-bottom: 6px;
  }

  .bot-kw {
    font-size: 11.5px;
    color: #9ca3af;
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
}
</style>
