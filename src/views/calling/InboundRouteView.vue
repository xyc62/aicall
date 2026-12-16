<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">呼入接待</h1>
        <InfoTip text="配置 400 / 固话接入号码与 AI 自动首接话术路由；支持点击「模拟来电」直接拉起实时呼入会话并在「正在呼叫」中监看接管。" />
      </div>
      <div class="header-ops">
        <el-tag type="info" class="tabular">今日呼入 {{ todayInboundTotal }} 通</el-tag>
        <el-button class="mob-touch" @click="loadData">刷新</el-button>
        <el-button v-if="canManage" class="mob-touch" type="primary" @click="openEdit(null)">+ 新增呼入路由</el-button>
      </div>
    </div>

    <div class="app-card table-card" v-loading="loading">
      <el-table v-if="!appStore.isMobile" :data="routes" stripe style="width: 100%" empty-text="暂无呼入路由配置">
        <el-table-column prop="calleePattern" label="接入号码规则" width="160" class-name="tabular" />
        <el-table-column prop="lineName" label="绑定线路" width="150" show-overflow-tooltip />
        <el-table-column prop="scriptName" label="首接话术" min-width="200" show-overflow-tooltip />
        <el-table-column prop="transferTarget" label="溢出转人工目标" width="160" show-overflow-tooltip />
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.enabled ? 'success' : 'info'" size="small">{{ row.enabled ? '已启用' : '已停用' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="220" align="center" fixed="right">
          <template #default="{ row }">
            <el-button size="small" type="success" plain :disabled="!row.enabled" @click="openSimulate(row)">模拟来电</el-button>
            <el-button v-if="canManage" size="small" type="primary" link @click="openEdit(row)">编辑</el-button>
            <el-button v-if="canManage" size="small" type="danger" link @click="removeRoute(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list">
        <div v-for="row in routes" :key="row.id" class="mobile-item">
          <div class="m-top">
            <strong class="tabular">{{ row.calleePattern }}</strong>
            <el-tag :type="row.enabled ? 'success' : 'info'" size="small">{{ row.enabled ? '已启用' : '已停用' }}</el-tag>
          </div>
          <div class="m-sub">话术：{{ row.scriptName }}</div>
          <div class="m-sub">线路：{{ row.lineName }} · 转人工：{{ row.transferTarget }}</div>
          <div class="m-ops">
            <el-button class="mob-touch" size="small" type="success" plain :disabled="!row.enabled" @click="openSimulate(row)">模拟来电</el-button>
            <el-button v-if="canManage" class="mob-touch" size="small" type="primary" plain @click="openEdit(row)">编辑</el-button>
            <el-button v-if="canManage" class="mob-touch" size="small" type="danger" plain @click="removeRoute(row)">删除</el-button>
          </div>
        </div>
        <el-empty v-if="!routes.length" description="暂无呼入路由配置" />
      </div>
    </div>

    <!-- 新增/编辑路由弹窗 -->
    <el-dialog v-model="editOpen" :title="editForm.id ? '编辑呼入路由' : '新增呼入路由'" width="min(520px, 94vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="被叫接入号码规则（如 400-820-6192 或 0571-*）" required>
          <el-input v-model="editForm.calleePattern" placeholder="输入接入固话/400号码或通配规则" />
        </el-form-item>
        <el-form-item label="绑定接入线路">
          <el-select v-model="editForm.lineId" clearable placeholder="全部线路通用" style="width: 100%">
            <el-option v-for="l in lines" :key="l.id" :label="l.enabled ? l.name : `${l.name} (已停用)`" :value="l.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="AI 首接话术" required>
          <el-select v-model="editForm.scriptId" placeholder="选择呼入接待话术" style="width: 100%">
            <el-option v-for="s in scripts" :key="s.id" :label="s.enabled ? s.name : `${s.name} (已停用)`" :value="s.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="溢出转人工目标班组 / 分机">
          <el-input v-model="editForm.transferTarget" placeholder="如：本科资深顾问组" />
        </el-form-item>
        <el-form-item label="启用状态">
          <el-switch v-model="editForm.enabled" active-text="立即启用接待" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitRoute">保存路由</el-button>
      </template>
    </el-dialog>

    <!-- 模拟客户来电弹窗 -->
    <el-dialog v-model="simOpen" title="模拟客户呼入接待" width="min(440px, 94vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="客户主叫号码" required>
          <el-input v-model="simForm.callerPhone" placeholder="如 13900139888" />
        </el-form-item>
        <el-form-item label="主叫客户姓名">
          <el-input v-model="simForm.callerName" placeholder="如：来电咨询客户" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="simOpen = false">取消</el-button>
        <el-button type="primary" :loading="simulating" @click="submitSimulate">接入并前往正在呼叫</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { inboundApi, type InboundRouteItem, type InboundRoutesResponse } from '@/api/crm'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'

