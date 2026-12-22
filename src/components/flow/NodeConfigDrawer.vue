<template>
  <el-drawer
    :model-value="visible"
    :size="appStore.isMobile ? '100%' : '540px'"
    destroy-on-close
    @close="emit('close')"
  >
    <template #header>
      <div class="drawer-title-row">
        <el-tag :type="isJump ? 'success' : 'primary'" size="small">
          {{ isJump ? '跳转节点' : nodeTypeLabel }}
        </el-tag>
        <span class="drawer-title-text">{{ isJump ? '编辑跳转节点' : '编辑普通节点' }}</span>
      </div>
    </template>

    <div v-if="draft" class="drawer-form-body">
      <div class="grid-2">
        <div class="field-item">
          <label class="field-label">节点名称</label>
          <el-input v-model="draft.name" />
        </div>
        <div class="field-item">
          <label class="field-label">标签名称</label>
          <el-input v-model="draft.tag" placeholder="选填，用于通话分析" />
        </div>
      </div>

      <!-- 节点话术 -->
      <section class="section-box">
        <div class="section-head">
          <span>{{ isJump ? '话术描述' : '节点话术' }}</span>
          <el-checkbox v-model="draft.enabledLlm">切换到大模型回答</el-checkbox>
        </div>
        <el-input
          v-model="draft.aiword"
          type="textarea"
          :rows="3"
          maxlength="200"
          show-word-limit
        />
        <div class="audio-bar">
          <el-button size="small" :disabled="!draft.isRecord" @click="playNodeAudio">试听</el-button>
          <el-button size="small" type="primary" plain :loading="nodeAudioBusy" @click="synthNodeAudio">TTS 合成</el-button>
          <el-button v-if="draft.isRecord" size="small" type="danger" plain :loading="nodeAudioBusy" @click="deleteNodeAudio">删除音频</el-button>
          <el-button v-if="!isJump" size="small" plain @click="addExtraWord">+ 新建话术</el-button>
        </div>
        <audio
          v-if="nodePreviewUrl"
          :key="nodePreviewUrl"
          :src="nodePreviewUrl"
          controls
          autoplay
          style="width: 100%; height: 34px"
          @error="onNodeAudioError"
        />
        <div v-if="!isJump && draft.extraWords && draft.extraWords.length" class="extra-list">
          <div v-for="(_w, idx) in draft.extraWords" :key="idx" class="extra-row">
            <el-input
              v-model="draft.extraWords[idx]"
              type="textarea"
              :rows="2"
              maxlength="200"
              show-word-limit
              :placeholder="`请输入第 ${idx + 1} 条轮播备用话术`"
            />
            <el-button size="small" type="danger" plain @click="removeExtraWord(idx)">删除</el-button>
          </div>
        </div>
      </section>

      <!-- 跳转节点策略 -->
      <section v-if="isJump" class="section-box">
        <div class="section-head"><span>跳转策略</span></div>
        <div class="field-item">
          <label class="field-label"><span class="req">*</span>跳转到</label>
          <el-select v-model="draft.jumpType" style="width: 100%">
            <el-option label="挂机" value="hangup" />
            <el-option label="下一主动流程" value="next" />
            <el-option label="指定主动流程" value="specified" />
            <el-option label="转人工" value="transfer" />
          </el-select>
        </div>
        <div v-if="draft.jumpType === 'specified'" class="field-item">
          <label class="field-label"><span class="req">*</span>目标流程</label>
          <el-select v-model="draft.jumpTargetFlowId" style="width: 100%">
            <el-option v-for="f in mainFlows" :key="f.id" :label="f.name" :value="f.id" />
          </el-select>
        </div>
      </section>

      <!-- 普通节点：回答分支 -->
      <section v-if="!isJump" class="section-box">
        <div class="section-head">
          <div class="head-with-tip">
            <span>回答分支</span>
            <InfoTip text="系统分支默认继承全平台系统关键词，铅笔图标可补充本节点关键词或转为自定义。同一句客户原话按「自定义 &gt; 拒绝 &gt; 否定 &gt; 肯定」的顺序匹配；被「不」否定的词与「有没有」「是不是」这类正反问句不算命中。勾选状态控制该分支是否参与路由。" />
          </div>
          <div class="switch-inline">
            <span>全部流转</span>
            <el-switch v-model="draft.allBranchSwitch" size="small" />
          </div>
        </div>

        <el-tag v-if="draft.allBranchSwitch" type="primary" effect="light">
          已开启全部流转，客户任意回答均进入统一出口
        </el-tag>

        <template v-else>
          <el-alert v-if="systemFailed && !systemLibrary" type="error" :closable="false" show-icon class="system-note">
            <span>系统关键词加载失败</span>
            <el-button text size="small" type="primary" @click="loadSystem(true)">重试</el-button>
          </el-alert>
          <el-alert v-else-if="systemLibrary && !systemLibrary.enabled" type="warning" :closable="false" show-icon class="system-note" title="系统关键词已停用，继承分支当前只匹配节点关键词" />

          <div class="branch-grid">
            <div v-for="b in sysBranches" :key="b.id" class="branch-row">
              <el-checkbox v-model="b.checked" :disabled="b.locked">
                {{ b.title }}
                <span v-if="systemCount(b) !== null" class="kw-badge system tabular" :class="{ detached: b.useSysKeys === false }">
                  {{ b.useSysKeys === false ? '自定义' : `系统 ${systemCount(b)}` }}
                </span>
                <span v-if="countKeywords(b.keys)" class="kw-badge tabular">{{ countKeywords(b.keys) }}</span>
              </el-checkbox>
              <el-button text size="small" @click="openBranchEdit(b)">
                <el-icon><Edit /></el-icon>
              </el-button>
            </div>
          </div>

          <div class="custom-bar">
            <span>自定义回答分支</span>
            <el-button size="small" type="primary" plain @click="addCustomBranch">+ 新建分支</el-button>
          </div>

          <div class="branch-grid">
            <div v-for="b in customBranches" :key="b.id" class="branch-row">
              <el-checkbox v-model="b.checked">
                {{ b.title }}
                <span class="kw-badge tabular">{{ countKeywords(b.keys) }}</span>
              </el-checkbox>
              <div class="branch-ops">
                <el-button text size="small" @click="openBranchEdit(b)">
                  <el-icon><Edit /></el-icon>
                </el-button>
                <el-button text type="danger" size="small" @click="removeBranch(b.id)">
                  <el-icon><Delete /></el-icon>
                </el-button>
              </div>
            </div>
          </div>
        </template>
      </section>

      <!-- 普通节点：优先设置 -->
      <section v-if="!isJump" class="section-box">
        <div class="section-head"><span>优先设置</span></div>
        <div class="inline-row">
          <span class="row-label">未识别优先</span>
          <el-radio-group v-model="draft.unknowPriority">
            <el-radio value="node">本节点优先</el-radio>
            <el-radio value="kb">知识库优先</el-radio>
          </el-radio-group>
        </div>
        <div class="inline-row">
          <el-checkbox v-model="draft.repeatEnable">重复此句</el-checkbox>
          <el-input-number v-model="draft.repeatCount" :min="0" :max="5" :disabled="!draft.repeatEnable" size="small" />
          <span class="unit-text">次</span>
        </div>
      </section>

      <!-- 其他设置 -->
      <section class="section-box">
        <div class="section-head"><span>其他设置</span></div>

        <div class="setting-line">
          <el-checkbox v-model="draft.isBreak" class="chk-fixed">允许打断</el-checkbox>
          <el-select v-if="isJump" v-model="draft.jumpBreakMode" :disabled="!draft.isBreak" style="flex: 1">
            <el-option label="默认" value="default" />
            <el-option label="仅判定AI说话完成后的客户说话内容" value="after_ai" />
          </el-select>
          <el-select v-else v-model="draft.breakMode" :disabled="!draft.isBreak" style="flex: 1">
            <el-option v-for="m in INTERRUPT_MODES" :key="m.value" :label="m.label" :value="m.value" />
          </el-select>
        </div>

        <div v-if="!isJump" class="break-pct-line">
          <span>录音播报至</span>
          <el-input-number v-model="draft.breakPercent" :min="0" :max="100" :disabled="!draft.isBreak" size="small" />
          <span>% 之前不支持打断</span>
        </div>

        <div class="setting-line">
          <el-checkbox v-model="draft.setGrade" class="chk-fixed">设置客户等级</el-checkbox>
          <el-select v-model="draft.grade" :disabled="!draft.setGrade" style="flex: 1">
            <el-option v-for="g in GRADES" :key="g" :label="g" :value="g" />
          </el-select>
        </div>

        <div v-if="!isJump" class="setting-line">
          <el-checkbox v-model="draft.speedEnable" class="chk-fixed">Bot反应速度</el-checkbox>
          <el-select v-model="draft.responseSpeed" :disabled="!draft.speedEnable" style="flex: 1">
            <el-option v-for="s in RESPONSE_SPEEDS" :key="s.value" :label="s.label" :value="s.value" />
          </el-select>
        </div>

        <div class="setting-line">
          <el-checkbox v-model="draft.sendSms" class="chk-fixed">发送短信</el-checkbox>
          <el-select v-model="draft.smsTemplateId" :disabled="!draft.sendSms" style="flex: 1">
            <el-option v-for="t in SMS_TEMPLATES" :key="t.id" :label="t.name" :value="t.id" />
          </el-select>
        </div>
      </section>
    </div>

    <template #footer>
      <div class="drawer-footer-bar">
        <el-button type="danger" plain @click="handleDelete">删除节点</el-button>
        <div class="right-btns">
          <el-button @click="emit('close')">取消</el-button>
          <el-button type="primary" @click="handleConfirm">确认</el-button>
        </div>
      </div>
    </template>
  </el-drawer>

  <BranchEditDialog
    :visible="editingBranch !== null"
    :branch="editingBranch"
    :candidate-nodes="candidateNodes"
    :node-branches="draft?.branches || []"
    @close="editingBranch = null"
    @save="handleSaveBranch"
  />
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Delete, Edit } from '@element-plus/icons-vue'
import { GRADES, INTERRUPT_MODES, RESPONSE_SPEEDS, SMS_TEMPLATES } from '@/data/seed'
import { botApi } from '@/api/bot'
import { findMatchingCloneVoice, resolveTtsVoiceCode } from '@/utils/voiceCatalog'
import { useAiCallStore } from '@/stores/aicall'
import { useAppStore } from '@/stores/app'
import { useSystemKeywords } from '@/composables/useSystemKeywords'
import { categoryOf, splitKeywords } from '@/utils/branchMatch'
import InfoTip from '@/components/InfoTip.vue'
import BranchEditDialog from './BranchEditDialog.vue'
import type { FlowBranch, FlowNodeItem, ScriptFlow } from '@/types/domain'

