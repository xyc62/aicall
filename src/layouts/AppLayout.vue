<template>
  <div class="shell-root">
    <!-- 顶部栏 -->
    <header class="topbar">
      <div class="topbar-left">
        <el-button
          v-if="appStore.isMobile"
          text
          circle
          aria-label="展开导航菜单"
          @click="appStore.mobileDrawerOpen = true"
        >
          <el-icon :size="18"><Menu /></el-icon>
        </el-button>

        <div class="brand" @click="go(appStore.firstAllowedRoute())">
          <span class="brand-logo">AI</span>
          <span class="brand-name">智能语音企业平台</span>
        </div>

        <div v-if="appStore.allowedTopModules.length > 0" class="top-mod-switch desktop-only">
          <button
            v-if="appStore.allowedTopModules.includes('workbench')"
            type="button"
            class="top-mod-btn"
            :class="{ active: appStore.topModule === 'workbench' }"
            @click="switchTopModule('workbench')"
          >
            AI工作台
          </button>
          <button
            v-if="appStore.allowedTopModules.includes('crm')"
            type="button"
            class="top-mod-btn"
            :class="{ active: appStore.topModule === 'crm' }"
            @click="switchTopModule('crm')"
          >
            客户中心
          </button>
          <button
            v-if="appStore.allowedTopModules.includes('admin')"
            type="button"
            class="top-mod-btn"
            :class="{ active: appStore.topModule === 'admin' }"
            @click="switchTopModule('admin')"
          >
            系统管理
          </button>
        </div>

        <button v-if="appStore.hasMenuAccess('/call/calling')" type="button" class="calling-pill desktop-only" @click="go('/call/calling')">
          <span class="pulse-dot" />
          <span>正在呼叫</span>
        </button>
      </div>

      <div class="topbar-right">
        <el-select
          v-if="appStore.isSuperAdmin && appStore.tenants.length > 0"
          :model-value="appStore.activeTenantId"
          size="small"
          class="tenant-switcher desktop-only"
          :class="{ 'is-foreign-tenant': appStore.activeTenantId !== 1 }"
          placeholder="切换企业视角"
          @change="handleSwitchTenant"
        >
          <el-option
            v-for="t in appStore.tenants"
            :key="t.id"
            :label="`视角：${t.name}`"
            :value="t.id"
          />
        </el-select>

        <el-tooltip v-if="appStore.hasMenuAccess('/crm/workremain')" content="工作提醒" placement="bottom">
          <el-button class="desktop-only" text circle aria-label="工作提醒" @click="go('/crm/workremain')">
            <el-icon :size="16"><Bell /></el-icon>
          </el-button>
        </el-tooltip>

        <el-tooltip :content="appStore.isDark ? '切换浅色主题' : '切换深色主题'" placement="bottom">
          <el-button text circle :aria-label="appStore.isDark ? '切换浅色主题' : '切换深色主题'" @click="appStore.toggleTheme()">
            <el-icon :size="16">
              <Sunny v-if="appStore.isDark" />
              <Moon v-else />
            </el-icon>
          </el-button>
        </el-tooltip>

        <el-dropdown trigger="click" @command="handleUserCommand">
          <button type="button" class="avatar-chip">
            <span class="avatar-circle">{{ userInitial }}</span>
            <span class="desktop-only">{{ appStore.user?.displayName || '未登录' }}</span>
          </button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item disabled>
                {{
                  appStore.isSuperAdmin
                    ? '平台超管 (SUPER_ADMIN)'
                    : appStore.isTenantAdmin
                      ? '企业管理员 (TENANT_ADMIN)'
                      : '普通坐席 (EMPLOYEE)'
                }}
              </el-dropdown-item>
              <el-dropdown-item v-if="appStore.user?.tenantName" disabled>
                所属企业：{{ appStore.user.tenantName }}
              </el-dropdown-item>
              <el-dropdown-item v-if="appStore.hasMenuAccess('/call/calling')" command="calling" divided>正在呼叫监看</el-dropdown-item>
              <el-dropdown-item v-if="appStore.allowedTopModules.includes('admin')" command="admin">进入系统管理</el-dropdown-item>
              <el-dropdown-item command="logout" divided>退出登录</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </header>

    <!-- 主体区 -->
    <div class="shell-body">
      <!-- 桌面侧边栏 -->
      <aside v-if="!appStore.isMobile" class="sidebar" :class="{ collapsed: appStore.sidebarCollapsed }">
        <div class="sidebar-scroll">
          <template v-for="group in currentNavGroups" :key="group.label">
            <div class="nav-group-label">{{ appStore.sidebarCollapsed ? group.short : group.label }}</div>
            <button
              v-for="item in group.items"
              :key="item.path"
              type="button"
              class="nav-item"
              :class="{ active: route.path === item.path }"
              :title="item.title"
              @click="go(item.path)"
            >
              <el-icon :size="16"><component :is="item.icon" /></el-icon>
              <span v-if="!appStore.sidebarCollapsed" class="nav-text">{{ item.title }}</span>
              <span
                v-if="!appStore.sidebarCollapsed && item.badge !== undefined"
                class="nav-badge tabular"
              >
                {{ item.badge }}
              </span>
            </button>
          </template>
        </div>
        <div class="sidebar-footer">
          <el-button
            text
            circle
            :title="appStore.sidebarCollapsed ? '展开侧栏' : '收起侧栏'"
            @click="appStore.sidebarCollapsed = !appStore.sidebarCollapsed"
          >
            <el-icon><Expand v-if="appStore.sidebarCollapsed" /><Fold v-else /></el-icon>
          </el-button>
        </div>
      </aside>

      <!-- 移动端导航抽屉 -->
      <el-drawer
        v-model="appStore.mobileDrawerOpen"
        direction="ltr"
        size="264px"
        :with-header="false"
      >
        <div class="mobile-nav-inner">
          <div v-if="appStore.allowedTopModules.length > 0" class="mobile-mod-tabs">
            <button
              v-if="appStore.allowedTopModules.includes('workbench')"
              type="button"
              class="top-mod-btn"
              :class="{ active: appStore.topModule === 'workbench' }"
              @click="switchTopModule('workbench', false)"
            >
              AI工作台
            </button>
            <button
              v-if="appStore.allowedTopModules.includes('crm')"
              type="button"
              class="top-mod-btn"
              :class="{ active: appStore.topModule === 'crm' }"
              @click="switchTopModule('crm', false)"
            >
              客户中心
            </button>
            <button
              v-if="appStore.allowedTopModules.includes('admin')"
              type="button"
              class="top-mod-btn"
              :class="{ active: appStore.topModule === 'admin' }"
              @click="switchTopModule('admin', false)"
            >
              系统管理
            </button>
          </div>
          <div class="sidebar-scroll">
            <template v-for="group in currentNavGroups" :key="group.label">
              <div class="nav-group-label">{{ group.label }}</div>
              <button
                v-for="item in group.items"
                :key="item.path"
                type="button"
                class="nav-item"
                :class="{ active: route.path === item.path }"
                @click="go(item.path)"
              >
                <el-icon :size="16"><component :is="item.icon" /></el-icon>
                <span class="nav-text">{{ item.title }}</span>
                <span v-if="item.badge !== undefined" class="nav-badge tabular">{{ item.badge }}</span>
              </button>
            </template>
          </div>
        </div>
      </el-drawer>

      <!-- 主内容路由视图 -->
      <main class="main-viewport">
        <router-view :key="appStore.activeTenantId" />
      </main>
    </div>

    <!-- 移动端底部安全区导航（按菜单权限动态生成） -->
    <nav
      v-if="appStore.isMobile && mobileBottomItems.length > 0"
      class="mobile-bottom-nav"
      aria-label="移动端主导航"
      :style="{ gridTemplateColumns: `repeat(${mobileBottomItems.length}, 1fr)` }"
    >
      <button
        v-for="item in mobileBottomItems"
        :key="item.path"
        type="button"
        class="mobile-bottom-btn"
        :class="{ active: item.active }"
        @click="go(item.path)"
      >
        <el-icon :size="18"><component :is="item.icon" /></el-icon>
        <span>{{ item.label }}</span>
      </button>
    </nav>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, watch, type Component } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  Bell,
  ChatDotRound,
  Cpu,
  DataAnalysis,
  Document,
  Expand,
  Fold,
  HomeFilled,
  List,
  Menu,
  Moon,
  Phone,
  PhoneFilled,
  PriceTag,
  Setting,
  Sunny,
  UserFilled,
  Wallet,
  Warning
} from '@element-plus/icons-vue'
import { useAppStore } from '@/stores/app'
import { useAiCallStore } from '@/stores/aicall'
import type { TopModuleKey } from '@/types/domain'