const router = useRouter()
const appStore = useAppStore()
const loading = ref(false)
const saving = ref(false)
const simulating = ref(false)
const editOpen = ref(false)
const simOpen = ref(false)

const routes = ref<InboundRouteItem[]>([])
const lines = ref<InboundRoutesResponse['lines']>([])
const scripts = ref<InboundRoutesResponse['scripts']>([])
const todayInboundTotal = ref(0)
const canManage = ref(false)

const editForm = reactive({
  id: null as number | null,
  lineId: null as number | null,
  calleePattern: '',
  scriptId: null as number | null,
  transferTarget: '人工顾问坐席组',
  enabled: true
})

const simForm = reactive({
  routeId: 0,
  callerPhone: '13900139888',
  callerName: '来电咨询客户'
})

async function loadData() {
  loading.value = true
  try {
    const res = await inboundApi.listRoutes()
    routes.value = res.routes || []
    lines.value = res.lines || []
    scripts.value = res.scripts || []
    todayInboundTotal.value = res.todayInboundTotal || 0
    canManage.value = !!res.canManage
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载呼入路由失败')
  } finally {
    loading.value = false
  }
}

function openEdit(row: InboundRouteItem | null) {
  if (row) {
    editForm.id = row.id
    editForm.lineId = row.lineId
    editForm.calleePattern = row.calleePattern
    editForm.scriptId = row.scriptId
    editForm.transferTarget = row.transferTarget
    editForm.enabled = row.enabled
  } else {
    editForm.id = null
    editForm.lineId = lines.value[0]?.id ?? null
    editForm.calleePattern = ''
    editForm.scriptId = scripts.value[0]?.id ?? null
    editForm.transferTarget = '人工顾问坐席组'
    editForm.enabled = true
  }
  editOpen.value = true
}

async function submitRoute() {
  if (!editForm.calleePattern.trim() || !editForm.scriptId) {
    ElMessage.warning('请填写接入号码并选择首接话术')
    return
  }
  saving.value = true
  try {
    const payload = {
      lineId: editForm.lineId,
      calleePattern: editForm.calleePattern.trim(),
      scriptId: editForm.scriptId,
      transferTarget: editForm.transferTarget.trim(),
      enabled: editForm.enabled
    }
    if (editForm.id) {
      await inboundApi.updateRoute(editForm.id, payload)
      ElMessage.success('呼入路由已更新')
    } else {
      await inboundApi.createRoute(payload)
      ElMessage.success('呼入路由已创建')
    }
    editOpen.value = false
    await loadData()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存呼入路由失败')
  } finally {
    saving.value = false
  }
}

async function removeRoute(row: InboundRouteItem) {
  try {
    await ElMessageBox.confirm(`确认删除呼入路由「${row.calleePattern}」？`, '删除确认', { type: 'warning' })
    await inboundApi.deleteRoute(row.id)
    ElMessage.success('呼入路由已删除')
    await loadData()
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '删除失败')
  }
}

function openSimulate(row: InboundRouteItem) {
  simForm.routeId = row.id
  simForm.callerPhone = '13900139' + String(Math.floor(100 + Math.random() * 899))
  simForm.callerName = '来电咨询客户'
  simOpen.value = true
}

async function submitSimulate() {
  simulating.value = true
  try {
    await inboundApi.simulateCall(simForm.routeId, {
      callerPhone: simForm.callerPhone,
      callerName: simForm.callerName,
      autoCustomer: false
    })
    simOpen.value = false
    ElMessage.success('呼入会话已接入，正在前往「正在呼叫」实时监看')
    await router.push('/call/calling')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '发起呼入会话失败')
  } finally {
    simulating.value = false
  }
}

onMounted(loadData)
</script>

<style scoped>
.header-ops { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
.table-card { padding: 14px; }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item {
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.m-top, .m-ops { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
.m-sub { font-size: 12px; color: var(--app-text-secondary); }
@media (max-width: 767px) {
  .mob-touch { min-height: 40px; }
  .m-ops .el-button { flex: 1; }
  .m-ops :deep(.el-button + .el-button) { margin-left: 0; }
}
</style>
