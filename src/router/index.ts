import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { ElMessage } from 'element-plus'
import { registerAuthHooks } from '@/api/http'
import { useAppStore } from '@/stores/app'

const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/LoginView.vue'),
    meta: { title: '账号登录', public: true }
  },
  {
    path: '/',
    component: () => import('@/layouts/AppLayout.vue'),
    redirect: () => useAppStore().firstAllowedRoute(),
    children: [
      { path: '/mymain/main', name: 'dashboard', component: () => import('@/views/DashboardView.vue'), meta: { title: '我的主页', module: 'workbench' } },
      { path: '/call/calling', name: 'calling', component: () => import('@/views/calling/CallingView.vue'), meta: { title: '正在呼叫', module: 'workbench' } },
      { path: '/dialcenter/multtask', name: 'multtask', component: () => import('@/views/calling/MultiTaskView.vue'), meta: { title: '多任务呼叫', module: 'workbench' } },
      { path: '/dialcenter/callout', name: 'callout', component: () => import('@/views/calling/CallRecordsView.vue'), meta: { title: '呼出记录', module: 'workbench' } },
      { path: '/masscall/calllist', name: 'calllist', component: () => import('@/views/calling/LeadListView.vue'), meta: { title: '名单数据', module: 'workbench' } },
      { path: '/dialcenter/callin', name: 'callin', component: () => import('@/views/calling/InboundRouteView.vue'), meta: { title: '呼入接待', module: 'workbench' } },
      { path: '/dialcenter/dayshieldmanage', name: 'dayshield', component: () => import('@/views/calling/DayShieldView.vue'), meta: { title: '天盾拦截', module: 'workbench' } },
      { path: '/dialcenter/callblackmanage', name: 'blacklist', component: () => import('@/views/admin/AdminBlacklistView.vue'), meta: { title: '通话黑名单', module: 'workbench' } },
      { path: '/bot/botview', name: 'botview', component: () => import('@/views/bot/BotManageView.vue'), meta: { title: 'BOT管理', module: 'workbench' } },
      { path: '/bot/semantemelabel', name: 'semantic', component: () => import('@/views/bot/SemanticLabelView.vue'), meta: { title: '语义标签', module: 'workbench' } },
      { path: '/statistic/mobilestatistic', name: 'mobilestatistic', component: () => import('@/views/calling/CallStatsView.vue'), meta: { title: '通话统计', module: 'workbench' } },
      { path: '/statistic/financialOverview', name: 'financial', component: () => import('@/views/StandardTableView.vue'), meta: { title: '财务状况', module: 'workbench', pageKey: '/statistic/financialOverview' } },
      { path: '/statistic/expensereport', name: 'expense', component: () => import('@/views/StandardTableView.vue'), meta: { title: '消费报表', module: 'workbench', pageKey: '/statistic/expensereport' } },
      { path: '/set/apiandpush', name: 'apiandpush', component: () => import('@/views/settings/ApiAndPushView.vue'), meta: { title: '对接与推送', module: 'workbench' } },
      { path: '/communicate/logsmanage', name: 'logs', component: () => import('@/views/StandardTableView.vue'), meta: { title: '日志分析', module: 'workbench', pageKey: '/communicate/logsmanage' } },
      { path: '/crm/mycustomer', name: 'mycustomer', component: () => import('@/views/crm/CrmCustomerView.vue'), meta: { title: '我的客户', module: 'crm' } },
      { path: '/crm/sea', name: 'sea', component: () => import('@/views/crm/CrmSeaView.vue'), meta: { title: '客户公海', module: 'crm' } },
      { path: '/crm/workremain', name: 'workremain', component: () => import('@/views/crm/CrmReminderView.vue'), meta: { title: '工作提醒', module: 'crm' } },
      { path: '/crm/dialrecord', name: 'crmdial', component: () => import('@/views/calling/CallRecordsView.vue'), meta: { title: '客户通话记录', module: 'crm' } },
      // Admin 系统管理（区分平台超管与企业管理员）
      { path: '/admin/tenants', name: 'admin-tenants', component: () => import('@/views/admin/AdminTenantsView.vue'), meta: { title: '企业租户管理', module: 'admin', requireSuperAdmin: true } },
      { path: '/admin/users', name: 'admin-users', component: () => import('@/views/admin/AdminUsersView.vue'), meta: { title: '账号与权限', module: 'admin', requireAdmin: true } },
      { path: '/admin/lines', name: 'admin-lines', component: () => import('@/views/admin/AdminLinesView.vue'), meta: { title: 'SIP/WS线路', module: 'admin', requireAdmin: true } },
      { path: '/admin/engines', name: 'admin-engines', component: () => import('@/views/admin/AdminEnginesView.vue'), meta: { title: 'AI引擎配置', module: 'admin', requireSuperAdmin: true } },
      { path: '/admin/keywords', name: 'admin-keywords', component: () => import('@/views/admin/AdminKeywordsView.vue'), meta: { title: '系统关键词', module: 'admin', requireSuperAdmin: true } },
      { path: '/admin/shield', name: 'admin-shield', component: () => import('@/views/admin/AdminShieldView.vue'), meta: { title: '天盾拦截配置', module: 'admin', requireSuperAdmin: true } },
      { path: '/admin/blacklist', name: 'admin-blacklist', component: () => import('@/views/admin/AdminBlacklistView.vue'), meta: { title: '通话黑名单', module: 'admin', requireAdmin: true } },
      { path: '/admin/voices', name: 'admin-voices', component: () => import('@/views/admin/AdminVoicesView.vue'), meta: { title: '音色克隆审核', module: 'admin', requireAdmin: true } },
      { path: '/admin/monitor', name: 'admin-monitor', component: () => import('@/views/admin/AdminMonitorView.vue'), meta: { title: '系统监控与审计', module: 'admin', requireSuperAdmin: true } }
    ]
  },
  { path: '/:pathMatch(.*)*', redirect: () => useAppStore().firstAllowedRoute() }
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

