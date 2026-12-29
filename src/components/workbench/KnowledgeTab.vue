<template>
  <div class="kb-split">
    <!-- 左侧知识分组 -->
    <aside class="app-card kb-group-box">
      <el-button type="primary" plain size="small" class="kb-btn" @click="addGroup">+ 新建知识分组</el-button>
      <button
        type="button"
        class="grp-btn"
        :class="{ active: activeGroupId === 'all' }"
        @click="activeGroupId = 'all'"
      >
        <span>全部分组</span>
        <span class="tabular">{{ aiStore.kbItems.length }}</span>
      </button>
      <button
        v-for="g in aiStore.kbGroups"
        :key="g.id"
        type="button"
        class="grp-btn"
        :class="{ active: activeGroupId === g.id }"
        @click="activeGroupId = g.id"
      >
        <span>{{ g.name }}</span>
        <span class="tabular">{{ countByGroup(g.id) }}</span>
      </button>
    </aside>

    <!-- 右侧知识库表 -->
    <div class="kb-main">
      <div class="kb-toolbar">
        <div class="kb-search-group">
          <el-input v-model="search" placeholder="搜索标准问题或关键词..." clearable class="kb-search" />
          <InfoTip text="匹配顺序遵循：关键字优先级 > 知识节点高优；支持单句回答、多句轮播录音及切入多轮会话。" />
        </div>
        <el-button type="primary" size="small" class="kb-btn" @click="addKbItem">+ 新建问题</el-button>
      </div>

      <div class="app-card">
        <el-table :data="filteredItems" stripe style="width: 100%">
          <el-table-column label="标准问题" min-width="180">
            <template #default="{ row }">
              <div class="kb-title-cell">
                <strong>{{ row.title }}</strong>
                <div class="kb-tags">
                  <el-tag v-if="row.highPriority" type="warning" size="small">高优</el-tag>
                  <el-tag v-if="row.multiTurn" type="primary" size="small">多轮</el-tag>
                  <el-tag v-if="!row.isRecord" type="danger" size="small">待录</el-tag>
                </div>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="类型" width="104">
            <template #default="{ row }">
              <el-tag :type="row.type === '业务问题' ? 'success' : 'info'" size="small">{{ row.type }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="keys" label="关键词" min-width="170" show-overflow-tooltip />
          <el-table-column label="流转策略" width="136">
            <template #default="{ row }">{{ jumpLabel(row) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="230" fixed="right">
            <template #default="{ row }">
              <div class="kb-row-ops">
                <el-button size="small" type="primary" plain @click="openEdit(row)">编辑</el-button>
                <el-button size="small" @click="toggleHigh(row)">{{ row.highPriority ? '取消高优' : '高优' }}</el-button>
                <el-button size="small" type="danger" plain @click="removeItem(row)">删除</el-button>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <!-- 双 Tab 知识节点抽屉 -->
    <el-drawer
      :model-value="draft !== null"
      title="编辑知识节点"
      :size="appStore.isMobile ? '100%' : '540px'"
      destroy-on-close
      @close="draft = null"
    >
      <template v-if="draft">
        <el-tabs v-model="drawerTab">
          <el-tab-pane label="基础信息" name="base">
            <el-form label-position="top">
              <div class="grid-2">
                <el-form-item label="标题" required>
                  <el-input v-model="draft.title" />
                </el-form-item>
                <el-form-item label="问题类型">
                  <el-select v-model="draft.type" style="width: 100%">
                    <el-option label="业务问题" value="业务问题" />
                    <el-option label="一般问题" value="一般问题" />
                  </el-select>
                </el-form-item>
                <el-form-item label="所属分组" class="span-2">
                  <el-select v-model="draft.groupId" style="width: 100%" @change="syncGroupName">
                    <el-option v-for="g in aiStore.kbGroups" :key="g.id" :label="g.name" :value="g.id" />
                  </el-select>
                </el-form-item>
              </div>
              <el-form-item label="关键词（英文逗号分隔，支持正则）" required>
                <el-input v-model="draft.keys" type="textarea" :rows="2" />
              </el-form-item>
              <el-form-item label="客户问法（回车分隔，上限 5000 字）">
                <el-input v-model="draft.ask" type="textarea" :rows="3" maxlength="5000" show-word-limit />
              </el-form-item>
              <div class="grid-2">
                <el-form-item label="回答方式">
                  <el-select v-model="draft.answerType" style="width: 100%" @change="onAnswerTypeChange">
                    <el-option label="单句回答" value="single" />
                    <el-option label="进入多轮会话" value="multi" />
                  </el-select>
                </el-form-item>
                <el-form-item label="命中后跳转到">
                  <el-select v-model="draft.jumpType" style="width: 100%" :disabled="draft.answerType === 'multi'">
                    <el-option label="等待用户应答" value="wait" />
                    <el-option label="下一主动流程" value="next" />
                    <el-option label="指定主动流程" value="specified" />
                    <el-option label="转人工" value="transfer" />
                    <el-option label="挂机" value="hangup" />
                  </el-select>
                </el-form-item>
                <el-form-item v-if="draft.answerType === 'multi'" label="目标多轮流程" required class="span-2">
                  <el-select v-model="draft.multiFlowId" style="width: 100%" :placeholder="multiPlaceholder">
                    <el-option v-for="f in multiFlows" :key="f.id" :label="f.name" :value="f.id" />
                  </el-select>
                </el-form-item>
                <el-form-item
                  v-if="draft.answerType !== 'multi' && draft.jumpType === 'specified'"
                  label="目标主动流程"
                  required
                  class="span-2"
                >
                  <el-select v-model="draft.jumpTarget" style="width: 100%">
                    <el-option v-for="f in mainFlows" :key="f.id" :label="f.name" :value="String(f.id)" />
                  </el-select>
                </el-form-item>
              </div>
              <div class="kb-flags">
                <el-checkbox v-model="draft.ignoreSilence">忽略无声</el-checkbox>
                <el-checkbox v-model="draft.followMain">跟随主流程播放</el-checkbox>
                <el-checkbox v-model="draft.joinBlack">命中后加入黑名单</el-checkbox>
                <div class="setting-line">
                  <el-checkbox v-model="draft.setGrade" class="chk-fixed" @change="onSetGradeChange">设置客户等级</el-checkbox>
                  <el-select v-model="draft.grade" :disabled="!draft.setGrade" style="flex: 1; min-width: 0">
                    <el-option v-for="g in GRADES" :key="g" :label="g" :value="g" />
                  </el-select>
                </div>
              </div>
            </el-form>
          </el-tab-pane>

          <el-tab-pane :label="`回答语音 (${draft.voices.length})`" name="voice">
            <div class="voice-list">
              <div v-for="(v, idx) in draft.voices" :key="idx" class="voice-card">
                <div class="voice-head">
                  <strong>轮播语音 #{{ idx + 1 }}</strong>
                  <el-tag :type="v.recorded ? 'success' : 'danger'" size="small">
                    {{ v.recorded ? '已录音' : '待录音' }}
                  </el-tag>
                </div>
                <el-input v-model="v.text" type="textarea" :rows="3" maxlength="200" show-word-limit />
                <div class="voice-ops">
                  <el-tag type="info" size="small">请在「录音与合成」页签上传或合成真实音频</el-tag>
                  <el-button
                    v-if="draft.voices.length > 1"
                    size="small"
                    type="danger"
                    plain
                    @click="draft.voices.splice(idx, 1)"
                  >
                    删除
                  </el-button>
                </div>
              </div>
              <el-button type="primary" plain size="small" class="kb-btn" @click="addVoice">+ 添加轮播回答语音</el-button>
            </div>
          </el-tab-pane>
        </el-tabs>
      </template>

      <template #footer>
        <el-button class="kb-btn kb-drawer-btn" @click="draft = null">取消</el-button>
        <el-button type="primary" class="kb-btn kb-drawer-btn" @click="saveDraft">确认</el-button>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAiCallStore } from '@/stores/aicall'
