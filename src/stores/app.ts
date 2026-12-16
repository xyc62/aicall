import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { authApi } from '@/api/admin'
import type { AuthUserProfile, TopModuleKey } from '@/types/domain'

const THEME_KEY = 'aicall_theme'

export const useAppStore = defineStore('app', () => {
  const user = ref<AuthUserProfile | null>(null)
  const authChecked = ref<boolean>(false)
  const isAuthenticated = computed(() => user.value !== null)
  const isAdmin = computed(() => Boolean(user.value?.isAdmin))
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

  async function hydrateAuth(): Promise<boolean> {
    if (authChecked.value) return isAuthenticated.value
    try {
      user.value = await authApi.me()
    } catch {
      user.value = null
    } finally {
      authChecked.value = true
    }
    return isAuthenticated.value
  }

  async function refreshMe(): Promise<void> {
    try {
      user.value = await authApi.me()
      if (!user.value?.isAdmin && topModule.value === 'admin') {
        topModule.value = 'workbench'
      }
    } catch {
      clearAuth()
    }
  }

  function clearAuth() {
    user.value = null
    authChecked.value = true
    if (topModule.value === 'admin') {
      topModule.value = 'workbench'
    }
  }

  async function login(username: string, password: string): Promise<AuthUserProfile> {
    const profile = await authApi.login(username, password)
    user.value = profile
    authChecked.value = true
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
    isDark,
    sidebarCollapsed,
    mobileDrawerOpen,
    isMobile,
    topModule,
    applyTheme,
    toggleTheme,
    hydrateAuth,
    refreshMe,
    clearAuth,
    login,
    logout,
    syncViewport
  }
})
