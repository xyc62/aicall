import type { TopModuleKey } from '@/types/domain'

export type MenuScope = 'all' | 'tenant_admin' | 'super_admin'

export interface MenuItemDef {
  path: string
  title: string
  iconName: string
  scope: MenuScope
  /** 企业管理员视角下显示的标题（不填则沿用 title） */
  tenantAdminTitle?: string
}

export interface MenuGroupDef {
  key: string
  label: string
  short: string
  module: TopModuleKey
  items: MenuItemDef[]
}

const MODULE_LABELS: Record<TopModuleKey, string> = {
  workbench: 'AI工作台',
  crm: '客户中心',
  admin: '系统管理'
}

const MODULE_ORDER: TopModuleKey[] = ['workbench', 'crm', 'admin']

export const ALL_MENU_GROUPS: MenuGroupDef[] = [
  {
    key: 'wb-overview',
    label: '总览',
    short: '总览',
    module: 'workbench',
    items: [{ path: '/mymain/main', title: '我的主页', iconName: 'HomeFilled', scope: 'all' }]
  },
  {
    key: 'wb-callcenter',
    label: 'AI呼叫中心',
    short: '呼叫',
    module: 'workbench',
    items: [
      { path: '/call/calling', title: '正在呼叫', iconName: 'PhoneFilled', scope: 'all' },
      { path: '/dialcenter/multtask', title: '多任务呼叫', iconName: 'Phone', scope: 'all' },
      { path: '/dialcenter/callout', title: '呼出记录', iconName: 'List', scope: 'all' },
      { path: '/masscall/calllist', title: '名单数据', iconName: 'Document', scope: 'all' },
      { path: '/dialcenter/callin', title: '呼入接待', iconName: 'Phone', scope: 'all' },
      { path: '/dialcenter/dayshieldmanage', title: '天盾拦截', iconName: 'Warning', scope: 'all' },
      { path: '/dialcenter/callblackmanage', title: '通话黑名单', iconName: 'Warning', scope: 'all' }
    ]
  },
  {
    key: 'wb-engine',
    label: 'AI引擎',
    short: '引擎',
    module: 'workbench',
    items: [
      { path: '/bot/botview', title: 'BOT管理', iconName: 'Cpu', scope: 'all' },
      { path: '/bot/semantemelabel', title: '语义标签', iconName: 'PriceTag', scope: 'all' }
    ]
  },
  {
    key: 'wb-stats',
    label: '统计与系统',
    short: '统计',
    module: 'workbench',
    items: [
      { path: '/statistic/mobilestatistic', title: '通话统计', iconName: 'DataAnalysis', scope: 'all' },
      { path: '/statistic/financialOverview', title: '财务状况', iconName: 'Wallet', scope: 'all' },
      { path: '/statistic/expensereport', title: '消费报表', iconName: 'Document', scope: 'all' },
      { path: '/set/apiandpush', title: '对接与推送', iconName: 'Setting', scope: 'all' },
      { path: '/communicate/logsmanage', title: '日志分析', iconName: 'List', scope: 'all' }
    ]
  },
  {
    key: 'crm-center',
    label: '客户中心',
    short: '客户',
    module: 'crm',
    items: [
      { path: '/crm/mycustomer', title: '我的客户', iconName: 'UserFilled', scope: 'all' },
      { path: '/crm/sea', title: '客户公海', iconName: 'UserFilled', scope: 'all' },
      { path: '/crm/workremain', title: '工作提醒', iconName: 'Bell', scope: 'all' },
      { path: '/crm/dialrecord', title: '通话记录', iconName: 'Phone', scope: 'all' }
    ]
  },
  {
    key: 'admin-tenant',
    label: '租户与账号',
    short: '租户',
    module: 'admin',
    items: [
      { path: '/admin/tenants', title: '企业租户管理', iconName: 'HomeFilled', scope: 'super_admin' },
      { path: '/admin/users', title: '账号与权限', iconName: 'UserFilled', scope: 'tenant_admin' },
      { path: '/admin/lines', title: 'SIP/WS线路', iconName: 'Phone', scope: 'tenant_admin', tenantAdminTitle: '企业线路分配' },
      { path: '/admin/engines', title: 'AI引擎配置', iconName: 'Setting', scope: 'super_admin' }
    ]
  },
  {
    key: 'admin-dialog',
    label: '对话策略',
    short: '对话',
    module: 'admin',
    items: [{ path: '/admin/keywords', title: '系统关键词', iconName: 'ChatDotRound', scope: 'super_admin' }]
  },
  {
    key: 'admin-risk',
    label: '风控与拦截',
    short: '风控',
    module: 'admin',
    items: [
      { path: '/admin/shield', title: '天盾拦截配置', iconName: 'Warning', scope: 'super_admin' },
      { path: '/admin/blacklist', title: '通话黑名单', iconName: 'Warning', scope: 'tenant_admin' }
    ]
  },
  {
    key: 'admin-voice',
    label: '语音与观测',
    short: '观测',
    module: 'admin',
    items: [
      { path: '/admin/voices', title: '音色克隆审核', iconName: 'Cpu', scope: 'tenant_admin' },
      { path: '/admin/monitor', title: '系统监控审计', iconName: 'DataAnalysis', scope: 'super_admin' }
    ]
  }
]