const props = defineProps<{
  visible: boolean
  node: FlowNodeItem | null
  allFlowNodes: FlowNodeItem[]
  mainFlows: ScriptFlow[]
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'save', updated: FlowNodeItem): void
  (e: 'delete', nodeId: number): void
}>()

const aiStore = useAiCallStore()
const appStore = useAppStore()
const draft = ref<FlowNodeItem | null>(null)
const editingBranch = ref<FlowBranch | null>(null)
const isNewBranch = ref(false)
const nodeAudioBusy = ref(false)
const nodePreviewUrl = ref('')
const { library: systemLibrary, failed: systemFailed, load: loadSystem } = useSystemKeywords()

watch(
  () => props.node,
  val => {
    draft.value = val ? JSON.parse(JSON.stringify(val)) : null
    editingBranch.value = null
    nodePreviewUrl.value = ''
    nodeAudioBusy.value = false
    if (val && val.nodeType !== 301) void loadSystem()
  },
  { immediate: true }
)

const isJump = computed(() => draft.value?.nodeType === 301)

const nodeTypeLabel = computed(() => {
  const map: Record<number, string> = {
    101: '语音节点',
    102: '采集节点',
    103: '文字节点',
    104: 'IVR节点',
    301: '跳转节点'
  }
  return map[draft.value?.nodeType || 101] || '语音节点'
})

