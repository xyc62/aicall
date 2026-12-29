<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">账号与权限管理</h1>
        <InfoTip
          :text="appStore.isSuperAdmin
            ? '平台超管可按账号勾选该账号可访问的操作目录，未单独配置的账号按角色默认开放。'
            : '可创建企业管理员与普通坐席，删除员工时自动解绑其名下线路。'"
        />
      </div>
      <div class="header-actions">
        <el-select
          v-if="appStore.isSuperAdmin"
          v-model="selectedTenantId"
          clearable
          placeholder="全部企业"
          style="width: 180px"
          @change="loadUsers"
        >
          <el-option v-for="t in tenants" :key="t.id" :label="`${t.name} (${t.code})`" :value="t.id" />
        </el-select>
        <el-button @click="loadUsers" :loading="loading">刷新</el-button>
        <el-button type="primary" @click="openCreate">新增账号</el-button>
      </div>
    </div>

    <div class="app-card table-card">
      <!-- 桌面端表格 -->
      <el-table v-if="!appStore.isMobile" :data="users" v-loading="loading" stripe style="width: 100%" empty-text="暂无账号数据">
        <el-table-column v-if="appStore.isSuperAdmin" prop="tenantName" label="所属企业" min-width="130">
          <template #default="{ row }">{{ row.tenantName || `#${row.tenantId}` }}</template>
        </el-table-column>
        <el-table-column prop="username" label="账号" min-width="120" />
        <el-table-column prop="displayName" label="姓名" min-width="110" />
        <el-table-column label="角色" width="120">
          <template #default="{ row }">
            <el-tag :type="roleTagType(row.role)" size="small">
              {{ roleLabel(row.role) }}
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
        <el-table-column label="操作目录" min-width="140">
          <template #default="{ row }">
            <el-tag v-if="row.role === 'SUPER_ADMIN'" size="small" type="danger" effect="plain">全部目录</el-tag>
            <el-tag v-else-if="row.allowedMenus == null" size="small" type="info" effect="plain">
              默认全部 ({{ defaultCount(row.role) }}项)
            </el-tag>
            <el-tag v-else size="small" type="primary" effect="plain">
              自定义 ({{ row.allowedMenus.length }}/{{ defaultCount(row.role) }}项)
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="260" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
            <el-button
              v-if="appStore.isSuperAdmin && row.role !== 'SUPER_ADMIN'"
              link
              type="primary"
              size="small"
              @click="openMenuDrawer(row)"
            >
              操作目录
            </el-button>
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
            <el-tag :type="roleTagType(row.role)" size="small">
              {{ roleLabel(row.role) }}
            </el-tag>
          </div>
          <div class="m-meta">
            <span v-if="appStore.isSuperAdmin">企业：{{ row.tenantName || `#${row.tenantId}` }}</span>
            <span>坐席号：{{ row.seatNumber || '-' }}</span>
            <span>绑定线路：{{ row.lines.length }} 条</span>
            <span>目录：{{ menuSummaryText(row) }}</span>
          </div>
          <div class="m-actions">
            <el-switch :model-value="row.enabled" @change="toggleEnabled(row, Boolean($event))" />
            <div class="m-btns">
              <el-button class="touch-btn" @click="openEdit(row)">编辑</el-button>
              <el-button
                v-if="appStore.isSuperAdmin && row.role !== 'SUPER_ADMIN'"
                class="touch-btn"
                type="primary"
                plain
                @click="openMenuDrawer(row)"
              >
                目录
              </el-button>
              <el-button class="touch-btn" type="warning" plain @click="openResetPwd(row)">改密</el-button>
              <el-button class="touch-btn" type="danger" plain @click="handleDelete(row)">删除</el-button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 新增 / 编辑弹窗 -->
    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑账号' : '新增账号'" width="min(520px, 94vw)" destroy-on-close>
      <el-form label-position="top" :model="form">
        <el-form-item v-if="appStore.isSuperAdmin && !editingId" label="所属企业" required>
          <el-select v-model="form.tenantId" style="width: 100%" placeholder="选择所属企业">
            <el-option v-for="t in tenants" :key="t.id" :label="`${t.name} (${t.code})`" :value="t.id" />
          </el-select>
        </el-form-item>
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
              <el-option label="企业管理员 (TENANT_ADMIN)" value="TENANT_ADMIN" />
              <el-option v-if="appStore.isSuperAdmin" label="平台超管 (SUPER_ADMIN)" value="SUPER_ADMIN" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="!editingId" label="初始密码（≥6位）" required>
            <el-input v-model="form.password" type="password" show-password />
          </el-form-item>
          <el-form-item v-else label="CTI 坐席号">
            <el-input v-model="form.seatNumber" placeholder="如 10004_1001" />
          </el-form-item>
        </div>
        <div v-if="showCustomMenuSwitch" class="custom-menu-box">
          <div class="custom-menu-head">
            <div>
              <div class="custom-menu-title">自定义操作目录</div>
              <div class="muted">关闭时按角色默认全量开放</div>
            </div>
            <el-switch v-model="customMenus" />
          </div>
          <div v-if="customMenus" class="custom-menu-body">
            <div v-for="mod in customMenuModules" :key="mod.key" class="menu-module compact">
              <div class="menu-module-head">
                <el-checkbox
                  :model-value="isAllSelected(customSelected, modulePaths(mod.key, customMenuModules))"
                  :indeterminate="isPartial(customSelected, modulePaths(mod.key, customMenuModules))"
                  @change="togglePaths(customSelected, modulePaths(mod.key, customMenuModules), Boolean($event))"
                >
                  <span class="menu-module-title">{{ mod.label }}</span>
                </el-checkbox>
                <span class="menu-module-count tabular">
                  {{ countSelected(customSelected, modulePaths(mod.key, customMenuModules)) }}/{{ modulePaths(mod.key, customMenuModules).length }}
                </span>
              </div>
              <div v-for="group in mod.groups" :key="group.label" class="menu-group">
                <div class="menu-group-label">{{ group.label }}</div>
                <div class="menu-grid">
                  <el-checkbox
                    v-for="item in group.items"
                    :key="item.path"
                    class="menu-item"
                    :model-value="customSelected.includes(item.path)"
                    @change="togglePaths(customSelected, [item.path], Boolean($event))"
                  >
                    {{ item.title }}
                  </el-checkbox>
                </div>
              </div>
            </div>
          </div>
        </div>
        <el-form-item v-if="!editingId" label="CTI 坐席号">
          <el-input v-model="form.seatNumber" placeholder="如 10004_1001（选填，全平台唯一）" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitUser">保存</el-button>
      </template>
    </el-dialog>

    <!-- 配置操作目录抽屉 -->
    <el-drawer
      v-model="menuDrawerVisible"
      class="menu-perm-drawer"
      :size="appStore.isMobile ? '100%' : '560px'"
      title="配置操作目录"
      destroy-on-close
    >
      <div v-if="menuTarget" class="menu-drawer-head">
        <div class="menu-drawer-account">
          <span class="menu-drawer-name">{{ menuTarget.displayName }}</span>
          <span class="muted">@{{ menuTarget.username }}</span>
          <el-tag :type="roleTagType(menuTarget.role)" size="small">{{ roleLabel(menuTarget.role) }}</el-tag>
        </div>
        <div class="menu-drawer-tools">
          <span class="menu-drawer-count tabular">已选 {{ menuSelected.length }} / {{ menuTotalCount }} 项</span>
          <el-button size="small" @click="togglePaths(menuSelected, menuAllPaths, true)">全选</el-button>
          <el-button size="small" :loading="menuSaving" @click="resetMenuDefault">恢复默认</el-button>
        </div>
      </div>

      <div class="menu-drawer-body">
        <div v-for="mod in menuModules" :key="mod.key" class="menu-module">
          <div class="menu-module-head">
            <el-checkbox
              :model-value="isAllSelected(menuSelected, modulePaths(mod.key))"
              :indeterminate="isPartial(menuSelected, modulePaths(mod.key))"
              @change="togglePaths(menuSelected, modulePaths(mod.key), Boolean($event))"
            >
              <span class="menu-module-title">{{ mod.label }}</span>
            </el-checkbox>
            <span class="menu-module-count tabular">
              {{ countSelected(menuSelected, modulePaths(mod.key)) }}/{{ modulePaths(mod.key).length }}
            </span>
          </div>
          <div v-for="group in mod.groups" :key="group.label" class="menu-group">
            <div class="menu-group-label">{{ group.label }}</div>
            <div class="menu-grid">
              <el-checkbox
                v-for="item in group.items"
                :key="item.path"
                class="menu-item"
                :model-value="menuSelected.includes(item.path)"
                @change="togglePaths(menuSelected, [item.path], Boolean($event))"
              >
                {{ item.title }}
              </el-checkbox>
            </div>
          </div>
        </div>
      </div>

      <template #footer>
        <div class="menu-drawer-footer">
          <el-button @click="menuDrawerVisible = false">取消</el-button>
          <el-button type="primary" :loading="menuSaving" @click="saveMenuConfig">保存配置</el-button>
        </div>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { adminApi } from '@/api/admin'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import {
  getAssignableMenuModules,
  getDefaultMenuPaths,
  type AssignableMenuModule
} from '@/config/menus'
import type { AdminTenantItem, AdminUserItem, TopModuleKey, UserRole } from '@/types/domain'

