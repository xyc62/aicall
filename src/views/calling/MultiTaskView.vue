<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">多任务呼叫</h1>
        <InfoTip text="按线路并发上限、通话黑名单前置拦截与账号拨打间隔并行调度外呼队列；启动后可在「正在呼叫」实时监看并人工接管。" />
      </div>
      <div class="header-ops">
        <el-tag type="info" effect="plain" class="tabular">
          租户并发 {{ tenantActiveCalls }} / {{ tenantMaxConcurrency }} 路
        </el-tag>
        <el-button class="mob-touch" @click="loadTasks">刷新</el-button>
        <el-button class="mob-touch" type="success" plain @click="router.push('/call/calling')">进入正在呼叫</el-button>
        <el-button class="mob-touch" type="primary" @click="openCreate">+ 新建外呼任务</el-button>
      </div>
    </div>

    <div class="app-card table-card" v-loading="loading">
      <el-table v-if="!appStore.isMobile" :data="tasks" stripe style="width: 100%" empty-text="暂无外呼任务，点击右上角「新建外呼任务」">
        <el-table-column label="任务名称" min-width="210">
          <template #default="{ row }">
            <div style="font-weight: 600">{{ row.name }}</div>
            <div class="tabular sub-code">{{ row.code }}</div>
          </template>
        </el-table-column>
        <el-table-column label="关联话术" min-width="180">
          <template #default="{ row }">
            <el-button link type="primary" @click="openScript(row.scriptId)">{{ row.script }}</el-button>
          </template>
        </el-table-column>
        <el-table-column prop="line" label="绑定线路" width="145" show-overflow-tooltip />
        <el-table-column label="并发 / 在呼" width="105" class-name="tabular">
          <template #default="{ row }">{{ row.concurrency }} 路 · {{ row.activeCalls }}</template>
        </el-table-column>
        <el-table-column label="完成进度" width="110" class-name="tabular">
          <template #default="{ row }">{{ row.done }} / {{ row.total }}</template>
        </el-table-column>
        <el-table-column label="接通 / A-B" width="105" class-name="tabular">
          <template #default="{ row }">
            {{ row.connected }} / <strong style="color: var(--app-success)">{{ row.intentAB }}</strong>
          </template>
        </el-table-column>
        <el-table-column label="状态" min-width="120">
          <template #default="{ row }">
            <div class="status-cell">
              <el-tag :type="row.status === 'running' ? 'success' : 'warning'" size="small">
                {{ row.status === 'running' ? '运行中' : '已暂停' }}
              </el-tag>
              <el-tooltip v-if="row.pauseReason" :content="row.pauseReason" placement="top">
                <el-tag type="danger" size="small" effect="plain" class="pause-tag">异常暂停</el-tag>
              </el-tooltip>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="150" align="center">
          <template #default="{ row }">
            <el-button
              size="small"
              :type="row.status === 'running' ? 'warning' : 'primary'"
              plain
              :loading="togglingId === row.id"
              @click="toggleTask(row)"
            >
              {{ row.status === 'running' ? '暂停' : '启动' }}
            </el-button>
            <el-button size="small" type="danger" link :disabled="row.status === 'running'" @click="removeTask(row)">
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list">
        <div v-for="row in tasks" :key="row.id" class="mobile-item">
          <div class="m-top">
            <strong>{{ row.name }}</strong>
            <el-tag :type="row.status === 'running' ? 'success' : 'warning'" size="small">
              {{ row.status === 'running' ? '运行中' : '已暂停' }}
            </el-tag>
          </div>
          <div class="m-meta">话术：{{ row.script }} · 线路：{{ row.line }}</div>
          <div v-if="row.pauseReason" class="m-pause-err">{{ row.pauseReason }}</div>
          <div class="m-stats tabular">
            <span>并发 {{ row.concurrency }} 路</span>
            <span>进度 {{ row.done }}/{{ row.total }}</span>
            <span>接通 {{ row.connected }}</span>
          </div>
          <div class="m-ops">
            <el-button
              class="mob-touch"
              size="small"
              :type="row.status === 'running' ? 'warning' : 'primary'"
              plain
              :loading="togglingId === row.id"
              @click="toggleTask(row)"
            >
              {{ row.status === 'running' ? '暂停任务' : '启动外呼' }}
            </el-button>
            <el-button class="mob-touch" size="small" type="danger" plain :disabled="row.status === 'running'" @click="removeTask(row)">
              删除
            </el-button>
          </div>
        </div>
        <el-empty v-if="!tasks.length" description="暂无外呼任务，点击右上角新建" />
      </div>
    </div>

    <!-- 新建外呼任务弹窗 -->
    <el-dialog v-model="createOpen" title="新建外呼任务" width="min(560px, 94vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="任务名称" required>
          <el-input v-model="form.name" placeholder="如：华东高三春季第二批外呼" />
        </el-form-item>
        <div class="form-grid-2">
          <el-form-item label="关联话术" required>
            <el-select v-model="form.scriptId" placeholder="选择话术" style="width: 100%">
              <el-option v-for="s in scripts" :key="s.id" :label="s.name" :value="s.id" />
            </el-select>
          </el-form-item>
          <el-form-item label="绑定外呼线路">
            <el-select v-model="form.lineId" clearable placeholder="优先匹配归属坐席真实线路" style="width: 100%" @change="onLineChange">
              <el-option
                v-for="l in lines"
                :key="l.id"
                :label="formatLineLabel(l)"
                :value="l.id"
                :disabled="!l.enabled"
              />
            </el-select>
          </el-form-item>
        </div>
        <div class="form-grid-2">
          <el-form-item :label="selectedLineIsSip ? '任务并发数（真实 SIP 固定 1 路）' : `任务并发数（租户上限 ${tenantMaxConcurrency} 路）`">
            <el-input-number
              v-model="form.concurrency"
              :min="1"
              :max="selectedLineIsSip ? 1 : tenantMaxConcurrency"
              :disabled="selectedLineIsSip"
              style="width: 100%"
            />
          </el-form-item>
          <el-form-item label="允许外呼时段">
            <div class="time-range-row">
              <el-input v-model="form.scheduleStart" placeholder="08:30" />
              <span>-</span>
              <el-input v-model="form.scheduleEnd" placeholder="21:00" />
            </div>
          </el-form-item>
        </div>
        <div class="form-grid-2">
          <el-form-item label="未接通重拨次数">
            <el-input-number v-model="form.maxRetry" :min="0" :max="5" style="width: 100%" />
          </el-form-item>
          <el-form-item label="重拨间隔（分钟）">
            <el-input-number v-model="form.retryIntervalMin" :min="1" :max="1440" :disabled="form.maxRetry === 0" style="width: 100%" />
          </el-form-item>
        </div>
        <el-form-item label="初始待呼名单（可选，每行：号码,姓名,公司）">
          <el-input
            v-model="form.initialLeadsText"
            type="textarea"
            :rows="4"
            placeholder="13800138301,张先生,杭州西湖区&#10;13800138302,王女士,宁波鄞州区"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitCreate">创建任务</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { dialApi, type DialTaskLineOption, type DialTaskListResponse, type DialTaskView } from '@/api/dial'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'

