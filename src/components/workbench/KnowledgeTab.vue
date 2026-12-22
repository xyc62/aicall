<template>
  <div class="kb-split">
    <!-- 左侧知识分组 -->
    <aside class="app-card kb-group-box">
      <el-button type="primary" plain size="small" @click="addGroup">+ 新建知识分组</el-button>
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
          <el-input v-model="search" placeholder="搜索标准问题或关键词..." clearable style="width: 240px" />
          <InfoTip text="匹配顺序遵循：关键字优先级 > 知识节点高优；支持单句回答、多句轮播录音及切入多轮会话。" />
        </div>
        <el-button type="primary" size="small" @click="addKbItem">+ 新建问题</el-button>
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
          <el-table-column label="操作" width="150" fixed="right">
            <template #default="{ row }">
              <el-button size="small" type="primary" plain @click="openEdit(row)">编辑</el-button>
              <el-button size="small" @click="toggleHigh(row)">{{ row.highPriority ? '取消高优' : '高优' }}</el-button>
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
              </div>
              <el-form-item label="关键词（英文逗号分隔，支持正则）" required>
                <el-input v-model="draft.keys" type="textarea" :rows="2" />
              </el-form-item>
              <el-form-item label="客户问法（回车分隔，上限 5000 字）">
                <el-input v-model="draft.ask" type="textarea" :rows="3" maxlength="5000" show-word-limit />
              </el-form-item>
              <div class="grid-2">
                <el-form-item label="回答方式">
                  <el-select v-model="draft.answerType" style="width: 100%">
                    <el-option label="单句回答" value="single" />
                    <el-option label="进入多轮会话" value="multi" />
                  </el-select>
                </el-form-item>
                <el-form-item label="命中后跳转到">
                  <el-select v-model="draft.jumpType" style="width: 100%">
                    <el-option label="等待用户应答" value="wait" />
                    <el-option label="下一主动流程" value="next" />
                    <el-option label="指定主动流程" value="specified" />
                    <el-option label="转人工" value="transfer" />
                    <el-option label="挂机" value="hangup" />
                  </el-select>
                </el-form-item>
              </div>
              <div class="kb-flags">
                <el-checkbox v-model="draft.ignoreSilence">忽略无声</el-checkbox>
                <el-checkbox v-model="draft.followMain">跟随主流程播放</el-checkbox>
                <el-checkbox v-model="draft.joinBlack">命中后加入黑名单</el-checkbox>
                <el-checkbox v-model="draft.setGrade">设置客户等级</el-checkbox>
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
              <el-button type="primary" plain size="small" @click="addVoice">+ 添加轮播回答语音</el-button>
            </div>
          </el-tab-pane>
        </el-tabs>
      </template>

      <template #footer>
        <el-button @click="draft = null">取消</el-button>
        <el-button type="primary" @click="saveDraft">确认</el-button>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { useAiCallStore } from '@/stores/aicall'
import { useAppStore } from '@/stores/app'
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
  if (k.jumpType === 'transfer') return `转人工(${k.transferExt || '默认'})`
  if (k.jumpType === 'hangup') return '挂机'
  if (k.jumpType === 'specified') return `跳转:${k.jumpTarget || '指定'}`
  if (k.jumpType === 'next') return '下一主动流程'
  return '等待应答'
}

function addGroup() {
  const id = aiStore.kbGroups.length + 1
  aiStore.kbGroups.push({ id, name: `新知识分组 ${id}`, count: 0 })
  ElMessage.success('已新建知识分组')
}

function addKbItem() {
  const maxId = aiStore.kbItems.reduce((m, k) => Math.max(m, k.id), 5010)
  const item: KnowledgeItem = {
    id: maxId + 1,
    groupId: activeGroupId.value === 'all' ? 0 : activeGroupId.value,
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
    grade: 'C类(很少)',
    sendSms: false,
    joinBlack: false,
    continuousPlayNum: 1,
    voices: [{ text: '请输入标准回答语音文本。', desc: '', recorded: false }],
    updatedAt: '2026-12-14 20:45'
  }
  isNewDraft.value = true
  draft.value = item
  drawerTab.value = 'base'
}

function openEdit(item: KnowledgeItem) {
  isNewDraft.value = false
  draft.value = JSON.parse(JSON.stringify(item))
  drawerTab.value = 'base'
}

function toggleHigh(item: KnowledgeItem) {
  item.highPriority = !item.highPriority
  aiStore.markScriptNeedsReload(props.scriptId)
}

function addVoice() {
  draft.value?.voices.push({ text: '新增轮播回答语音内容', desc: '', recorded: false })
}

function saveDraft() {
  if (!draft.value) return
  if (!draft.value.title.trim()) {
    ElMessage.warning('请填写标准问题标题')
    drawerTab.value = 'base'
    return
  }
  if (!draft.value.keys.trim()) {
    ElMessage.warning('请填写至少一个关键词')
    drawerTab.value = 'base'
    return
  }
  draft.value.title = draft.value.title.trim()
  draft.value.keys = draft.value.keys.trim()
  draft.value.multiTurn = draft.value.answerType === 'multi'
  // 保持真实录音状态（由「录音与合成」页签以磁盘文件为准同步），新条目默认未录音
  if (isNewDraft.value) {
    draft.value.isRecord = 0
  }
  const idx = aiStore.kbItems.findIndex(k => k.id === draft.value!.id)
  if (idx !== -1) {
    aiStore.kbItems[idx] = draft.value
  } else {
    aiStore.kbItems.unshift(draft.value)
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
.grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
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
.voice-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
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
</style>