const appStore = useAppStore()
const users = ref<AdminUserItem[]>([])
const tenants = ref<AdminTenantItem[]>([])
const selectedTenantId = ref<number | null>(null)
const loading = ref(false)
const saving = ref(false)
const dialogVisible = ref(false)
const editingId = ref<number | null>(null)

const form = reactive({
  tenantId: 1 as number,
  username: '',
  displayName: '',
  password: '',
  role: 'EMPLOYEE' as UserRole,
  seatNumber: ''
})

function roleLabel(role: string) {
  if (role === 'SUPER_ADMIN') return '平台超管'
  if (role === 'TENANT_ADMIN' || role === 'ADMIN') return '企业管理员'
  return '普通坐席'
}

function roleTagType(role: string): 'danger' | 'warning' | 'info' {
  if (role === 'SUPER_ADMIN') return 'danger'
  if (role === 'TENANT_ADMIN' || role === 'ADMIN') return 'warning'
  return 'info'
}

/* ---------- 操作目录：通用勾选工具 ---------- */

function isAllSelected(selected: string[], paths: string[]): boolean {
  return paths.length > 0 && paths.every(path => selected.includes(path))
}

function isPartial(selected: string[], paths: string[]): boolean {
  return !isAllSelected(selected, paths) && paths.some(path => selected.includes(path))
}