const router = useRouter()
const appStore = useAppStore()
const loading = ref(false)
const saving = ref(false)
const createOpen = ref(false)
const togglingId = ref<number | null>(null)
let pollingInFlight = false

const tasks = ref<DialTaskView[]>([])
const scripts = ref<DialTaskListResponse['scripts']>([])
const lines = ref<DialTaskLineOption[]>([])
const recommendedLineId = ref<number | null>(null)
const tenantMaxConcurrency = ref(50)
const tenantActiveCalls = ref(0)
let pollTimer: ReturnType<typeof setInterval> | null = null

const form = reactive({
  name: '',
  scriptId: null as number | null,
  lineId: null as number | null,
  concurrency: 1,
  scheduleStart: '08:30',
  scheduleEnd: '21:00',
  maxRetry: 1,
  retryIntervalMin: 30,
  initialLeadsText: ''
})

const selectedLine = computed(() => lines.value.find((l) => l.id === form.lineId) || null)
const selectedLineIsSip = computed(() => selectedLine.value?.dialMode === 'sip_rtp')

function formatLineLabel(l: DialTaskLineOption): string {
  const mode = l.dialMode === 'sip_rtp' ? 'SIP实线' : l.dialMode === 'chitu_ws' ? '赤兔实线' : '模拟'
  const owner = l.ownerName ? ` · ${l.ownerName}` : ''
  const reg = l.dialMode === 'sip_rtp' ? (l.registered ? ' · 在线' : ' · 未注册') : ''
  return `${l.name} (${mode}${owner}${reg})`
}

function onLineChange() {
  if (selectedLineIsSip.value) {
    form.concurrency = 1
  }
}

