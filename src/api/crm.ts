import { apiRequest, appendTenantQuery } from './http'

export interface CallRecordSummary {
  id: number
  callUuid: string
  externalCallId?: string
  direction: 'outbound' | 'inbound'
  phone: string
  customerName: string
  taskId: number | null
  taskName: string
  scriptId: number | null
  scriptName: string
  status: string
  statusLabel: string
  outcome: string
  durationSec: number
  rounds: number
  grade: string
  tags: string[]
  markedValid: boolean
  remark: string
  audioPath: string
  hasAudio: boolean
  createdAt: string
  answeredAt: string
  endedAt: string
}

export interface CallRecordTurn {
  id: number
  turnSeq: number
  epochNo: number
  role: 'customer' | 'ai' | 'agent' | 'system'
  text: string
  nodeId: number | null
  nodeName: string
  decisionTrace: Record<string, unknown> | null
  createdAt: string
  /** 该轮在全程录音中的截取区间（毫秒），后端未截取时为 null */
  audioStartMs?: number | null
  audioEndMs?: number | null
  /** 是否存在该轮的单声道截取音频 */
  hasTurnAudio?: boolean
}

export interface CallRecordsResponse {
  records: CallRecordSummary[]
  total?: number
  page?: number
  pageSize?: number
  summary: {
    total: number
    connected: number
    connectRate: number
    intentAB: number
    validCount: number
    avgDurationSec: number
  }
}

export interface DashboardStatsResponse {
  kpi: {
    todayTotal: number
    todayConnected: number
    todayConnectRate: number
    todayIntentAB: number
    todayAbRate: number
    runningTasks: number
    activeCalls: number
    lineCapacity: number
    pendingReminders: number
    sevenDayTotal: number
  }
  trend: {
    date: string
    label: string
    total: number
    connected: number
    connectRate: number
    avgDurationSec: number
    intentAB: number
  }[]
  intentStats: {
    name: string
    count: number
    pct: number
    color: string
  }[]
  tasks: {
    id: number
    name: string
    scriptId: number
    script: string
    concurrency: number
    done: number
    total: number
    intentAB: number
    status: 'running' | 'paused'
  }[]
}

export interface CrmCustomerItem {
  id: number
  ownerUserId: number | null
  name: string
  phone: string
  grade: string
  source: string
  tags: string[]
  status: string
  statusLabel: string
  seaReason: string
  nextFollowAt: string
  lastCallAt: string
  createdAt: string
}

export interface CrmReminderItem {
  id: number
  customerId: number | null
  customerName: string
  customerPhone: string
  callUuid: string
  title: string
  remindAt: string
  overdue: boolean
  status: 'pending' | 'done'
  createdAt: string
}

export interface InboundRouteItem {
  id: number
  lineId: number | null
  lineName: string
  calleePattern: string
  scriptId: number | null
  scriptName: string
  transferTarget: string
  enabled: boolean
  createdAt: string
}

export interface InboundRoutesResponse {
  routes: InboundRouteItem[]
  lines: { id: number; name: string; enabled: boolean }[]
  scripts: { id: number; name: string; enabled: boolean }[]
  todayInboundTotal: number
  canManage: boolean
}

export const callRecordApi = {
  list(params?: { q?: string; grade?: string; direction?: string; markedValid?: boolean; limit?: number; page?: number; pageSize?: number; startTime?: string; endTime?: string }) {
    const qs = new URLSearchParams()
    if (params?.startTime) qs.set('startTime', params.startTime)
    if (params?.endTime) qs.set('endTime', params.endTime)
    if (params?.q) qs.set('q', params.q)
    if (params?.grade) qs.set('grade', params.grade)
    if (params?.direction) qs.set('direction', params.direction)
    if (params?.markedValid) qs.set('markedValid', 'true')
    if (params?.page) qs.set('page', String(params.page))
    if (params?.pageSize) qs.set('pageSize', String(params.pageSize))
    if (params?.limit) qs.set('limit', String(params.limit))
    const suffix = qs.toString() ? `?${qs.toString()}` : ''
    return apiRequest<CallRecordsResponse>(`/api/v1/calls/records${suffix}`)
  },
  detail(callUuid: string) {
    return apiRequest<{ record: CallRecordSummary; turns: CallRecordTurn[] }>(`/api/v1/calls/records/${encodeURIComponent(callUuid)}`)
  },
  markValid(callUuid: string, valid: boolean) {
    return apiRequest<CallRecordSummary>(`/api/v1/calls/records/${encodeURIComponent(callUuid)}/mark-valid`, {
      method: 'POST',
      body: { valid }
    })
  },
  // Fetched by the browser itself (an <audio> element, a download link), so the tenant travels as a query parameter
  audioUrl(callUuid: string) {
    return appendTenantQuery(
      `/api/v1/calls/records/${encodeURIComponent(callUuid)}/audio?_t=${Date.now()}`
    )
  },
  // 单轮截取的单声道原声，同样由浏览器直接访问，租户以查询参数携带
  turnAudioUrl(callUuid: string, turnId: number) {
    return appendTenantQuery(
      `/api/v1/calls/records/${encodeURIComponent(callUuid)}/turns/${turnId}/audio`
    )
  },
  exportUrl(params?: { q?: string; grade?: string; direction?: string; markedValid?: boolean; startTime?: string; endTime?: string }) {
    const qs = new URLSearchParams()
    if (params?.startTime) qs.set('startTime', params.startTime)
    if (params?.endTime) qs.set('endTime', params.endTime)
    if (params?.q) qs.set('q', params.q)
    if (params?.grade) qs.set('grade', params.grade)
    if (params?.direction) qs.set('direction', params.direction)
    if (params?.markedValid) qs.set('markedValid', 'true')
    qs.set('_t', String(Date.now()))
    return appendTenantQuery(`/api/v1/calls/records/export?${qs.toString()}`)
  },
  dashboard() {
    return apiRequest<DashboardStatsResponse>('/api/v1/stats/dashboard')
  }
}