function countSelected(selected: string[], paths: string[]): number {
  return paths.filter(path => selected.includes(path)).length
}

function togglePaths(selected: string[], paths: string[], checked: boolean) {
  const set = new Set(selected)
  paths.forEach(path => (checked ? set.add(path) : set.delete(path)))
  selected.splice(0, selected.length, ...set)
}

function modulePaths(key: TopModuleKey, modules: AssignableMenuModule[] = menuModules.value): string[] {
  return modules
    .filter(mod => mod.key === key)
    .flatMap(mod => mod.groups.flatMap(group => group.items.map(item => item.path)))
}

function defaultCount(role: string): number {
  return role === 'SUPER_ADMIN' ? 0 : getDefaultMenuPaths(role).length
}

function menuSummaryText(row: AdminUserItem): string {
  if (row.role === 'SUPER_ADMIN') return '全部目录'
  if (row.allowedMenus == null) return `默认全部 (${defaultCount(row.role)})`
  return `自定义 (${row.allowedMenus.length}/${defaultCount(row.role)})`
}

/* ---------- 操作目录：独立配置抽屉 ---------- */

const menuDrawerVisible = ref(false)
const menuTarget = ref<AdminUserItem | null>(null)
const menuSelected = ref<string[]>([])
const menuSaving = ref(false)

const menuModules = computed<AssignableMenuModule[]>(() => getAssignableMenuModules(menuTarget.value?.role))
const menuAllPaths = computed(() => menuModules.value.reduce((acc: string[], mod) => acc.concat(modulePaths(mod.key)), []))
const menuTotalCount = computed(() => menuModules.value.reduce((sum, mod) => sum + modulePaths(mod.key).length, 0))

function openMenuDrawer(row: AdminUserItem) {
  menuTarget.value = row
  const defaults = getDefaultMenuPaths(row.role)
  menuSelected.value = row.allowedMenus == null ? [...defaults] : row.allowedMenus.filter(path => defaults.includes(path))
  menuDrawerVisible.value = true
}

async function saveMenuConfig() {
  if (!menuTarget.value) return
  if (menuSelected.value.length === 0) {
    ElMessage.warning('请至少保留一个可访问的操作目录')
    return
  }
  menuSaving.value = true
  try {
    await adminApi.updateUser(menuTarget.value.id, { allowedMenus: [...menuSelected.value] })
    ElMessage.success('操作目录已保存并立即生效')
    menuDrawerVisible.value = false
    await loadUsers()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    menuSaving.value = false
  }
}

async function resetMenuDefault() {
  if (!menuTarget.value) return
  menuSaving.value = true
  try {
    await adminApi.updateUser(menuTarget.value.id, { resetAllowedMenus: true })
    ElMessage.success('已恢复为角色默认操作目录')
    menuDrawerVisible.value = false
    await loadUsers()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    menuSaving.value = false
  }
}

/* ---------- 新增账号：自定义操作目录 ---------- */

const customMenus = ref(false)
const customSelected = ref<string[]>([])

const showCustomMenuSwitch = computed(
  () => appStore.isSuperAdmin && !editingId.value && form.role !== 'SUPER_ADMIN'
)
const customMenuModules = computed<AssignableMenuModule[]>(() => getAssignableMenuModules(form.role))

