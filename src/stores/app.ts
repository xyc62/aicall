import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { adminApi, authApi } from '@/api/admin'
import { getOverrideTenantId, setOverrideTenantId } from '@/api/http'
import { ALL_MENU_GROUPS, getDefaultMenuPaths } from '@/config/menus'
import type { AdminTenantItem, AuthUserProfile, TopModuleKey } from '@/types/domain'

const THEME_KEY = 'aicall_theme'

export const useAppStore = defineStore('app', () => {
  const user = ref<AuthUserProfile | null>(null)
  const authChecked = ref<boolean>(false)
  const isAuthenticated = computed(() => user.value !== null)
  const isSuperAdmin = computed(() => Boolean(user.value?.isSuperAdmin || user.value?.role === 'SUPER_ADMIN'))
  const isTenantAdmin = computed(() => Boolean(user.value?.isTenantAdmin || user.value?.role === 'TENANT_ADMIN' || user.value?.role === 'ADMIN'))
  const isAdmin = computed(() => Boolean(user.value?.isAdmin || isSuperAdmin.value || isTenantAdmin.value))
  const tenants = ref<AdminTenantItem[]>([])
  const activeTenantId = ref<number>(getOverrideTenantId() ?? 1)
  const isDark = ref<boolean>(localStorage.getItem(THEME_KEY) === 'dark')
  const sidebarCollapsed = ref<boolean>(false)
  const mobileDrawerOpen = ref<boolean>(false)
  const isMobile = ref<boolean>(typeof window !== 'undefined' ? window.innerWidth <= 767 : false)
  const topModule = ref<TopModuleKey>('workbench')

  function applyTheme(dark: boolean) {
    isDark.value = dark
    document.documentElement.classList.toggle('dark', dark)
    localStorage.setItem(THEME_KEY, dark ? 'dark' : 'light')
  }

  function toggleTheme() {
    applyTheme(!isDark.value)
  }

  async function loadTenants(force = false): Promise<void> {
    if (!isSuperAdmin.value) {
      tenants.value = []
      return
    }
    if (!force && tenants.value.length > 0) return
    try {
      tenants.value = await adminApi.listTenants()
    } catch {
      // ignore non-critical dropdown fetch failure
    }
  }

  async function switchTenant(tenantId: number): Promise<void> {
    if (!isSuperAdmin.value) return
    activeTenantId.value = tenantId
    setOverrideTenantId(tenantId)
    await refreshMe()
  }

  function syncTenantAfterAuth(profile: AuthUserProfile | null) {
    if (!profile) {
      setOverrideTenantId(null)
      activeTenantId.value = 1
      tenants.value = []
      return
    }
    if (profile.isSuperAdmin || profile.role === 'SUPER_ADMIN') {
      activeTenantId.value = profile.tenantId || getOverrideTenantId() || 1
      setOverrideTenantId(activeTenantId.value)
    } else {
      setOverrideTenantId(null)
      activeTenantId.value = profile.tenantId || 1
      tenants.value = []
    }
  }

  async function hydrateAuth(): Promise<boolean> {
    if (authChecked.value) return isAuthenticated.value
    try {
      user.value = await authApi.me()
      syncTenantAfterAuth(user.value)
    } catch {
      user.value = null
      syncTenantAfterAuth(null)
    } finally {
      authChecked.value = true
    }
    return isAuthenticated.value
  }

  async function refreshMe(): Promise<void> {
    try {
      user.value = await authApi.me()
      syncTenantAfterAuth(user.value)
      if (!allowedTopModules.value.includes(topModule.value) && allowedTopModules.value.length > 0) {
        // 当前顶层目录已无任何可访问菜单（如管理员被收回全部 admin 目录）时，切到首个可访问目录
        topModule.value = allowedTopModules.value[0]
      }
    } catch {
      clearAuth()
    }
  }

  function clearAuth() {
    user.value = null
    authChecked.value = true
    syncTenantAfterAuth(null)
    if (topModule.value === 'admin') {
      topModule.value = 'workbench'
    }
  }

  async function login(username: string, password: string): Promise<AuthUserProfile> {
    setOverrideTenantId(null)
    const profile = await authApi.login(username, password)
    user.value = profile
    authChecked.value = true
    syncTenantAfterAuth(profile)
    return profile
  }

  async function logout() {
    try {
      await authApi.logout()
    } catch {
      // ignore network error during logout
    }
    clearAuth()
  }

  /** 当前用户是否有权访问指定菜单路径（角色上限 ∩ 已分配菜单） */
  function hasMenuAccess(path: string): boolean {
    if (!isAuthenticated.value) return false
    if (isSuperAdmin.value) return true
    const roleCeiling = new Set(getDefaultMenuPaths(user.value?.role))
    if (!roleCeiling.has(path)) return false
    const allowedMenus = user.value?.allowedMenus
    if (allowedMenus == null) return true
    return allowedMenus.includes(path)
  }

  const allowedTopModules = computed<TopModuleKey[]>(() =>
    (['workbench', 'crm', 'admin'] as TopModuleKey[]).filter(mod =>
      ALL_MENU_GROUPS.some(group => group.module === mod && group.items.some(item => hasMenuAccess(item.path)))
    )
  )

  /** 指定模块（或全站）的第一条有权限路径 */
  function firstAllowedRoute(mod?: TopModuleKey): string {
    const groups = ALL_MENU_GROUPS.filter(group => !mod || group.module === mod)
    if (!mod && hasMenuAccess('/bot/botview')) return '/bot/botview'
    for (const group of groups) {
      const hit = group.items.find(item => hasMenuAccess(item.path))
      if (hit) return hit.path
    }
    return '/mymain/main'
  }

  function syncViewport() {
    isMobile.value = window.innerWidth <= 767
    if (!isMobile.value) {
      mobileDrawerOpen.value = false
    }
  }

  return {
    user,
    authChecked,
    isAuthenticated,
    isAdmin,
    isSuperAdmin,
    isTenantAdmin,
    tenants,
    activeTenantId,
    isDark,
    sidebarCollapsed,
    mobileDrawerOpen,
    isMobile,
    topModule,
    applyTheme,
    toggleTheme,
    loadTenants,
    switchTenant,
    hydrateAuth,
    refreshMe,
    clearAuth,
    login,
    logout,
    syncViewport,
    hasMenuAccess,
    allowedTopModules,
    firstAllowedRoute
  }
})
