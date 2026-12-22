<template>
  <!-- 同路由携带 openWordsId 进入全屏话术配置工作台 -->
  <ScriptWorkbench
    v-if="openWordsId && viewMode !== 'split'"
    :script-id="openWordsId"
    :initial-tab="activeWbTab"
    @back="closeWorkbench"
    @tab-change="onWorkbenchTabChange"
  />

  <!-- 列表分栏视图 -->
  <div v-else-if="viewMode === 'split'" class="page-wrap split-page">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">BOT管理</h1>
        <InfoTip text="列表分栏视图适合在多套话术间高频切换对比；点右上角可一键切回卡片网格视图。" />
      </div>
      <div class="header-ops">
        <el-segmented
          v-model="viewMode"
          size="small"
          :options="[
            { label: '卡片', value: 'card' },
            { label: '列表分栏', value: 'split' }
          ]"
          @change="onViewModeChange"
        />
        <el-button size="small" @click="openImportDialog">上传话术</el-button>
        <el-button type="primary" size="small" @click="createScript">+ 新建话术</el-button>
      </div>
    </div>

    <div class="bot-split-grid">
      <div class="app-card split-list-card">
        <div class="split-search">
          <el-input v-model="search" placeholder="搜索话术名称..." clearable />
        </div>
        <div class="split-rows">
          <div
            v-for="s in splitFilteredScripts"
            :key="s.id"
            class="split-row"
            :class="{ active: splitScriptId === s.id }"
            @click="splitScriptId = s.id"
          >
            <div class="split-row-top">
              <strong class="split-row-name">{{ s.name }}</strong>
              <el-tag v-if="s.enabled" type="success" size="small">启用</el-tag>
            </div>
            <div class="split-row-sub tabular">
              <span>ID {{ s.id }} · {{ s.categoryLabel }}</span>
              <span>{{ s.size }}</span>
            </div>
          </div>
        </div>
      </div>

      <div class="app-card split-workbench-wrap">
        <ScriptWorkbench v-if="aiStore.botLoaded && splitScriptId" :script-id="splitScriptId" embedded />
      </div>
    </div>
  </div>

  <!-- 默认卡片网格视图 -->
  <div v-else class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">BOT管理</h1>
        <InfoTip text="双击任意话术卡片（或点“配置话术”）在当前页签打开话术配置工作台；启用中话术默认锁定防误关。" />
      </div>
      <div class="header-ops">
        <el-button @click="openImportDialog">上传话术</el-button>
        <el-button type="primary" @click="createScript">+ 新建话术</el-button>
      </div>
    </div>

    <div class="bot-card-layout">
      <!-- 左侧分组边栏 -->
      <aside class="app-card group-sidebar">
        <el-segmented
          v-model="viewMode"
          size="small"
          block
          :options="[
            { label: '卡片', value: 'card' },
            { label: '列表分栏', value: 'split' }
          ]"
          @change="onViewModeChange"
        />
        <el-button type="primary" plain size="small" @click="createGroup">+ 新建分组</el-button>
        <div class="group-list">
          <button
            type="button"
            class="grp-item"
            :class="{ active: groupId === 'all' }"
            @click="groupId = 'all'"
          >
            <span>全部话术</span>
            <span class="tabular">{{ aiStore.scripts.length }}</span>
          </button>
          <button
            v-for="g in aiStore.botGroups"
            :key="g.id"
            type="button"
            class="grp-item"
            :class="{ active: groupId === g.id }"
            @click="groupId = g.id"
          >
            <span>{{ g.name }}</span>
            <span class="tabular">{{ countByGroup(g.id) }}</span>
          </button>
        </div>
      </aside>

      <!-- 右侧筛选 + 卡片网格 -->
      <div class="bot-main-col">
        <div class="filter-row">
          <el-input v-model="search" placeholder="搜索话术名称..." clearable style="width: 240px" />
          <el-select v-model="industry" clearable placeholder="全部行业" style="width: 160px">
            <el-option v-for="ind in Object.keys(INDUSTRIES)" :key="ind" :label="ind" :value="ind" />
          </el-select>
        </div>

        <div class="cat-pills">
          <el-button
            v-for="c in catTabs"
            :key="c.key"
            size="small"
            :type="category === c.key ? 'primary' : 'default'"
            :plain="category === c.key"
            @click="category = c.key"
          >
            {{ c.label }} ({{ c.count }})
          </el-button>
        </div>

        <!-- 启用中话术快捷条 -->
        <div v-if="enabledScript" class="enabled-banner">
          <div class="enabled-left">
            <el-tag type="success" effect="dark" size="small">启用中</el-tag>
            <strong>{{ enabledScript.name }}</strong>
            <span class="enabled-meta tabular">ID {{ enabledScript.id }} · {{ enabledScript.categoryLabel }}</span>
          </div>
          <el-button size="small" type="primary" @click="openWorkbench(enabledScript.id)">进入话术配置</el-button>
        </div>

        <!-- 话术卡片网格 -->
        <div class="cards-grid">
          <article
            v-for="s in filteredScripts"
            :key="s.id"
            class="app-card bot-card"
            :class="{ enabled: s.enabled }"
            @dblclick="openWorkbench(s.id)"
          >
            <div class="card-accent-bar" />
            <div class="card-body">
              <div class="card-top">
                <div class="card-badges">
                  <el-tag :type="s.category === 'pro' ? 'primary' : 'info'" size="small">{{ s.categoryLabel }}</el-tag>
                  <el-tag :type="s.status === 'online' ? 'success' : 'warning'" size="small">
                    {{ s.status === 'online' ? '已上线' : '草稿' }}
                  </el-tag>
                  <el-tag v-if="s.needsReload" type="warning" effect="plain" size="small">待重载</el-tag>
                </div>
                <div @click.stop>
                  <el-switch
                    :model-value="s.enabled"
                    :disabled="s.enabled"
                    @change="handleEnableSwitch(s)"
                  />
                </div>
              </div>

              <div class="card-title">{{ s.name }}</div>
              <div class="card-desc">{{ s.desc }}</div>

              <div class="card-meta tabular">
                <span>ID：{{ s.id }}</span>
                <span>体积：{{ s.size }}</span>
                <span>行业：{{ s.industry }}/{{ s.subIndustry }}</span>
                <span>更新：{{ s.updatedAt.slice(5) }}</span>
              </div>
            </div>

            <div class="card-foot" @click.stop>
              <el-button size="small" type="primary" plain @click="openWorkbench(s.id)">配置话术</el-button>
              <div class="card-icons">
                <el-button text circle size="small" title="重载生效" @click="reloadItem(s)">
                  <el-icon><Refresh /></el-icon>
                </el-button>
                <el-button text circle size="small" title="下载导出" :loading="exportingId === s.id" @click="exportItem(s)">
                  <el-icon><Download /></el-icon>
                </el-button>
                <el-button text circle size="small" title="发布" @click="publishItem(s)">
                  <el-icon><Promotion /></el-icon>
                </el-button>
                <el-button text circle size="small" type="danger" title="删除" @click="deleteItem(s)">
                  <el-icon><Delete /></el-icon>
                </el-button>
              </div>
            </div>
          </article>
        </div>
      </div>
    </div>
  </div>

  <!-- 上传导入话术包弹窗 -->
  <el-dialog v-model="importVisible" title="上传导入话术包" width="min(540px, 94vw)" destroy-on-close>
    <div class="import-dialog-body">
      <el-upload
        drag
        :auto-upload="false"
        :limit="1"
        :show-file-list="false"
        accept=".json,.bot"
        :on-change="handleImportFileChange"
        :on-exceed="handleImportExceed"
      >
        <el-icon class="import-upload-icon"><UploadFilled /></el-icon>
        <div class="el-upload__text">
          将 <code>.bot.json</code> / <code>.json</code> / <code>.bot</code> 话术包拖到此处，或 <em>点击选择文件</em>
        </div>
        <template #tip>
          <div class="el-upload__tip">
            支持通过本平台导出的完整话术包（含主流程、多轮会话、知识库、话后处理与话术设置），单文件不超过 5MB。
          </div>
        </template>
      </el-upload>

      <div v-if="importError" class="import-alert error">{{ importError }}</div>

      <div v-if="importPreview" class="import-preview-card">
        <div class="import-preview-head">
          <strong>已解析：{{ importFileName }}</strong>
          <el-tag size="small" type="success">校验通过</el-tag>
        </div>
        <div class="import-preview-stats tabular">
          <span>流程：{{ importPreview.flowCount }} 个</span>
          <span>节点：{{ importPreview.nodeCount }} 个</span>
          <span>知识库：{{ importPreview.kbCount }} 条</span>
          <span>话后规则：{{ importPreview.ruleCount }} 条</span>
        </div>
        <div v-if="importPreview.exportedAt" class="import-preview-sub">
          原话术：{{ importPreview.originName }} · 导出时间：{{ importPreview.exportedAt }}
        </div>
      </div>

      <el-form v-if="importPreview" label-position="top" class="import-form">
        <el-form-item label="导入后话术名称" required>
          <el-input v-model="importForm.name" maxlength="128" placeholder="请输入话术名称" />
        </el-form-item>
        <div class="import-grid-2">
          <el-form-item label="目标分组">
            <el-select v-model="importForm.groupId" style="width: 100%">
              <el-option :value="0" label="默认未分组" />
              <el-option v-for="g in aiStore.botGroups" :key="g.id" :label="g.name" :value="g.id" />
            </el-select>
          </el-form-item>
          <el-form-item label="话术类型">
            <el-select v-model="importForm.category" style="width: 100%">
              <el-option value="pro" label="专业版话术" />
              <el-option value="normal" label="普通话术" />
              <el-option value="llm" label="大模型话术" />
            </el-select>
          </el-form-item>
        </div>
      </el-form>
    </div>
    <template #footer>
      <el-button @click="importVisible = false">取消</el-button>
      <el-button type="primary" :disabled="!importPackage" :loading="importing" @click="submitImport">
        确认导入
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox, type UploadFile } from 'element-plus'
import { Delete, Download, Promotion, Refresh, UploadFilled } from '@element-plus/icons-vue'
import { INDUSTRIES } from '@/data/seed'
import { useAiCallStore } from '@/stores/aicall'
import InfoTip from '@/components/InfoTip.vue'
import ScriptWorkbench from './ScriptWorkbench.vue'
import type { ScriptCategory, ScriptItem, WorkbenchTabKey } from '@/types/domain'