const route = useRoute()
const router = useRouter()
const appStore = useAppStore()
const aiStore = useAiCallStore()

const userInitial = computed(() => (appStore.user?.displayName || appStore.user?.username || 'A').charAt(0).toUpperCase())

interface NavItemDef {
  path: string
  title: string
  icon: Component
  badge?: number
}

interface NavGroupDef {
  label: string
  short: string
  items: NavItemDef[]
}

/** 仅保留当前账号有权限访问的菜单项，并剔除空分组 */
function filterNavGroups(groups: NavGroupDef[]): NavGroupDef[] {
  return groups
    .map(group => ({ ...group, items: group.items.filter(item => appStore.hasMenuAccess(item.path)) }))
    .filter(group => group.items.length > 0)
}

const allNavGroups = computed<NavGroupDef[]>(() => {
  if (appStore.topModule === 'admin' && appStore.isAdmin) {
    if (appStore.isSuperAdmin) {
      return [
        {
          label: '租户与账号',
          short: '租户',
          items: [
            { path: '/admin/tenants', title: '企业租户管理', icon: HomeFilled },
            { path: '/admin/users', title: '账号与权限', icon: UserFilled },
            { path: '/admin/lines', title: 'SIP/WS线路', icon: Phone },
            { path: '/admin/engines', title: 'AI引擎配置', icon: Setting }
          ]
        },
        {
          label: '对话策略',
          short: '对话',
          items: [{ path: '/admin/keywords', title: '系统关键词', icon: ChatDotRound }]
        },
        {
          label: '风控与拦截',
          short: '风控',
          items: [
            { path: '/admin/shield', title: '天盾拦截配置', icon: Warning },
            { path: '/admin/blacklist', title: '通话黑名单', icon: Warning }
          ]
        },
        {
          label: '语音与观测',
          short: '观测',
          items: [
            { path: '/admin/voices', title: '音色克隆审核', icon: Cpu },
            { path: '/admin/monitor', title: '系统监控审计', icon: DataAnalysis }
          ]
        }
      ]
    }
    return [
      {
        label: '企业管理',
        short: '企业',
        items: [
          { path: '/admin/users', title: '账号与权限', icon: UserFilled },
          { path: '/admin/lines', title: '企业线路分配', icon: Phone }
        ]
      },
      {
        label: '风控与语音',
        short: '风控',
        items: [
          { path: '/admin/blacklist', title: '通话黑名单', icon: Warning },
          { path: '/admin/voices', title: '音色克隆审核', icon: Cpu }
        ]
      }
    ]
  }
  if (appStore.topModule === 'crm') {
    return [
      {
        label: '客户中心',
        short: '客户',
        items: [
          { path: '/crm/mycustomer', title: '我的客户', icon: UserFilled },
          { path: '/crm/sea', title: '客户公海', icon: UserFilled },
          { path: '/crm/workremain', title: '工作提醒', icon: Bell },
          { path: '/crm/dialrecord', title: '通话记录', icon: Phone }
        ]
      }
    ]
  }
  return [
    {
      label: '总览',
      short: '总览',
      items: [{ path: '/mymain/main', title: '我的主页', icon: HomeFilled }]
    },
    {
      label: 'AI呼叫中心',
      short: '呼叫',
      items: [
        { path: '/call/calling', title: '正在呼叫', icon: PhoneFilled },
        { path: '/dialcenter/multtask', title: '多任务呼叫', icon: Phone },
        { path: '/dialcenter/callout', title: '呼出记录', icon: List },
        { path: '/masscall/calllist', title: '名单数据', icon: Document },
        { path: '/dialcenter/callin', title: '呼入接待', icon: Phone },
        { path: '/dialcenter/dayshieldmanage', title: '天盾拦截', icon: Warning },
        { path: '/dialcenter/callblackmanage', title: '通话黑名单', icon: Warning }
      ]
    },
    {
      label: 'AI引擎',
      short: '引擎',
      items: [
        { path: '/bot/botview', title: 'BOT管理', icon: Cpu, badge: aiStore.botLoaded ? aiStore.scripts.length : undefined },
        { path: '/bot/semantemelabel', title: '语义标签', icon: PriceTag }
      ]
    },
    {
      label: '统计与系统',
      short: '统计',
      items: [
        { path: '/statistic/mobilestatistic', title: '通话统计', icon: DataAnalysis },
        { path: '/statistic/financialOverview', title: '财务状况', icon: Wallet },
        { path: '/statistic/expensereport', title: '消费报表', icon: Document },
        { path: '/set/apiandpush', title: '对接与推送', icon: Setting },
        { path: '/communicate/logsmanage', title: '日志分析', icon: List }
      ]
    }
  ]
})