const sysBranches = computed(() => (draft.value?.branches || []).filter(b => !b.custom))
const customBranches = computed(() => (draft.value?.branches || []).filter(b => b.custom))
const candidateNodes = computed(() => props.allFlowNodes.filter(n => n.id !== draft.value?.id))

function countKeywords(keys: string): number {
  return splitKeywords(keys).length
}

/** How many shared words a 肯定 / 否定 / 拒绝 branch answers to; null until the library has loaded, or for other branches. */
function systemCount(b: FlowBranch): number | null {
  const category = categoryOf(b)
  if (!systemLibrary.value || !category) return null
  return systemLibrary.value[category].length
}

function syncLiveNodeRecordFlag(nodeId: number, recorded: boolean) {
  for (const flowList of [aiStore.flows[10], aiStore.flows[20]]) {
    for (const f of flowList) {
      const live = f.nodes.find(n => n.id === nodeId)
      if (live) {
        live.isRecord = recorded ? 1 : 0
        return
      }
    }
  }
}

function playNodeAudio() {
  if (!draft.value) return
  const sid = aiStore.activeWorkspaceScriptId || 1
  nodePreviewUrl.value = botApi.scriptAudioUrl(sid, `flow_${draft.value.id}`)
}

function onNodeAudioError() {
  if (draft.value) {
    draft.value.isRecord = 0
    syncLiveNodeRecordFlag(draft.value.id, false)
  }
  nodePreviewUrl.value = ''
  ElMessage.warning('暂无音频文件，请点击「TTS 合成」或前往「录音与合成」页录制')
}

