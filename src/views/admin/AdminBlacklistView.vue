<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">通话黑名单管理</h1>
        <InfoTip text="外呼发起前强制校验黑名单并拦截；支持管理员批量加黑、区分全局池与账号池，变更自动同步至语音执行面。" />
      </div>
      <div class="header-actions">
        <el-button @click="loadList" :loading="loading">刷新</el-button>
        <el-button v-if="appStore.isAdmin" type="primary" @click="openAdd">新增黑名单</el-button>
      </div>
    </div>

    <div class="app-card filter-card">
      <el-input v-model="filters.q" placeholder="搜索号码或加黑原因..." clearable style="max-width: 240px" @keyup.enter="loadList" @clear="loadList" />
      <el-select v-model="filters.source" clearable placeholder="全部来源" style="width: 140px" @change="loadList">
        <el-option label="管理员手动" value="manual" />
        <el-option label="天盾拦截" value="shield" />
      </el-select>
      <el-select v-model="filters.scope" clearable placeholder="全部范围" style="width: 140px" @change="loadList">
        <el-option label="全局黑名单池" value="global" />
        <el-option label="本账号专属" value="local" />
      </el-select>
      <el-button type="primary" plain @click="loadList">查询</el-button>
    </div>

    <div class="app-card table-card">
      <el-table v-if="!appStore.isMobile" :data="rows" v-loading="loading" stripe style="width: 100%" empty-text="暂无黑名单记录">
        <el-table-column prop="phone" label="号码" min-width="140" class-name="tabular" />
        <el-table-column label="范围" width="120">
          <template #default="{ row }">
            <el-tag size="small" :type="row.isGlobal ? 'danger' : 'info'">
              {{ row.isGlobal ? '全局黑名单' : '账号黑名单' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="来源" width="110">
          <template #default="{ row }">
            <el-tag size="small" :type="row.source === 'shield' ? 'warning' : 'primary'" effect="plain">
              {{ row.source === 'shield' ? '天盾自动' : '手动添加' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="reason" label="加黑原因" min-width="180" show-overflow-tooltip />
        <el-table-column label="到期时间" width="160" class-name="tabular">
          <template #default="{ row }">{{ row.expireAt ? fmtTime(row.expireAt) : '永久有效' }}</template>
        </el-table-column>
        <el-table-column label="添加时间" width="160" class-name="tabular">
          <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column v-if="appStore.isAdmin" label="操作" width="84" align="center">
          <template #default="{ row }">
            <el-button
              v-if="appStore.isSuperAdmin || !row.isGlobal"
              link
              type="danger"
              size="small"
              @click="removeRow(row)"
            >移出</el-button>
            <span v-else class="muted">只读</span>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list" v-loading="loading">
        <div v-for="row in rows" :key="row.id" class="mobile-item">
          <div class="m-top">
            <strong class="tabular">{{ row.phone }}</strong>
            <el-tag size="small" :type="row.isGlobal ? 'danger' : 'info'">{{ row.isGlobal ? '全局' : '账号' }}</el-tag>
          </div>
          <div class="m-meta">
            <span>来源：{{ row.source === 'shield' ? '天盾自动' : '手动添加' }}</span>
            <span>到期：{{ row.expireAt ? fmtTime(row.expireAt) : '永久' }}</span>
          </div>
          <div class="m-reason">{{ row.reason || '-' }}</div>
          <div v-if="appStore.isAdmin && (appStore.isSuperAdmin || !row.isGlobal)" class="m-actions">
            <el-button class="touch-btn" type="danger" plain @click="removeRow(row)">移出黑名单</el-button>
          </div>
        </div>
        <el-empty v-if="!rows.length" description="暂无黑名单记录" />
      </div>
    </div>

    <!-- 批量新增弹窗 -->
    <el-dialog v-model="addDialog" title="新增通话黑名单" width="min(500px, 94vw)" destroy-on-close>
      <el-form label-position="top" :model="addForm">
        <el-form-item label="拦截号码（支持批量，逗号或换行分隔）" required>
          <el-input v-model="addForm.phones" type="textarea" :rows="4" placeholder="13800138000&#10;13900139000" />
        </el-form-item>
        <div class="form-grid-2">
          <el-form-item v-if="appStore.isSuperAdmin" label="写入全局黑名单池">
            <el-switch v-model="addForm.isGlobal" />
          </el-form-item>
          <el-form-item label="有效天数（0 为永久）">
            <el-input-number v-model="addForm.validDays" :min="0" :max="3650" style="width: 100%" />
          </el-form-item>
        </div>
        <el-form-item label="加黑原因">
          <el-input v-model="addForm.reason" placeholder="如 客户拒绝回访 / 投诉风险" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="addDialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitAdd">确认加黑</el-button>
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
import type { BlacklistEntryItem } from '@/types/domain'

const appStore = useAppStore()
const loading = ref(false)
const saving = ref(false)
const rows = ref<BlacklistEntryItem[]>([])
const addDialog = ref(false)

const filters = reactive({
  q: '',
  source: '',
  scope: '' as '' | 'global' | 'local'
})

const addForm = reactive({
  phones: '',
  reason: '管理员手动加黑',
  isGlobal: true,
  validDays: 0
})

function fmtTime(raw: string | null) {
  if (!raw) return '-'
  return raw.replace('T', ' ').slice(0, 19)
}

async function loadList() {
  loading.value = true
  try {
    const isGlobal = filters.scope === 'global' ? true : filters.scope === 'local' ? false : null
    rows.value = await adminApi.listBlacklist({ q: filters.q, source: filters.source, isGlobal })
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

function openAdd() {
  Object.assign(addForm, { phones: '', reason: '管理员手动加黑', isGlobal: appStore.isSuperAdmin, validDays: 0 })
  addDialog.value = true
}

async function submitAdd() {
  if (!addForm.phones.trim()) {
    ElMessage.warning('请输入至少一个号码')
    return
  }
  saving.value = true
  try {
    const res = await adminApi.addBlacklist({
      phones: addForm.phones,
      reason: addForm.reason,
      isGlobal: addForm.isGlobal,
      validDays: addForm.validDays > 0 ? addForm.validDays : null
    })
    ElMessage.success(`成功加黑 ${res.addedCount} 条${res.skippedCount ? `（重复跳过 ${res.skippedCount} 条）` : ''}`)
    addDialog.value = false
    await loadList()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function removeRow(row: BlacklistEntryItem) {
  try {
    await ElMessageBox.confirm(`确认将号码「${row.phone}」移出黑名单？`, '移出确认', { type: 'warning' })
    await adminApi.deleteBlacklist(row.id)
    ElMessage.success('已移出黑名单')
    await loadList()
  } catch (e) {
    if (e !== 'cancel' && e !== 'close') {
      ElMessage.error((e as Error).message)
    }
  }
}

onMounted(loadList)
</script>

<style scoped>
.page-wrap { display: flex; flex-direction: column; gap: 14px; }
.page-header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.page-title-row { display: flex; align-items: center; gap: 8px; }
.page-title { margin: 0; font-size: 18px; font-weight: 700; }
.header-actions { display: flex; gap: 8px; }
.filter-card { padding: 12px 14px; display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.table-card { padding: 14px; }
.form-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item { border: 1px solid var(--app-border); border-radius: 10px; padding: 12px; display: flex; flex-direction: column; gap: 8px; }
.m-top { display: flex; align-items: center; justify-content: space-between; }
.m-meta { display: flex; flex-wrap: wrap; gap: 12px; font-size: 12px; color: var(--app-text-secondary); }
.m-reason { font-size: 13px; }
.m-actions { display: flex; justify-content: flex-end; }
.touch-btn { min-height: 36px; padding: 6px 12px; }
.muted { color: var(--app-text-muted); font-size: 12px; }
@media (max-width: 767px) { .form-grid-2 { grid-template-columns: 1fr; } }
</style>