const currentNavGroups = computed<NavGroupDef[]>(() => filterNavGroups(allNavGroups.value))

/** 移动端底部导航可见项（按菜单权限过滤） */
const mobileBottomItems = computed(() => {
  const defs = [
    { path: '/mymain/main', label: '主页', icon: HomeFilled, active: route.path === '/mymain/main' },
    { path: '/call/calling', label: '正在呼叫', icon: PhoneFilled, active: route.path === '/call/calling' || route.path.startsWith('/dialcenter') },
    { path: '/bot/botview', label: 'BOT话术', icon: Cpu, active: route.path.startsWith('/bot') },
    { path: '/crm/mycustomer', label: '客户', icon: UserFilled, active: route.path.startsWith('/crm') }
  ]
  return defs.filter(item => appStore.hasMenuAccess(item.path))
})

function go(path: string) {
  appStore.mobileDrawerOpen = false
  if (route.path === path && Object.keys(route.query).length === 0) return
  router.push(path)
}

function switchTopModule(mod: TopModuleKey, navigate = true) {
  appStore.topModule = mod
  if (navigate) go(appStore.firstAllowedRoute(mod))
}

async function handleSwitchTenant(tenantId: number) {
  await appStore.switchTenant(tenantId)
  const target = appStore.tenants.find(t => t.id === tenantId)
  ElMessage.success(`已切换至「${target?.name || `#${tenantId}`}」企业视角`)
}

onMounted(() => {
  if (appStore.isSuperAdmin) {
    void appStore.loadTenants()
  }
})

watch(
  () => appStore.isSuperAdmin,
  isSuper => {
    if (isSuper) void appStore.loadTenants(true)
  }
)

async function handleUserCommand(cmd: string) {
  if (cmd === 'calling') {
    go('/call/calling')
  } else if (cmd === 'admin') {
    switchTopModule('admin')
  } else if (cmd === 'logout') {
    await appStore.logout()
    router.push('/login')
  }
}
</script>

<style scoped>
.shell-root {
  height: 100%;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--app-bg);
}
.topbar {
  height: var(--topbar-h);
  background: var(--app-surface);
  border-bottom: 1px solid var(--app-border);
  padding: 0 16px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-shrink: 0;
  z-index: 30;
}
.topbar-left,
.topbar-right {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}
.tenant-switcher {
  width: 175px;
}
.tenant-switcher.is-foreign-tenant :deep(.el-select__wrapper) {
  box-shadow: 0 0 0 1px var(--el-color-warning) inset;
}
.brand {
  display: flex;
  align-items: center;
  gap: 9px;
  cursor: pointer;
  white-space: nowrap;
}
.brand-logo {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  background: linear-gradient(135deg, #2563eb, #0ea5e9);
  color: #fff;
  font-size: 13px;
  font-weight: 800;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.brand-name {
  font-size: 15px;
  font-weight: 700;
  color: var(--app-text);
}
.top-mod-switch,
.mobile-mod-tabs {
  display: inline-flex;
  gap: 4px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 3px;
}
.mobile-mod-tabs {
  display: flex;
  gap: 4px;
  margin-bottom: 10px;
}
.mobile-mod-tabs .top-mod-btn {
  flex: 1;
  min-width: 0;
  padding: 7px 6px;
  text-align: center;
  white-space: nowrap;
}
.top-mod-btn {
  border: none;
  background: transparent;
  color: var(--app-text-secondary);
  font-size: 13px;
  font-weight: 500;
  padding: 5px 12px;
  border-radius: 6px;
  cursor: pointer;
  transition: all 0.15s;
}
.top-mod-btn.active {
  background: var(--app-surface);
  color: var(--app-primary);
  box-shadow: var(--app-shadow-sm);
  font-weight: 600;
}
.calling-pill {
  border: none;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 11px;
  border-radius: 999px;
  background: var(--app-success-soft);
  color: var(--app-success);
  font-size: 12px;
  font-weight: 600;
}
.avatar-chip {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 3px 10px 3px 4px;
  border-radius: 999px;
  border: 1px solid var(--app-border);
  background: var(--app-surface-subtle);
  color: var(--app-text);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}
.avatar-circle {
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: var(--app-primary);
  color: #fff;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  font-weight: 700;
}
.shell-body {
  flex: 1;
  min-height: 0;
  display: flex;
  overflow: hidden;
}
.sidebar {
  width: var(--sidebar-w);
  background: var(--app-surface);
  border-right: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  flex-shrink: 0;
  transition: width 0.2s ease;
}
.sidebar.collapsed {
  width: var(--sidebar-collapsed-w);
}
.sidebar-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 8px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.nav-group-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--app-text-muted);
  padding: 10px 10px 4px;
  white-space: nowrap;
}
.sidebar.collapsed .nav-group-label {
  text-align: center;
  padding: 10px 0 4px;
  font-size: 10px;
}
.nav-item {
  width: 100%;
  min-height: 38px;
  padding: 0 10px;
  border: none;
  border-radius: 7px;
  background: transparent;
  color: var(--app-text-secondary);
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
  cursor: pointer;
  transition: all 0.15s;
  text-align: left;
}
.nav-item:hover {
  background: var(--app-surface-hover);
  color: var(--app-text);
}
.nav-item.active {
  background: var(--app-primary-soft);
  color: var(--app-primary);
  font-weight: 600;
}
.sidebar.collapsed .nav-item {
  justify-content: center;
  padding: 0;
}
.nav-text {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.nav-badge {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--app-surface-hover);
  color: var(--app-text-muted);
}
.sidebar-footer {
  padding: 8px;
  border-top: 1px solid var(--app-border);
  display: flex;
  justify-content: flex-end;
}
.sidebar.collapsed .sidebar-footer {
  justify-content: center;
}
.main-viewport {
  flex: 1;
  min-width: 0;
  overflow-y: auto;
  overflow-x: hidden;
  display: flex;
  flex-direction: column;
}
.mobile-nav-inner {
  height: 100%;
  display: flex;
  flex-direction: column;
}
.mobile-bottom-nav {
  height: calc(var(--mobile-bar-h) + env(safe-area-inset-bottom, 0px));
  padding-bottom: env(safe-area-inset-bottom, 0px);
  background: var(--app-surface);
  border-top: 1px solid var(--app-border);
  display: grid;
  flex-shrink: 0;
  z-index: 30;
}
.mobile-bottom-btn {
  border: none;
  background: transparent;
  color: var(--app-text-muted);
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 3px;
  font-size: 11px;
  min-height: 44px;
  cursor: pointer;
}
.mobile-bottom-btn.active {
  color: var(--app-primary);
  font-weight: 600;
}
</style>