import { useAppStore } from '@/stores/app'
import { GRADES } from '@/data/seed'
import InfoTip from '@/components/InfoTip.vue'
import type { KnowledgeItem } from '@/types/domain'

const props = defineProps<{ scriptId: number }>()
const aiStore = useAiCallStore()
const appStore = useAppStore()

const activeGroupId = ref<'all' | number>('all')
const search = ref('')
const draft = ref<KnowledgeItem | null>(null)
const isNewDraft = ref(false)
const drawerTab = ref<'base' | 'voice'>('base')

const mainFlows = computed(() => aiStore.flows[10] || [])
const multiFlows = computed(() => aiStore.flows[20] || [])
const multiPlaceholder = computed(() =>
  multiFlows.value.length ? '请选择目标多轮流程' : '请先在多轮会话页签新建流程'
)

function countByGroup(gid: number): number {
  return aiStore.kbItems.filter(k => k.groupId === gid).length
}

const filteredItems = computed(() =>
  aiStore.kbItems.filter(item => {
    if (activeGroupId.value !== 'all' && item.groupId !== activeGroupId.value) return false
    if (search.value && !(item.title + item.keys).includes(search.value.trim())) return false
    return true
  })
)

function jumpLabel(k: KnowledgeItem): string {
  if (k.answerType === 'multi') {
    const f = multiFlows.value.find(m => m.id === k.multiFlowId)
    return f ? `多轮:${f.name}` : '多轮会话'
  }
  if (k.jumpType === 'transfer') return `转人工(${k.transferExt || '默认'})`
  if (k.jumpType === 'hangup') return '挂机'
  if (k.jumpType === 'specified') {
    const f = mainFlows.value.find(m => String(m.id) === k.jumpTarget || m.name === k.jumpTarget)
    return `跳转:${f ? f.name : k.jumpTarget || '未指定'}`
  }
  if (k.jumpType === 'next') return '下一主动流程'
  return '等待应答'
}