watch(
  () => form.role,
  role => {
    if (editingId.value) return
    customSelected.value = getDefaultMenuPaths(role)
  }
)

async function loadUsers() {
  loading.value = true
  try {
    if (appStore.isSuperAdmin && !tenants.value.length) {
      tenants.value = await adminApi.listTenants()
    }
    users.value = await adminApi.listUsers(selectedTenantId.value)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingId.value = null
  Object.assign(form, {
    tenantId: selectedTenantId.value || appStore.user?.tenantId || 1,
    username: '',
    displayName: '',
    password: '',
    role: 'EMPLOYEE',
    seatNumber: ''
  })
  customMenus.value = false
  customSelected.value = getDefaultMenuPaths(form.role)
  dialogVisible.value = true
}

function openEdit(row: AdminUserItem) {
  editingId.value = row.id
  Object.assign(form, {
    tenantId: row.tenantId,
    username: row.username,
    displayName: row.displayName,
    password: '',
    role: row.role === 'ADMIN' ? 'TENANT_ADMIN' : row.role,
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
      const useCustomMenus = showCustomMenuSwitch.value && customMenus.value
      if (useCustomMenus && customSelected.value.length === 0) {
        ElMessage.warning('请至少保留一个可访问的操作目录')
        return
      }
      await adminApi.createUser({
        tenantId: appStore.isSuperAdmin ? form.tenantId : undefined,
        username: form.username,
        displayName: form.displayName,
        password: form.password,
        role: form.role,
        seatNumber: form.seatNumber,
        allowedMenus: useCustomMenus ? [...customSelected.value] : undefined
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
.header-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.table-card { padding: 14px; }
.chip-row { display: flex; flex-wrap: wrap; gap: 6px; }
.muted { color: var(--app-text-muted); font-size: 12px; }
.form-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item { border: 1px solid var(--app-border); border-radius: 10px; padding: 12px; display: flex; flex-direction: column; gap: 8px; }
.m-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.m-actions { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; }
.m-title { display: flex; align-items: baseline; gap: 6px; }
.m-meta { display: flex; flex-wrap: wrap; gap: 12px; font-size: 12px; color: var(--app-text-secondary); }
.m-btns { display: flex; flex-wrap: wrap; gap: 6px; }
.m-btns .el-button + .el-button { margin-left: 0; }
.touch-btn { min-height: 36px; padding: 6px 12px; }
@media (max-width: 767px) { .form-grid-2 { grid-template-columns: 1fr; } }

/* 操作目录 */
.custom-menu-box { border: 1px solid var(--app-border); border-radius: 8px; padding: 10px 12px; margin-bottom: 14px; }
.custom-menu-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.custom-menu-title { font-size: 13px; font-weight: 600; color: var(--app-text); }
.custom-menu-body { display: flex; flex-direction: column; gap: 8px; margin-top: 10px; border-top: 1px solid var(--app-border); padding-top: 10px; }
.menu-drawer-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px 12px; padding-bottom: 10px; margin-bottom: 10px; border-bottom: 1px solid var(--app-border); }
.menu-drawer-account { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; min-width: 0; }
.menu-drawer-name { font-size: 14px; font-weight: 700; color: var(--app-text); }
.menu-drawer-tools { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.menu-drawer-count { font-size: 12px; color: var(--app-text-secondary); }
.menu-drawer-footer { display: flex; justify-content: flex-end; gap: 8px; }
.menu-module { border: 1px solid var(--app-border); border-radius: 10px; padding: 10px 12px; margin-bottom: 10px; background: var(--app-surface-subtle); }
.menu-module.compact { margin-bottom: 0; padding: 8px 10px; }
.menu-module-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 6px; }
.menu-module.compact .menu-module-head { margin-bottom: 4px; }
.menu-module-title { font-size: 13px; font-weight: 700; color: var(--app-text); }
.menu-module-count { font-size: 12px; color: var(--app-text-muted); flex-shrink: 0; }
.menu-group + .menu-group { margin-top: 6px; }
.menu-group-label { font-size: 12px; color: var(--app-text-muted); padding: 2px 0; }
.menu-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 2px 8px; }
.menu-item { min-height: 36px; margin-right: 0; }
.menu-item :deep(.el-checkbox__label) { font-size: 13px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
@media (max-width: 767px) {
  .menu-grid { grid-template-columns: 1fr; }
  .touch-btn { min-height: 40px; }
  .menu-item { min-height: 42px; }
}
:global(.menu-perm-drawer .el-drawer__body) { padding-top: 12px; padding-bottom: 16px; }
:global(.menu-perm-drawer .el-drawer__footer) { padding: 10px 20px; border-top: 1px solid var(--app-border); }
</style>
