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
          <span style="color: var(--app-success)">已完成 {{ b.done }}</span>
          <span style="color: var(--el-color-danger)">黑名单拦截 {{ b.blocked }}</span>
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
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag size="small" :type="statusMeta(row.status).type">{{ statusMeta(row.status).label }}</el-tag>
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
            <el-tag size="small" :type="statusMeta(row.status).type">{{ statusMeta(row.status).label }}</el-tag>
          </div>
          <div class="m-sub">{{ row.batchNo }} · {{ row.taskName }}</div>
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
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { dialApi, type DialLeadBatch, type DialLeadItem, type DialTaskView } from '@/api/dial'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'

const appStore = useAppStore()
const loading = ref(false)
const importing = ref(false)
const importOpen = ref(false)
const leads = ref<DialLeadItem[]>([])
const batches = ref<DialLeadBatch[]>([])
const tasks = ref<DialTaskView[]>([])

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

function statusMeta(st: string): { label: string; type: 'info' | 'warning' | 'success' | 'danger' } {
  if (st === 'calling') return { label: '呼叫中', type: 'warning' }
  if (st === 'done') return { label: '已完成', type: 'success' }
  if (st === 'blocked_blacklist') return { label: '黑名单拦截', type: 'danger' }
  return { label: '待呼叫', type: 'info' }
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
