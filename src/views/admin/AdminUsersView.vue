<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">账号与权限管理</h1>
        <InfoTip text="仅系统管理员可维护账号与角色；删除员工时自动解绑其名下线路，系统至少保留一名启用状态的管理员。" />
      </div>
      <div class="header-actions">
        <el-button @click="loadUsers" :loading="loading">刷新</el-button>
        <el-button type="primary" @click="openCreate">新增账号</el-button>
      </div>
    </div>

    <div class="app-card table-card">
      <!-- 桌面端表格 -->
      <el-table v-if="!appStore.isMobile" :data="users" v-loading="loading" stripe style="width: 100%">
        <el-table-column prop="username" label="账号" min-width="120" />
        <el-table-column prop="displayName" label="姓名" min-width="110" />
        <el-table-column label="角色" width="105">
          <template #default="{ row }">
            <el-tag :type="row.role === 'ADMIN' ? 'danger' : 'info'" size="small">
              {{ row.role === 'ADMIN' ? '管理员' : '普通坐席' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-switch :model-value="row.enabled" size="small" @change="toggleEnabled(row, Boolean($event))" />
          </template>
        </el-table-column>
        <el-table-column prop="seatNumber" label="CTI 坐席号" min-width="130">
          <template #default="{ row }">{{ row.seatNumber || '-' }}</template>
        </el-table-column>
        <el-table-column label="绑定线路" min-width="180">
          <template #default="{ row }">
            <div class="chip-row">
              <el-tag v-for="l in row.lines" :key="l.id" size="small" type="primary" effect="plain">{{ l.name }}</el-tag>
              <span v-if="!row.lines.length" class="muted">未绑定</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="210" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
            <el-button link type="warning" size="small" @click="openResetPwd(row)">重置密码</el-button>
            <el-button link type="danger" size="small" @click="handleDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <!-- 移动端单列卡片 -->
      <div v-else class="mobile-list" v-loading="loading">
        <div v-for="row in users" :key="row.id" class="mobile-item">
          <div class="m-top">
            <div class="m-title">
              <strong>{{ row.displayName }}</strong>
              <span class="muted">@{{ row.username }}</span>
            </div>
            <el-tag :type="row.role === 'ADMIN' ? 'danger' : 'info'" size="small">
              {{ row.role === 'ADMIN' ? '管理员' : '坐席' }}
            </el-tag>
          </div>
          <div class="m-meta">
            <span>坐席号：{{ row.seatNumber || '-' }}</span>
            <span>绑定线路：{{ row.lines.length }} 条</span>
          </div>
          <div class="m-actions">
            <el-switch :model-value="row.enabled" @change="toggleEnabled(row, Boolean($event))" />
            <div class="m-btns">
              <el-button class="touch-btn" @click="openEdit(row)">编辑</el-button>
              <el-button class="touch-btn" type="warning" plain @click="openResetPwd(row)">改密</el-button>
              <el-button class="touch-btn" type="danger" plain @click="handleDelete(row)">删除</el-button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 新增 / 编辑弹窗（不含意向推送配置） -->
    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑账号' : '新增账号'" width="min(500px, 94vw)" destroy-on-close>
      <el-form label-position="top" :model="form">
        <div class="form-grid-2">
          <el-form-item label="登录账号" required>
            <el-input v-model="form.username" :disabled="Boolean(editingId)" placeholder="如 zhangsan" />
          </el-form-item>
          <el-form-item label="显示名称">
            <el-input v-model="form.displayName" placeholder="如 张顾问" />
          </el-form-item>
        </div>
        <div class="form-grid-2">
          <el-form-item label="角色权限" required>
            <el-select v-model="form.role" style="width: 100%">
              <el-option label="普通坐席 (EMPLOYEE)" value="EMPLOYEE" />
              <el-option label="系统管理员 (ADMIN)" value="ADMIN" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="!editingId" label="初始密码（≥6位）" required>
            <el-input v-model="form.password" type="password" show-password />
          </el-form-item>
          <el-form-item v-else label="CTI 坐席号">
            <el-input v-model="form.seatNumber" placeholder="如 10004_1001" />
          </el-form-item>
        </div>
        <el-form-item v-if="!editingId" label="CTI 坐席号">
          <el-input v-model="form.seatNumber" placeholder="如 10004_1001（选填）" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitUser">保存</el-button>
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
import type { AdminUserItem } from '@/types/domain'

const appStore = useAppStore()
const users = ref<AdminUserItem[]>([])
const loading = ref(false)
const saving = ref(false)
const dialogVisible = ref(false)
const editingId = ref<number | null>(null)

const form = reactive({
  username: '',
  displayName: '',
  password: '',
  role: 'EMPLOYEE' as 'ADMIN' | 'EMPLOYEE',
  seatNumber: ''
})

async function loadUsers() {
  loading.value = true
  try {
    users.value = await adminApi.listUsers()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingId.value = null
  Object.assign(form, {
    username: '',
    displayName: '',
    password: '',
    role: 'EMPLOYEE',
    seatNumber: ''
  })
  dialogVisible.value = true
}

function openEdit(row: AdminUserItem) {
  editingId.value = row.id
  Object.assign(form, {
    username: row.username,
    displayName: row.displayName,
    password: '',
    role: row.role,
    seatNumber: row.seatNumber
  })
  dialogVisible.value = true
}

async function submitUser() {
  saving.value = true
  try {
    if (editingId.value) {
      await adminApi.updateUser(editingId.value, {
        displayName: form.displayName,
        role: form.role,
        seatNumber: form.seatNumber
      })
      ElMessage.success('账号已更新')
    } else {
      await adminApi.createUser({
        username: form.username,
        displayName: form.displayName,
        password: form.password,
        role: form.role,
        seatNumber: form.seatNumber
      })
      ElMessage.success('账号已创建')
    }
    dialogVisible.value = false
    await loadUsers()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function toggleEnabled(row: AdminUserItem, val: boolean) {
  try {
    await adminApi.updateUser(row.id, { enabled: val })
    row.enabled = val
    ElMessage.success(val ? '账号已启用' : '账号已停用')
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function openResetPwd(row: AdminUserItem) {
  try {
    const { value } = await ElMessageBox.prompt(`为「${row.displayName}」设置新密码（至少 6 位）`, '重置密码', {
      inputType: 'password',
      inputPattern: /^.{6,64}$/,
      inputErrorMessage: '密码长度需在 6–64 位之间'
    })
    await adminApi.resetPassword(row.id, value)
    ElMessage.success('密码已重置并吊销旧会话')
  } catch (e) {
    if (e !== 'cancel' && e !== 'close') {
      ElMessage.error((e as Error).message)
    }
  }
}

async function handleDelete(row: AdminUserItem) {
  try {
    await ElMessageBox.confirm(`删除账号「${row.username}」后，其名下线路将自动解绑。确认继续？`, '删除确认', {
      type: 'warning'
    })
    await adminApi.deleteUser(row.id)
    ElMessage.success('账号已删除')
    await loadUsers()
  } catch (e) {
    if (e !== 'cancel' && e !== 'close') {
      ElMessage.error((e as Error).message)
    }
  }
}

onMounted(loadUsers)
</script>

<style scoped>
.page-wrap { display: flex; flex-direction: column; gap: 14px; }
.page-header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.page-title-row { display: flex; align-items: center; gap: 8px; }
.page-title { margin: 0; font-size: 18px; font-weight: 700; }
.header-actions { display: flex; gap: 8px; }
.table-card { padding: 14px; }
.chip-row { display: flex; flex-wrap: wrap; gap: 6px; }
.muted { color: var(--app-text-muted); font-size: 12px; }
.form-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item { border: 1px solid var(--app-border); border-radius: 10px; padding: 12px; display: flex; flex-direction: column; gap: 8px; }
.m-top, .m-actions { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.m-title { display: flex; align-items: baseline; gap: 6px; }
.m-meta { display: flex; flex-wrap: wrap; gap: 12px; font-size: 12px; color: var(--app-text-secondary); }
.m-btns { display: flex; gap: 6px; }
.touch-btn { min-height: 36px; padding: 6px 12px; }
@media (max-width: 767px) { .form-grid-2 { grid-template-columns: 1fr; } }
</style>
