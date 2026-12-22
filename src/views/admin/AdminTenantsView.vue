<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">企业租户管理</h1>
        <InfoTip text="仅平台超级管理员可开通、停用客户企业及分配账号/并发配额；企业停用或到期后，该企业下所有管理员和员工会话将立即被拦截。" />
      </div>
      <div class="header-actions">
        <el-button @click="loadTenants" :loading="loading">刷新</el-button>
        <el-button type="primary" @click="openCreate">开通新企业</el-button>
      </div>
    </div>

    <div class="app-card table-card">
      <el-table v-if="!appStore.isMobile" :data="tenants" v-loading="loading" stripe style="width: 100%" empty-text="暂无企业租户">
        <el-table-column prop="name" label="企业名称" min-width="160">
          <template #default="{ row }">
            <div class="name-cell">
              <strong>{{ row.name }}</strong>
              <span class="muted">{{ row.code }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="105">
          <template #default="{ row }">
            <el-tag v-if="row.expired" type="warning" size="small">已到期</el-tag>
            <el-tag v-else :type="row.status === 'active' ? 'success' : 'danger'" size="small">
              {{ row.status === 'active' ? '正常' : '已停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="账号数 / 上限" width="125" class-name="tabular">
          <template #default="{ row }">{{ row.userCount }} / {{ row.maxUsers }}</template>
        </el-table-column>
        <el-table-column label="线路数" width="85" class-name="tabular">
          <template #default="{ row }">{{ row.lineCount }}</template>
        </el-table-column>
        <el-table-column prop="maxConcurrency" label="并发上限" width="95" class-name="tabular" />
        <el-table-column label="联系人" min-width="140">
          <template #default="{ row }">
            <span>{{ row.contactName || '-' }}</span>
            <span v-if="row.contactPhone" class="muted"> {{ row.contactPhone }}</span>
          </template>
        </el-table-column>
        <el-table-column label="服务到期" width="150" class-name="tabular">
          <template #default="{ row }">{{ row.expireAt ? fmtDate(row.expireAt) : '长期有效' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="180" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">配额/编辑</el-button>
            <el-button
              v-if="row.id !== 1"
              link
              :type="row.status === 'active' ? 'danger' : 'success'"
              size="small"
              @click="toggleStatus(row)"
            >
              {{ row.status === 'active' ? '停用' : '启用' }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list" v-loading="loading">
        <div v-for="row in tenants" :key="row.id" class="mobile-item">
          <div class="m-top">
            <div>
              <strong>{{ row.name }}</strong>
              <span class="muted"> ({{ row.code }})</span>
            </div>
            <el-tag :type="row.expired ? 'warning' : (row.status === 'active' ? 'success' : 'danger')" size="small">
              {{ row.expired ? '已到期' : (row.status === 'active' ? '正常' : '已停用') }}
            </el-tag>
          </div>
          <div class="m-meta">
            <span>账号：{{ row.userCount }}/{{ row.maxUsers }}</span>
            <span>线路：{{ row.lineCount }}</span>
            <span>并发：{{ row.maxConcurrency }}</span>
            <span>到期：{{ row.expireAt ? fmtDate(row.expireAt) : '长期有效' }}</span>
          </div>
          <div class="m-actions">
            <el-button class="touch-btn" @click="openEdit(row)">编辑配额</el-button>
            <el-button
              v-if="row.id !== 1"
              class="touch-btn"
              :type="row.status === 'active' ? 'danger' : 'success'"
              plain
              @click="toggleStatus(row)"
            >
              {{ row.status === 'active' ? '停用企业' : '启用企业' }}
            </el-button>
          </div>
        </div>
      </div>
    </div>

    <!-- 开通新企业弹窗 -->
    <el-dialog v-model="createVisible" title="开通新企业（含初始管理员）" width="min(560px, 94vw)" destroy-on-close>
      <el-form label-position="top" :model="createForm">
        <div class="form-grid-2">
          <el-form-item label="企业名称" required>
            <el-input v-model="createForm.name" placeholder="如：星辰教育科技" />
          </el-form-item>
          <el-form-item label="企业编码（自动生成，可修改）">
            <el-input v-model="createForm.code" placeholder="留空则由系统自动生成">
              <template #append>
                <el-button @click="regenerateCode">重新生成</el-button>
              </template>
            </el-input>
          </el-form-item>
        </div>
        <div class="form-grid-2">
          <el-form-item label="联系人">
            <el-input v-model="createForm.contactName" placeholder="如：李总" />
          </el-form-item>
          <el-form-item label="联系电话">
            <el-input v-model="createForm.contactPhone" placeholder="选填" />
          </el-form-item>
        </div>
        <div class="form-grid-3">
          <el-form-item label="最大员工数">
            <el-input-number v-model="createForm.maxUsers" :min="1" :max="1000" style="width: 100%" />
          </el-form-item>
          <el-form-item label="最大并发路数">
            <el-input-number v-model="createForm.maxConcurrency" :min="1" :max="500" style="width: 100%" />
          </el-form-item>
          <el-form-item label="服务到期日（留空长期）">
            <el-date-picker
              v-model="createForm.expireAt"
              type="date"
              value-format="YYYY-MM-DD"
              format="YYYY-MM-DD"
              placeholder="留空长期有效"
              clearable
              :shortcuts="expireShortcuts"
              style="width: 100%"
            />
          </el-form-item>
        </div>
        <div class="section-divider">初始企业管理员账号（可选，创建后即可登录）</div>
        <div class="form-grid-3">
          <el-form-item label="管理员登录账号">
            <el-input v-model="createForm.adminUsername" placeholder="如：xc_admin" />
          </el-form-item>
          <el-form-item label="显示名称">
            <el-input v-model="createForm.adminDisplayName" placeholder="如：星辰管理员" />
          </el-form-item>
          <el-form-item label="初始密码（≥6位）">
            <el-input v-model="createForm.adminPassword" type="password" show-password placeholder="至少6位" />
          </el-form-item>
        </div>
        <el-form-item label="备注">
          <el-input v-model="createForm.remark" placeholder="选填" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitCreate">确认开通</el-button>
      </template>
    </el-dialog>

    <!-- 编辑企业配额弹窗 -->
    <el-dialog v-model="editVisible" title="编辑企业信息与配额" width="min(520px, 94vw)" destroy-on-close>
      <el-form label-position="top" :model="editForm">
        <el-form-item label="企业名称" required>
          <el-input v-model="editForm.name" />
        </el-form-item>
        <div class="form-grid-2">
          <el-form-item label="联系人">
            <el-input v-model="editForm.contactName" />
          </el-form-item>
          <el-form-item label="联系电话">
            <el-input v-model="editForm.contactPhone" />
          </el-form-item>
        </div>
        <div class="form-grid-2">
          <el-form-item label="最大员工数">
            <el-input-number v-model="editForm.maxUsers" :min="1" :max="1000" style="width: 100%" />
          </el-form-item>
          <el-form-item label="最大并发路数">
            <el-input-number v-model="editForm.maxConcurrency" :min="1" :max="500" style="width: 100%" />
          </el-form-item>
        </div>
        <el-form-item label="服务到期日（留空为长期有效）">
          <el-date-picker
            v-model="editForm.expireAt"
            type="date"
            value-format="YYYY-MM-DD"
            format="YYYY-MM-DD"
            placeholder="留空表示长期有效"
            clearable
            :shortcuts="expireShortcuts"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="editForm.remark" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitEdit">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { adminApi } from '@/api/admin'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import type { AdminTenantItem } from '@/types/domain'

const appStore = useAppStore()
const tenants = ref<AdminTenantItem[]>([])
const loading = ref(false)
const saving = ref(false)
const createVisible = ref(false)
const editVisible = ref(false)
const editingId = ref<number | null>(null)

const createForm = reactive({
  name: '',
  code: '',
  contactName: '',
  contactPhone: '',
  maxUsers: 20,
  maxConcurrency: 10,
  expireAt: '' as string | null,
  adminUsername: '',
  adminDisplayName: '',
  adminPassword: '',
  remark: ''
})

const editForm = reactive({
  name: '',
  contactName: '',
  contactPhone: '',
  maxUsers: 20,
  maxConcurrency: 10,
  expireAt: '' as string | null,
  remark: ''
})

function addMonths(months: number) {
  const d = new Date()
  d.setMonth(d.getMonth() + months)
  return d
}

const expireShortcuts = [
  { text: '1个月后', value: () => addMonths(1) },
  { text: '3个月后', value: () => addMonths(3) },
  { text: '半年后', value: () => addMonths(6) },
  { text: '1年后', value: () => addMonths(12) }
]

function generateTenantCode() {
  const chars = 'abcdefghjkmnpqrstuvwxyz23456789'
  let suffix = ''
  for (let i = 0; i < 6; i++) {
    suffix += chars[Math.floor(Math.random() * chars.length)]
  }
  return `ent_${suffix}`
}

function regenerateCode() {
  createForm.code = generateTenantCode()
}

function fmtDate(raw: string | null) {
  if (!raw) return '-'
  return raw.replace('T', ' ').slice(0, 10)
}

async function loadTenants() {
  loading.value = true
  try {
    tenants.value = await adminApi.listTenants()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

function openCreate() {
  Object.assign(createForm, {
    name: '',
    code: generateTenantCode(),
    contactName: '',
    contactPhone: '',
    maxUsers: 20,
    maxConcurrency: 10,
    expireAt: null,
    adminUsername: '',
    adminDisplayName: '',
    adminPassword: '',
    remark: ''
  })
  createVisible.value = true
}

function openEdit(row: AdminTenantItem) {
  editingId.value = row.id
  Object.assign(editForm, {
    name: row.name,
    contactName: row.contactName || '',
    contactPhone: row.contactPhone || '',
    maxUsers: row.maxUsers,
    maxConcurrency: row.maxConcurrency,
    expireAt: row.expireAt ? fmtDate(row.expireAt) : '',
    remark: row.remark || ''
  })
  editVisible.value = true
}

async function submitCreate() {
  saving.value = true
  try {
    const expireStr = (createForm.expireAt || '').trim()
    await adminApi.createTenant({
      ...createForm,
      code: createForm.code.trim(),
      expireAt: expireStr || null
    })
    ElMessage.success('企业租户已开通')
    createVisible.value = false
    await loadTenants()
    void appStore.loadTenants(true)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function submitEdit() {
  if (!editingId.value) return
  saving.value = true
  try {
    const expireStr = (editForm.expireAt || '').trim()
    await adminApi.updateTenant(editingId.value, {
      name: editForm.name,
      contactName: editForm.contactName,
      contactPhone: editForm.contactPhone,
      maxUsers: editForm.maxUsers,
      maxConcurrency: editForm.maxConcurrency,
      expireAt: expireStr || null,
      clearExpireAt: !expireStr,
      remark: editForm.remark
    })
    ElMessage.success('企业信息已更新')
    editVisible.value = false
    await loadTenants()
    void appStore.loadTenants(true)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function toggleStatus(row: AdminTenantItem) {
  const nextStatus = row.status === 'active' ? 'suspended' : 'active'
  const label = nextStatus === 'suspended' ? '停用' : '启用'
  try {
    await ElMessageBox.confirm(
      `确认${label}企业「${row.name}」？${nextStatus === 'suspended' ? '停用后该企业所有账号将立即无法访问系统。' : ''}`,
      `${label}企业`,
      { type: 'warning' }
    )
    await adminApi.updateTenant(row.id, { status: nextStatus })
    ElMessage.success(`企业已${label}`)
    await loadTenants()
  } catch (e) {
    if (e !== 'cancel' && e !== 'close') {
      ElMessage.error((e as Error).message)
    }
  }
}

onMounted(loadTenants)
</script>

<style scoped>
.page-wrap { display: flex; flex-direction: column; gap: 14px; }
.page-header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.page-title-row { display: flex; align-items: center; gap: 8px; }
.page-title { margin: 0; font-size: 18px; font-weight: 700; }
.header-actions { display: flex; gap: 8px; }
.table-card { padding: 14px; }
.name-cell { display: flex; flex-direction: column; gap: 2px; }
.muted { color: var(--app-text-muted); font-size: 12px; }
.form-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.form-grid-3 { display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 12px; }
.section-divider { margin: 6px 0 12px; padding-top: 10px; border-top: 1px dashed var(--app-border); font-size: 13px; font-weight: 600; color: var(--app-text-secondary); }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item { border: 1px solid var(--app-border); border-radius: 10px; padding: 12px; display: flex; flex-direction: column; gap: 8px; }
.m-top, .m-actions { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.m-meta { display: flex; flex-wrap: wrap; gap: 12px; font-size: 12px; color: var(--app-text-secondary); }
.touch-btn { min-height: 36px; padding: 6px 12px; }
@media (max-width: 767px) { .form-grid-2, .form-grid-3 { grid-template-columns: 1fr; } }
</style>