async function addGroup() {
  try {
    const { value } = await ElMessageBox.prompt('请输入知识分组名称', '新建知识分组', {
      confirmButtonText: '确定',
      cancelButtonText: '取消',
      inputPattern: /\S/,
      inputErrorMessage: '分组名称不能为空'
    })
    const name = value.trim()
    if (!name) {
      ElMessage.warning('分组名称不能为空')
      return
    }
    if (aiStore.kbGroups.some(g => g.name === name)) {
      ElMessage.warning('该知识分组已存在')
      return
    }
    const id = aiStore.kbGroups.reduce((m, g) => Math.max(m, g.id), 0) + 1
    aiStore.kbGroups.push({ id, name, count: 0 })
    aiStore.markScriptNeedsReload(props.scriptId)
    ElMessage.success('已新建知识分组')
  } catch {
    /* 用户取消 */
  }
}

function nowLabel(): string {
  const d = new Date()
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

function addKbItem() {
  const maxId = aiStore.kbItems.reduce((m, k) => Math.max(m, k.id), 5010)
  const groupId =
    activeGroupId.value !== 'all' ? activeGroupId.value : (aiStore.kbGroups[0]?.id ?? 1)
  const item: KnowledgeItem = {
    id: maxId + 1,
    groupId,
    groupName: aiStore.kbGroups.find(g => g.id === groupId)?.name || '业务核心问题',
    title: '',
    type: '业务问题',
    tag: '业务咨询',
    highPriority: false,
    isRecord: 0,
    multiTurn: false,
    keys: '',
    ask: '',
    answerType: 'single',
    jumpType: 'wait',
    ignoreSilence: false,
    followMain: false,
    setGrade: false,
    grade: GRADES[2] || 'C类(很少)',
    sendSms: false,
    joinBlack: false,
    continuousPlayNum: 1,
    voices: [{ text: '请输入标准回答语音文本。', desc: '', recorded: false }],
    updatedAt: nowLabel()
  }
  isNewDraft.value = true
  draft.value = item
  drawerTab.value = 'base'
}

function openEdit(item: KnowledgeItem) {
  isNewDraft.value = false
  const copy: KnowledgeItem = JSON.parse(JSON.stringify(item))
  if (copy.jumpType === 'specified' && copy.answerType !== 'multi') {
    // 历史数据可能以流程名或节点 ID 存储，统一归一化为流程 ID 字符串以便下拉回显
    const byName = mainFlows.value.find(f => f.name === copy.jumpTarget)
    if (byName) {
      copy.jumpTarget = String(byName.id)
    } else {
      const hit = mainFlows.value.find(
        f => String(f.id) === copy.jumpTarget || f.nodes.some(n => String(n.id) === copy.jumpTarget)
      )
      copy.jumpTarget = hit ? String(hit.id) : copy.jumpTarget || ''
    }
  }
  draft.value = copy
  drawerTab.value = 'base'
}

function syncGroupName() {
  if (!draft.value) return
  draft.value.groupName =
    aiStore.kbGroups.find(g => g.id === draft.value!.groupId)?.name || '业务核心问题'
}

function onAnswerTypeChange(val: 'single' | 'multi') {
  if (!draft.value) return
  if (val === 'multi') draft.value.jumpType = 'wait'
}

function onSetGradeChange(val: boolean | string | number) {
  if (!draft.value) return
  if (val && !draft.value.grade) draft.value.grade = GRADES[2] || 'C类(很少)'
}

function toggleHigh(item: KnowledgeItem) {
  item.highPriority = !item.highPriority
  aiStore.markScriptNeedsReload(props.scriptId)
}

async function removeItem(item: KnowledgeItem) {
  try {
    await ElMessageBox.confirm(`确定删除知识节点「${item.title}」？`, '删除知识节点', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }
  aiStore.kbItems = aiStore.kbItems.filter(k => k.id !== item.id)
  if (draft.value?.id === item.id) draft.value = null
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success('知识节点已删除')
}

function addVoice() {
  draft.value?.voices.push({ text: '新增轮播回答语音内容', desc: '', recorded: false })
}

function saveDraft() {
  if (!draft.value) return
  const d = draft.value
  const warn = (msg: string) => {
    ElMessage.warning(msg)
    drawerTab.value = 'base'
  }
  if (!d.title.trim()) return warn('请填写标准问题标题')
  if (!d.keys.trim()) return warn('请填写至少一个关键词')
  if (d.answerType === 'multi' && !d.multiFlowId) return warn('请选择目标多轮流程')
  if (d.answerType === 'single' && d.jumpType === 'specified' && !(d.jumpTarget || '').trim()) {
    return warn('请选择目标主动流程')
  }

  d.title = d.title.trim()
  d.keys = d.keys.trim()
  d.multiTurn = d.answerType === 'multi'
  if (d.answerType === 'single') {
    d.multiFlowId = undefined
  } else {
    d.jumpType = 'wait'
  }
  if (d.jumpType !== 'specified') d.jumpTarget = ''
  d.groupName = aiStore.kbGroups.find(g => g.id === d.groupId)?.name || '业务核心问题'
  d.updatedAt = nowLabel()
  // 保持真实录音状态（由「录音与合成」页签以磁盘文件为准同步），新条目默认未录音
  if (isNewDraft.value) {
    d.isRecord = 0
  }
  const idx = aiStore.kbItems.findIndex(k => k.id === d.id)
  if (idx !== -1) {
    aiStore.kbItems[idx] = d
  } else {
    aiStore.kbItems.unshift(d)
  }
  isNewDraft.value = false
  draft.value = null
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success('知识节点已保存')
}
</script>

<style scoped>
.kb-split {
  display: grid;
  grid-template-columns: 210px minmax(0, 1fr);
  gap: 16px;
  padding: 16px;
  align-items: start;
}
.kb-group-box {
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.kb-group-box :deep(.kb-btn) {
  width: 100%;
  margin-left: 0;
}
.grp-btn {
  width: 100%;
  border: none;
  background: transparent;
  padding: 8px 10px;
  border-radius: 6px;
  display: flex;
  justify-content: space-between;
  font-size: 13px;
  color: var(--app-text-secondary);
  cursor: pointer;
}
.grp-btn:hover { background: var(--app-surface-hover); color: var(--app-text); }
.grp-btn.active { background: var(--app-primary-soft); color: var(--app-primary); font-weight: 600; }
.kb-main {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}
.kb-toolbar {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}
.kb-search-group {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex: 1;
}
.kb-search {
  width: 240px;
  max-width: 100%;
}
.kb-title-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.kb-tags {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
}
.kb-row-ops {
  display: flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}
.kb-row-ops :deep(.el-button + .el-button) {
  margin-left: 0;
}
.grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}
.grid-2 > .span-2 {
  grid-column: 1 / -1;
}
.kb-flags {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
  padding: 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
}
.kb-flags > .setting-line {
  grid-column: 1 / -1;
}
.setting-line {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}
.chk-fixed {
  flex-shrink: 0;
  margin-right: 0;
}
.voice-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.voice-list > .kb-btn {
  align-self: flex-start;
}
.voice-card {
  padding: 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.voice-head,
.voice-ops {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}
.voice-ops { justify-content: flex-start; }
@media (max-width: 900px) {
  .kb-split { grid-template-columns: 1fr; padding: 12px; }
  .grid-2 { grid-template-columns: 1fr; }
}
@media (max-width: 767px) {
  .kb-toolbar { flex-direction: column; align-items: stretch; }
  .kb-search-group { width: 100%; flex-wrap: wrap; }
  .kb-search { width: 100%; }
  .grp-btn,
  .kb-group-box :deep(.kb-btn),
  .kb-toolbar :deep(.kb-btn),
  .voice-list :deep(.kb-btn) {
    min-height: 40px;
    box-sizing: border-box;
  }
  :global(.kb-drawer-btn) {
    min-height: 40px;
    min-width: 84px;
  }
  .kb-flags { grid-template-columns: 1fr; }
  .el-drawer__body :deep(.el-form-item),
  .el-form-item,
  .el-select,
  .el-input {
    max-width: 100%;
  }
  .setting-line {
    flex-wrap: wrap;
  }
  .setting-line .el-select {
    flex: 1 1 100%;
  }
}
</style>