const route = useRoute()
const router = useRouter()
const aiStore = useAiCallStore()

const viewMode = ref<'card' | 'split'>(route.query.view === 'split' ? 'split' : 'card')
const groupId = ref<'all' | number>('all')
const category = ref<'all' | ScriptCategory>('all')
const search = ref('')
const industry = ref('')
const splitScriptId = ref<number>(aiStore.scripts[0]?.id || 1)
const exportingId = ref<number | null>(null)

const importVisible = ref(false)
const importing = ref(false)
const importFileName = ref('')
const importError = ref('')
const importPackage = ref<Record<string, unknown> | null>(null)
const importPreview = ref<{
  originName: string
  flowCount: number
  nodeCount: number
  kbCount: number
  ruleCount: number
  exportedAt: string
} | null>(null)
const importForm = reactive({
  name: '',
  groupId: 0,
  category: 'pro' as ScriptCategory
})

onMounted(async () => {
  try {
    await aiStore.fetchBotCatalog()
    if (aiStore.scripts.length && !aiStore.scripts.some(s => s.id === splitScriptId.value)) {
      splitScriptId.value = aiStore.scripts[0].id
    }
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载话术列表失败')
  }
})

const openWordsId = computed<number | null>(() => {
  const raw = route.query.openWordsId
  return raw ? Number(raw) : null
})

