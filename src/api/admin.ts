import { apiRequest } from './http'
import type {
  AdminLineItem,
  AdminTenantItem,
  AdminUserItem,
  AuditLogItem,
  AuthUserProfile,
  BlacklistEntryItem,
  ConfigSectionView,
  KeywordCategory,
  MonitorOverview,
  ShieldCategoryApi,
  ShieldConfigApi,
  SystemKeywordView,
  VoiceProfileItem
} from '@/types/domain'

export const authApi = {
  login(username: string, password: string) {
    return apiRequest<AuthUserProfile>('/api/v1/auth/login', {
      method: 'POST',
      body: { username, password }
    })
  },
  logout() {
    return apiRequest<void>('/api/v1/auth/logout', { method: 'POST' })
  },
  me() {
    return apiRequest<AuthUserProfile>('/api/v1/auth/me')
  }
}

export const adminApi = {
  // Tenants (SUPER_ADMIN)
  listTenants() {
    return apiRequest<AdminTenantItem[]>('/api/v1/admin/tenants')
  },
  createTenant(body: Record<string, unknown>) {
    return apiRequest<AdminTenantItem>('/api/v1/admin/tenants', { method: 'POST', body })
  },
  updateTenant(id: number, body: Record<string, unknown>) {
    return apiRequest<AdminTenantItem>(`/api/v1/admin/tenants/${id}`, { method: 'PUT', body })
  },

  // Users
  listUsers(tenantId?: number | null) {
    const q = tenantId ? `?tenantId=${tenantId}` : ''
    return apiRequest<AdminUserItem[]>(`/api/v1/admin/users${q}`)
  },
  createUser(body: Record<string, unknown>) {
    return apiRequest<AdminUserItem>('/api/v1/admin/users', { method: 'POST', body })
  },
  updateUser(id: number, body: Record<string, unknown>) {
    return apiRequest<AdminUserItem>(`/api/v1/admin/users/${id}`, { method: 'PUT', body })
  },
  resetPassword(id: number, password: string) {
    return apiRequest<void>(`/api/v1/admin/users/${id}/reset-password`, {
      method: 'POST',
      body: { password }
    })
  },
  deleteUser(id: number) {
    return apiRequest<void>(`/api/v1/admin/users/${id}`, { method: 'DELETE' })
  },

  // Lines
  listLines(tenantId?: number | null) {
    const q = tenantId ? `?tenantId=${tenantId}` : ''
    return apiRequest<AdminLineItem[]>(`/api/v1/admin/lines${q}`)
  },
  createLine(body: Record<string, unknown>) {
    return apiRequest<AdminLineItem>('/api/v1/admin/lines', { method: 'POST', body })
  },
  updateLine(id: number, body: Record<string, unknown>) {
    return apiRequest<AdminLineItem>(`/api/v1/admin/lines/${id}`, { method: 'PUT', body })
  },
  deleteLine(id: number) {
    return apiRequest<void>(`/api/v1/admin/lines/${id}`, { method: 'DELETE' })
  },
  restartLine(id: number) {
    return apiRequest<Record<string, unknown>>(`/api/v1/admin/lines/${id}/restart`, { method: 'POST' })
  },
  setLinePower(id: number, enabled: boolean) {
    return apiRequest<Record<string, unknown>>(`/api/v1/lines/${id}/power`, {
      method: 'POST',
      body: { enabled }
    })
  },

  // Configs & Health
  getAllConfigs() {
    return apiRequest<Record<string, ConfigSectionView>>('/api/v1/admin/configs')
  },
  updateConfig(section: string, body: Record<string, unknown>) {
    return apiRequest<ConfigSectionView>(`/api/v1/admin/configs/${section}`, {
      method: 'PUT',
      body
    })
  },
  probeHealth(target: string, overrideBody?: Record<string, unknown>) {
    return apiRequest<{ ok: boolean; target: string; latencyMs?: number; detail: string; nativeStatus?: Record<string, unknown> }>(
      `/api/v1/admin/health/${target}`,
      { method: 'POST', body: overrideBody ?? {} }
    )
  },
  getCtiStatus() {
    return apiRequest<{
      enabled: boolean
      mode: string
      wsUrl: string
      lastError: string
      loggedInCount: number
      monitoredActiveCalls: number
      sessions: Array<{
        seatDn: string
        extension: string
        role: string
        connected: boolean
        loggedIn: boolean
        conflictHalted: boolean
        status: string
        monitoredCount: number
        activeCallId: string
      }>
    }>('/api/v1/admin/cti/status')
  },

  // System keywords
  getDialogueKeywords() {
    return apiRequest<SystemKeywordView>('/api/v1/admin/dialogue-keywords')
  },
  updateDialogueKeywords(library: { enabled: boolean } & Record<KeywordCategory, string[]>) {
    return apiRequest<SystemKeywordView>('/api/v1/admin/dialogue-keywords', {
      method: 'PUT',
      body: library
    })
  },

  // Voices
  listVoices() {
    return apiRequest<VoiceProfileItem[]>('/api/v1/admin/voices')
  },
  createVoice(body: {
    username?: string
    displayName: string
    providerEngine: 'qianwen' | 'local'
    source: 'mic' | 'upload' | 'provider_id'
    audioBase64?: string
    fileName?: string
    mimeType?: string
    durationSec?: number
    providerVoiceId?: string
    enrollAudioUrl?: string
    autoApprove?: boolean
    note?: string
  }) {
    return apiRequest<{
      voice: VoiceProfileItem
      voiceCode: string
      enrollDetail: string
      enrollFailed?: boolean
      pregen: Record<string, unknown>
    }>('/api/v1/admin/voices', { method: 'POST', body })
  },
  deleteVoice(id: number) {
    return apiRequest<{ deleted: boolean; id: number }>(`/api/v1/admin/voices/${id}`, {
      method: 'DELETE'
    })
  },
  reviewVoice(id: number, action: 'approve' | 'reject', note = '') {
    return apiRequest<{ voice: VoiceProfileItem; pregen: Record<string, unknown> }>(
      `/api/v1/admin/voices/${id}/review`,
      { method: 'POST', body: { action, note } }
    )
  },
  triggerPregen(id: number) {
    return apiRequest<{ voice: VoiceProfileItem; pregen: Record<string, unknown> }>(
      `/api/v1/admin/voices/${id}/pregen`,
      { method: 'POST' }
    )
  },

  // Monitor & Audit
  getMonitorOverview() {
    return apiRequest<MonitorOverview>('/api/v1/admin/monitor/overview')
  },
  listAuditLogs(limit = 50) {
    return apiRequest<AuditLogItem[]>(`/api/v1/admin/audit-logs?limit=${limit}`)
  },

  // Shield
  getShieldConfig() {
    return apiRequest<ShieldConfigApi>('/api/v1/shield')
  },
  toggleShieldCategory(id: number, enabled: boolean) {
    return apiRequest<ShieldCategoryApi>(`/api/v1/shield/categories/${id}/toggle`, {
      method: 'PUT',
      body: { enabled }
    })
  },
  saveShieldCustomWords(words: string[], autoBlacklistEnabled: boolean) {
    return apiRequest<{ customWords: string[]; autoBlacklistEnabled: boolean }>('/api/v1/shield/custom-words', {
      method: 'PUT',
      body: { words, autoBlacklistEnabled }
    })
  },
  createShieldCategory(body: Record<string, unknown>) {
    return apiRequest<ShieldCategoryApi>('/api/v1/admin/shield/categories', { method: 'POST', body })
  },
  updateShieldCategory(id: number, body: Record<string, unknown>) {
    return apiRequest<ShieldCategoryApi>(`/api/v1/admin/shield/categories/${id}`, { method: 'PUT', body })
  },
  deleteShieldCategory(id: number) {
    return apiRequest<void>(`/api/v1/admin/shield/categories/${id}`, { method: 'DELETE' })
  },

  // Blacklist
  listBlacklist(params: { q?: string; source?: string; isGlobal?: boolean | null } = {}) {
    const sp = new URLSearchParams()
    if (params.q) sp.set('q', params.q)
    if (params.source) sp.set('source', params.source)
    if (typeof params.isGlobal === 'boolean') sp.set('isGlobal', String(params.isGlobal))
    const qs = sp.toString()
    return apiRequest<BlacklistEntryItem[]>(`/api/v1/blacklist${qs ? `?${qs}` : ''}`)
  },
  addBlacklist(body: { phones: string; reason: string; isGlobal: boolean; validDays: number | null }) {
    return apiRequest<{ addedCount: number; skippedCount: number; added: string[] }>('/api/v1/admin/blacklist', {
      method: 'POST',
      body
    })
  },
  deleteBlacklist(id: number) {
    return apiRequest<void>(`/api/v1/admin/blacklist/${id}`, { method: 'DELETE' })
  }
}