export const crmApi = {
  listCustomers(params?: { q?: string; grade?: string; status?: string }) {
    const qs = new URLSearchParams()
    if (params?.q) qs.set('q', params.q)
    if (params?.grade) qs.set('grade', params.grade)
    if (params?.status) qs.set('status', params.status)
    const suffix = qs.toString() ? `?${qs.toString()}` : ''
    return apiRequest<CrmCustomerItem[]>(`/api/v1/crm/customers${suffix}`)
  },
  createCustomer(payload: {
    name: string
    phone: string
    grade?: string
    source?: string
    tags?: string[]
    status?: string
    nextFollowAt?: string
    followNote?: string
  }) {
    return apiRequest<CrmCustomerItem>('/api/v1/crm/customers', { method: 'POST', body: payload })
  },
  updateCustomer(
    id: number,
    payload: {
      name?: string
      grade?: string
      status?: string
      tags?: string[]
      nextFollowAt?: string
      followNote?: string
      createReminder?: boolean
    }
  ) {
    return apiRequest<CrmCustomerItem>(`/api/v1/crm/customers/${id}`, { method: 'PUT', body: payload })
  },
  releaseToSea(id: number, reason = '') {
    return apiRequest<{ released: boolean; id: number }>(`/api/v1/crm/customers/${id}/release`, {
      method: 'POST',
      body: { reason }
    })
  },
  deleteCustomer(id: number) {
    return apiRequest<{ deleted: boolean }>(`/api/v1/crm/customers/${id}`, { method: 'DELETE' })
  },
  listSea(params?: { q?: string; grade?: string }) {
    const qs = new URLSearchParams()
    if (params?.q) qs.set('q', params.q)
    if (params?.grade) qs.set('grade', params.grade)
    const suffix = qs.toString() ? `?${qs.toString()}` : ''
    return apiRequest<CrmCustomerItem[]>(`/api/v1/crm/sea${suffix}`)
  },
  claimSea(id: number) {
    return apiRequest<CrmCustomerItem>(`/api/v1/crm/sea/${id}/claim`, { method: 'POST' })
  },
  listReminders(status = 'all') {
    return apiRequest<CrmReminderItem[]>(`/api/v1/crm/reminders?status=${encodeURIComponent(status)}`)
  },
  createReminder(payload: { title: string; customerId?: number | null; callUuid?: string; remindAt?: string }) {
    return apiRequest<CrmReminderItem>('/api/v1/crm/reminders', { method: 'POST', body: payload })
  },
  setReminderStatus(id: number, status: 'pending' | 'done') {
    return apiRequest<CrmReminderItem>(`/api/v1/crm/reminders/${id}/status`, { method: 'POST', body: { status } })
  },
  deleteReminder(id: number) {
    return apiRequest<{ deleted: boolean }>(`/api/v1/crm/reminders/${id}`, { method: 'DELETE' })
  }
}

export const inboundApi = {
  listRoutes() {
    return apiRequest<InboundRoutesResponse>('/api/v1/inbound/routes')
  },
  createRoute(payload: {
    lineId?: number | null
    calleePattern: string
    scriptId: number
    transferTarget: string
    enabled: boolean
  }) {
    return apiRequest<InboundRouteItem>('/api/v1/inbound/routes', { method: 'POST', body: payload })
  },
  updateRoute(
    id: number,
    payload: {
      lineId?: number | null
      calleePattern: string
      scriptId: number
      transferTarget: string
      enabled: boolean
    }
  ) {
    return apiRequest<InboundRouteItem>(`/api/v1/inbound/routes/${id}`, { method: 'PUT', body: payload })
  },
  deleteRoute(id: number) {
    return apiRequest<{ deleted: boolean }>(`/api/v1/inbound/routes/${id}`, { method: 'DELETE' })
  },
  simulateCall(id: number, payload?: { callerPhone?: string; callerName?: string; autoCustomer?: boolean }) {
    return apiRequest<{ uuid: string; phone: string }>(`/api/v1/inbound/routes/${id}/simulate`, {
      method: 'POST',
      body: payload || {}
    })
  }
}