async function loadTasks(silent = false) {
  if (silent && (pollingInFlight || document.hidden)) return
  if (!silent) loading.value = true
  pollingInFlight = true
  try {
    const res = await dialApi.listTasks()
    tasks.value = res.tasks || []
    scripts.value = res.scripts || []
    lines.value = res.lines || []
    recommendedLineId.value = typeof res.recommendedLineId === 'number' ? res.recommendedLineId : null
    if (typeof res.tenantMaxConcurrency === 'number' && res.tenantMaxConcurrency > 0) {
      tenantMaxConcurrency.value = res.tenantMaxConcurrency
    }
    if (typeof res.tenantActiveCalls === 'number' && res.tenantActiveCalls >= 0) {
      tenantActiveCalls.value = res.tenantActiveCalls
    }
  } catch (e: unknown) {
    if (!silent) ElMessage.error(e instanceof Error ? e.message : '加载外呼任务失败')
  } finally {
    loading.value = false
    pollingInFlight = false
  }
}

function openScript(scriptId: number) {
  router.push({ path: '/bot/botview', query: { openWordsId: String(scriptId), tab: 'flow' } })
}

function openCreate() {
  form.name = ''
  form.scriptId = scripts.value[0]?.id ?? null
  form.lineId = recommendedLineId.value ?? lines.value.find((l) => l.enabled)?.id ?? null
  form.concurrency = selectedLineIsSip.value ? 1 : Math.min(2, tenantMaxConcurrency.value)
  form.scheduleStart = '08:30'
  form.scheduleEnd = '21:00'
  form.maxRetry = 1
  form.retryIntervalMin = 30
  form.initialLeadsText = ''
  createOpen.value = true
}

async function submitCreate() {
  if (!form.name.trim() || !form.scriptId) {
    ElMessage.warning('请填写任务名称并选择关联话术')
    return
  }
  saving.value = true
  try {
    await dialApi.createTask({
      name: form.name.trim(),
      scriptId: form.scriptId,
      lineId: form.lineId,
      concurrency: selectedLineIsSip.value ? 1 : form.concurrency,
      scheduleStart: form.scheduleStart.trim() || '08:30',
      scheduleEnd: form.scheduleEnd.trim() || '21:00',
      maxRetry: form.maxRetry,
      retryIntervalMin: form.retryIntervalMin,
      initialLeadsText: form.initialLeadsText
    })
    ElMessage.success('外呼任务已创建并入库')
    createOpen.value = false
    await loadTasks()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '创建任务失败')
  } finally {
    saving.value = false
  }
}

async function toggleTask(t: DialTaskView) {
  if (togglingId.value !== null) return
  togglingId.value = t.id
  try {
    if (t.status === 'running') {
      await dialApi.pauseTask(t.id)
      ElMessage.success(`任务「${t.name}」已暂停`)
    } else {
      await dialApi.startTask(t.id)
      ElMessage.success(`任务「${t.name}」已启动，正在按并发配额调度外呼`)
    }
    await loadTasks(true)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '操作失败')
  } finally {
    togglingId.value = null
  }
}

async function removeTask(t: DialTaskView) {
  try {
    await ElMessageBox.confirm(`确认删除任务「${t.name}」及其关联名单？`, '删除确认', { type: 'warning' })
    await dialApi.deleteTask(t.id)
    ElMessage.success('任务已删除')
    await loadTasks(true)
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '删除失败')
  }
}

onMounted(() => {
  void loadTasks()
  pollTimer = setInterval(() => void loadTasks(true), 4000)
})

onUnmounted(() => {
  if (pollTimer) clearInterval(pollTimer)
})
</script>

<style scoped>
.header-ops { display: flex; gap: 8px; flex-wrap: wrap; }
.table-card { padding: 14px; }
.sub-code { font-size: 12px; color: var(--app-text-muted); }
.form-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 0 14px; }
.status-cell { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.pause-tag { cursor: help; }
.m-pause-err { font-size: 12px; color: var(--el-color-danger); line-height: 1.4; }
.time-range-row { display: flex; align-items: center; gap: 6px; width: 100%; }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item {
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.m-top, .m-ops { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.m-meta, .m-stats { font-size: 12px; color: var(--app-text-secondary); display: flex; gap: 12px; flex-wrap: wrap; }
@media (max-width: 768px) {
  .form-grid-2 { grid-template-columns: 1fr; }
  .mob-touch { min-height: 40px; }
  .m-ops .el-button { flex: 1; }
}
</style>