const VALID_WB_TABS: WorkbenchTabKey[] = ['flow', 'kb', 'multi', 'aftercall', 'audio', 'settings', 'llm', 'train']

const activeWbTab = computed<WorkbenchTabKey>(() => {
  const raw = route.query.tab as WorkbenchTabKey | undefined
  return raw && VALID_WB_TABS.includes(raw) ? raw : 'flow'
})

watch(
  () => route.query.view,
  v => {
    viewMode.value = v === 'split' ? 'split' : 'card'
  }
)

const enabledScript = computed(() => aiStore.scripts.find(s => s.enabled))

const catTabs = computed(() => [
  { key: 'all' as const, label: '全部话术', count: aiStore.scripts.length },
  { key: 'pro' as const, label: '专业版话术', count: aiStore.scripts.filter(s => s.category === 'pro').length },
  { key: 'normal' as const, label: '普通话术', count: aiStore.scripts.filter(s => s.category === 'normal').length },
  { key: 'llm' as const, label: '大模型话术', count: aiStore.scripts.filter(s => s.category === 'llm').length }
])

const filteredScripts = computed(() =>
  aiStore.scripts.filter(s => {
    if (groupId.value !== 'all' && s.groupId !== groupId.value) return false
    if (category.value !== 'all' && s.category !== category.value) return false
    if (industry.value && s.industry !== industry.value) return false
    if (search.value && !s.name.toLowerCase().includes(search.value.trim().toLowerCase())) return false
    return true
  })
)

