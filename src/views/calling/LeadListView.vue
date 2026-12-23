<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">名单数据</h1>
        <InfoTip text="集中管理外呼名单批次，支持逗号/换行粘贴导入，导入时自动执行同任务去重与通话黑名单前置拦截。" />
      </div>
      <div class="header-ops">
        <el-button class="mob-touch" @click="loadData">刷新</el-button>
        <el-button class="mob-touch" type="primary" @click="openImport">+ 导入名单批次</el-button>
      </div>
    </div>

    <!-- 批次概览 -->
    <div v-if="batches.length" class="batch-strip">
      <div v-for="b in batches" :key="`${b.batchNo}-${b.taskId}`" class="app-card batch-card">
        <div class="batch-top">
          <strong class="truncate">{{ b.batchNo }}</strong>
          <el-tag size="small" type="info">{{ b.taskName }}</el-tag>
        </div>
        <div class="batch-stats tabular">
          <span>总数 {{ b.total }}</span>
          <span style="color: var(--app-primary)">待呼 {{ b.pending }}</span>
          <span v-if="(b.retrying ?? 0) > 0" style="color: var(--el-color-warning)">待重呼 {{ b.retrying }}</span>
          <span style="color: var(--app-success)">已完成 {{ b.done }}</span>
          <span style="color: var(--el-color-danger)">黑名单拦截 {{ b.blocked }}</span>
        </div>
        <div v-if="!b.taskId && b.pending > 0" class="batch-actions">
          <el-button class="mob-touch" size="small" plain @click="openBindBatch(b)">绑定任务</el-button>
          <el-button class="mob-touch" size="small" type="primary" plain @click="openQuickTaskFromBatch(b)">一键建任务</el-button>
        </div>
      </div>
    </div>

    <!-- 筛选与明细 -->
    <div class="app-card list-card" v-loading="loading">
      <div class="filter-bar">
        <el-input v-model="filters.q" placeholder="搜索号码、客户姓名或批次..." clearable style="max-width: 240px" @keyup.enter="loadData" />
        <el-select v-model="filters.taskId" clearable placeholder="全部任务" style="width: 200px" @change="loadData">
          <el-option v-for="t in tasks" :key="t.id" :label="t.name" :value="t.id" />
        </el-select>
        <el-select v-model="filters.status" clearable placeholder="全部状态" style="width: 140px" @change="loadData">
          <el-option value="pending" label="待呼叫" />
          <el-option value="calling" label="呼叫中" />
          <el-option value="done" label="已完成" />
          <el-option value="blocked_blacklist" label="黑名单拦截" />
        </el-select>
        <el-button class="mob-touch" @click="loadData">查询</el-button>
      </div>

      <el-table v-if="!appStore.isMobile" :data="leads" stripe style="width: 100%" empty-text="暂无名单数据，点击右上角导入">
        <el-table-column prop="phone" label="客户号码" width="140" class-name="tabular" />
        <el-table-column prop="customerName" label="客户姓名" width="120" />
        <el-table-column prop="batchNo" label="所属批次" min-width="150" show-overflow-tooltip />
        <el-table-column prop="taskName" label="绑定任务" min-width="180" show-overflow-tooltip />
        <el-table-column label="状态" width="170">
          <template #default="{ row }">
            <div class="status-cell">
              <el-tag size="small" :type="statusMeta(row).type">{{ statusMeta(row).label }}</el-tag>
              <div v-if="row.status === 'pending' && row.nextRetryAt" class="retry-hint tabular">下次 {{ formatRetryTime(row.nextRetryAt) }}</div>
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="createdAt" label="导入时间" width="150" class-name="tabular" />
        <el-table-column label="操作" width="80" align="center">
          <template #default="{ row }">
            <el-button link type="danger" size="small" :disabled="row.status === 'calling'" @click="removeLead(row)">
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list">
        <div v-for="row in leads" :key="row.id" class="mobile-item">
          <div class="m-top">
            <strong class="tabular">{{ row.phone }} · {{ row.customerName }}</strong>
            <el-tag size="small" :type="statusMeta(row).type">{{ statusMeta(row).label }}</el-tag>
          </div>
          <div class="m-sub">{{ row.batchNo }} · {{ row.taskName }}<template v-if="row.status === 'pending' && row.nextRetryAt"> · 下次重呼 {{ formatRetryTime(row.nextRetryAt) }}</template></div>
          <div class="m-foot">
            <span class="tabular">{{ row.createdAt }}</span>
            <el-button class="mob-touch" size="small" type="danger" plain :disabled="row.status === 'calling'" @click="removeLead(row)">删除</el-button>
          </div>
        </div>
        <el-empty v-if="!leads.length" description="暂无名单数据" />
      </div>
    </div>

    <!-- 导入名单弹窗 -->
    <el-dialog v-model="importOpen" title="导入外呼名单批次" width="min(540px, 94vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="绑定外呼任务">
          <el-select v-model="importForm.taskId" clearable placeholder="可选：直接绑定至指定外呼任务" style="width: 100%">
            <el-option v-for="t in tasks" :key="t.id" :label="t.name" :value="t.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="批次名称">
          <el-input v-model="importForm.batchNo" placeholder="留空自动生成批次编号" />
        </el-form-item>
        <el-form-item label="号码明细（每行一条：号码,姓名,备注/公司）" required>
          <div class="file-import-bar">
            <input ref="fileInputRef" type="file" accept=".txt,.csv" style="display: none" @change="onFileSelected" />
            <el-button size="small" class="mob-touch" @click="fileInputRef?.click()">读取本地 CSV / TXT</el-button>
          </div>
          <el-input
            v-model="importForm.rawText"
            type="textarea"
            :rows="6"
            placeholder="13800138201,陈先生,杭州西湖区&#10;13800138202,李女士,南京鼓楼区&#10;13800138203,王经理,苏州工业园区"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="importOpen = false">取消</el-button>
        <el-button type="primary" :loading="importing" @click="submitImport">确认导入并去重</el-button>
      </template>
    </el-dialog>

    <!-- 绑定到已有任务弹窗 -->
    <el-dialog v-model="bindOpen" title="绑定批次到外呼任务" width="min(460px, 94vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="待绑定批次">
          <el-input :model-value="bindForm.batchNo" disabled />
        </el-form-item>
        <el-form-item label="目标外呼任务" required>
          <el-select v-model="bindForm.taskId" placeholder="请选择外呼任务" style="width: 100%">
            <el-option v-for="t in tasks" :key="t.id" :label="`${t.name} (${t.line})`" :value="t.id" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="bindOpen = false">取消</el-button>
        <el-button type="primary" :loading="binding" @click="submitBindBatch">确认绑定</el-button>
      </template>
    </el-dialog>

    <!-- 从未绑定批次一键建任务弹窗 -->
    <el-dialog v-model="quickTaskOpen" title="从批次一键创建外呼任务" width="min(520px, 94vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="任务名称" required>
          <el-input v-model="quickTaskForm.name" placeholder="输入外呼任务名称" />
        </el-form-item>
        <div class="form-grid-2">
          <el-form-item label="关联话术" required>
            <el-select v-model="quickTaskForm.scriptId" placeholder="选择话术" style="width: 100%">
              <el-option v-for="s in scripts" :key="s.id" :label="s.name" :value="s.id" />
            </el-select>
          </el-form-item>
          <el-form-item label="绑定外呼线路">
            <el-select v-model="quickTaskForm.lineId" clearable placeholder="优先匹配归属坐席真实线路" style="width: 100%">
              <el-option
                v-for="l in lines"
                :key="l.id"
                :label="`${l.name}${l.ownerName ? ' · ' + l.ownerName : ''}`"
                :value="l.id"
                :disabled="!l.enabled"
              />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item>
          <el-checkbox v-model="quickTaskForm.autoStart">创建后立即启动外呼</el-checkbox>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="quickTaskOpen = false">取消</el-button>
        <el-button type="primary" :loading="creatingQuickTask" @click="submitQuickTask">创建并绑定批次</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { dialApi, type DialLeadBatch, type DialLeadItem, type DialTaskLineOption, type DialTaskListResponse, type DialTaskView } from '@/api/dial'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'

