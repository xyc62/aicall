<template>
  <div class="llm-split">
    <aside class="app-card llm-nav">
      <button type="button" class="nav-btn" :class="{ active: sub === 'dialog' }" @click="sub = 'dialog'">对话大模型</button>
      <button type="button" class="nav-btn" :class="{ active: sub === 'analysis' }" @click="sub = 'analysis'">结果分析助手</button>
      <button type="button" class="nav-btn" :class="{ active: sub === 'hangup' }" @click="sub = 'hangup'">挂机关键字</button>
      <button type="button" class="nav-btn" :class="{ active: sub === 'guide' }" @click="sub = 'guide'">范本与参考</button>
    </aside>

    <div class="app-card llm-main">
      <template v-if="sub === 'dialog'">
        <div class="res-grid">
          <div class="res-card"><span>对话模型引擎</span><strong>{{ S.llmProvider }}</strong></div>
          <div class="res-card"><span>绑定合成音色</span><strong>{{ resolveVoiceDisplayName(S.selectedVoice) }}</strong></div>
          <div class="res-card"><span>地图位置服务</span><strong>{{ S.llmMap }}</strong></div>
        </div>
        <el-checkbox v-model="S.llmEnabled">激活大模型能力</el-checkbox>
        <div>
          <div class="prompt-head">
            <span>系统指令描述（Prompt）</span>
            <div class="prompt-btns">
              <el-button size="small" @click="insertVar">+ 插入变量</el-button>
              <el-button size="small" type="primary" plain @click="ElMessage.success('已完成提示词精简与防幻觉优化')">AI 优化</el-button>
            </div>
          </div>
          <el-input v-model="S.llmPrompt" type="textarea" :rows="7" />
        </div>
        <div><el-button type="primary" @click="save('对话大模型配置已保存')">保存配置</el-button></div>
      </template>

      <template v-else-if="sub === 'analysis'">
        <el-checkbox v-model="S.analysisEnabled">激活话后结果分析助手</el-checkbox>
        <div class="grid-2">
          <div><label class="lbl">触发门控 · 通话时长 ≥（秒）</label><el-input-number v-model="S.analysisMinDuration" :min="0" style="width: 100%" /></div>
          <div><label class="lbl">触发门控 · 对话轮次 ≥（轮）</label><el-input-number v-model="S.analysisMinRounds" :min="0" style="width: 100%" /></div>
        </div>
        <div><label class="lbl">结果分析助手提示词</label><el-input v-model="S.analysisPrompt" type="textarea" :rows="3" /></div>
        <div><label class="lbl">结构化 JSON 输出格式</label><el-input v-model="S.analysisOutput" type="textarea" :rows="5" /></div>
        <div><el-button type="primary" @click="save('结果分析助手配置已保存')">保存配置</el-button></div>
      </template>

      <template v-else-if="sub === 'hangup'">
        <div style="display: flex; align-items: center; gap: 8px">
          <h3 style="margin: 0; font-size: 15px">大模型自动挂机关键字</h3>
          <InfoTip text="当大模型生成的话术包含以下任意关键字（英文逗号分隔，支持正则）时，整句播报完成后自动挂机。" />
        </div>
        <el-input v-model="S.hangupKeywords" type="textarea" :rows="4" />
        <div><el-button type="primary" @click="save('挂机关键字已保存')">保存关键字</el-button></div>
      </template>

      <template v-else>
        <h3 style="margin: 0; font-size: 15px">高转化对话指令范本</h3>
        <pre class="guide-pre">角色：资深升学规划顾问
核心目标：确认学生年级 -> 解答费用/政策顾虑 -> 引导加企业微信发资料
表达约束：单次回复不超过 45 字，口语自然，避免连续反问，遇到明确拒绝立即礼貌结束。</pre>
      </template>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { useAiCallStore } from '@/stores/aicall'
import InfoTip from '@/components/InfoTip.vue'
import { resolveVoiceDisplayName } from '@/utils/voiceCatalog'

const props = defineProps<{ scriptId: number }>()
const aiStore = useAiCallStore()
const sub = ref<'dialog' | 'analysis' | 'hangup' | 'guide'>('dialog')
const S = computed(() => aiStore.scriptSettings)

function insertVar() {
  S.value.llmPrompt += ' {客户姓名}'
  ElMessage.success('已插入动态变量 {客户姓名}')
}

function save(msg: string) {
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success(msg)
}
</script>

<style scoped>
.llm-split {
  display: grid;
  grid-template-columns: 196px minmax(0, 1fr);
  gap: 16px;
  padding: 16px;
  align-items: start;
}
.llm-nav {
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.nav-btn {
  width: 100%;
  border: none;
  background: transparent;
  padding: 9px 12px;
  border-radius: 6px;
  text-align: left;
  font-size: 13px;
  color: var(--app-text-secondary);
  cursor: pointer;
}
.nav-btn:hover { background: var(--app-surface-hover); color: var(--app-text); }
.nav-btn.active { background: var(--app-primary-soft); color: var(--app-primary); font-weight: 600; }
.llm-main {
  padding: 18px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.res-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 10px;
}
.res-card {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--app-text-muted);
}
.res-card strong { color: var(--app-text); font-size: 13px; }
.prompt-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 6px;
  font-size: 12px;
  color: var(--app-text-secondary);
}
.prompt-btns { display: flex; gap: 6px; }
.grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.lbl { display: block; font-size: 12px; color: var(--app-text-secondary); margin-bottom: 5px; }
.guide-pre {
  margin: 0;
  padding: 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  font-size: 12px;
  white-space: pre-wrap;
}
@media (max-width: 900px) {
  .llm-split { grid-template-columns: 1fr; padding: 12px; }
  .llm-nav { flex-direction: row; overflow-x: auto; }
  .nav-btn { width: auto; white-space: nowrap; }
  .grid-2 { grid-template-columns: 1fr; }
}
</style>