const splitFilteredScripts = computed(() =>
  aiStore.scripts.filter(s =>
    !search.value || s.name.toLowerCase().includes(search.value.trim().toLowerCase())
  )
)

function countByGroup(gid: number) {
  return aiStore.scripts.filter(s => s.groupId === gid).length
}

function onViewModeChange(mode: 'card' | 'split') {
  if (mode === 'split') {
    router.replace({ path: '/bot/botview', query: { view: 'split' } })
  } else {
    router.replace({ path: '/bot/botview' })
  }
}

function openWorkbench(scriptId: number) {
  const s = aiStore.getScriptById(scriptId)
  router.push({
    path: '/bot/botview',
    query: { openWordsId: String(scriptId), wordsName: s.name, tab: 'flow' }
  })
}

function closeWorkbench() {
  router.push({ path: '/bot/botview' })
}

function onWorkbenchTabChange(tab: WorkbenchTabKey) {
  router.replace({
    path: '/bot/botview',
    query: { ...route.query, tab }
  })
}

async function createGroup() {
  try {
    const { value } = await ElMessageBox.prompt('请输入新话术分组名称', '新建分组', {
      inputPlaceholder: '如：春季招生外呼',
      inputValidator: v => (v && v.trim().length > 0 ? true : '分组名称不能为空')
    })
    await aiStore.createGroup(value.trim())
    ElMessage.success('已创建新分组并落库')
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '创建分组失败')
  }
}

async function createScript() {
  try {
    const { value } = await ElMessageBox.prompt('请输入新话术名称', '新建话术', {
      inputPlaceholder: '如：春季本科招生-V2',
      inputValidator: v => (v && v.trim().length > 0 ? true : '话术名称不能为空')
    })
    const created = await aiStore.createScript({
      name: value.trim(),
      groupId: groupId.value === 'all' ? aiStore.botGroups[0]?.id || 0 : groupId.value,
      category: category.value === 'all' ? 'pro' : category.value
    })
    splitScriptId.value = created.id
    ElMessage.success(`话术「${created.name}」已新建落库，双击卡片即可配置`)
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '新建话术失败')
  }
}

async function handleEnableSwitch(s: ScriptItem) {
  if (s.enabled) return
  try {
    await aiStore.enableScript(s.id)
    ElMessage.success(`已切换启用话术：「${s.name}」`)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '切换启用失败')
  }
}

async function reloadItem(s: ScriptItem) {
  try {
    const res = await aiStore.reloadScript(s.id, false)
    if (res.runtimeSynced === false) {
      ElMessage.warning(`话术「${s.name}」已编译落库，但语音执行面同步失败`)
    } else {
      const warnSuffix = res.warnings.length ? `（${res.warnings.length} 条图告警）` : ''
      ElMessage.success(`话术「${s.name}」编译重载成功：${res.nodeCount} 节点 / ${res.kbCount} 知识库${warnSuffix}`)
    }
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '编译重载失败')
  }
}

async function publishItem(s: ScriptItem) {
  try {
    const res = await aiStore.reloadScript(s.id, true)
    if (res.runtimeSynced === false) {
      ElMessage.warning(`话术「${s.name}」已发布，但语音执行面暂未同步`)
    } else {
      ElMessage.success(`话术「${s.name}」已发布上线并同步引擎（${res.compiledHash.slice(0, 8)}）`)
    }
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '发布失败')
  }
}

async function exportItem(s: ScriptItem) {
  if (exportingId.value !== null) return
  exportingId.value = s.id
  try {
    const fileName = await aiStore.exportScript(s.id)
    ElMessage.success(`已导出话术包：${fileName}`)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '导出话术失败')
  } finally {
    exportingId.value = null
  }
}

