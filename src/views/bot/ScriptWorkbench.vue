<template>
  <div v-if="script" class="workbench-shell">
    <!-- 顶部工具栏 -->
    <div class="wb-topbar">
      <div class="wb-left">
        <el-button v-if="!embedded" size="small" @click="handleBack">
          <el-icon><ArrowLeft /></el-icon>
          <span>返回</span>
        </el-button>
        <strong class="wb-name">{{ script.name }}</strong>
        <el-tag type="info" size="small" class="tabular">ID {{ script.id }}</el-tag>
        <el-button
          size="small"
          :loading="reloading"
          :type="script.needsReload ? 'warning' : 'default'"
          @click="handleReload"
        >
          <el-icon><Refresh /></el-icon>
          <span>{{ script.needsReload ? '有变更 · 立即重载生效' : '修改后必须重载才能生效' }}</span>
        </el-button>
      </div>

      <div class="wb-right">
        <el-button text circle title="下载导出" :loading="exporting" @click="handleExport">
          <el-icon><Download /></el-icon>
        </el-button>
        <el-button text circle title="发布" :loading="reloading" :disabled="script.status === 'online'" @click="handlePublish">
          <el-icon><Promotion /></el-icon>
        </el-button>
        <el-tag type="primary" size="small" class="desktop-only">{{ script.categoryLabel }}</el-tag>
      </div>
    </div>

    <!-- 9 大功能 Tab -->
    <div class="wb-tabs-strip">
      <button
        v-for="t in tabs"
        :key="t.key"
        type="button"
        class="wb-tab-btn"
        :class="{ active: activeTab === t.key }"
        :disabled="t.disabled"
        :title="t.disabled ? '当前话术未开启跨账户同步' : ''"
        @click="switchTab(t.key)"
      >
        {{ t.label }}
      </button>
    </div>

    <!-- Tab 主内容 -->
    <div class="wb-body" v-loading="aiStore.workspaceLoading">
      <FlowEditor v-if="activeTab === 'flow'" key="flow-10" :script-id="script.id" :flow-type="10" />
      <FlowEditor v-else-if="activeTab === 'multi'" key="flow-20" :script-id="script.id" :flow-type="20" />
      <KnowledgeTab v-else-if="activeTab === 'kb'" :script-id="script.id" />
      <AfterCallTab v-else-if="activeTab === 'aftercall'" :script-id="script.id" />
      <AudioTtsTab v-else-if="activeTab === 'audio'" :script-id="script.id" />
      <SettingsTab v-else-if="activeTab === 'settings'" :script-id="script.id" />
      <LlmSettingsTab v-else-if="activeTab === 'llm'" :script-id="script.id" />
      <TrainTab v-else-if="activeTab === 'train'" :key="script.id" :script-id="script.id" />
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ArrowLeft, Download, Promotion, Refresh } from '@element-plus/icons-vue'
import { useAiCallStore } from '@/stores/aicall'
import FlowEditor from '@/components/flow/FlowEditor.vue'
import KnowledgeTab from '@/components/workbench/KnowledgeTab.vue'
import AfterCallTab from '@/components/workbench/AfterCallTab.vue'
import AudioTtsTab from '@/components/workbench/AudioTtsTab.vue'
import SettingsTab from '@/components/workbench/SettingsTab.vue'
import LlmSettingsTab from '@/components/workbench/LlmSettingsTab.vue'
import TrainTab from '@/components/workbench/TrainTab.vue'
import type { WorkbenchTabKey } from '@/types/domain'

const props = withDefaults(
  defineProps<{
    scriptId: number
    initialTab?: WorkbenchTabKey
    embedded?: boolean
  }>(),
  {
    initialTab: 'flow',
    embedded: false
  }
)

const emit = defineEmits<{
  (e: 'back'): void
  (e: 'tab-change', tab: WorkbenchTabKey): void
}>()

const aiStore = useAiCallStore()
const activeTab = ref<WorkbenchTabKey>(props.initialTab)
const reloading = ref(false)
const exporting = ref(false)