const appStore = useAppStore()
const loading = ref(false)
const importing = ref(false)
const importOpen = ref(false)
const bindOpen = ref(false)
const binding = ref(false)
const quickTaskOpen = ref(false)
const creatingQuickTask = ref(false)
const fileInputRef = ref<HTMLInputElement | null>(null)
const leads = ref<DialLeadItem[]>([])
const batches = ref<DialLeadBatch[]>([])
const tasks = ref<DialTaskView[]>([])
const scripts = ref<DialTaskListResponse['scripts']>([])
const lines = ref<DialTaskLineOption[]>([])
const recommendedLineId = ref<number | null>(null)

const filters = reactive({
  q: '',
  taskId: undefined as number | undefined,
  status: ''
})

const importForm = reactive({
  taskId: null as number | null,
  batchNo: '',
  rawText: ''
})

const bindForm = reactive({
  batchNo: '',
  taskId: null as number | null
})

const quickTaskForm = reactive({
  batchNo: '',
  name: '',
  scriptId: null as number | null,
  lineId: null as number | null,
  autoStart: false
})

function statusMeta(row: Pick<DialLeadItem, 'status' | 'retryCount' | 'nextRetryAt'>): { label: string; type: 'info' | 'warning' | 'success' | 'danger' } {
  if (row.status === 'calling') return { label: '呼叫中', type: 'warning' }
  if (row.status === 'done') return { label: '已完成', type: 'success' }
  if (row.status === 'blocked_blacklist') return { label: '黑名单拦截', type: 'danger' }
  if ((row.retryCount ?? 0) > 0 || row.nextRetryAt) {
    return { label: `待重呼(第${row.retryCount || 1}次)`, type: 'warning' }
  }
  return { label: '待呼叫', type: 'info' }
}