function openImportDialog() {
  importFileName.value = ''
  importError.value = ''
  importPackage.value = null
  importPreview.value = null
  importForm.name = ''
  importForm.groupId = groupId.value === 'all' ? aiStore.botGroups[0]?.id || 0 : groupId.value
  importForm.category = category.value === 'all' ? 'pro' : category.value
  importVisible.value = true
}

function handleImportExceed(files: File[]) {
  const file = files[0]
  if (file) void parseImportFile(file)
}

function handleImportFileChange(uploadFile: UploadFile) {
  if (uploadFile.raw) {
    void parseImportFile(uploadFile.raw)
  }
}

async function parseImportFile(file: File) {
  importError.value = ''
  importPackage.value = null
  importPreview.value = null
  importFileName.value = file.name

  if (file.size > 5 * 1024 * 1024) {
    importError.value = '话术包文件不能超过 5MB'
    return
  }
  try {
    const text = await file.text()
    const parsed = JSON.parse(text) as Record<string, unknown>
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      importError.value = '文件内容必须是 JSON 对象'
      return
    }
    const flowsObj = parsed.flows as Record<string, unknown> | undefined
    const kbItemsArr = Array.isArray(parsed.kbItems) ? parsed.kbItems : []
    const rulesArr = Array.isArray(parsed.afterCallRules) ? parsed.afterCallRules : []
    if ((!flowsObj || typeof flowsObj !== 'object') && kbItemsArr.length === 0) {
      importError.value = '无效的话术包：未找到 flows（流程）或 kbItems（知识库）字段'
      return
    }

    let flowCount = 0
    let nodeCount = 0
    if (flowsObj && typeof flowsObj === 'object') {
      for (const key of ['10', '20']) {
        const list = flowsObj[key]
        if (Array.isArray(list)) {
          flowCount += list.length
          for (const f of list) {
            if (f && typeof f === 'object' && Array.isArray((f as Record<string, unknown>).nodes)) {
              nodeCount += ((f as Record<string, unknown>).nodes as unknown[]).length
            }
          }
        }
      }
    }

    const scriptMeta = (parsed.script && typeof parsed.script === 'object'
      ? parsed.script
      : {}) as Record<string, unknown>
    const originName = String(scriptMeta.name || file.name.replace(/\.(bot\.json|json|bot)$/i, '') || '导入话术').trim()
    const existingNames = new Set(aiStore.scripts.map(s => s.name))
    const suggestedName = existingNames.has(originName) ? `${originName}（导入）` : originName
    const rawCat = String(scriptMeta.category || '')
    const parsedCat: ScriptCategory = rawCat === 'pro' || rawCat === 'normal' || rawCat === 'llm' ? rawCat : 'pro'

    importPackage.value = parsed
    importPreview.value = {
      originName,
      flowCount,
      nodeCount,
      kbCount: kbItemsArr.length,
      ruleCount: rulesArr.length,
      exportedAt: typeof parsed.exportedAt === 'string' ? parsed.exportedAt : ''
    }
    importForm.name = suggestedName
    importForm.category = parsedCat
  } catch {
    importError.value = '无法解析文件，请确认选择的是有效的 .bot.json / .json / .bot 话术包'
  }
}

async function submitImport() {
  if (!importPackage.value) return
  const cleanName = importForm.name.trim()
  if (!cleanName) {
    ElMessage.warning('请输入导入后的话术名称')
    return
  }
  importing.value = true
  try {
    const res = await aiStore.importScript({
      name: cleanName,
      groupId: importForm.groupId,
      category: importForm.category,
      packageData: importPackage.value
    })
    splitScriptId.value = res.script.id
    importVisible.value = false
    ElMessage.success(
      `话术「${res.script.name}」导入成功（${res.importedFlowCount} 流程 / ${res.importedNodeCount} 节点 / ${res.importedKbCount} 知识库）`
    )
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '导入话术失败')
  } finally {
    importing.value = false
  }
}