watch(
  () => props.initialTab,
  val => {
    if (val) activeTab.value = val
  }
)

watch(
  () => props.scriptId,
  async id => {
    if (!id) return
    try {
      await aiStore.loadScriptWorkspace(id)
    } catch (e: unknown) {
      ElMessage.error(e instanceof Error ? e.message : '加载话术工作台失败')
    }
  },
  { immediate: true }
)

const script = computed(() => aiStore.getScriptById(props.scriptId))

const tabs: { key: WorkbenchTabKey; label: string; disabled?: boolean }[] = [
  { key: 'flow', label: '主流程' },
  { key: 'kb', label: '知识库' },
  { key: 'multi', label: '多轮会话' },
  { key: 'aftercall', label: '话后处理' },
  { key: 'audio', label: '录音与合成' },
  { key: 'sync', label: '同步', disabled: true },
  { key: 'settings', label: '设置' },
  { key: 'llm', label: '大模型设置' },
  { key: 'train', label: '训练' }
]

function switchTab(key: WorkbenchTabKey) {
  activeTab.value = key
  emit('tab-change', key)
}

async function handleBack() {
  await aiStore.flushPendingSave().catch(() => {})
  emit('back')
}

async function handleReload() {
  if (!script.value || reloading.value) return
  reloading.value = true
  try {
    const res = await aiStore.reloadScript(script.value.id, false)
    if (res.runtimeSynced === false) {
      ElMessage.warning(`话术已编译落库（${res.nodeCount} 节点），但语音执行面暂未连接，请稍后重试重载`)
    } else {
      const warnMsg = res.warnings.length ? `（告警：${res.warnings[0]}）` : ''
      ElMessage.success(`编译重载成功（${res.nodeCount} 节点 / ${res.kbCount} 知识库 · ${res.compiledHash.slice(0, 8)}）${warnMsg}`)
    }
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '编译重载失败')
  } finally {
    reloading.value = false
  }
}

async function handleExport() {
  if (!script.value || exporting.value) return
  exporting.value = true
  try {
    const fileName = await aiStore.exportScript(script.value.id)
    ElMessage.success(`已导出话术包：${fileName}`)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '导出话术失败')
  } finally {
    exporting.value = false
  }
}

async function handlePublish() {
  if (!script.value || reloading.value) return
  reloading.value = true
  try {
    const res = await aiStore.reloadScript(script.value.id, true)
    if (res.runtimeSynced === false) {
      ElMessage.warning(`话术「${script.value.name}」已标记上线，但语音执行面同步失败，请稍后重试重载`)
    } else {
      ElMessage.success(`话术「${script.value.name}」已编译发布上线（${res.compiledHash.slice(0, 8)}）`)
    }
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '发布失败')
  } finally {
    reloading.value = false
  }
}
</script>

<style scoped>
.workbench-shell {
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: var(--app-bg);
}
.wb-topbar {
  background: var(--app-surface);
  border-bottom: 1px solid var(--app-border);
  padding: 10px 16px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-shrink: 0;
}
.wb-left,
.wb-right {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  min-width: 0;
}
.wb-name {
  font-size: 15px;
  font-weight: 700;
  color: var(--app-text);
}
.wb-tabs-strip {
  background: var(--app-surface);
  border-bottom: 1px solid var(--app-border);
  padding: 0 16px;
  display: flex;
  align-items: center;
  gap: 4px;
  overflow-x: auto;
  flex-shrink: 0;
}
.wb-tab-btn {
  border: none;
  background: transparent;
  padding: 10px 14px;
  font-size: 13px;
  font-weight: 500;
  color: var(--app-text-secondary);
  border-bottom: 2px solid transparent;
  cursor: pointer;
  white-space: nowrap;
  transition: all 0.15s;
}
.wb-tab-btn:hover:not(:disabled) {
  color: var(--app-text);
}
.wb-tab-btn.active {
  color: var(--app-primary);
  border-bottom-color: var(--app-primary);
  font-weight: 600;
}
.wb-tab-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}
.wb-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  display: flex;
  flex-direction: column;
}
</style>