function formatRetryTime(val?: string): string {
  if (!val) return ''
  return val.length >= 16 ? val.slice(5, 16) : val
}

async function loadData() {
  loading.value = true
  try {
    const [leadRes, taskRes] = await Promise.all([
      dialApi.listLeads({ taskId: filters.taskId, status: filters.status, q: filters.q }),
      dialApi.listTasks()
    ])
    leads.value = leadRes.leads || []
    batches.value = leadRes.batches || []
    tasks.value = taskRes.tasks || []
    scripts.value = taskRes.scripts || []
    lines.value = taskRes.lines || []
    recommendedLineId.value = typeof taskRes.recommendedLineId === 'number' ? taskRes.recommendedLineId : null
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载名单数据失败')
  } finally {
    loading.value = false
  }
}

function openImport() {
  importForm.taskId = tasks.value[0]?.id ?? null
  importForm.batchNo = ''
  importForm.rawText = ''
  importOpen.value = true
}

function onFileSelected(e: Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  if (file.size > 2 * 1024 * 1024) {
    ElMessage.warning('文件不能超过 2MB')
    input.value = ''
    return
  }
  const reader = new FileReader()
  reader.onload = () => {
    const content = typeof reader.result === 'string' ? reader.result : ''
    importForm.rawText = content.replace(/^\uFEFF/, '')
    if (!importForm.batchNo.trim()) {
      importForm.batchNo = file.name.replace(/\.[^.]+$/, '').slice(0, 64)
    }
    ElMessage.success(`已读取文件 ${file.name}`)
  }
  reader.readAsText(file, 'utf-8')
  input.value = ''
}

function openBindBatch(b: DialLeadBatch) {
  bindForm.batchNo = b.batchNo
  bindForm.taskId = tasks.value[0]?.id ?? null
  bindOpen.value = true
}

async function submitBindBatch() {
  if (!bindForm.taskId) {
    ElMessage.warning('请选择目标外呼任务')
    return
  }
  binding.value = true
  try {
    const res = await dialApi.bindBatchToTask({ batchNo: bindForm.batchNo, taskId: bindForm.taskId })
    ElMessage.success(`已绑定 ${res.bound} 条号码（去重跳过 ${res.duplicateSkipped} 条）`)
    bindOpen.value = false
    await loadData()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '绑定失败')
  } finally {
    binding.value = false
  }
}