async function synthNodeAudio() {
  if (!draft.value || !draft.value.aiword?.trim()) {
    ElMessage.warning('请先填写节点话术文本')
    return
  }
  const targetNodeId = draft.value.id
  const sid = aiStore.activeWorkspaceScriptId || 1
  const text = draft.value.aiword
  nodeAudioBusy.value = true
  try {
    const selected = aiStore.scriptSettings.selectedVoice || ''
    const cloneVoices = await botApi.listAvailableCloneVoices().catch(() => [])
    const matchedClone = findMatchingCloneVoice(selected, cloneVoices)
    await botApi.synthesizeScriptAudio(sid, `flow_${targetNodeId}`, {
      text,
      voiceCode: matchedClone ? matchedClone.voiceCode : resolveTtsVoiceCode(selected),
      voiceProfileId: matchedClone?.id,
      mode: matchedClone ? 'clone' : 'tts'
    })
    syncLiveNodeRecordFlag(targetNodeId, true)
    if (draft.value?.id === targetNodeId) {
      draft.value.isRecord = 1
      nodePreviewUrl.value = botApi.scriptAudioUrl(sid, `flow_${targetNodeId}`)
    }
    ElMessage.success('已合成节点语音并开始试听')
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    nodeAudioBusy.value = false
  }
}

async function deleteNodeAudio() {
  if (!draft.value) return
  const targetNodeId = draft.value.id
  const sid = aiStore.activeWorkspaceScriptId || 1
  nodeAudioBusy.value = true
  try {
    await botApi.deleteScriptAudio(sid, `flow_${targetNodeId}`)
    syncLiveNodeRecordFlag(targetNodeId, false)
    if (draft.value?.id === targetNodeId) {
      draft.value.isRecord = 0
      nodePreviewUrl.value = ''
    }
    ElMessage.success('已删除节点音频，可重新录音或合成')
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    nodeAudioBusy.value = false
  }
}

function addExtraWord() {
  if (!draft.value) return
  draft.value.extraWords = draft.value.extraWords || []
  draft.value.extraWords.push('')
}

function removeExtraWord(idx: number) {
  if (!draft.value?.extraWords) return
  draft.value.extraWords.splice(idx, 1)
}

function openBranchEdit(b: FlowBranch) {
  isNewBranch.value = false
  editingBranch.value = { ...b }
}