let hooksBound = false
function ensureAuthHooks() {
  if (hooksBound) return
  hooksBound = true
  registerAuthHooks({
    onUnauthorized: () => {
      const appStore = useAppStore()
      appStore.clearAuth()
      if (router.currentRoute.value.path !== '/login') {
        const current = router.currentRoute.value.fullPath
        router.replace({ path: '/login', query: current && current !== '/' ? { redirect: current } : undefined })
      }
    },
    onForbidden: () => {
      const appStore = useAppStore()
      void appStore.refreshMe()
    }
  })
}

router.beforeEach(async to => {
  ensureAuthHooks()
  const appStore = useAppStore()
  if (!appStore.authChecked) {
    await appStore.hydrateAuth()
  }

  if (!to.meta.public && !appStore.isAuthenticated) {
    return { path: '/login', query: to.fullPath !== '/' ? { redirect: to.fullPath } : undefined }
  }

  if (to.path === '/login' && appStore.isAuthenticated) {
    return appStore.firstAllowedRoute()
  }

  if (to.meta.requireSuperAdmin && !appStore.isSuperAdmin) {
    ElMessage.warning('需要平台超级管理员权限才能访问该页面')
    return appStore.firstAllowedRoute()
  }

  if (to.meta.requireAdmin && !appStore.isAdmin) {
    ElMessage.warning('需要管理员权限才能访问该页面')
    return { path: appStore.firstAllowedRoute() }
  }

  if (!to.meta.public && !appStore.hasMenuAccess(to.path)) {
    ElMessage.warning('当前账号无权访问该操作目录')
    const fallback = appStore.firstAllowedRoute()
    if (fallback !== to.path) return { path: fallback }
  }

  if (to.meta.module === 'crm') {
    appStore.topModule = 'crm'
  } else if (to.meta.module === 'admin') {
    appStore.topModule = 'admin'
  } else if (to.meta.module === 'workbench') {
    appStore.topModule = 'workbench'
  }

  document.title = `${(to.meta.title as string) || '工作台'} - 智能语音服务平台`
  return true
})

export default router