export const ALL_MENU_ITEMS: MenuItemDef[] = ALL_MENU_GROUPS.flatMap(group => group.items)

/** 某角色可见（可分配）的菜单项 */
export function getMenuItemsForRole(role?: string | null): MenuItemDef[] {
  const isSuperAdmin = role === 'SUPER_ADMIN'
  const isTenantAdmin = isSuperAdmin || role === 'TENANT_ADMIN' || role === 'ADMIN'
  return ALL_MENU_ITEMS.filter(item => {
    if (item.scope === 'super_admin') return isSuperAdmin
    if (item.scope === 'tenant_admin') return isTenantAdmin
    return true
  })
}

/** 某角色的默认菜单上限路径集合 */
export function getDefaultMenuPaths(role?: string | null): string[] {
  return getMenuItemsForRole(role).map(item => item.path)
}

export function getMenuItemByPath(path: string): MenuItemDef | null {
  return ALL_MENU_ITEMS.find(item => item.path === path) ?? null
}

export function getModuleByPath(path: string): TopModuleKey | null {
  return ALL_MENU_GROUPS.find(g => g.items.some(i => i.path === path))?.module ?? null
}

export interface AssignableMenuItem {
  path: string
  title: string
}

export interface AssignableMenuGroup {
  label: string
  items: AssignableMenuItem[]
}

export interface AssignableMenuModule {
  key: TopModuleKey
  label: string
  groups: AssignableMenuGroup[]
}

const TENANT_ADMIN_ORDER: TopModuleKey[] = ['workbench', 'crm', 'admin']

/** 供超管为指定角色勾选的菜单模块（按模块 → 分组层级） */
export function getAssignableMenuModules(role?: string | null): AssignableMenuModule[] {
  const isSuperAdmin = role === 'SUPER_ADMIN'
  const isTenantAdmin = isSuperAdmin || role === 'TENANT_ADMIN' || role === 'ADMIN'
  const order = isSuperAdmin ? MODULE_ORDER : isTenantAdmin ? TENANT_ADMIN_ORDER : (['workbench', 'crm'] as TopModuleKey[])
  const visible = new Set(getMenuItemsForRole(role))

  return order
    .map(key => {
      const groups = ALL_MENU_GROUPS
        .filter(group => group.module === key)
        .map(group => ({
          label: group.label,
          items: group.items
            .filter(item => visible.has(item))
            .map(item => ({
              path: item.path,
              // 企业管理员侧边栏中该菜单显示的标题
              title: !isSuperAdmin && item.tenantAdminTitle ? item.tenantAdminTitle : item.title
            }))
        }))
        .filter(group => group.items.length > 0)
      return {
        key,
        label: !isSuperAdmin && isTenantAdmin && key === 'admin' ? `${MODULE_LABELS[key]}·企业级` : MODULE_LABELS[key],
        groups
      }
    })
    .filter(module => module.groups.length > 0)
}