function addCustomBranch() {
  if (!draft.value) return
  const existing = draft.value.branches || []
  const maxId = existing.reduce((m, b) => Math.max(m, b.id), 0)
  const nb: FlowBranch = {
    id: Math.max(maxId + 1, Date.now() % 1000000),
    title: `自定义意图${existing.length + 1}`,
    sysName: null,
    attr: '默认',
    checked: true,
    custom: true,
    keys: '咨询详情,发资料',
    ask: '',
    score: 0,
    targetNodeId: null
  }
  isNewBranch.value = true
  editingBranch.value = nb
}

function removeBranch(branchId: number) {
  if (!draft.value?.branches) return
  draft.value.branches = draft.value.branches.filter(b => b.id !== branchId)
}

function handleSaveBranch(updated: FlowBranch) {
  if (!draft.value) return
  draft.value.branches = draft.value.branches || []
  const idx = draft.value.branches.findIndex(b => b.id === updated.id)
  if (idx !== -1) {
    draft.value.branches[idx] = updated
  } else {
    draft.value.branches.push(updated)
  }
  isNewBranch.value = false
  editingBranch.value = null
  ElMessage.success(`分支「${updated.title}」已更新`)
}

function handleDelete() {
  if (!draft.value) return
  emit('delete', draft.value.id)
}

function handleConfirm() {
  if (!draft.value) return
  if (!draft.value.name.trim()) {
    ElMessage.warning('请填写节点名称')
    return
  }
  draft.value.name = draft.value.name.trim()
  if (Array.isArray(draft.value.extraWords)) {
    draft.value.extraWords = draft.value.extraWords
      .map(w => w.trim())
      .filter(w => Boolean(w) && !w.startsWith('轮播备用话术 #'))
  }
  if (draft.value.nodeType === 301 && draft.value.jumpType === 'specified') {
    if (!draft.value.jumpTargetFlowId) {
      ElMessage.warning('请选择要跳转的目标流程')
      return
    }
    const tf = props.mainFlows.find(f => f.id === draft.value?.jumpTargetFlowId)
    draft.value.jumpTargetFlowName = tf ? tf.name : '指定流程'
  }
  emit('save', draft.value)
}
</script>

<style scoped>
.drawer-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.drawer-title-text {
  font-size: 15px;
  font-weight: 700;
  color: var(--app-text);
}
.drawer-form-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.extra-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.extra-row {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}
.grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}
.field-item {
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.field-label {
  font-size: 12px;
  font-weight: 500;
  color: var(--app-text-secondary);
}
.req {
  color: var(--app-danger);
  margin-right: 3px;
}
.section-box {
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  border-radius: 10px;
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 13px;
  font-weight: 600;
}
.head-with-tip,
.switch-inline {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.audio-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.extra-hint {
  font-size: 12px;
  color: var(--app-text-secondary);
}
.branch-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
}
.branch-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  padding: 4px 8px;
  border-radius: 6px;
  border: 1px solid var(--app-border);
  background: var(--app-surface);
}
.kw-badge {
  font-size: 11px;
  padding: 0 5px;
  border-radius: 999px;
  background: var(--app-surface-hover);
  color: var(--app-text-muted);
  margin-left: 4px;
}
.kw-badge.system {
  background: var(--app-primary-soft);
  color: var(--app-primary);
}
.kw-badge.system.detached {
  background: var(--app-surface-hover);
  color: var(--app-text-muted);
}
.kw-badge + .kw-badge {
  margin-left: 2px;
}
.system-note {
  width: 100%;
}
.custom-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  font-weight: 600;
  color: var(--app-text-secondary);
}
.branch-ops {
  display: inline-flex;
  align-items: center;
}
.inline-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}
.row-label,
.unit-text {
  font-size: 12px;
  color: var(--app-text-secondary);
}
.setting-line {
  display: flex;
  align-items: center;
  gap: 10px;
}
.chk-fixed {
  min-width: 112px;
}
.break-pct-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding-left: 122px;
  font-size: 12px;
  color: var(--app-text-secondary);
}
.drawer-footer-bar {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.right-btns {
  display: flex;
  gap: 8px;
}
@media (max-width: 767px) {
  .grid-2,
  .branch-grid {
    grid-template-columns: 1fr;
  }
  .break-pct-line {
    padding-left: 0;
  }
}
</style>
