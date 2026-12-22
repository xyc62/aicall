<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">SIP / WS 分机线路管理</h1>
        <InfoTip text="支持模拟联调 (sim)、赤兔 WS 实线 (chitu_ws) 与标准 SIP + RTP 实线 (sip_rtp)；配置 SIP 服务器与分机并启用后，语音执行面将自动发起 UDP SIP REGISTER 注册与 60 秒保活。" />
      </div>
      <div class="header-actions">
        <el-select
          v-if="appStore.isSuperAdmin"
          v-model="selectedTenantId"
          clearable
          placeholder="全部企业"
          style="width: 180px"
          @change="loadData"
        >
          <el-option v-for="t in tenants" :key="t.id" :label="`${t.name} (${t.code})`" :value="t.id" />
        </el-select>
        <el-button @click="loadData" :loading="loading">刷新</el-button>
        <el-button v-if="appStore.isSuperAdmin" type="primary" @click="openCreate">新增线路</el-button>
      </div>
    </div>

    <div class="app-card table-card">
      <el-table v-if="!appStore.isMobile" :data="lines" v-loading="loading" stripe style="width: 100%" empty-text="暂无外呼线路配置">
        <el-table-column v-if="appStore.isSuperAdmin" prop="tenantName" label="归属企业" min-width="120">
          <template #default="{ row }">{{ row.tenantName || `#${row.tenantId}` }}</template>
        </el-table-column>
        <el-table-column prop="name" label="线路名称" min-width="150" />
        <el-table-column label="呼叫模式" width="115">
          <template #default="{ row }">
            <el-tag
              size="small"
              :type="row.dialMode === 'chitu_ws' ? 'warning' : (row.dialMode === 'sip_rtp' ? 'success' : 'info')"
              effect="plain"
            >
              {{ dialModeLabel(row.dialMode) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="媒体模式" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.mediaTransport === 'ws' ? 'success' : 'primary'">
              {{ row.mediaTransport.toUpperCase() }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="注册状态" min-width="150">
          <template #default="{ row }">
            <div class="sip-status-cell">
              <el-tag size="small" :type="sipStatusType(row.sipStatus)">
                {{ sipStatusLabel(row.sipStatus) }}
              </el-tag>
              <span v-if="row.registered && (row.publicAddr || row.localAddr)" class="muted tabular">
                {{ row.publicAddr ? `公网 ${row.publicAddr}` : row.localAddr }}
              </span>
              <span v-if="row.sipError" class="sip-err-text">{{ row.sipError }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="启用" width="80">
          <template #default="{ row }">
            <el-switch :model-value="row.enabled" size="small" @change="togglePower(row, Boolean($event))" />
          </template>
        </el-table-column>
        <el-table-column label="分机 / 服务器" min-width="170">
          <template #default="{ row }">
            <span class="tabular">{{ row.username || row.wsExt || '-' }}</span>
            <span v-if="row.sipServer" class="muted"> @ {{ row.sipServer }}:{{ row.sipPort }}</span>
          </template>
        </el-table-column>
        <el-table-column label="归属坐席" width="110">
          <template #default="{ row }">{{ row.ownerName || '未分配' }}</template>
        </el-table-column>
        <el-table-column prop="voiceCode" label="音色" min-width="130" />
        <el-table-column prop="concurrencyLimit" label="并发" width="70" class-name="tabular" />
        <el-table-column label="操作" width="180" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">{{ appStore.isSuperAdmin ? '配置' : '分配' }}</el-button>
            <el-button link type="warning" size="small" @click="handleRestart(row)">重注</el-button>
            <el-button v-if="appStore.isSuperAdmin" link type="danger" size="small" @click="handleDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list" v-loading="loading">
        <div v-for="row in lines" :key="row.id" class="mobile-item">
          <div class="m-top">
            <strong>{{ row.name }}</strong>
            <div class="m-tags">
              <el-tag size="small" :type="sipStatusType(row.sipStatus)">{{ sipStatusLabel(row.sipStatus) }}</el-tag>
              <el-tag size="small" :type="row.dialMode === 'chitu_ws' ? 'warning' : (row.dialMode === 'sip_rtp' ? 'success' : 'info')" effect="plain">
                {{ dialModeLabel(row.dialMode) }}
              </el-tag>
              <el-tag size="small" :type="row.mediaTransport === 'ws' ? 'success' : 'primary'">{{ row.mediaTransport.toUpperCase() }}</el-tag>
            </div>
          </div>
          <div v-if="row.sipError" class="sip-err-text">{{ row.sipError }}</div>
          <div class="m-meta">
            <span>分机：{{ row.username || row.wsExt || '-' }}</span>
            <span v-if="row.sipServer">服务器：{{ row.sipServer }}:{{ row.sipPort }}</span>
            <span>归属：{{ row.ownerName || '未分配' }}</span>
            <span>并发：{{ row.concurrencyLimit }}</span>
          </div>
          <div class="m-actions">
            <el-switch :model-value="row.enabled" @change="togglePower(row, Boolean($event))" />
            <div class="m-btns">
              <el-button class="touch-btn" @click="openEdit(row)">{{ appStore.isSuperAdmin ? '配置' : '分配' }}</el-button>
              <el-button class="touch-btn" type="warning" plain @click="handleRestart(row)">重注</el-button>
              <el-button v-if="appStore.isSuperAdmin" class="touch-btn" type="danger" plain @click="handleDelete(row)">删除</el-button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <el-dialog v-model="dialogVisible" :title="editingId ? (appStore.isSuperAdmin ? '编辑线路' : '分配线路归属') : '新增线路'" width="min(560px, 94vw)" destroy-on-close>
      <el-form label-position="top" :model="form">
        <el-form-item v-if="appStore.isSuperAdmin" label="归属企业（划拨给指定公司）" required>
          <el-select v-model="form.tenantId" style="width: 100%" @change="onTenantChange">
            <el-option v-for="t in tenants" :key="t.id" :label="`${t.name} (${t.code})`" :value="t.id" />
          </el-select>
        </el-form-item>
        <div v-if="appStore.isSuperAdmin" class="form-grid-2">
          <el-form-item label="线路名称" required>
            <el-input v-model="form.name" placeholder="如 华东外呼主线-01" />
          </el-form-item>
          <el-form-item label="呼叫模式" required>
            <el-select v-model="form.dialMode" style="width: 100%" @change="onDialModeChange">
              <el-option label="SIP + RTP 实线 (sip_rtp)" value="sip_rtp" />
              <el-option label="赤兔 WS 实线 (chitu_ws)" value="chitu_ws" />
              <el-option label="模拟联调 (sim)" value="sim" />
            </el-select>
          </el-form-item>
        </div>

        <div v-if="appStore.isSuperAdmin" class="form-grid-2">
          <el-form-item label="媒体传输模式" required>
            <el-select v-model="form.mediaTransport" style="width: 100%" :disabled="form.dialMode === 'chitu_ws'">
              <el-option label="SIP + RTP (rtp)" value="rtp" />
              <el-option label="混合模式 (hybrid)" value="hybrid" />
              <el-option label="赤兔 WebSocket (ws)" value="ws" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="form.dialMode === 'chitu_ws'" label="WS 音频网关接入路径">
            <el-input :model-value="wsIngestHint" readonly />
          </el-form-item>
          <el-form-item v-else>
            <template #label>
              <span class="label-with-tip">
                默认并发数
                <InfoTip v-if="form.dialMode === 'sip_rtp'" text="SIP 注册线路同一时间只承载 1 路通话：一个分机注册对应一条语音通路，并发固定为 1。" />
              </span>
            </template>
            <el-input-number v-model="form.concurrencyLimit" :min="1" :max="form.dialMode === 'sip_rtp' ? 1 : 64" :disabled="form.dialMode === 'sip_rtp'" style="width: 100%" />
          </el-form-item>
        </div>

        <div v-if="appStore.isSuperAdmin && form.dialMode === 'chitu_ws'" class="form-grid-2">
          <el-form-item label="赤兔坐席号 / thisDN（选填）">
            <el-input v-model="form.ctiSeatNumber" placeholder="留空则优先取绑定坐席或分机号" />
          </el-form-item>
          <el-form-item label="外呼路径覆盖（选填）">
            <el-input v-model="form.ctiDialPath" placeholder="留空沿用全局 /open/cti/dial" />
          </el-form-item>
        </div>

        <div v-if="appStore.isSuperAdmin && form.mediaTransport !== 'ws'" class="form-grid-2">
          <el-form-item label="SIP 服务器地址">
            <el-input v-model="form.sipServer" placeholder="如 192.168.1.100" />
          </el-form-item>
          <el-form-item label="SIP 端口">
            <el-input-number v-model="form.sipPort" :min="1" :max="65535" style="width: 100%" />
          </el-form-item>
        </div>

        <div v-if="appStore.isSuperAdmin" class="form-grid-2">
          <el-form-item :label="form.mediaTransport === 'ws' ? '赤兔分机号 (wsExt)' : 'SIP 认证分机'">
            <el-input v-model="form.username" placeholder="如 8001 或 10004_1001" />
          </el-form-item>
          <el-form-item v-if="form.mediaTransport !== 'ws'" label="SIP 认证密码（留 ******** 保持不变）">
            <el-input v-model="form.password" type="password" show-password />
          </el-form-item>
        </div>

        <el-form-item v-if="appStore.isSuperAdmin && form.mediaTransport === 'hybrid'" label="赤兔 WS 推流分机号 (wsExt)">
          <el-input v-model="form.wsExt" placeholder="如 10004_1001（混合模式必填）" />
        </el-form-item>

        <div class="form-grid-2">
          <el-form-item label="绑定归属坐席">
            <el-select v-model="form.ownerUserId" clearable placeholder="不指定（企业公共线路）" style="width: 100%">
              <el-option v-for="u in tenantScopedUsers" :key="u.id" :label="`${u.displayName} (${u.username})`" :value="u.id" />
            </el-select>
          </el-form-item>
          <el-form-item label="默认音色标识">
            <el-input v-model="form.voiceCode" placeholder="如 xiaoyun 或 clone:zhangsan:v1" />
          </el-form-item>
        </div>

        <div class="form-grid-2">
          <el-form-item v-if="appStore.isSuperAdmin && form.dialMode === 'chitu_ws'" label="默认并发数">
            <el-input-number v-model="form.concurrencyLimit" :min="1" :max="64" style="width: 100%" />
          </el-form-item>
          <el-form-item label="启用状态">
            <el-switch v-model="form.enabled" />
          </el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitLine">保存并同步</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { adminApi } from '@/api/admin'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import type { AdminLineItem, AdminTenantItem, AdminUserItem } from '@/types/domain'

const appStore = useAppStore()
const lines = ref<AdminLineItem[]>([])
const users = ref<AdminUserItem[]>([])
const tenants = ref<AdminTenantItem[]>([])
const selectedTenantId = ref<number | null>(null)
const loading = ref(false)
const saving = ref(false)
const dialogVisible = ref(false)
const editingId = ref<number | null>(null)
let refreshTimer: number | null = null

const form = reactive({
  tenantId: 1 as number,
  name: '',
  enabled: true,
  mediaTransport: 'rtp' as 'rtp' | 'hybrid' | 'ws',
  dialMode: 'sip_rtp' as 'sim' | 'chitu_ws' | 'sip_rtp',
  sipServer: '',
  sipPort: 5060,
  username: '',
  password: '',
  ownerUserId: null as number | null,
  scriptId: null as number | null,
  voiceCode: 'xiaoyun',
  concurrencyLimit: 4,
  wsExt: '',
  ctiSeatNumber: '',
  ctiDialPath: ''
})

const wsIngestHint = computed(() => {
  const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
  return `${proto}//${window.location.host}/media/ingest`
})

function dialModeLabel(mode?: string): string {
  if (mode === 'chitu_ws') return '赤兔实线'
  if (mode === 'sip_rtp') return 'SIP 实线'
  return '模拟联调'
}

function sipStatusLabel(st?: string): string {
  switch (st) {
    case 'registered': return '已注册'
    case 'registering': return '注册中'
    case 'auth_failed': return '鉴权被拒'
    case 'timeout': return '注册超时'
    case 'ws_only': return 'WS 推流'
    case 'disabled': return '已停用'
    case 'not_configured': return '未配 SIP'
    case 'runtime_offline': return '执行面离线'
    case 'error': return '注册异常'
    default: return '待注册'
  }
}

function sipStatusType(st?: string): 'success' | 'primary' | 'warning' | 'danger' | 'info' {
  if (st === 'registered') return 'success'
  if (st === 'registering' || st === 'ws_only') return 'primary'
  if (st === 'auth_failed' || st === 'timeout' || st === 'error' || st === 'runtime_offline') return 'danger'
  return 'info'
}

function scheduleStatusRefresh(delayMs = 1500) {
  if (refreshTimer !== null) window.clearTimeout(refreshTimer)
  refreshTimer = window.setTimeout(() => {
    refreshTimer = null
    void loadData()
  }, delayMs)
}

function onDialModeChange(mode: 'sim' | 'chitu_ws' | 'sip_rtp') {
  if (mode === 'chitu_ws') {
    form.mediaTransport = 'ws'
  } else if (mode === 'sip_rtp') {
    if (form.mediaTransport === 'ws') form.mediaTransport = 'rtp'
    form.concurrencyLimit = 1
  }
}

const tenantScopedUsers = computed(() =>
  users.value.filter(u => !form.tenantId || u.tenantId === form.tenantId)
)

function onTenantChange() {
  if (form.ownerUserId != null && !tenantScopedUsers.value.some(u => u.id === form.ownerUserId)) {
    form.ownerUserId = null
  }
}

async function loadData() {
  loading.value = true
  try {
    if (appStore.isSuperAdmin && !tenants.value.length) {
      tenants.value = await adminApi.listTenants()
    }
    const [lineList, userList] = await Promise.all([
      adminApi.listLines(selectedTenantId.value),
      adminApi.listUsers(appStore.isSuperAdmin ? null : undefined)
    ])
    lines.value = lineList
    users.value = userList
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingId.value = null
  Object.assign(form, {
    tenantId: selectedTenantId.value || 1,
    name: '',
    enabled: true,
    mediaTransport: 'rtp',
    dialMode: 'sim',
    sipServer: '192.168.1.100',
    sipPort: 5060,
    username: '',
    password: '',
    ownerUserId: null,
    scriptId: null,
    voiceCode: 'xiaoyun',
    concurrencyLimit: 4,
    wsExt: '',
    ctiSeatNumber: '',
    ctiDialPath: ''
  })
  dialogVisible.value = true
}

function openEdit(row: AdminLineItem) {
  editingId.value = row.id
  Object.assign(form, {
    tenantId: row.tenantId || 1,
    name: row.name,
    enabled: row.enabled,
    mediaTransport: row.mediaTransport,
    dialMode: row.dialMode || 'sim',
    sipServer: row.sipServer,
    sipPort: row.sipPort,
    username: row.username || row.wsExt,
    password: row.password,
    ownerUserId: row.ownerUserId,
    scriptId: row.scriptId,
    voiceCode: row.voiceCode,
    concurrencyLimit: row.dialMode === 'sip_rtp' ? 1 : row.concurrencyLimit,
    wsExt: row.wsExt,
    ctiSeatNumber: row.ctiSeatNumber || '',
    ctiDialPath: row.ctiDialPath || ''
  })
  dialogVisible.value = true
}

async function submitLine() {
  saving.value = true
  try {
    const payload = {
      ...form,
      concurrencyLimit: form.dialMode === 'sip_rtp' ? 1 : form.concurrencyLimit,
      wsExt: form.mediaTransport === 'ws'
        ? form.username
        : form.mediaTransport === 'hybrid'
          ? form.wsExt
          : ''
    }
    if (editingId.value) {
      await adminApi.updateLine(editingId.value, payload)
      ElMessage.success('线路已更新并同步')
    } else {
      await adminApi.createLine(payload)
      ElMessage.success('线路已创建并同步')
    }
    dialogVisible.value = false
    await loadData()
    scheduleStatusRefresh(1500)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function togglePower(row: AdminLineItem, val: boolean) {
  try {
    await adminApi.setLinePower(row.id, val)
    row.enabled = val
    ElMessage.success(val ? '线路已上线，正在发起注册' : '线路已下线并注销')
    scheduleStatusRefresh(1200)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function handleRestart(row: AdminLineItem) {
  try {
    const res = await adminApi.restartLine(row.id)
    if (res.synced) {
      ElMessage.success(`已重新触发「${row.name}」SIP 注册与同步`)
      scheduleStatusRefresh(1500)
    } else {
      ElMessage.warning('线路已保存，语音执行面离线时将在启动后自动注册')
    }
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function handleDelete(row: AdminLineItem) {
  try {
    await ElMessageBox.confirm(`确认删除线路「${row.name}」？`, '删除线路', { type: 'warning' })
    await adminApi.deleteLine(row.id)
    ElMessage.success('线路已删除')
    await loadData()
  } catch (e) {
    if (e !== 'cancel' && e !== 'close') {
      ElMessage.error((e as Error).message)
    }
  }
}

onMounted(loadData)
onBeforeUnmount(() => {
  if (refreshTimer !== null) {
    window.clearTimeout(refreshTimer)
    refreshTimer = null
  }
})
</script>

<style scoped>
.page-wrap { display: flex; flex-direction: column; gap: 14px; }
.page-header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.page-title-row { display: flex; align-items: center; gap: 8px; }
.page-title { margin: 0; font-size: 18px; font-weight: 700; }
.header-actions { display: flex; gap: 8px; }
.table-card { padding: 14px; }
.muted { color: var(--app-text-muted); font-size: 12px; }
.sip-status-cell { display: flex; flex-direction: column; align-items: flex-start; gap: 3px; }
.sip-err-text { font-size: 12px; color: var(--el-color-danger); line-height: 1.4; word-break: break-word; }
.form-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.label-with-tip { display: inline-flex; align-items: center; gap: 6px; }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item { border: 1px solid var(--app-border); border-radius: 10px; padding: 12px; display: flex; flex-direction: column; gap: 8px; }
.m-top, .m-actions { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.m-tags { display: flex; align-items: center; gap: 6px; }
.m-meta { display: flex; flex-wrap: wrap; gap: 10px; font-size: 12px; color: var(--app-text-secondary); }
.m-btns { display: flex; flex-wrap: wrap; gap: 6px; }
.touch-btn { min-height: 40px; padding: 6px 12px; }
@media (max-width: 767px) {
  .form-grid-2 { grid-template-columns: 1fr; }
  .header-actions :deep(.el-button),
  :deep(.el-dialog__footer .el-button) { min-height: 40px; }
}
</style>