async function deleteItem(s: ScriptItem) {
  if (s.enabled) {
    ElMessage.warning('启用中话术禁止直接删除')
    return
  }
  try {
    await ElMessageBox.confirm(`确认删除话术「${s.name}」及其全部节点与知识库？`, '删除确认', { type: 'warning' })
    await aiStore.deleteScript(s.id)
    if (splitScriptId.value === s.id) {
      splitScriptId.value = aiStore.scripts[0]?.id || 0
    }
    ElMessage.success(`已删除话术「${s.name}」`)
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '删除失败')
  }
}
</script>

<style scoped>
.header-ops {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.bot-card-layout {
  display: grid;
  grid-template-columns: 216px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}
.group-sidebar {
  padding: 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.group-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.grp-item {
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
.grp-item:hover { background: var(--app-surface-hover); color: var(--app-text); }
.grp-item.active { background: var(--app-primary-soft); color: var(--app-primary); font-weight: 600; }
.bot-main-col {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}
.filter-row,
.cat-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}
.enabled-banner {
  padding: 10px 14px;
  border-radius: 10px;
  background: var(--app-success-soft);
  border: 1px solid rgba(22, 163, 74, 0.28);
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}
.enabled-left {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}
.enabled-meta { color: var(--app-text-secondary); }
.cards-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(290px, 1fr));
  gap: 14px;
}
.bot-card {
  overflow: hidden;
  display: flex;
  flex-direction: column;
  cursor: pointer;
  transition: transform 0.15s, border-color 0.15s, box-shadow 0.15s;
}
.bot-card:hover {
  border-color: var(--app-primary);
  box-shadow: var(--app-shadow-md);
  transform: translateY(-1px);
}
.card-accent-bar {
  height: 4px;
  background: transparent;
}
.bot-card.enabled .card-accent-bar { background: var(--app-success); }
.card-body {
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  flex: 1;
}
.card-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}
.card-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.card-title {
  font-size: 15px;
  font-weight: 700;
  color: var(--app-text);
}
.card-desc {
  font-size: 12px;
  color: var(--app-text-secondary);
  line-height: 1.5;
  min-height: 36px;
}
.card-meta {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px;
  font-size: 12px;
  color: var(--app-text-muted);
  padding-top: 8px;
  border-top: 1px solid var(--app-border);
}
.card-foot {
  padding: 8px 12px;
  border-top: 1px solid var(--app-border);
  background: var(--app-surface-subtle);
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.card-icons {
  display: flex;
  align-items: center;
  gap: 2px;
}

.split-page {
  height: 100%;
  padding: 12px 14px;
}
.bot-split-grid {
  flex: 1;
  min-height: 620px;
  display: grid;
  grid-template-columns: 270px minmax(0, 1fr);
  gap: 14px;
}
.split-list-card {
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.split-search {
  padding: 10px;
  border-bottom: 1px solid var(--app-border);
}
.split-rows {
  flex: 1;
  overflow-y: auto;
}
.split-row {
  padding: 11px 12px;
  border-bottom: 1px solid var(--app-border);
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.split-row:hover { background: var(--app-surface-hover); }
.split-row.active {
  background: var(--app-primary-soft);
  border-left: 3px solid var(--app-primary);
}
.split-row-top,
.split-row-sub {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
}
.split-row-name {
  font-size: 13px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.split-row-sub {
  font-size: 12px;
  color: var(--app-text-muted);
}
.split-workbench-wrap {
  overflow: hidden;
  display: flex;
  flex-direction: column;
}
.import-dialog-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.import-upload-icon {
  font-size: 38px;
  color: var(--app-primary);
  margin-bottom: 6px;
}
.import-alert.error {
  padding: 8px 12px;
  border-radius: 6px;
  background: rgba(239, 68, 68, 0.08);
  border: 1px solid rgba(239, 68, 68, 0.3);
  color: #dc2626;
  font-size: 13px;
}
.import-preview-card {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.import-preview-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 13px;
}
.import-preview-stats {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  font-size: 12px;
  color: var(--app-text-secondary);
}
.import-preview-sub {
  font-size: 12px;
  color: var(--app-text-muted);
}
.import-form {
  margin-top: 4px;
}
.import-grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

@media (max-width: 960px) {
  .bot-card-layout,
  .bot-split-grid {
    grid-template-columns: 1fr;
  }
  .split-page {
    height: auto;
  }
  .split-list-card {
    max-height: 240px;
  }
}
</style>