function openQuickTaskFromBatch(b: DialLeadBatch) {
  quickTaskForm.batchNo = b.batchNo
  quickTaskForm.name = `${b.batchNo} 外呼任务`
  quickTaskForm.scriptId = scripts.value[0]?.id ?? null
  quickTaskForm.lineId = recommendedLineId.value ?? lines.value.find((l) => l.enabled)?.id ?? null
  quickTaskForm.autoStart = false
  quickTaskOpen.value = true
}

async function submitQuickTask() {
  if (!quickTaskForm.name.trim() || !quickTaskForm.scriptId) {
    ElMessage.warning('请填写任务名称并选择话术')
    return
  }
  creatingQuickTask.value = true
  try {
    const res = await dialApi.createTask({
      name: quickTaskForm.name.trim(),
      scriptId: quickTaskForm.scriptId,
      lineId: quickTaskForm.lineId,
      concurrency: 1,
      bindBatchNo: quickTaskForm.batchNo
    })
    if (quickTaskForm.autoStart && res.task?.id) {
      try {
        await dialApi.startTask(res.task.id)
        ElMessage.success(`任务「${res.task.name}」已创建并启动外呼`)
      } catch (startErr: unknown) {
        ElMessage.warning(
          `任务「${res.task.name}」已创建并绑定批次，但自动启动失败：${startErr instanceof Error ? startErr.message : '请手动启动'}`
        )
      }
    } else {
      ElMessage.success(`任务「${res.task?.name || quickTaskForm.name}」已创建并绑定该批次`)
    }
    quickTaskOpen.value = false
    await loadData()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '创建任务失败')
  } finally {
    creatingQuickTask.value = false
  }
}

async function submitImport() {
  if (!importForm.rawText.trim()) {
    ElMessage.warning('请输入待导入号码数据')
    return
  }
  importing.value = true
  try {
    const res = await dialApi.importLeads({
      taskId: importForm.taskId,
      batchNo: importForm.batchNo.trim(),
      rawText: importForm.rawText
    })
    ElMessage.success(
      `批次 ${res.batchNo} 导入完成：有效 ${res.imported} 条，去重 ${res.duplicateSkipped} 条，黑名单拦截 ${res.blacklistBlocked} 条`
    )
    importOpen.value = false
    await loadData()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '导入失败')
  } finally {
    importing.value = false
  }
}

async function removeLead(row: DialLeadItem) {
  try {
    await ElMessageBox.confirm(`确认删除号码 ${row.phone}？`, '删除确认', { type: 'warning' })
    await dialApi.deleteLead(row.id)
    ElMessage.success('已删除号码')
    await loadData()
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '删除失败')
  }
}

onMounted(loadData)
</script>

<style scoped>
.header-ops { display: flex; gap: 8px; flex-wrap: wrap; }
.batch-strip {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));
  gap: 12px;
}
.batch-card {
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.batch-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}
.batch-stats {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--app-text-secondary);
}
.batch-actions { display: flex; gap: 8px; flex-wrap: wrap; padding-top: 2px; }
.status-cell { display: flex; flex-direction: column; align-items: flex-start; gap: 2px; }
.retry-hint { font-size: 11px; color: var(--app-text-secondary); line-height: 1.2; }
.file-import-bar { width: 100%; margin-bottom: 8px; }
.form-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 0 14px; }
@media (max-width: 768px) {
  .form-grid-2 { grid-template-columns: 1fr; }
}
.list-card { padding: 14px; display: flex; flex-direction: column; gap: 12px; }
.filter-bar { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item {
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.m-top, .m-foot { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.m-sub { font-size: 12px; color: var(--app-text-muted); }
@media (max-width: 768px) {
  .mob-touch { min-height: 40px; }
  .filter-bar > * { width: 100% !important; max-width: none !important; }
}
</style>
